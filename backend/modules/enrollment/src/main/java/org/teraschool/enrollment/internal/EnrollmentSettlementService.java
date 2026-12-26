package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.ExtraConsumptions;
import org.teraschool.enrollment.api.ServiceFeeConsumptions;
import org.teraschool.finance.api.DifferenceLedger;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 结算单据：服务费消费登记与独立审核、额外消费单据。
 *
 * <p>服务费消费只减少服务费项目余额，不直接改报名余额字段；额外消费审核通过写应收调整（enrollment.charge），
 * 保证净应收始终由原始应收与调整汇总得出。两类单据都按业务日期判断锁月，登记与审核都需要对应动作且审核人 不能是登记人。
 */
@Service
class EnrollmentSettlementService implements ServiceFeeConsumptions, ExtraConsumptions {
  private static final String SERVICE_FEE_REVIEW = "SERVICE_FEE_REVIEW";
  private static final String EXTRA_MAINTAIN = "EXTRA_CONSUMPTION_MAINTAIN";
  private static final Set<String> STATUSES = Set.of("PENDING", "APPROVED", "REJECTED");
  private static final Set<String> CATEGORIES = Set.of("MATERIAL", "ACTIVITY", "OTHER");
  private static final java.util.regex.Pattern MONEY =
      java.util.regex.Pattern.compile("\\d{1,10}(\\.\\d{1,2})?");

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final PeriodGate periods;
  private final DifferenceLedger differences;

  EnrollmentSettlementService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      PeriodGate periods,
      DifferenceLedger differences) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.periods = periods;
    this.differences = differences;
  }

  // ------------------------------------------------------------ 服务费消费

  @Override
  public ServiceFeeConsumptions.ServiceFeeConsumptionEntry register(
      UUID enrollmentId, ServiceFeeConsumptions.ServiceFeeConsumptionRegister command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、服务费金额和请求身份");
    var amount = positiveMoney(command.amount(), "服务费消费金额");
    var consumedOn = businessDate(command.consumedOn(), "消费日期");
    var memo = text(command.memo(), 200, "消费说明");
    var actor = actors.requireAction(SERVICE_FEE_REVIEW);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(SERVICE_FEE_REVIEW);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的服务费审核权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            periods.requireOpen(schoolId, consumedOn);
            var digest =
                fingerprint(
                    "SERVICE_FEE_CONSUMPTION",
                    enrollmentId.toString(),
                    String.valueOf(command.itemId()),
                    amount.toPlainString(),
                    consumedOn.toString(),
                    String.valueOf(memo));
            var prior =
                sql.fetchOne(
                    "select id,fingerprint from enrollment.service_fee_consumption"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    command.requestId().toString());
            if (prior != null) {
              if (!digest.equals(prior.get("fingerprint", String.class)))
                throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
              return entry(prior.get("id", UUID.class));
            }
            var item = selectItem(enrollmentId, enrollment, command.itemId());
            var available =
                available(
                    item, enrollment.get("service_fee", BigDecimal.class), enrollmentId, null);
            if (amount.compareTo(available) > 0)
              throw new EnrollmentConflict("SERVICE_FEE_CONSUMPTION_EXCEEDS_REMAINING");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.service_fee_consumption"
                    + "(id,tenant_id,enrollment_id,service_fee_item_id,amount,consumed_on,status,memo,"
                    + "created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,'PENDING',?,?,?,?)",
                id,
                actor.tenantId(),
                enrollmentId,
                item.get("id", UUID.class),
                amount,
                consumedOn,
                memo,
                actor.accountId(),
                command.requestId().toString(),
                digest);
            audit(
                actor,
                "SERVICE_FEE_CONSUMPTION_REQUESTED",
                id,
                schoolId,
                "item="
                    + item.get("id", UUID.class)
                    + ",amount="
                    + amount.toPlainString()
                    + ",date="
                    + consumedOn);
            return entry(id);
          });
    }
  }

  @Override
  public ServiceFeeConsumptions.ServiceFeeConsumptionEntry review(
      UUID id, ServiceFeeConsumptions.ServiceFeeConsumptionReview command) {
    if (id == null || command == null || command.decision() == null)
      throw new IllegalArgumentException("需要消费单与审核决定");
    var target = decision(command.decision());
    var reason = text(command.reason(), 200, "审核说明");
    if (reason == null) throw new IllegalArgumentException("需要审核说明");
    var actor = actors.requireAction(SERVICE_FEE_REVIEW);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(SERVICE_FEE_REVIEW);
            var row = requireConsumptionForUpdate(id);
            var schoolId = schoolOfEnrollment(row.get("enrollment_id", UUID.class));
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的服务费审核权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (command.version() != null && command.version() != row.get("version", Long.class))
              throw new EnrollmentConflict("VERSION_CONFLICT");
            var current = row.get("status", String.class);
            if (!"PENDING".equals(current)) {
              if (target.equals(current)
                  && actor.accountId().equals(row.get("reviewed_by", UUID.class))
                  && reason.equals(row.get("review_reason", String.class))) return entry(id);
              throw new EnrollmentConflict("SERVICE_FEE_CONSUMPTION_ALREADY_REVIEWED");
            }
            if (actor.accountId().equals(row.get("created_by", UUID.class)))
              throw new AccessDeniedException("登记人不能审核自己提交的消费");
            var consumedOn = row.get("consumed_on", LocalDate.class);
            periods.requireOpen(schoolId, consumedOn);
            if ("APPROVED".equals(target)) {
              var item =
                  sql.fetchOne(
                      "select id,name,amount from enrollment.service_fee_item where id=? and enrollment_id=?",
                      row.get("service_fee_item_id", UUID.class),
                      row.get("enrollment_id", UUID.class));
              if (item == null) throw new EnrollmentConflict("SERVICE_FEE_ITEM_NOT_FOUND");
              var serviceFee =
                  sql.fetchOne(
                          "select service_fee from enrollment.enrollment where id=?",
                          row.get("enrollment_id", UUID.class))
                      .get("service_fee", BigDecimal.class);
              var available = available(item, serviceFee, row.get("enrollment_id", UUID.class), id);
              if (row.get("amount", BigDecimal.class).compareTo(available) > 0)
                throw new EnrollmentConflict("SERVICE_FEE_CONSUMPTION_EXCEEDS_REMAINING");
            }
            sql.execute(
                "update enrollment.service_fee_consumption set status=?,review_reason=?,"
                    + "reviewed_by=?,reviewed_at=clock_timestamp(),version=version+1 where id=? and status='PENDING'",
                target,
                reason,
                actor.accountId(),
                id);
            audit(
                actor,
                "APPROVED".equals(target)
                    ? "SERVICE_FEE_CONSUMED"
                    : "SERVICE_FEE_CONSUMPTION_REJECTED",
                id,
                schoolId,
                "item="
                    + row.get("service_fee_item_id", UUID.class)
                    + ",amount="
                    + row.get("amount", BigDecimal.class).toPlainString());
            return entry(id);
          });
    }
  }

  @Override
  public List<ServiceFeeConsumptions.ServiceFeeConsumptionEntry> list(
      UUID schoolId, String status, String from, String to) {
    var actor = actors.requireAction(SERVICE_FEE_REVIEW);
    var normalized = optionalStatus(status);
    var start = optionalDate(from, "开始日期");
    var end = optionalDate(to, "结束日期");
    if (schoolId != null && !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的服务费查看权限");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var sqlText =
              new StringBuilder(
                  "select c.id,c.enrollment_id,c.service_fee_item_id,i.name as item_name,c.amount,"
                      + "c.consumed_on,c.status,c.memo,c.review_reason,c.reviewed_by,c.reviewed_at,"
                      + "c.created_by,c.created_at,c.version from enrollment.service_fee_consumption c"
                      + " join enrollment.service_fee_item i on i.id=c.service_fee_item_id"
                      + " where 1=1");
          var params = new ArrayList<Object>();
          if (schoolId != null) {
            sqlText.append(
                " and c.enrollment_id in (select id from enrollment.enrollment where school_id=?)");
            params.add(schoolId);
          } else if (actor.schools().isEmpty()) {
            throw new AccessDeniedException("无服务费学校范围");
          } else {
            sqlText
                .append(
                    " and c.enrollment_id in (select id from enrollment.enrollment where school_id in (")
                .append(
                    String.join(",", java.util.Collections.nCopies(actor.schools().size(), "?")))
                .append("))");
            params.addAll(actor.schools());
          }
          if (normalized != null) {
            sqlText.append(" and c.status=?");
            params.add(normalized);
          }
          if (start != null) {
            sqlText.append(" and c.consumed_on>=?");
            params.add(start);
          }
          if (end != null) {
            sqlText.append(" and c.consumed_on<=?");
            params.add(end);
          }
          sqlText.append(" order by c.consumed_on desc,c.created_at desc limit 500");
          return sql.fetch(sqlText.toString(), params.toArray()).map(this::serviceFeeEntry);
        });
  }

  @Override
  public List<ServiceFeeConsumptions.ServiceFeeConsumptionEntry> byEnrollment(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          readableEnrollment(scope, enrollmentId);
          return sql.fetch(
                  "select c.id,c.enrollment_id,c.service_fee_item_id,i.name as item_name,c.amount,"
                      + "c.consumed_on,c.status,c.memo,c.review_reason,c.reviewed_by,c.reviewed_at,"
                      + "c.created_by,c.created_at,c.version from enrollment.service_fee_consumption c"
                      + " join enrollment.service_fee_item i on i.id=c.service_fee_item_id"
                      + " where c.enrollment_id=? order by c.consumed_on desc,c.created_at desc",
                  enrollmentId)
              .map(this::serviceFeeEntry);
        });
  }

  /** 项目可消费余额：项目原额 − 已退 − 已批消费 − 待审消费，并与报名整体服务费余额取小。 */
  private BigDecimal available(
      Record item, BigDecimal serviceFee, UUID enrollmentId, UUID excludeConsumption) {
    var itemId = item.get("id", UUID.class);
    var refundedItem =
        sql.fetchOne(
                "select coalesce(sum(r.amount),0) from enrollment.service_fee_refund r"
                    + " where r.enrollment_id=? and coalesce(r.item_id,r.enrollment_id)=?"
                    + " and not exists (select 1 from enrollment.service_fee_refund_reversal v where v.refund_id=r.id)",
                enrollmentId,
                itemId)
            .get(0, BigDecimal.class);
    var consumedItem =
        sql.fetchOne(
                "select coalesce(sum(amount),0) from enrollment.service_fee_consumption"
                    + " where service_fee_item_id=? and status='APPROVED'",
                itemId)
            .get(0, BigDecimal.class);
    var pendingItem =
        sql.fetchOne(
                "select coalesce(sum(amount),0) from enrollment.service_fee_consumption"
                    + " where service_fee_item_id=? and status='PENDING' and (?::uuid is null or id<>?::uuid)",
                itemId,
                excludeConsumption,
                excludeConsumption)
            .get(0, BigDecimal.class);
    var itemAvailable =
        item.get("amount", BigDecimal.class)
            .subtract(refundedItem)
            .subtract(consumedItem)
            .subtract(pendingItem)
            .max(BigDecimal.ZERO);
    var refundedAll =
        sql.fetchOne(
                "select coalesce(sum(r.amount),0) from enrollment.service_fee_refund r"
                    + " where r.enrollment_id=? and not exists"
                    + " (select 1 from enrollment.service_fee_refund_reversal v where v.refund_id=r.id)",
                enrollmentId)
            .get(0, BigDecimal.class);
    var reduced =
        sql.fetchOne(
                "select coalesce(sum(coalesce(service_share,case when action='SERVICE_FEE_REDUCTION' then amount else 0 end)),0) from enrollment.discount"
                    + " where enrollment_id=?",
                enrollmentId)
            .get(0, BigDecimal.class);
    var approvedAll =
        sql.fetchOne(
                "select coalesce(sum(amount),0) from enrollment.service_fee_consumption"
                    + " where enrollment_id=? and status='APPROVED'",
                enrollmentId)
            .get(0, BigDecimal.class);
    var pendingAll =
        sql.fetchOne(
                "select coalesce(sum(amount),0) from enrollment.service_fee_consumption"
                    + " where enrollment_id=? and status='PENDING' and (?::uuid is null or id<>?::uuid)",
                enrollmentId,
                excludeConsumption,
                excludeConsumption)
            .get(0, BigDecimal.class);
    var enrollmentAvailable =
        serviceFee
            .subtract(refundedAll)
            .subtract(reduced)
            .subtract(approvedAll)
            .subtract(pendingAll)
            .max(BigDecimal.ZERO);
    return itemAvailable.min(enrollmentAvailable);
  }

  private Record selectItem(UUID enrollmentId, Record enrollment, UUID requested) {
    var items =
        sql.fetch(
            "select id,name,amount from enrollment.service_fee_item where enrollment_id=? order by name,id",
            enrollmentId);
    if (items.isEmpty()) {
      var serviceFee = enrollment.get("service_fee", BigDecimal.class);
      if (serviceFee == null || serviceFee.signum() <= 0)
        throw new EnrollmentConflict("SERVICE_FEE_ITEM_NOT_FOUND");
      if (requested != null && !requested.equals(enrollmentId))
        throw new EnrollmentConflict("SERVICE_FEE_ITEM_NOT_FOUND");
      // 历史单项目报名没有明细行时，按原报名号补一行“原报名服务费”，与退费入口保持同一口径。
      sql.execute(
          "insert into enrollment.service_fee_item(tenant_id,enrollment_id,id,name,amount) values (?,?,?,?,?)",
          enrollment.get("tenant_id", UUID.class),
          enrollmentId,
          enrollmentId,
          "原报名服务费",
          serviceFee);
      items =
          sql.fetch(
              "select id,name,amount from enrollment.service_fee_item where enrollment_id=? order by name,id",
              enrollmentId);
    }
    if (requested == null) {
      if (items.size() != 1) throw new EnrollmentConflict("SERVICE_FEE_ITEM_REQUIRED");
      return items.getFirst();
    }
    return items.stream()
        .filter(item -> requested.equals(item.get("id", UUID.class)))
        .findFirst()
        .orElseThrow(() -> new EnrollmentConflict("SERVICE_FEE_ITEM_NOT_FOUND"));
  }

  // -------------------------------------------------------------- 额外消费

  @Override
  public ExtraConsumptions.ExtraConsumptionEntry registerExtra(
      UUID enrollmentId, ExtraConsumptions.ExtraConsumptionRegister command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、额外消费金额和请求身份");
    var category = category(command.category());
    var amount = positiveMoney(command.amount(), "额外消费金额");
    var occurredOn = businessDate(command.occurredOn(), "发生日期");
    var memo = text(command.memo(), 200, "额外消费说明");
    var actor = actors.requireAction(EXTRA_MAINTAIN);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(EXTRA_MAINTAIN);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的额外消费维护权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            var classId = command.classId();
            if (command.lessonId() != null) {
              var lesson =
                  sql.fetchOne(
                      "select l.class_id,c.school_id from teaching.lesson l"
                          + " join teaching.class c on c.id=l.class_id where l.id=?",
                      command.lessonId());
              if (lesson == null)
                throw new EnrollmentConflict("EXTRA_CONSUMPTION_LESSON_NOT_FOUND");
              if (!schoolId.equals(lesson.get("school_id", UUID.class)))
                throw new EnrollmentConflict("EXTRA_CONSUMPTION_CLASS_MISMATCH");
              var lessonClass = lesson.get("class_id", UUID.class);
              if (classId != null && !classId.equals(lessonClass))
                throw new EnrollmentConflict("EXTRA_CONSUMPTION_CLASS_MISMATCH");
              classId = lessonClass;
            }
            if (classId != null) {
              var klass = sql.fetchOne("select school_id from teaching.class where id=?", classId);
              if (klass == null) throw new EnrollmentConflict("EXTRA_CONSUMPTION_CLASS_NOT_FOUND");
              if (!schoolId.equals(klass.get("school_id", UUID.class)))
                throw new EnrollmentConflict("EXTRA_CONSUMPTION_CLASS_MISMATCH");
            }
            periods.requireOpen(schoolId, occurredOn);
            var digest =
                fingerprint(
                    "EXTRA_CONSUMPTION",
                    enrollmentId.toString(),
                    category,
                    String.valueOf(classId),
                    String.valueOf(command.lessonId()),
                    amount.toPlainString(),
                    occurredOn.toString(),
                    String.valueOf(memo));
            var prior =
                sql.fetchOne(
                    "select id,fingerprint from enrollment.extra_consumption"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    command.requestId().toString());
            if (prior != null) {
              if (!digest.equals(prior.get("fingerprint", String.class)))
                throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
              return extraEntry(prior.get("id", UUID.class));
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.extra_consumption"
                    + "(id,tenant_id,enrollment_id,class_id,lesson_id,category,amount,occurred_on,status,"
                    + "memo,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,'PENDING',?,?,?,?)",
                id,
                actor.tenantId(),
                enrollmentId,
                classId,
                command.lessonId(),
                category,
                amount,
                occurredOn,
                memo,
                actor.accountId(),
                command.requestId().toString(),
                digest);
            audit(
                actor,
                "EXTRA_CONSUMPTION_REQUESTED",
                id,
                schoolId,
                "category=" + category + ",amount=" + amount.toPlainString());
            return extraEntry(id);
          });
    }
  }

  @Override
  public ExtraConsumptions.ExtraConsumptionEntry reviewExtra(
      UUID id, ExtraConsumptions.ExtraConsumptionReview command) {
    if (id == null || command == null || command.decision() == null)
      throw new IllegalArgumentException("需要额外消费单与审核决定");
    var target = decision(command.decision());
    var reason = text(command.reason(), 200, "审核说明");
    if (reason == null) throw new IllegalArgumentException("需要审核说明");
    var actor = actors.requireAction(EXTRA_MAINTAIN);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(EXTRA_MAINTAIN);
            var row = requireExtraForUpdate(id);
            var enrollmentId = row.get("enrollment_id", UUID.class);
            var schoolId = schoolOfEnrollment(enrollmentId);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的额外消费维护权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (command.version() != null && command.version() != row.get("version", Long.class))
              throw new EnrollmentConflict("VERSION_CONFLICT");
            var current = row.get("status", String.class);
            if (!"PENDING".equals(current)) {
              if (target.equals(current)
                  && actor.accountId().equals(row.get("reviewed_by", UUID.class))
                  && reason.equals(row.get("review_reason", String.class))) return extraEntry(id);
              if (!("APPROVED".equals(current) && "REJECTED".equals(target)))
                throw new EnrollmentConflict("EXTRA_CONSUMPTION_ALREADY_REVIEWED");
            }
            if (actor.accountId().equals(row.get("created_by", UUID.class)))
              throw new AccessDeniedException("登记人不能审核自己提交的消费");
            var occurredOn = row.get("occurred_on", LocalDate.class);
            periods.requireOpen(schoolId, occurredOn);
            var amount = row.get("amount", BigDecimal.class);
            if ("APPROVED".equals(target)) {
              var chargeId = UUID.randomUUID();
              sql.execute(
                  "insert into enrollment.charge(id,tenant_id,enrollment_id,kind,amount,reason)"
                      + " values (?,?,?,'ADJUSTMENT',?,?)",
                  chargeId,
                  actor.tenantId(),
                  enrollmentId,
                  amount,
                  "额外消费：" + categoryLabel(row.get("category", String.class)));
              sql.execute(
                  "update enrollment.extra_consumption set status='APPROVED',charge_id=?,review_reason=?,"
                      + "reviewed_by=?,reviewed_at=clock_timestamp(),version=version+1 where id=?",
                  chargeId,
                  reason,
                  actor.accountId(),
                  id);
              audit(
                  actor,
                  "EXTRA_CONSUMPTION_APPROVED",
                  id,
                  schoolId,
                  "charge=" + chargeId + ",amount=" + amount.toPlainString());
            } else {
              var reversal = "APPROVED".equals(current);
              if (reversal)
                sql.execute(
                    "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason)"
                        + " values (?,?,'ADJUSTMENT',?,'额外消费冲销')",
                    actor.tenantId(),
                    enrollmentId,
                    amount.negate());
              sql.execute(
                  "update enrollment.extra_consumption set status='REJECTED',charge_id=null,review_reason=?,"
                      + "reviewed_by=?,reviewed_at=clock_timestamp(),version=version+1 where id=?",
                  reason,
                  actor.accountId(),
                  id);
              audit(
                  actor,
                  reversal ? "EXTRA_CONSUMPTION_REVERSED" : "EXTRA_CONSUMPTION_REJECTED",
                  id,
                  schoolId,
                  "amount=" + amount.toPlainString());
            }
            return extraEntry(id);
          });
    }
  }

  @Override
  public List<ExtraConsumptions.ExtraConsumptionEntry> listExtra(
      UUID schoolId, String status, String from, String to) {
    var actor = actors.requireAction(EXTRA_MAINTAIN);
    var normalized = optionalStatus(status);
    var start = optionalDate(from, "开始日期");
    var end = optionalDate(to, "结束日期");
    if (schoolId != null && !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的额外消费查看权限");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var sqlText =
              new StringBuilder(
                  "select x.id,x.enrollment_id,x.class_id,x.lesson_id,x.category,x.amount,x.occurred_on,"
                      + "x.status,x.memo,x.review_reason,x.reviewed_by,x.reviewed_at,x.created_by,"
                      + "x.created_at,x.version from enrollment.extra_consumption x where 1=1");
          var params = new ArrayList<Object>();
          if (schoolId != null) {
            sqlText.append(
                " and x.enrollment_id in (select id from enrollment.enrollment where school_id=?)");
            params.add(schoolId);
          } else if (actor.schools().isEmpty()) {
            throw new AccessDeniedException("无额外消费学校范围");
          } else {
            sqlText
                .append(
                    " and x.enrollment_id in (select id from enrollment.enrollment where school_id in (")
                .append(
                    String.join(",", java.util.Collections.nCopies(actor.schools().size(), "?")))
                .append("))");
            params.addAll(actor.schools());
          }
          if (normalized != null) {
            sqlText.append(" and x.status=?");
            params.add(normalized);
          }
          if (start != null) {
            sqlText.append(" and x.occurred_on>=?");
            params.add(start);
          }
          if (end != null) {
            sqlText.append(" and x.occurred_on<=?");
            params.add(end);
          }
          sqlText.append(" order by x.occurred_on desc,x.created_at desc limit 500");
          return sql.fetch(sqlText.toString(), params.toArray()).map(this::extraRow);
        });
  }

  @Override
  public List<ExtraConsumptions.ExtraConsumptionEntry> byEnrollmentExtra(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          readableEnrollment(scope, enrollmentId);
          return sql.fetch(
                  "select x.id,x.enrollment_id,x.class_id,x.lesson_id,x.category,x.amount,x.occurred_on,"
                      + "x.status,x.memo,x.review_reason,x.reviewed_by,x.reviewed_at,x.created_by,"
                      + "x.created_at,x.version from enrollment.extra_consumption x"
                      + " where x.enrollment_id=? order by x.occurred_on desc,x.created_at desc",
                  enrollmentId)
              .map(this::extraRow);
        });
  }

  // ---------------------------------------------------------------- 工具

  private ServiceFeeConsumptions.ServiceFeeConsumptionEntry entry(UUID id) {
    var row =
        sql.fetchOne(
            "select c.id,c.enrollment_id,c.service_fee_item_id,i.name as item_name,c.amount,"
                + "c.consumed_on,c.status,c.memo,c.review_reason,c.reviewed_by,c.reviewed_at,"
                + "c.created_by,c.created_at,c.version from enrollment.service_fee_consumption c"
                + " join enrollment.service_fee_item i on i.id=c.service_fee_item_id where c.id=?",
            id);
    if (row == null) throw new IllegalArgumentException("服务费消费单不存在");
    return serviceFeeEntry(row);
  }

  private ServiceFeeConsumptions.ServiceFeeConsumptionEntry serviceFeeEntry(Record row) {
    return new ServiceFeeConsumptions.ServiceFeeConsumptionEntry(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("service_fee_item_id", UUID.class),
        row.get("item_name", String.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("consumed_on", LocalDate.class).toString(),
        row.get("status", String.class),
        row.get("memo", String.class),
        row.get("review_reason", String.class),
        row.get("reviewed_by", UUID.class),
        timestamp(row.get("reviewed_at", java.time.OffsetDateTime.class)),
        row.get("created_by", UUID.class),
        timestamp(row.get("created_at", java.time.OffsetDateTime.class)),
        row.get("version", Long.class));
  }

  private ExtraConsumptions.ExtraConsumptionEntry extraEntry(UUID id) {
    var row =
        sql.fetchOne(
            "select x.id,x.enrollment_id,x.class_id,x.lesson_id,x.category,x.amount,x.occurred_on,"
                + "x.status,x.memo,x.review_reason,x.reviewed_by,x.reviewed_at,x.created_by,"
                + "x.created_at,x.version from enrollment.extra_consumption x where x.id=?",
            id);
    if (row == null) throw new IllegalArgumentException("额外消费单不存在");
    return extraRow(row);
  }

  private ExtraConsumptions.ExtraConsumptionEntry extraRow(Record row) {
    return new ExtraConsumptions.ExtraConsumptionEntry(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("lesson_id", UUID.class),
        row.get("category", String.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("occurred_on", LocalDate.class).toString(),
        row.get("status", String.class),
        row.get("memo", String.class),
        row.get("review_reason", String.class),
        row.get("reviewed_by", UUID.class),
        timestamp(row.get("reviewed_at", java.time.OffsetDateTime.class)),
        row.get("created_by", UUID.class),
        timestamp(row.get("created_at", java.time.OffsetDateTime.class)),
        row.get("version", Long.class));
  }

  private Record requireEnrollmentForUpdate(UUID id) {
    var row = sql.fetchOne("select * from enrollment.enrollment where id=? for update", id);
    if (row == null) throw new IllegalArgumentException("报名不存在");
    return row;
  }

  private Record requireConsumptionForUpdate(UUID id) {
    var row =
        sql.fetchOne("select * from enrollment.service_fee_consumption where id=? for update", id);
    if (row == null) throw new IllegalArgumentException("服务费消费单不存在");
    return row;
  }

  private Record requireExtraForUpdate(UUID id) {
    var row = sql.fetchOne("select * from enrollment.extra_consumption where id=? for update", id);
    if (row == null) throw new IllegalArgumentException("额外消费单不存在");
    return row;
  }

  private UUID schoolOfEnrollment(UUID enrollmentId) {
    var row = sql.fetchOne("select school_id from enrollment.enrollment where id=?", enrollmentId);
    if (row == null) throw new IllegalArgumentException("报名不存在");
    return row.get("school_id", UUID.class);
  }

  private Record readableEnrollment(ResourceScope scope, UUID enrollmentId) {
    var row = sql.fetchOne("select * from enrollment.enrollment where id=?", enrollmentId);
    if (row == null) throw new IllegalArgumentException("报名不存在");
    if (!scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("无该报名的查看权限");
    return row;
  }

  private String status(String value) {
    if (value == null || value.isBlank()) return null;
    var normalized = value.strip().toUpperCase(Locale.ROOT);
    if (!STATUSES.contains(normalized)) throw new IllegalArgumentException("单据状态无效");
    return normalized;
  }

  private String optionalStatus(String value) {
    return status(value);
  }

  private String category(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要额外消费类别");
    var normalized = value.strip().toUpperCase(Locale.ROOT);
    if (!CATEGORIES.contains(normalized)) throw new IllegalArgumentException("额外消费类别无效");
    return normalized;
  }

  private String decision(String value) {
    var normalized = value.strip().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "APPROVE", "APPROVED" -> "APPROVED";
      case "REJECT", "REJECTED" -> "REJECTED";
      default -> throw new IllegalArgumentException("审核决定须为 APPROVE 或 REJECT");
    };
  }

  private LocalDate businessDate(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private LocalDate optionalDate(String value, String label) {
    if (value == null || value.isBlank()) return null;
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private BigDecimal positiveMoney(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    var text = value.strip();
    if (!MONEY.matcher(text).matches()) throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() <= 0) throw new IllegalArgumentException(label + "必须大于零");
    return amount;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.chars().anyMatch(c -> c < 0x20 || c == 0x7f))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private String timestamp(java.time.OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  private String categoryLabel(String category) {
    return switch (category) {
      case "MATERIAL" -> "教材";
      case "ACTIVITY" -> "活动";
      default -> "其他";
    };
  }

  private void audit(Actor actor, String action, UUID resource, UUID school, String changed) {
    sql.execute(
        "insert into audit.enrollment_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        changed,
        RequestTrace.id());
  }

  private String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(String.join("\u001f", parts).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unsupported) {
      throw new IllegalStateException(unsupported);
    }
  }
}
