package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.PayrollOperations;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 教师课酬（H10-01）：按作用域规则把课次与教学活动折算成月度课酬单。
 *
 * <p>规则优先级固定为「教师 + 班型 &gt; 教师 &gt; 班型 &gt; 全校默认」，同一作用域取生效日期最新的一条； 没有命中规则不阻断生成，金额记 0 并标
 * NO_RULE，由教务在确认前补规则后重新生成。 课次按实际授课教师计酬，只统计 CONFIRMED/CLOSED；教学活动优先取登记的 pay_amount，为 0 时回落到活动费率。
 *
 * <p>生成按「请求号 + 学校 + 月份指纹」幂等，已确认的课酬单不能重新生成；确认后明细一并置为 CONFIRMED。
 */
@Service
class PayrollService implements PayrollOperations {
  private static final String READ = "PAYROLL_READ";
  private static final String MAINTAIN = "PAYROLL_MAINTAIN";
  private static final String SELF = "TEACHING_SELF_READ";
  private static final String RESOURCE = "TEACHING";
  private static final int MAX_CLASS_MODEL = 32;
  private static final BigDecimal MAX_RATE = new BigDecimal("1000000");
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  PayrollService(CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<PayRuleView> payRules(UUID schoolId, UUID teacherId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope(RESOURCE);
      actors.requireAction(READ);
      return tx.execute(
          scope.tenantId(),
          () -> {
            var readable = actors.requireResourceScopeInTransaction(RESOURCE);
            actors.requireActionInTransaction(READ);
            requireReadable(readable, schoolId);
            var rows =
                sql.fetch(
                    "select r.id,r.school_id,s.name as school_name,r.teacher_id,t.name as teacher_name,"
                        + "r.class_model_code,r.lesson_rate,r.activity_rate,r.effective_from,"
                        + "r.created_by,a.login as created_by_login,r.created_at,r.version"
                        + " from teaching.pay_rule r"
                        + " join organization.unit s on s.id=r.school_id and s.tenant_id=r.tenant_id"
                        + " left join organization.teacher t on t.tenant_id=r.tenant_id and t.id=r.teacher_id"
                        + " left join identity.account a on a.id=r.created_by"
                        + " where r.tenant_id=? and r.school_id=?"
                        + (teacherId == null ? "" : " and r.teacher_id=?")
                        + " order by r.effective_from desc,r.teacher_id,r.class_model_code",
                    teacherId == null
                        ? new Object[] {scope.tenantId(), schoolId}
                        : new Object[] {scope.tenantId(), schoolId, teacherId});
            var out = new ArrayList<PayRuleView>();
            for (var row : rows) out.add(ruleView(row));
            return List.copyOf(out);
          });
    }
  }

  @Override
  public PayRuleView createPayRule(SavePayRule command) {
    if (command == null) throw new IllegalArgumentException("需要计酬规则");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var lessonRate = rate(command.lessonRate(), "课次费率");
    var activityRate = rate(command.activityRate(), "活动费率");
    var effectiveFrom = date(command.effectiveFrom(), "生效日期");
    var classModel = trim(command.classModelCode(), MAX_CLASS_MODEL);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            requireWritableSchool(verified, command.schoolId());
            requireTeacher(command.schoolId(), command.teacherId());
            var fingerprint =
                fingerprint(
                    "pay-rule",
                    command.schoolId(),
                    command.teacherId(),
                    classModel,
                    lessonRate,
                    activityRate,
                    effectiveFrom);
            var replayed =
                sql.fetchOne(
                    "select id,fingerprint from teaching.pay_rule"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (replayed != null) {
              if (!fingerprint.equals(replayed.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return ruleView(ruleRow(replayed.get("id", UUID.class)));
            }
            var id = UUID.randomUUID();
            try {
              sql.execute(
                  "insert into teaching.pay_rule"
                      + "(id,tenant_id,school_id,teacher_id,class_model_code,lesson_rate,activity_rate,"
                      + "effective_from,created_by,request_id,fingerprint)"
                      + " values (?,?,?,?,?,?,?,?,?,?,?)",
                  id,
                  verified.tenantId(),
                  command.schoolId(),
                  command.teacherId(),
                  classModel,
                  lessonRate,
                  activityRate,
                  effectiveFrom,
                  verified.accountId(),
                  command.requestId(),
                  fingerprint);
            } catch (RuntimeException error) {
              if (uniqueViolation(error)) throw new TeachingConflict("PAY_RULE_EXISTS");
              throw error;
            }
            audit(
                verified.tenantId(),
                verified.accountId(),
                "PAY_RULE_CREATED",
                id,
                command.schoolId(),
                "teacher="
                    + Objects.toString(command.teacherId(), "ALL")
                    + ";class="
                    + Objects.toString(classModel, "ALL")
                    + ";from="
                    + effectiveFrom);
            return ruleView(ruleRow(id));
          });
    }
  }

  @Override
  public PayRuleView updatePayRule(UUID id, SavePayRule command) {
    if (id == null) throw new IllegalArgumentException("需要规则编号");
    if (command == null) throw new IllegalArgumentException("需要计酬规则");
    if (command.expectedVersion() == null) throw new IllegalArgumentException("需要版本号");
    var lessonRate = rate(command.lessonRate(), "课次费率");
    var activityRate = rate(command.activityRate(), "活动费率");
    var effectiveFrom = date(command.effectiveFrom(), "生效日期");
    var classModel = trim(command.classModelCode(), MAX_CLASS_MODEL);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            var row =
                sql.fetchOne(
                    "select id,school_id,teacher_id,version from teaching.pay_rule"
                        + " where tenant_id=? and id=? for update",
                    verified.tenantId(),
                    id);
            if (row == null) throw new TeachingConflict("PAY_RULE_NOT_FOUND");
            var schoolId = row.get("school_id", UUID.class);
            requireWritableSchool(verified, schoolId);
            if (command.schoolId() != null && !command.schoolId().equals(schoolId))
              throw new IllegalArgumentException("不能修改规则所属学校");
            if (!command.expectedVersion().equals(row.get("version", Long.class)))
              throw new TeachingConflict("VERSION_CONFLICT");
            var teacherId = command.teacherId();
            requireTeacher(schoolId, teacherId);
            try {
              sql.execute(
                  "update teaching.pay_rule set teacher_id=?,class_model_code=?,lesson_rate=?,"
                      + "activity_rate=?,effective_from=?,version=version+1,updated_at=CURRENT_TIMESTAMP"
                      + " where tenant_id=? and id=?",
                  teacherId,
                  classModel,
                  lessonRate,
                  activityRate,
                  effectiveFrom,
                  verified.tenantId(),
                  id);
            } catch (RuntimeException error) {
              if (uniqueViolation(error)) throw new TeachingConflict("PAY_RULE_EXISTS");
              throw error;
            }
            audit(
                verified.tenantId(),
                verified.accountId(),
                "PAY_RULE_UPDATED",
                id,
                schoolId,
                "teacher="
                    + Objects.toString(teacherId, "ALL")
                    + ";class="
                    + Objects.toString(classModel, "ALL")
                    + ";from="
                    + effectiveFrom);
            return ruleView(ruleRow(id));
          });
    }
  }

  @Override
  public PayrollRunView generate(UUID schoolId, String period, UUID requestId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (requestId == null) throw new IllegalArgumentException("需要请求号");
    var month = month(period);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            requireWritableSchool(verified, schoolId);
            var fingerprint = fingerprint("payroll-generate", schoolId, month.toString());
            var replayed =
                sql.fetchOne(
                    "select id,fingerprint from teaching.payroll_run"
                        + " where tenant_id=? and generated_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    requestId);
            if (replayed != null) {
              if (!fingerprint.equals(replayed.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return runView(replayed.get("id", UUID.class));
            }
            var existing =
                sql.fetchOne(
                    "select id,status from teaching.payroll_run"
                        + " where tenant_id=? and school_id=? and period=? for update",
                    verified.tenantId(),
                    schoolId,
                    month.toString());
            if (existing != null && "CONFIRMED".equals(existing.get("status", String.class)))
              throw new TeachingConflict("PAYROLL_ALREADY_CONFIRMED");
            var runId = existing == null ? UUID.randomUUID() : existing.get("id", UUID.class);
            if (existing == null) {
              sql.execute(
                  "insert into teaching.payroll_run"
                      + "(id,tenant_id,school_id,period,status,generated_by,generated_at,request_id,fingerprint)"
                      + " values (?,?,?,?,'DRAFT',?,CURRENT_TIMESTAMP,?,?)",
                  runId,
                  verified.tenantId(),
                  schoolId,
                  month.toString(),
                  verified.accountId(),
                  requestId,
                  fingerprint);
            } else {
              sql.execute(
                  "update teaching.payroll_run set generated_by=?,generated_at=CURRENT_TIMESTAMP,"
                      + "request_id=?,fingerprint=?,version=version+1"
                      + " where tenant_id=? and id=?",
                  verified.accountId(),
                  requestId,
                  fingerprint,
                  verified.tenantId(),
                  runId);
              sql.execute(
                  "delete from teaching.payroll_item where tenant_id=? and payroll_run_id=?",
                  verified.tenantId(),
                  runId);
            }
            var rules = loadRules(verified.tenantId(), schoolId, month.atEndOfMonth());
            var items = new ArrayList<Item>();
            loadLessons(verified.tenantId(), schoolId, month, rules, items);
            loadActivities(verified.tenantId(), schoolId, month, rules, items);
            for (var item : items) {
              sql.execute(
                  "insert into teaching.payroll_item"
                      + "(id,tenant_id,school_id,period,payroll_run_id,teacher_id,source_type,source_id,"
                      + "occurred_on,hours,rate,amount,amount_status,status,rule_id,request_id,fingerprint)"
                      + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,'DRAFT',?,?,?)",
                  item.id,
                  verified.tenantId(),
                  schoolId,
                  month.toString(),
                  runId,
                  item.teacherId,
                  item.sourceType,
                  item.sourceId,
                  item.occurredOn,
                  item.hours,
                  item.rate,
                  item.amount,
                  item.amountStatus,
                  item.ruleId,
                  requestId,
                  fingerprint("payroll-item", item.sourceType, item.sourceId));
            }
            var noRule = items.stream().filter(item -> "NO_RULE".equals(item.amountStatus)).count();
            audit(
                verified.tenantId(),
                verified.accountId(),
                "PAYROLL_GENERATED",
                runId,
                schoolId,
                "period=" + month + ";items=" + items.size() + ";noRule=" + noRule);
            return runView(runId);
          });
    }
  }

  @Override
  public List<PayrollRunView> payrolls(UUID schoolId, String period) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope(RESOURCE);
      actors.requireAction(READ);
      return tx.execute(
          scope.tenantId(),
          () -> {
            var readable = actors.requireResourceScopeInTransaction(RESOURCE);
            actors.requireActionInTransaction(READ);
            requireReadable(readable, schoolId);
            var out = new ArrayList<PayrollRunView>();
            for (var row :
                sql.fetch(
                    "select id from teaching.payroll_run"
                        + " where tenant_id=? and school_id=?"
                        + (period == null || period.isBlank() ? "" : " and period=?")
                        + " order by period desc",
                    period == null || period.isBlank()
                        ? new Object[] {scope.tenantId(), schoolId}
                        : new Object[] {scope.tenantId(), schoolId, month(period).toString()}))
              out.add(runView(row.get("id", UUID.class)));
            return List.copyOf(out);
          });
    }
  }

  @Override
  public PayrollRunView confirm(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要课酬单编号");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            var row =
                sql.fetchOne(
                    "select id,school_id,period,status from teaching.payroll_run"
                        + " where tenant_id=? and id=? for update",
                    verified.tenantId(),
                    id);
            if (row == null) throw new TeachingConflict("PAYROLL_NOT_FOUND");
            var schoolId = row.get("school_id", UUID.class);
            requireWritableSchool(verified, schoolId);
            if ("CONFIRMED".equals(row.get("status", String.class))) return runView(id);
            sql.execute(
                "update teaching.payroll_run set status='CONFIRMED',confirmed_by=?,"
                    + "confirmed_at=CURRENT_TIMESTAMP,version=version+1"
                    + " where tenant_id=? and id=? and status='DRAFT'",
                verified.accountId(),
                verified.tenantId(),
                id);
            sql.execute(
                "update teaching.payroll_item set status='CONFIRMED'"
                    + " where tenant_id=? and payroll_run_id=?",
                verified.tenantId(),
                id);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "PAYROLL_CONFIRMED",
                id,
                schoolId,
                "period=" + row.get("period", String.class));
            return runView(id);
          });
    }
  }

  @Override
  public MyPayrollView myPayroll(String period) {
    var month = month(period);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(SELF);
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction(SELF);
            var teacher =
                sql.fetchOne(
                    "select t.id,t.name,t.school_id from organization.teacher t"
                        + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                        + " where t.tenant_id=? and e.account_id=? and t.active",
                    verified.tenantId(),
                    verified.accountId());
            if (teacher == null) throw new AccessDeniedException("账号未绑定教师，无法查看本人课酬");
            var teacherId = teacher.get("id", UUID.class);
            var run =
                sql.fetchOne(
                    "select id,status from teaching.payroll_run"
                        + " where tenant_id=? and school_id=? and period=?",
                    verified.tenantId(),
                    teacher.get("school_id", UUID.class),
                    month.toString());
            if (run == null)
              return new MyPayrollView(
                  month.toString(),
                  teacherId,
                  teacher.get("name", String.class),
                  "MISSING",
                  money(ZERO),
                  money(ZERO),
                  List.of());
            var items = items(run.get("id", UUID.class), teacherId);
            var total = ZERO;
            var confirmed = ZERO;
            for (var item : items) {
              total = total.add(new BigDecimal(item.amount()));
              if ("CONFIRMED".equals(item.status()))
                confirmed = confirmed.add(new BigDecimal(item.amount()));
            }
            return new MyPayrollView(
                month.toString(),
                teacherId,
                teacher.get("name", String.class),
                run.get("status", String.class),
                money(total),
                money(confirmed),
                items);
          });
    }
  }

  // region 生成

  /** 规则快照：按作用域索引，后出现（生效日期更新）的覆盖先出现的。 */
  private record Rules(
      Map<String, Rule> exact,
      Map<UUID, Rule> byTeacher,
      Map<String, Rule> byClass,
      Rule fallback) {
    static Rules empty() {
      return new Rules(new HashMap<>(), new HashMap<>(), new HashMap<>(), null);
    }

    Rule forLesson(UUID teacherId, String classModel) {
      var hit = exact.get(key(teacherId, classModel));
      if (hit != null) return hit;
      hit = byTeacher.get(teacherId);
      if (hit != null) return hit;
      hit = byClass.get(classModel);
      if (hit != null) return hit;
      return fallback;
    }

    Rule forActivity(UUID teacherId) {
      var hit = byTeacher.get(teacherId);
      return hit != null ? hit : fallback;
    }

    static String key(UUID teacherId, String classModel) {
      return Objects.toString(teacherId, "") + "|" + Objects.toString(classModel, "");
    }
  }

  private record Rule(UUID id, BigDecimal lessonRate, BigDecimal activityRate) {}

  private record Item(
      UUID id,
      UUID teacherId,
      String sourceType,
      UUID sourceId,
      LocalDate occurredOn,
      BigDecimal hours,
      BigDecimal rate,
      BigDecimal amount,
      String amountStatus,
      UUID ruleId) {}

  private Rules loadRules(UUID tenantId, UUID schoolId, LocalDate periodEnd) {
    var exact = new HashMap<String, Rule>();
    var byTeacher = new HashMap<UUID, Rule>();
    var byClass = new HashMap<String, Rule>();
    Rule[] fallback = new Rule[1];
    var rows =
        sql.fetch(
            "select id,teacher_id,class_model_code,lesson_rate,activity_rate"
                + " from teaching.pay_rule"
                + " where tenant_id=? and school_id=? and effective_from<=?"
                + " order by effective_from asc,version asc",
            tenantId,
            schoolId,
            periodEnd);
    for (var row : rows) {
      var rule =
          new Rule(
              row.get("id", UUID.class),
              row.get("lesson_rate", BigDecimal.class),
              row.get("activity_rate", BigDecimal.class));
      var teacherId = row.get("teacher_id", UUID.class);
      var classModel = row.get("class_model_code", String.class);
      if (teacherId != null && classModel != null)
        exact.put(Rules.key(teacherId, classModel), rule);
      else if (teacherId != null) byTeacher.put(teacherId, rule);
      else if (classModel != null) byClass.put(classModel, rule);
      else fallback[0] = rule;
    }
    return new Rules(exact, byTeacher, byClass, fallback[0]);
  }

  private void loadLessons(
      UUID tenantId, UUID schoolId, YearMonth month, Rules rules, List<Item> out) {
    var rows =
        sql.fetch(
            "select l.id,coalesce(l.actual_teacher_id,l.teacher_id) as teacher_id,l.lesson_date,"
                + "l.hours,c.class_type"
                + " from teaching.lesson l"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
                + " where l.tenant_id=? and c.school_id=? and l.lesson_date between ? and ?"
                + " and l.status in ('CONFIRMED','CLOSED')"
                + " and coalesce(l.actual_teacher_id,l.teacher_id) is not null"
                + " order by l.lesson_date,l.id",
            tenantId,
            schoolId,
            month.atDay(1),
            month.atEndOfMonth());
    for (var row : rows) {
      var teacherId = row.get("teacher_id", UUID.class);
      var hours = scale(row.get("hours", BigDecimal.class));
      var rule = rules.forLesson(teacherId, row.get("class_type", String.class));
      var amount = rule == null ? ZERO : scale(hours.multiply(rule.lessonRate()));
      out.add(
          new Item(
              UUID.randomUUID(),
              teacherId,
              "LESSON",
              row.get("id", UUID.class),
              row.get("lesson_date", LocalDate.class),
              hours,
              rule == null ? ZERO : scale(rule.lessonRate()),
              amount,
              rule == null ? "NO_RULE" : "OK",
              rule == null ? null : rule.id()));
    }
  }

  private void loadActivities(
      UUID tenantId, UUID schoolId, YearMonth month, Rules rules, List<Item> out) {
    var rows =
        sql.fetch(
            "select id,teacher_id,activity_date,starts_at,ends_at,pay_amount"
                + " from teaching.teacher_activity"
                + " where tenant_id=? and school_id=? and activity_date between ? and ?"
                + " and status='RECORDED'"
                + " order by activity_date,id",
            tenantId,
            schoolId,
            month.atDay(1),
            month.atEndOfMonth());
    for (var row : rows) {
      var teacherId = row.get("teacher_id", UUID.class);
      var hours = hours(row.get("starts_at", LocalTime.class), row.get("ends_at", LocalTime.class));
      var paid = scale(row.get("pay_amount", BigDecimal.class));
      var rule = rules.forActivity(teacherId);
      BigDecimal rate;
      BigDecimal amount;
      String status;
      if (paid.signum() > 0) {
        amount = paid;
        rate = hours.signum() > 0 ? scale(paid.divide(hours, 2, RoundingMode.HALF_UP)) : paid;
        status = "OK";
      } else if (rule != null) {
        rate = scale(rule.activityRate());
        amount = scale(hours.multiply(rule.activityRate()));
        status = "OK";
      } else {
        rate = ZERO;
        amount = ZERO;
        status = "NO_RULE";
      }
      out.add(
          new Item(
              UUID.randomUUID(),
              teacherId,
              "ACTIVITY",
              row.get("id", UUID.class),
              row.get("activity_date", LocalDate.class),
              hours,
              rate,
              amount,
              status,
              rule == null ? null : rule.id()));
    }
  }

  private static BigDecimal hours(LocalTime startsAt, LocalTime endsAt) {
    if (startsAt == null || endsAt == null) return ZERO;
    var minutes = ChronoUnit.MINUTES.between(startsAt, endsAt);
    if (minutes <= 0) return ZERO;
    return BigDecimal.valueOf(minutes).divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
  }

  // endregion

  // region 查询与视图

  private PayrollRunView runView(UUID id) {
    var row =
        sql.fetchOne(
            "select r.id,r.school_id,s.name as school_name,r.period,r.status,"
                + "ga.login as generated_by,ra.login as confirmed_by,r.generated_at,r.confirmed_at,r.version"
                + " from teaching.payroll_run r"
                + " join organization.unit s on s.id=r.school_id and s.tenant_id=r.tenant_id"
                + " left join identity.account ga on ga.id=r.generated_by"
                + " left join identity.account ra on ra.id=r.confirmed_by"
                + " where r.id=?",
            id);
    if (row == null) throw new TeachingConflict("PAYROLL_NOT_FOUND");
    var items = items(id, null);
    var total = ZERO;
    var noRule = 0;
    for (var item : items) {
      total = total.add(new BigDecimal(item.amount()));
      if ("NO_RULE".equals(item.amountStatus())) noRule++;
    }
    return new PayrollRunView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("period", String.class),
        row.get("status", String.class),
        row.get("generated_by", String.class),
        timestamp(row.get("generated_at", OffsetDateTime.class)),
        row.get("confirmed_by", String.class),
        timestamp(row.get("confirmed_at", OffsetDateTime.class)),
        money(total),
        items.size(),
        noRule,
        items,
        row.get("version", Long.class));
  }

  private List<PayrollItemView> items(UUID runId, UUID teacherId) {
    var rows =
        sql.fetch(
            "select i.id,i.teacher_id,t.name as teacher_name,i.source_type,i.source_id,i.occurred_on,"
                + "i.hours,i.rate,i.amount,i.amount_status,i.status"
                + " from teaching.payroll_item i"
                + " left join organization.teacher t on t.tenant_id=i.tenant_id and t.id=i.teacher_id"
                + " where i.payroll_run_id=?"
                + (teacherId == null ? "" : " and i.teacher_id=?")
                + " order by t.name,i.occurred_on,i.source_type",
            teacherId == null ? new Object[] {runId} : new Object[] {runId, teacherId});
    var out = new ArrayList<PayrollItemView>();
    for (var row : rows) {
      out.add(
          new PayrollItemView(
              row.get("id", UUID.class),
              row.get("teacher_id", UUID.class),
              row.get("teacher_name", String.class),
              row.get("source_type", String.class),
              row.get("source_id", UUID.class),
              row.get("occurred_on", LocalDate.class).toString(),
              dec(row.get("hours", BigDecimal.class)),
              dec(row.get("rate", BigDecimal.class)),
              dec(row.get("amount", BigDecimal.class)),
              row.get("amount_status", String.class),
              row.get("status", String.class)));
    }
    return List.copyOf(out);
  }

  private Record ruleRow(UUID id) {
    var row =
        sql.fetchOne(
            "select r.id,r.school_id,s.name as school_name,r.teacher_id,t.name as teacher_name,"
                + "r.class_model_code,r.lesson_rate,r.activity_rate,r.effective_from,"
                + "r.created_by,a.login as created_by_login,r.created_at,r.version"
                + " from teaching.pay_rule r"
                + " join organization.unit s on s.id=r.school_id and s.tenant_id=r.tenant_id"
                + " left join organization.teacher t on t.tenant_id=r.tenant_id and t.id=r.teacher_id"
                + " left join identity.account a on a.id=r.created_by"
                + " where r.id=?",
            id);
    if (row == null) throw new TeachingConflict("PAY_RULE_NOT_FOUND");
    return row;
  }

  private static PayRuleView ruleView(Record row) {
    return new PayRuleView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("class_model_code", String.class),
        dec(row.get("lesson_rate", BigDecimal.class)),
        dec(row.get("activity_rate", BigDecimal.class)),
        row.get("effective_from", LocalDate.class).toString(),
        row.get("created_by", UUID.class),
        row.get("created_by_login", String.class),
        timestamp(row.get("created_at", OffsetDateTime.class)),
        row.get("version", Long.class));
  }

  // endregion

  // region 校验与基础设施

  private void requireTeacher(UUID schoolId, UUID teacherId) {
    if (teacherId == null) return;
    var count =
        sql.fetchOne(
            "select count(*) as n from organization.teacher"
                + " where tenant_id=(select tenant_id from organization.unit where id=?)"
                + " and school_id=? and id=? and active",
            schoolId,
            schoolId,
            teacherId);
    if (count == null || count.get("n", Long.class) == 0L)
      throw new IllegalArgumentException("教师不存在或已停用");
  }

  private void requireReadable(ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务读取权限");
  }

  private void requireWritableSchool(Actor verified, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的教务维护权限");
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能维护课酬");
  }

  private void audit(
      UUID tenantId, UUID accountId, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.teaching_event"
            + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        tenantId,
        accountId,
        action,
        resourceId,
        schoolId,
        fields.length() > 400 ? fields.substring(0, 400) : fields,
        RequestTrace.id());
  }

  private static YearMonth month(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要月份");
    try {
      return YearMonth.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("月份格式必须为 YYYY-MM");
    }
  }

  private static BigDecimal rate(String value, String label) {
    if (value == null || value.isBlank()) return ZERO;
    BigDecimal parsed;
    try {
      parsed = new BigDecimal(value.strip());
    } catch (NumberFormatException invalid) {
      throw new IllegalArgumentException(label + "必须为数字");
    }
    if (parsed.signum() < 0) throw new IllegalArgumentException(label + "不能为负数");
    if (parsed.compareTo(MAX_RATE) > 0)
      throw new IllegalArgumentException(label + "不能超过" + MAX_RATE);
    return parsed.setScale(2, RoundingMode.HALF_UP);
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式必须为 YYYY-MM-DD");
    }
  }

  private static String trim(String value, int max) {
    if (value == null) return null;
    var text = value.strip();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException("最长 " + max + " 字");
    return text;
  }

  private static BigDecimal scale(BigDecimal value) {
    return value == null ? ZERO : value.setScale(2, RoundingMode.HALF_UP);
  }

  private static String money(BigDecimal value) {
    return scale(value).toPlainString();
  }

  private static String dec(BigDecimal value) {
    return value == null ? "0.00" : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static String timestamp(OffsetDateTime value) {
    return value == null ? null : value.toString();
  }

  private static String fingerprint(Object... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var builder = new StringBuilder();
      for (var part : parts) builder.append(Objects.toString(part, "")).append((char) 10);
      return HexFormat.of()
          .formatHex(digest.digest(builder.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  private static boolean uniqueViolation(Throwable error) {
    for (var cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    }
    return false;
  }

  // endregion
}
