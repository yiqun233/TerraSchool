package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.*;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.BusinessNumbering;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.product.api.PriceAccess;
import org.teraschool.product.api.PriceSnapshot;

/**
 * 报名履约的完整用例。
 *
 * <p>报名成立时从价格快照冻结商品名称、单价、课时与结算模式，并同时生成原始应收；之后改价、下架都不会改写 这条报名。审核是独立动作与独立权限，不能靠修改接口任意设置状态。
 */
@Service
public class EnrollmentService implements EnrollmentQueries, EnrollmentCommands, EnrollmentAccess {
  private static final java.util.regex.Pattern DECIMAL =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final Set<String> STATUS = Set.of("PENDING_AUDIT", "ACTIVE");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final BusinessNumbering businessNumbering;
  private final StudentAccess students;
  private final org.teraschool.identity.api.DisplayOptions displayOptions;
  private final PriceAccess prices;
  private final AdmissionGate admission;
  private final org.teraschool.finance.api.PeriodGate periods;
  private final org.teraschool.finance.api.DifferenceLedger differences;
  private final List<DiscountGuard> discountGuards;
  private final DiscountApproval discountApproval;
  private final List<UnapproveGuard> unapproveGuards;
  private final SettlementService settlement;

  public EnrollmentService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      BusinessNumbering businessNumbering,
      StudentAccess students,
      org.teraschool.identity.api.DisplayOptions displayOptions,
      PriceAccess prices,
      @Lazy AdmissionGate admission,
      org.teraschool.finance.api.PeriodGate periods,
      org.teraschool.finance.api.DifferenceLedger differences,
      List<DiscountGuard> discountGuards,
      @Lazy DiscountApproval discountApproval,
      List<UnapproveGuard> unapproveGuards,
      SettlementService settlement) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.businessNumbering = businessNumbering;
    this.students = students;
    this.displayOptions = displayOptions;
    this.prices = prices;
    this.admission = admission;
    this.periods = periods;
    this.differences = differences;
    this.discountGuards = List.copyOf(discountGuards);
    this.discountApproval = discountApproval;
    this.unapproveGuards = List.copyOf(unapproveGuards);
    this.settlement = settlement;
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public EnrollmentCapabilities capabilities() {
    var scope = actors.requireResourceScope("ENROLLMENT");
    boolean canApprove = hasAction("ENROLLMENT_APPROVE");
    boolean canDiscount = hasAction("ENROLLMENT_DISCOUNT");
    // 合同档案与预合同是分开的动作：只有报名读权限的账号不能凭此看见合同档案学校。
    var archiveSchoolIds = actionSchools("CONTRACT_ARCHIVE_READ");
    boolean canPrecontract = !actionSchools("CONTRACT_PRECONTRACT_USE").isEmpty();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var allSchoolIds = new LinkedHashSet<UUID>(scope.readableSchoolIds());
          allSchoolIds.addAll(archiveSchoolIds);
          var names = schools.names(allSchoolIds);
          var options =
              schoolOptions(scope.readableSchoolIds(), scope.maintainableSchoolIds(), names);
          var archiveOptions = schoolOptions(archiveSchoolIds, Set.of(), names);
          return new EnrollmentCapabilities(
              true,
              options.stream()
                  .anyMatch(EnrollmentCapabilities.EnrollmentSchoolOption::maintainable),
              canDiscount,
              canApprove,
              options,
              !archiveSchoolIds.isEmpty(),
              canPrecontract,
              archiveOptions);
        });
  }

  private Set<UUID> actionSchools(String action) {
    try {
      return Set.copyOf(actors.requireAction(action).schools());
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  private List<EnrollmentCapabilities.EnrollmentSchoolOption> schoolOptions(
      Set<UUID> readable, Set<UUID> maintainable, Map<UUID, String> names) {
    return readable.stream()
        .filter(names::containsKey)
        .sorted(Comparator.comparing((UUID key) -> names.get(key)).thenComparing(key -> key))
        .map(
            key ->
                new EnrollmentCapabilities.EnrollmentSchoolOption(
                    key, names.get(key), maintainable.contains(key)))
        .toList();
  }

  @Override
  public EnrollmentPage list(UUID schoolId, String status, int page, int size) {
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    if (status != null && !status.isBlank() && !STATUS.contains(status))
      throw new IllegalArgumentException("状态无效");
    var scope = actors.requireResourceScope("ENROLLMENT");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var filter = status == null || status.isBlank() ? "" : " and e.status=?";
          var args = new ArrayList<Object>();
          args.add(schoolId);
          if (!filter.isEmpty()) args.add(status);
          var countArgs = new ArrayList<>(args);
          long total =
              sql.fetchOne(
                      "select count(*) from enrollment.enrollment e where e.school_id=?" + filter,
                      countArgs.toArray())
                  .get(0, Long.class);
          args.add(size);
          args.add(page * size);
          var rows =
              sql.fetch(
                  "select e.id,e.enrollment_no,e.school_id,e.student_id,e.product_id,e.price_version_id,"
                      + "e.curriculum_name,e.product_name,e.price,e.hours,e.service_fee,"
                      + "e.settlement_mode,e.status,e.version,e.created_at,e.valid_until,"
                      + "e.campus_id,e.consultant_id,e.one_on_one,u.name as campus_name,emp.name as consultant_name,"
                      + "(select coalesce(sum(c.amount),0) from enrollment.charge c where c.enrollment_id=e.id)"
                      + " as net_amount"
                      + " from enrollment.enrollment e"
                      + " left join organization.unit u on u.tenant_id=e.tenant_id and u.id=e.campus_id"
                      + " left join organization.employee emp"
                      + " on emp.tenant_id=e.tenant_id and emp.id=e.consultant_id"
                      + " where e.school_id=?"
                      + filter
                      + " order by e.created_at desc, e.id limit ? offset ?",
                  args.toArray());
          var names = students.names(rows.map(row -> row.get("student_id", UUID.class)));
          return new EnrollmentPage(
              rows.map(row -> view(row, names.get(row.get("student_id", UUID.class)))),
              page,
              size,
              total);
        });
  }

  @Override
  public ConsumptionBasePage consumptionBase(
      UUID schoolId, List<UUID> curriculumIds, ConsumptionFilter filter, int page, int size) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    if (curriculumIds != null
        && (curriculumIds.size() > 5000
            || curriculumIds.stream().anyMatch(Objects::isNull)
            || new HashSet<>(curriculumIds).size() != curriculumIds.size()))
      throw new IllegalArgumentException("教学项目范围无效");
    if (filter != null
        && filter.settlementMode() != null
        && (filter.settlementMode() < 0 || filter.settlementMode() > 5))
      throw new IllegalArgumentException("结算方式无效");
    var scope = actors.requireResourceScope("ENROLLMENT");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          requireReadable(verified, schoolId);
          var predicates = new StringBuilder();
          var args = new ArrayList<Object>();
          args.add(schoolId);
          if (curriculumIds != null) {
            if (curriculumIds.isEmpty()) {
              predicates.append(" and false");
            } else {
              var marks = String.join(",", Collections.nCopies(curriculumIds.size(), "?"));
              predicates.append(
                  " and exists(select 1 from enrollment.enrollment_course visible_course"
                      + " where visible_course.enrollment_id=e.id and visible_course.curriculum_id in ("
                      + marks
                      + ")) and not exists(select 1 from enrollment.enrollment_course hidden_course"
                      + " where hidden_course.enrollment_id=e.id and hidden_course.curriculum_id not in ("
                      + marks
                      + "))");
              args.addAll(curriculumIds);
              args.addAll(curriculumIds);
            }
          }
          if (filter != null) {
            if (filter.studentId() != null) {
              predicates.append(" and e.student_id=?");
              args.add(filter.studentId());
            }
            if (filter.enrollmentId() != null) {
              predicates.append(" and e.id=?");
              args.add(filter.enrollmentId());
            }
            if (filter.settlementMode() != null) {
              predicates.append(" and e.settlement_mode=?");
              args.add(filter.settlementMode());
            }
            if (filter.classId() != null) {
              // 有效进班才算该班成员：退班后历史课次仍算消费，但班级筛选不再命中该报名。
              predicates.append(
                  " and exists(select 1 from teaching.enrollment_class x"
                      + " where x.enrollment_id=e.id and x.class_id=? and x.active)");
              args.add(filter.classId());
            }
          }
          var predicate = predicates.toString();
          var total =
              sql.fetchOne(
                      "select count(*) from enrollment.enrollment e where e.school_id=?"
                          + predicate,
                      args.toArray())
                  .get(0, Long.class);
          args.add(size);
          args.add((long) page * size);
          var rows =
              sql.fetch(
                  "select e.id,e.student_id,e.status,e.settlement_mode,e.price,e.hours,"
                      + "coalesce(c.cancelled_hours,0) as cancelled_hours"
                      + " from enrollment.enrollment e"
                      + " left join lateral (select sum(h.hours) as cancelled_hours"
                      + " from enrollment.hours_cancellation h where h.enrollment_id=e.id) c on true"
                      + " where e.school_id=?"
                      + predicate
                      + " order by e.created_at desc,e.id limit ? offset ?",
                  args.toArray());
          return new ConsumptionBasePage(
              rows.map(
                  row ->
                      new ConsumptionBase(
                          row.get("id", UUID.class),
                          row.get("student_id", UUID.class),
                          row.get("status", String.class),
                          row.get("settlement_mode", Integer.class),
                          money(row.get("price", BigDecimal.class)),
                          hours(row.get("hours", BigDecimal.class)),
                          hours(row.get("cancelled_hours", BigDecimal.class)))),
              page,
              size,
              total);
        });
  }

  @Override
  public EnrollmentView detail(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = requireEnrollment(scope, id);
          var student = students.require(row.get("student_id", UUID.class));
          return view(row, student.name());
        });
  }

  @Override
  public UUID productId(UUID enrollmentId) {
    return sql.fetchOne("select product_id from enrollment.enrollment where id=?", enrollmentId)
        .get(0, UUID.class);
  }

  @Override
  public EnrollmentRef require(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var row =
        sql.fetchOne(
            "select id,school_id,student_id,campus_id,valid_until,status,price,service_fee,hours,settlement_mode,one_on_one"
                + " from enrollment.enrollment where id=?",
            enrollmentId);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    return new EnrollmentRef(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("student_id", UUID.class),
        row.get("campus_id", UUID.class),
        row.get("valid_until", LocalDate.class),
        row.get("status", String.class),
        netAmount(enrollmentId),
        row.get("price", java.math.BigDecimal.class),
        row.get("service_fee", java.math.BigDecimal.class),
        serviceFeeRefunded(enrollmentId),
        discountAmount(enrollmentId),
        row.get("hours", java.math.BigDecimal.class),
        row.get("settlement_mode", Integer.class),
        cancelledHours(enrollmentId),
        courseRefs(enrollmentId),
        Boolean.TRUE.equals(row.get("one_on_one", Boolean.class)));
  }

  @Override
  public SuspensionWindow suspensionOn(UUID enrollmentId, LocalDate date) {
    if (enrollmentId == null || date == null) throw new IllegalArgumentException("需要报名与日期");
    var row =
        sql.fetchOne(
            "select id,suspend_from,coalesce(resumed_on,planned_resume_on) as resume_on"
                + " from enrollment.enrollment_suspension where enrollment_id=?"
                + " and status in ('ACTIVE','RESUMED') and suspend_from<=?"
                + " and coalesce(resumed_on,planned_resume_on)>?"
                + " order by suspend_from desc limit 1",
            enrollmentId,
            date,
            date);
    return row == null
        ? null
        : new SuspensionWindow(
            row.get("id", UUID.class),
            row.get("suspend_from", LocalDate.class),
            row.get("resume_on", LocalDate.class));
  }

  private List<EnrollmentAccess.CourseRef> courseRefs(UUID enrollmentId) {
    return sql.fetch(
            "select curriculum_id,hours,amount,cancelled_hours,cancelled_amount"
                + " from enrollment.enrollment_course where enrollment_id=? order by created_at,id",
            enrollmentId)
        .map(
            row ->
                new EnrollmentAccess.CourseRef(
                    row.get("curriculum_id", UUID.class),
                    row.get("hours", BigDecimal.class),
                    row.get("amount", BigDecimal.class),
                    row.get("cancelled_hours", BigDecimal.class),
                    row.get("cancelled_amount", BigDecimal.class)));
  }

  @Override
  public void resolveSettlementMode(UUID enrollmentId, int resolvedMode) {
    if (resolvedMode != 1 && resolvedMode != 2)
      throw new IllegalArgumentException("自动模式只能解析为 1 或 2");
    sql.execute(
        "update enrollment.enrollment set settlement_mode=?,settlement_mode_resolved_at="
            + "CURRENT_TIMESTAMP where id=? and settlement_mode=0",
        resolvedMode,
        enrollmentId);
  }

  // ---------------------------------------------------------------- 写入

  @Override
  public EnrollmentView create(CreateEnrollment command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command);
    }
  }

  @Override
  public EnrollmentBatch createBatch(CreateEnrollmentBatch command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.items().size() < 2 || command.items().size() > 10)
        throw new EnrollmentConflict("ENROLLMENT_BATCH_SIZE_INVALID");
      var studentId =
          command.items().getFirst() == null ? null : command.items().getFirst().studentId();
      if (studentId == null) throw new IllegalArgumentException("多产品报名须指定同一学员");
      var requestIds = new HashSet<UUID>();
      var products = new HashSet<UUID>();
      for (var item : command.items()) {
        if (item == null
            || item.studentId() == null
            || item.priceVersionId() == null
            || item.requestId() == null
            || !studentId.equals(item.studentId()))
          throw new IllegalArgumentException("多产品报名项必须属于同一学员并包含请求身份和价格版本");
        if (!requestIds.add(item.requestId()))
          throw new EnrollmentConflict("ENROLLMENT_BATCH_DUPLICATE_REQUEST");
      }
      var scope = actors.requireResourceScope("ENROLLMENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
            UUID batchSchoolId = null;
            for (var item : command.items()) {
              var snapshot = prices.require(item.priceVersionId());
              if (!verified.maintainableSchoolIds().contains(snapshot.schoolId()))
                throw new AccessDeniedException("无该学校的报名登记权限");
              if (batchSchoolId != null && !batchSchoolId.equals(snapshot.schoolId()))
                throw new EnrollmentConflict("ENROLLMENT_BATCH_SCHOOL_MISMATCH");
              batchSchoolId = snapshot.schoolId();
              if (!products.add(snapshot.productId()))
                throw new EnrollmentConflict("ENROLLMENT_BATCH_DUPLICATE_PRODUCT");
            }
            return new EnrollmentBatch(
                command.items().stream().map(this::createWithTrace).toList());
          });
    }
  }

  private EnrollmentView createWithTrace(CreateEnrollment command) {
    if (command == null || command.requestId() == null || command.studentId() == null)
      throw new IllegalArgumentException("需要请求身份、学员与价格版本或自选课报价");
    // 自选课报价与已发布价格版本二选一：两者同传无法判断金额来源，直接拒绝。
    if (command.priceVersionId() != null && command.customQuoteId() != null)
      throw new EnrollmentConflict("CUSTOM_QUOTE_PRICE_VERSION_CONFLICT");
    if (command.priceVersionId() == null && command.customQuoteId() == null)
      throw new IllegalArgumentException("需要请求身份、学员与价格版本或自选课报价");
    var on = businessDate(command.enrolledOn());
    var scope = actors.requireResourceScope("ENROLLMENT");
    if (command.customQuoteId() != null) return createFromCustomQuote(command, on, scope);
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var snapshot = prices.require(command.priceVersionId());
          var student = students.require(command.studentId());
          var schoolId = snapshot.schoolId();
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的报名登记权限");
          if (!schoolId.equals(student.schoolId())) throw new AccessDeniedException("学员档案不属于该校");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能登记报名");
          var campusId = command.campusId();
          var studentCampusRow =
              sql.fetchOne(
                  "select campus_id from archive.student where tenant_id=? and id=?",
                  scope.tenantId(),
                  command.studentId());
          var studentCampusId =
              studentCampusRow == null ? null : studentCampusRow.get("campus_id", UUID.class);
          if (campusId == null) campusId = studentCampusId;
          // 新报名必须落在启用校区；历史报名仍可读，停用校区的旧记录不因本检查消失。
          if (campusId != null) schools.requireCampus(schoolId, campusId);
          requireCrossCampusAllowed(
              scope.tenantId(), scope.accountId(), schoolId, studentCampusId, campusId);
          // 校区差异价随价格版本发布冻结：报名取本校快照，无差异价时沿用版本基准价。
          snapshot = prices.require(command.priceVersionId(), campusId);
          var consultantId = command.consultantId();
          if (consultantId != null
              && sql.fetchOne(
                      "select id from organization.employee"
                          + " where tenant_id=? and id=? and school_id=? and active",
                      scope.tenantId(),
                      consultantId,
                      schoolId)
                  == null) throw new IllegalArgumentException("课程顾问不属于该校或已停用");
          var fingerprint =
              fingerprint(
                  command.studentId().toString(),
                  command.priceVersionId().toString(),
                  on.toString());
          var previous = previousRequest(scope, command.requestId(), fingerprint);
          // 已登记的报名重试返回原快照，后续停售或产品课程变更只约束新报名。
          if (previous != null) return view(requireEnrollment(verified, previous), student.name());
          // 档案必须先通过审核才能产生报名事实；重放不受此检查影响。
          if (!"APPROVED".equals(student.reviewStatus()))
            throw new EnrollmentConflict("STUDENT_NOT_APPROVED");
          requireSellable(snapshot, on, campusId);
          var lines = coursesForPrice(snapshot, command.courses());
          var id = UUID.randomUUID();
          var enrollmentNo = businessNumbering.next(id, "ENROLLMENT", schoolId, campusId, on);
          sql.execute(
              "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,enrollment_no,product_id,"
                  + "price_version_id,curriculum_name,product_name,price,hours,service_fee,"
                  + "settlement_mode,valid_until,campus_id,consultant_id,one_on_one,campus_price_applied,"
                  + "enrolled_on)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              scope.tenantId(),
              schoolId,
              command.studentId(),
              enrollmentNo,
              snapshot.productId(),
              snapshot.priceVersionId(),
              snapshot.curriculumName(),
              snapshot.productName(),
              new BigDecimal(snapshot.price()),
              new BigDecimal(snapshot.hours()),
              new BigDecimal(snapshot.serviceFee()),
              snapshot.settlementMode(),
              snapshot.studyDays() == null ? null : on.plusDays(snapshot.studyDays() - 1L),
              campusId,
              consultantId,
              snapshot.oneOnOne(),
              snapshot.campusPriceApplied(),
              on);
          // 应收 = 商品价格 + 服务费；服务费在价格快照里单列，不摊进课时单价。
          var receivable =
              new BigDecimal(snapshot.price()).add(new BigDecimal(snapshot.serviceFee()));
          sql.execute(
              "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason)"
                  + " values (?,?,'ORIGINAL',?,'报名原始约定（含服务费）')",
              scope.tenantId(),
              id,
              receivable);
          sql.execute(
              "update enrollment.enrollment set declared_settlement_mode=? where id=?",
              snapshot.settlementMode(),
              id);
          insertCourses(scope.tenantId(), id, schoolId, snapshot, lines);
          if (snapshot.serviceFeeItems().isEmpty()) {
            var total = new BigDecimal(snapshot.serviceFee());
            if (total.signum() > 0)
              insertServiceFeeItem(
                  scope.tenantId(), id, id, "服务费", total, snapshot.priceVersionId(), "STANDARD");
          } else {
            for (var fee : snapshot.serviceFeeItems())
              insertServiceFeeItem(
                  scope.tenantId(),
                  id,
                  UUID.randomUUID(),
                  fee.name(),
                  new BigDecimal(fee.amount()),
                  snapshot.priceVersionId(),
                  fee.refundPolicy() == null ? "STANDARD" : fee.refundPolicy());
          }
          rememberRequest(scope, command.requestId(), id, fingerprint);
          audit(scope, "ENROLLMENT_CREATED", id, schoolId, "");
          return view(requireEnrollment(verified, id), student.name());
        });
  }

  /**
   * 自选课一次性报价报名：报价已由教务确认，登记时按报价金额与课时冻结，不再读取价格版本。
   *
   * <p>金额来源与普通报名一致——写入应收（ORIGINAL）与课程明细，只是单价来自报价单；报价单确认后只能被用掉一次。
   */
  private EnrollmentView createFromCustomQuote(
      CreateEnrollment command, LocalDate on, ResourceScope scope) {
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var student = students.require(command.studentId());
          var digest =
              fingerprint(
                  "CUSTOM_QUOTE",
                  command.studentId().toString(),
                  command.customQuoteId().toString(),
                  on.toString());
          // 幂等重放必须先于报价状态检查：首次成功后报价已转为 ENROLLED，重放仍应返回原报名。
          var previous = previousRequest(scope, command.requestId(), digest);
          if (previous != null) return view(requireEnrollment(verified, previous), student.name());
          var quote =
              sql.fetchOne(
                  "select q.id,q.school_id,q.student_id,q.curriculum_id,q.hours,q.unit_price,q.amount,"
                      + "q.status,q.enrollment_id,c.name as curriculum_name,c.active as curriculum_active"
                      + " from enrollment.custom_quote q"
                      + " left join product.curriculum c"
                      + " on c.tenant_id=q.tenant_id and c.id=q.curriculum_id"
                      + " where q.tenant_id=? and q.id=? for update of q",
                  scope.tenantId(),
                  command.customQuoteId());
          if (quote == null) throw new AccessDeniedException("自选课报价不存在或不可访问");
          var schoolId = quote.get("school_id", UUID.class);
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校的报名登记权限");
          if (!schoolId.equals(student.schoolId())) throw new AccessDeniedException("学员档案不属于该校");
          if (!command.studentId().equals(quote.get("student_id", UUID.class)))
            throw new AccessDeniedException("报价单学员与报名学员不一致");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能登记报名");
          if (quote.get("enrollment_id", UUID.class) != null)
            throw new EnrollmentConflict("CUSTOM_QUOTE_ALREADY_ENROLLED");
          if (!"CONFIRMED".equals(quote.get("status", String.class)))
            throw new EnrollmentConflict("CUSTOM_QUOTE_NOT_CONFIRMED");
          var curriculumId = quote.get("curriculum_id", UUID.class);
          if (!Boolean.TRUE.equals(quote.get("curriculum_active", Boolean.class)))
            throw new EnrollmentConflict("CURRICULUM_INACTIVE");
          var campusId = command.campusId();
          var studentCampusRow =
              sql.fetchOne(
                  "select campus_id from archive.student where tenant_id=? and id=?",
                  scope.tenantId(),
                  command.studentId());
          var studentCampusId =
              studentCampusRow == null ? null : studentCampusRow.get("campus_id", UUID.class);
          if (campusId == null) campusId = studentCampusId;
          if (campusId != null) schools.requireCampus(schoolId, campusId);
          requireCrossCampusAllowed(
              scope.tenantId(), scope.accountId(), schoolId, studentCampusId, campusId);
          var consultantId = command.consultantId();
          if (consultantId != null
              && sql.fetchOne(
                      "select id from organization.employee"
                          + " where tenant_id=? and id=? and school_id=? and active",
                      scope.tenantId(),
                      consultantId,
                      schoolId)
                  == null) throw new IllegalArgumentException("课程顾问不属于该校或已停用");
          // 报价单没有价格版本，商品取同校同课程的在售产品作为快照来源。
          var product =
              sql.fetchOne(
                  "select id,name,settlement_mode from product.product"
                      + " where tenant_id=? and school_id=? and curriculum_id=? and active"
                      + " order by created_at limit 1",
                  scope.tenantId(),
                  schoolId,
                  curriculumId);
          if (product == null) throw new EnrollmentConflict("CUSTOM_QUOTE_PRODUCT_MISSING");
          var hours = quote.get("hours", BigDecimal.class);
          var amount = quote.get("amount", BigDecimal.class).setScale(2, RoundingMode.UNNECESSARY);
          var id = UUID.randomUUID();
          var enrollmentNo = businessNumbering.next(id, "ENROLLMENT", schoolId, campusId, on);
          sql.execute(
              "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,enrollment_no,product_id,"
                  + "price_version_id,curriculum_name,product_name,price,hours,service_fee,"
                  + "settlement_mode,valid_until,campus_id,consultant_id,one_on_one,"
                  + "campus_price_applied,enrolled_on,custom_quote_id)"
                  + " values (?,?,?,?,?,?,null,?,?,?,?,0,?,null,?,?,false,false,?,?)",
              id,
              scope.tenantId(),
              schoolId,
              command.studentId(),
              enrollmentNo,
              product.get("id", UUID.class),
              quote.get("curriculum_name", String.class),
              product.get("name", String.class),
              amount,
              hours,
              product.get("settlement_mode", Integer.class),
              campusId,
              consultantId,
              on,
              command.customQuoteId());
          sql.execute(
              "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason)"
                  + " values (?,?,'ORIGINAL',?,'自选课一次性报价')",
              scope.tenantId(),
              id,
              amount);
          sql.execute(
              "insert into enrollment.enrollment_course"
                  + "(tenant_id,enrollment_id,curriculum_id,hours,amount) values (?,?,?,?,?)",
              scope.tenantId(),
              id,
              curriculumId,
              hours,
              amount);
          var consumed =
              sql.execute(
                  "update enrollment.custom_quote set status='ENROLLED',enrollment_id=?,"
                      + "version=version+1 where id=? and status='CONFIRMED' and enrollment_id is null",
                  id,
                  command.customQuoteId());
          if (consumed != 1) throw new EnrollmentConflict("CUSTOM_QUOTE_NOT_CONFIRMED");
          rememberRequest(scope, command.requestId(), id, digest);
          audit(
              scope,
              "CUSTOM_QUOTE_ENROLLED",
              id,
              schoolId,
              "quote=" + command.customQuoteId() + " hours=" + hours);
          return view(requireEnrollment(verified, id), student.name());
        });
  }

  @Override
  public EnrollmentView approve(UUID id, EnrollmentVersion command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return approveWithTrace(id, command);
    }
  }

  private EnrollmentView approveWithTrace(UUID id, EnrollmentVersion command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要报名和版本");
    var approve = actors.requireAction("ENROLLMENT_APPROVE");
    return tx.execute(
        approve.tenantId(),
        () -> {
          schools.lockTenant(approve.tenantId());
          var verified = actors.requireActionInTransaction("ENROLLMENT_APPROVE");
          var row = requireEnrollmentByTenant(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的报名审核权限");
          if (!"PENDING_AUDIT".equals(row.get("status", String.class)))
            throw new EnrollmentConflict("ENROLLMENT_NOT_PENDING");
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new EnrollmentConflict("VERSION_CONFLICT");
          int updated =
              sql.execute(
                  "update enrollment.enrollment set status='ACTIVE',approved_at=CURRENT_TIMESTAMP,"
                      + "approved_by=?,version=version+1 where id=? and version=? and status='PENDING_AUDIT'",
                  approve.accountId(),
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
          audit(approve, "ENROLLMENT_APPROVED", id, schoolId, "status");
          var student = students.require(row.get("student_id", UUID.class));
          return view(requireEnrollmentByTenant(id), student.name());
        });
  }

  @Override
  public EnrollmentView unapprove(UUID id, UnapproveEnrollment command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return unapproveWithTrace(id, command);
    }
  }

  /**
   * 反审核只回退状态，不删除审核历史之外的任何事实。
   *
   * <p>资金占用、资金预占、进班、课次消费与考勤任一仍有效时拒绝，并给出稳定的阻塞码； 调用方必须先撤分配、取消退款、退班或退课，再重试。重放同一 requestId 直接返回原结果。
   */
  private EnrollmentView unapproveWithTrace(UUID id, UnapproveEnrollment command) {
    if (id == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、反审核原因和请求身份");
    var reason = text(command.reason(), 200, "反审核原因");
    if (reason == null) throw new IllegalArgumentException("需要反审核原因");
    var actor = actors.requireAction("ENROLLMENT_UNAPPROVE");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("ENROLLMENT_UNAPPROVE");
          var row = requireEnrollmentForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的报名反审核权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能反审核报名");
          var digest = fingerprint("ENROLLMENT_UNAPPROVE", id.toString(), reason);
          if (previousRequest(verified, command.requestId(), digest, "ENROLLMENT_UNAPPROVE")
              != null)
            return view(
                requireEnrollmentByTenant(id),
                students.require(row.get("student_id", UUID.class)).name());
          if (!"ACTIVE".equals(row.get("status", String.class)))
            throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
          // 反审核会把已审核报名退回待审，属于对已确认审核事实的回退；当月财务期间已锁定时拒绝，
          // 避免结账后从业务侧改掉审核结论。重放同一 requestId 已在上方返回原结果，不受锁定影响。
          periods.requireOpen(schoolId, LocalDate.now());
          for (var guard : unapproveGuards) guard.requireUnapprovable(id, schoolId);
          int updated =
              sql.execute(
                  "update enrollment.enrollment set status='PENDING_AUDIT',approved_at=null,"
                      + "approved_by=null,version=version+1 where id=? and version=? and status='ACTIVE'",
                  id,
                  row.get("version", Long.class));
          if (updated != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
          audit(
              verified,
              "ENROLLMENT_UNAPPROVED",
              id,
              schoolId,
              "status=ACTIVE->PENDING_AUDIT;reason=" + reason);
          rememberRequest(verified, command.requestId(), "ENROLLMENT_UNAPPROVE", id, digest);
          return view(
              requireEnrollmentByTenant(id),
              students.require(row.get("student_id", UUID.class)).name());
        });
  }

  @Override
  public EnrollmentView defer(UUID id, DeferEnrollment command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null
          || command == null
          || command.approvalId() == null
          || command.validUntil() == null) throw new IllegalArgumentException("需要报名、延期审批和新有效期");
      var maintain = actors.requireAction("ENROLLMENT_MAINTAIN");
      return tx.execute(
          maintain.tenantId(),
          () -> {
            schools.lockTenant(maintain.tenantId());
            var verified = actors.requireActionInTransaction("ENROLLMENT_MAINTAIN");
            var row = requireEnrollmentForUpdate(id);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能延期报名");
            if (!"ACTIVE".equals(row.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            var currentUntil = row.get("valid_until", LocalDate.class);
            if (currentUntil == null)
              throw new EnrollmentConflict("ENROLLMENT_TERM_NOT_CONFIGURED");
            if (command.validUntil().isBefore(currentUntil))
              throw new EnrollmentConflict("DEFER_DATE_MUST_EXTEND_TERM");
            boolean alreadyUsed =
                discountApproval.consumeDefer(
                    schoolId, id, command.validUntil(), command.approvalId());
            if (alreadyUsed) {
              if (command.validUntil().equals(currentUntil))
                return view(
                    requireEnrollmentByTenant(id),
                    students.require(row.get("student_id", UUID.class)).name());
              throw new EnrollmentConflict("APPROVAL_ALREADY_USED");
            }
            if (!command.validUntil().isAfter(currentUntil))
              throw new EnrollmentConflict("DEFER_DATE_MUST_EXTEND_TERM");
            int updated =
                sql.execute(
                    "update enrollment.enrollment set valid_until=?,version=version+1 where id=? and version=? and valid_until=?",
                    command.validUntil(),
                    id,
                    row.get("version", Long.class),
                    currentUntil);
            if (updated != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
            audit(
                maintain,
                "ENROLLMENT_DEFERRED",
                id,
                schoolId,
                currentUntil + "->" + command.validUntil());
            return view(
                requireEnrollmentByTenant(id),
                students.require(row.get("student_id", UUID.class)).name());
          });
    }
  }

  // ---------------------------------------------------------------- 退课时

  @Override
  public CancellationView cancelHours(UUID id, CancelHours command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return cancelHoursWithTrace(id, command);
    }
  }

  /**
   * 记录本次退课时并追加应收减项。
   *
   * <p>金额按报名冻结快照计算：单价 =（价格 − 优惠）÷ 购买课时（6 位），本次减项 = 单价 × 本次退课时（2 位）；模式 4 再先扣已退费用与已退课时。这里只校验不超过「购买课时
   * − 已退课时」；已消耗课时与累计可退金额由编排用例先行校验。
   */
  private CancellationView cancelHoursWithTrace(UUID id, CancelHours command) {
    if (id == null || command == null) throw new IllegalArgumentException("需要报名和退课时");
    var hours = positiveHours(command.hours());
    var reason = text(command.reason(), 200, "退课时原因");
    var refund = actors.requireAction("REFUND_APPLY");
    return tx.execute(
        refund.tenantId(),
        () -> {
          schools.lockTenant(refund.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_APPLY");
          var row = requireEnrollmentForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的退课时权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能退课时");
          if (!"ACTIVE".equals(row.get("status", String.class)))
            throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
          var mode = row.get("settlement_mode", Integer.class);
          var purchased = row.get("hours", BigDecimal.class);
          var cancelled = cancelledHours(id);
          if (hours.compareTo(purchased.subtract(cancelled)) > 0)
            throw new EnrollmentConflict("HOURS_EXCEED_REMAINING");
          var amount = positiveHours(command.amount());
          if (command.curriculumId() != null) {
            // 模式 2/3/4/5：按课程退，金额取该课程单价；同时累计课程级已退，供模式 4/5 重算单价。
            var curriculumId = command.curriculumId();
            if (curriculumId == null) throw new EnrollmentConflict("CURRICULUM_REQUIRED");
            var line =
                sql.fetchOne(
                    "select id,hours,amount,cancelled_hours,cancelled_amount"
                        + " from enrollment.enrollment_course where enrollment_id=? and curriculum_id=?"
                        + " for update",
                    id,
                    curriculumId);
            if (line == null) throw new EnrollmentConflict("CURRICULUM_NOT_IN_ENROLLMENT");
            var lineHours = line.get("hours", BigDecimal.class);
            var lineCancelled = line.get("cancelled_hours", BigDecimal.class);
            if (hours.compareTo(lineHours.subtract(lineCancelled)) > 0)
              throw new EnrollmentConflict("HOURS_EXCEED_COURSE_REMAINING");
            sql.execute(
                "update enrollment.enrollment_course set cancelled_hours=cancelled_hours+?,"
                    + "cancelled_amount=cancelled_amount+?,version=version+1 where id=?",
                hours,
                amount,
                line.get("id", UUID.class));
          }
          var cancellationId = UUID.randomUUID();
          sql.execute(
              "insert into enrollment.hours_cancellation(id,tenant_id,enrollment_id,hours,amount,reason,curriculum_id,calculated_amount,approval_id,requested_by,approved_by,exempt) values (?,?,?,?,?,?,?,?,?,?,?,?)",
              cancellationId,
              refund.tenantId(),
              id,
              hours,
              amount,
              reason,
              command.curriculumId(),
              command.calculated(),
              command.approvalId(),
              refund.accountId(),
              command.approvedBy(),
              command.approvalId() == null);
          sql.execute(
              "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason)"
                  + " values (?,?,'ADJUSTMENT',?,'退课时减项')",
              refund.tenantId(),
              id,
              amount.negate());
          audit(
              refund,
              "HOURS_CANCELLED",
              id,
              schoolId,
              hours.toPlainString() + "课时/" + amount.toPlainString());
          // 模式 4/5 退课后立即留一条结算调整：调整前后实际费用、折算单价与尾差。
          settlement.recordAdjustment(
              verified.accountId(),
              schoolId,
              id,
              mode == null ? 0 : mode,
              cancellationId,
              hours,
              amount);
          return new CancellationView(
              cancellationId,
              id,
              hours(hours),
              money(amount),
              money(netAmount(id)),
              hours(cancelled.add(hours)));
        });
  }

  private Record requireEnrollmentForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,student_id,product_id,price_version_id,curriculum_name,product_name,"
                + "price,hours,service_fee,settlement_mode,status,version,created_at,valid_until from enrollment.enrollment"
                + " where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    return row;
  }

  private BigDecimal cancelledHours(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(hours),0) as total from enrollment.hours_cancellation where enrollment_id=?",
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private List<CourseLine> coursesForPrice(PriceSnapshot snapshot, List<CourseLine> requested) {
    if (snapshot.courses().isEmpty()) {
      // 无法核实组合历史的旧版本须重新发布；单课历史入口仍可沿用原参数。
      var count =
          sql.fetchCount(
              org.jooq.impl.DSL.table("product.product_composition"),
              org.jooq.impl.DSL.field("product_id", UUID.class).eq(snapshot.productId()));
      if (count > 1 && new BigDecimal(snapshot.hours()).signum() > 0)
        throw new EnrollmentConflict("PRICE_COURSE_SNAPSHOT_REQUIRED");
      return requested;
    }
    var frozen =
        snapshot.courses().stream()
            .map(course -> new CourseLine(course.curriculumId(), course.hours(), course.amount()))
            .toList();
    if (requested != null && !requested.isEmpty()) {
      var normalized =
          requested.stream()
              .map(
                  line ->
                      new CourseLine(
                          line.curriculumId(),
                          positiveHours(line.hours()).toPlainString(),
                          nonnegativeMoney(line.amount(), "课程费用").toPlainString()))
              .toList();
      if (frozen.size() != normalized.size()
          || !new HashSet<>(frozen).equals(new HashSet<>(normalized)))
        throw new EnrollmentConflict("PRODUCT_COURSE_MISMATCH");
    }
    return frozen;
  }

  /**
   * 写入课程明细。
   *
   * <p>未提供明细时按价格版本所属课程生成一条，其课时与费用等于快照；提供明细时要求课程属于同一学校、互不重复， 且课时与费用合计必须等于快照，避免明细与总价脱钩。
   */
  private void insertCourses(
      UUID tenantId,
      UUID enrollmentId,
      UUID schoolId,
      org.teraschool.product.api.PriceSnapshot snapshot,
      List<CourseLine> lines) {
    var totalHours = new BigDecimal(snapshot.hours());
    var totalAmount = new BigDecimal(snapshot.price());
    var normalized = new ArrayList<CourseLine>();
    if (totalHours.signum() == 0 && totalAmount.signum() == 0) {
      if (new BigDecimal(snapshot.serviceFee()).signum() <= 0
          || (lines != null && !lines.isEmpty()))
        throw new IllegalArgumentException("仅服务费报名必须没有课程明细且服务费大于零");
      return;
    }
    if (lines == null || lines.isEmpty()) {
      normalized.add(new CourseLine(snapshot.curriculumId(), snapshot.hours(), snapshot.price()));
    } else {
      var seen = new HashSet<UUID>();
      for (var line : lines) {
        if (line == null || line.curriculumId() == null)
          throw new IllegalArgumentException("课程明细必须指定课程");
        if (!seen.add(line.curriculumId())) throw new IllegalArgumentException("课程明细重复");
        var lineHours = positiveHours(line.hours());
        var lineAmount = nonnegativeMoney(line.amount(), "课程费用");
        var exists =
            sql.fetchOne(
                "select 1 from product.curriculum where id=? and school_id=?",
                line.curriculumId(),
                schoolId);
        if (exists == null) throw new IllegalArgumentException("课程不属于该学校");
        normalized.add(
            new CourseLine(
                line.curriculumId(), lineHours.toPlainString(), lineAmount.toPlainString()));
      }
      var sumHours =
          normalized.stream()
              .map(item -> new BigDecimal(item.hours()))
              .reduce(BigDecimal.ZERO, BigDecimal::add);
      var sumAmount =
          normalized.stream()
              .map(item -> new BigDecimal(item.amount()))
              .reduce(BigDecimal.ZERO, BigDecimal::add);
      if (sumHours.compareTo(totalHours) != 0 || sumAmount.compareTo(totalAmount) != 0)
        throw new IllegalArgumentException("课程明细合计必须等于价格版本的课时与价格");
    }
    for (var line : normalized)
      sql.execute(
          "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount)"
              + " values (?,?,?,?,?)",
          tenantId,
          enrollmentId,
          line.curriculumId(),
          new BigDecimal(line.hours()),
          new BigDecimal(line.amount()));
  }

  @Override
  public void transferCredit(
      UUID source,
      UUID target,
      UUID curriculum,
      UUID actor,
      UUID plan,
      BigDecimal hours,
      BigDecimal amount,
      BigDecimal offset) {
    String reason = "转班内部权益 " + plan;
    sql.execute(
        "insert into enrollment.hours_cancellation(tenant_id,enrollment_id,hours,amount,reason,curriculum_id,requested_by,transfer_out) select tenant_id,id,?,?,?,?,?,true from enrollment.enrollment where id=?",
        hours,
        amount,
        reason,
        curriculum,
        actor,
        source);
    if (sql.execute(
            "update enrollment.enrollment_course set cancelled_hours=cancelled_hours+?,cancelled_amount=cancelled_amount+?,version=version+1 where enrollment_id=? and curriculum_id=?",
            hours,
            amount,
            source,
            curriculum)
        != 1) throw new IllegalStateException("转出课程已变化");
    if (offset.signum() > 0)
      sql.execute(
          "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason) select tenant_id,id,'ADJUSTMENT',?,? from enrollment.enrollment where id=?",
          offset.negate(),
          reason,
          target);
  }

  @Override
  public BigDecimal cancelledAmount(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from enrollment.hours_cancellation"
                    + " where enrollment_id=?",
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private BigDecimal positiveHours(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("退课时必填");
    var text = value.strip();
    if (!DECIMAL.matcher(text).matches()) throw new IllegalArgumentException("退课时须为最多两位小数的十进制数");
    var hours = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (hours.signum() <= 0) throw new IllegalArgumentException("退课时必须大于零");
    return hours;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private String hours(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  @Override
  public ServiceFeeCancellationView cancelServiceFee(UUID id, CancelServiceFee command) {
    if (id == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、服务费金额和请求身份");
    var amount = positiveHours(command.amount());
    var additionalConsume = nonnegativeMoney(command.additionalConsume(), "额外消费");
    var reason = text(command.reason(), 200, "服务费退费原因");
    var actor = actors.requireAction("REFUND_APPLY");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_APPLY");
          var row = requireEnrollmentForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的服务费退费权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能退服务费");
          if (!"ACTIVE".equals(row.get("status", String.class)))
            throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
          periods.requireOpen(schoolId, LocalDate.now());
          var digest =
              fingerprint(
                  "SERVICE_FEE_REFUND",
                  id.toString(),
                  amount.toPlainString(),
                  additionalConsume.toPlainString(),
                  command.itemId() == null
                      ? String.valueOf(reason)
                      : reason + ":" + command.itemId());
          var prior =
              sql.fetchOne(
                  "select fingerprint from enrollment.creation_request where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (prior != null) {
            if (!digest.equals(prior.get("fingerprint", String.class)))
              throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
            var refunded = serviceFeeRefunded(id);
            return new ServiceFeeCancellationView(
                id, money(amount), money(additionalConsume), money(refunded), money(netAmount(id)));
          }
          var serviceFee = row.get("service_fee", BigDecimal.class);
          var refunded = serviceFeeRefunded(id);
          if (refunded.add(amount).add(serviceFeeReduced(id)).compareTo(serviceFee) > 0)
            throw new EnrollmentConflict("SERVICE_FEE_REFUND_EXCEEDS_REMAINING");
          var items = feeItems(id);
          // 历史单项目及早期创建入口继续按原报名号承接。
          if (items.isEmpty()) {
            if (command.itemId() != null && !id.equals(command.itemId()))
              throw new EnrollmentConflict("SERVICE_FEE_ITEM_NOT_FOUND");
            insertServiceFeeItem(actor.tenantId(), id, id, "原报名服务费", serviceFee, null, "LEGACY");
            items = feeItems(id);
          }
          if (command.itemId() == null && items.size() != 1)
            throw new EnrollmentConflict("SERVICE_FEE_ITEM_REQUIRED");
          var selected =
              command.itemId() == null
                  ? items.getFirst()
                  : items.stream()
                      .filter(item -> command.itemId().equals(item.get("id", UUID.class)))
                      .findFirst()
                      .orElseThrow(() -> new EnrollmentConflict("SERVICE_FEE_ITEM_NOT_FOUND"));
          var item = selected.get("id", UUID.class);
          if (new BigDecimal(
                      serviceFeeItemView(
                              selected,
                              serviceFee.subtract(refunded).subtract(serviceFeeReduced(id)))
                          .refundable())
                  .compareTo(amount)
              < 0) throw new EnrollmentConflict("SERVICE_FEE_ITEM_REFUND_EXCEEDS_REMAINING");
          if (selected.get("consumed", Boolean.class)
              && admission.blocksConsumedServiceFeeRefund(schoolId))
            throw new EnrollmentConflict("SERVICE_FEE_ITEM_ALREADY_CONSUMED");
          var refundId = command.requestId();
          sql.execute(
              "insert into enrollment.service_fee_refund(id,tenant_id,enrollment_id,amount,additional_consume,reason,item_id) values (?,?,?,?,?,?,?)",
              refundId,
              actor.tenantId(),
              id,
              amount,
              additionalConsume,
              reason,
              item);
          sql.execute(
              "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason) values (?,?,'ADJUSTMENT',?,'服务费退费')",
              actor.tenantId(),
              id,
              amount.negate());
          if (additionalConsume.signum() > 0)
            sql.execute(
                "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason) values (?,?,'ADJUSTMENT',?,'服务费退费附带额外消费')",
                actor.tenantId(),
                id,
                additionalConsume);
          sql.execute(
              "insert into enrollment.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint) values (?,?,?,'SERVICE_FEE_REFUND',?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              id,
              digest);
          audit(
              actor,
              "SERVICE_FEE_REFUNDED",
              id,
              schoolId,
              "item=" + item + ",amount=" + amount.toPlainString());
          // 服务费差额（DEC-036）：项目被本次退费结清后，原额与已退、已消费、减免之和仍有尾差时回记原月。
          var itemAmount = selected.get("amount", BigDecimal.class);
          var itemResidual =
              itemAmount
                  .subtract(selected.get("refunded", BigDecimal.class).add(amount))
                  .subtract(selected.get("consumed_amount", BigDecimal.class))
                  .subtract(serviceFeeReduced(id));
          var remainingAfter =
              serviceFee
                  .subtract(refunded.add(amount))
                  .subtract(serviceFeeReduced(id))
                  .subtract(serviceFeeConsumed(id))
                  .max(BigDecimal.ZERO);
          if (items.size() == 1 && remainingAfter.signum() == 0 && itemResidual.signum() != 0)
            differences.record(
                new org.teraschool.finance.api.DifferenceLedger.RecordDifference(
                    schoolId,
                    org.teraschool.finance.api.DifferenceLedger.SERVICE_FEE,
                    refundId,
                    id,
                    null,
                    java.time.YearMonth.now().toString(),
                    itemResidual,
                    BigDecimal.ZERO.setScale(2),
                    "服务费退费结清后项目原额与已退、已消费、减免存在尾差"));
          var refundedAfter = refunded.add(amount);
          return new ServiceFeeCancellationView(
              id,
              money(amount),
              money(additionalConsume),
              money(refundedAfter),
              money(netAmount(id)));
        });
  }

  @Override
  public ServiceFeeCancellationView reverseServiceFeeRefund(
      UUID id, ReverseServiceFeeRefund command) {
    if (id == null || command == null || command.requestId() == null || command.refundId() == null)
      throw new IllegalArgumentException("需要报名、原退费和冲正请求身份");
    var reason = text(command.reason(), 200, "冲正原因");
    var actor = actors.requireAction("HOURS_REVERSAL_EXECUTE");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("HOURS_REVERSAL_EXECUTE");
          var enrollment = requireEnrollmentForUpdate(id);
          var schoolId = enrollment.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的服务费退费冲正权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能冲正服务费退费");
          if (!"ACTIVE".equals(enrollment.get("status", String.class)))
            throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
          periods.requireOpen(schoolId, LocalDate.now());
          var original =
              sql.fetchOne(
                  "select amount,additional_consume,(refunded_at at time zone 'Asia/Shanghai')::date as refund_date"
                      + " from enrollment.service_fee_refund"
                      + " where id=? and enrollment_id=?",
                  command.refundId(),
                  id);
          if (original == null) throw new EnrollmentConflict("SERVICE_FEE_REFUND_NOT_FOUND");
          var amount = original.get("amount", BigDecimal.class);
          var additional = original.get("additional_consume", BigDecimal.class);
          periods.requireOpen(schoolId, original.get("refund_date", LocalDate.class));
          var digest =
              fingerprint(
                  "SERVICE_FEE_REVERSAL",
                  id.toString(),
                  command.refundId().toString(),
                  String.valueOf(reason));
          var prior =
              sql.fetchOne(
                  "select fingerprint from enrollment.creation_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (prior != null) {
            if (!digest.equals(prior.get("fingerprint", String.class)))
              throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
            return new ServiceFeeCancellationView(
                id,
                money(amount),
                money(additional),
                money(serviceFeeRefunded(id)),
                money(netAmount(id)));
          }
          var alreadyReversed =
              sql.fetchOne(
                  "select refund_id from enrollment.service_fee_refund_reversal where refund_id=?",
                  command.refundId());
          if (alreadyReversed != null)
            throw new EnrollmentConflict("SERVICE_FEE_REFUND_ALREADY_REVERSED");
          // 已发生的额外消费独立保留。
          var correction = amount;
          sql.execute(
              "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason)"
                  + " values (?,?,'ADJUSTMENT',?,'服务费退费冲正')",
              actor.tenantId(),
              id,
              correction);
          sql.execute(
              "insert into enrollment.service_fee_refund_reversal"
                  + "(tenant_id,enrollment_id,refund_id,reason) values (?,?,?,?)",
              actor.tenantId(),
              id,
              command.refundId(),
              reason);
          sql.execute(
              "insert into enrollment.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
                  + " values (?,?,?,'SERVICE_FEE_REVERSAL',?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              id,
              digest);
          audit(actor, "SERVICE_FEE_REFUND_REVERSED", id, schoolId, correction.toPlainString());
          return new ServiceFeeCancellationView(
              id,
              money(amount),
              money(additional),
              money(serviceFeeRefunded(id)),
              money(netAmount(id)));
        });
  }

  private BigDecimal serviceFeeRefunded(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(r.amount),0) as total from enrollment.service_fee_refund r"
                    + " where r.enrollment_id=? and not exists (select 1 from enrollment.service_fee_refund_reversal v where v.refund_id=r.id)",
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  @Override
  public List<ServiceFeeItemView> serviceFeeItems(UUID id) {
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row = requireEnrollment(actors.requireResourceScopeInTransaction("ENROLLMENT"), id);
          var original = row.get("service_fee", BigDecimal.class);
          if (original.signum() <= 0) return List.of();
          var available =
              original
                  .subtract(serviceFeeRefunded(id))
                  .subtract(serviceFeeReduced(id))
                  .subtract(serviceFeeConsumed(id))
                  .max(BigDecimal.ZERO);
          var items = feeItems(id);
          if (items.isEmpty())
            return List.of(new ServiceFeeItemView(id, "原报名服务费", money(original), money(available)));
          return items.stream().map(item -> serviceFeeItemView(item, available)).toList();
        });
  }

  private List<Record> feeItems(UUID id) {
    // 已消费包含两种口径：退费时随单登记的额外消费，以及独立审核通过的服务费消费。
    return new ArrayList<>(
        sql.fetch(
            "select i.id,i.name,i.amount,i.refund_policy,i.policy_version,coalesce(r.refunded,0) as refunded,"
                + " coalesce(c.consumed,0) as consumed_amount,"
                + " (coalesce(r.has_additional,false) or coalesce(c.has_consumed,false)) as consumed"
                + " from enrollment.service_fee_item i"
                + " left join (select coalesce(item_id,enrollment_id) as item_id,sum(amount) as refunded,"
                + " bool_or(additional_consume>0) as has_additional from enrollment.service_fee_refund r"
                + " where r.enrollment_id=? and not exists"
                + " (select 1 from enrollment.service_fee_refund_reversal v where v.refund_id=r.id)"
                + " group by 1) r on r.item_id=i.id"
                + " left join (select service_fee_item_id as item_id,sum(amount) as consumed,true as has_consumed"
                + " from enrollment.service_fee_consumption where enrollment_id=? and status='APPROVED'"
                + " group by 1) c on c.item_id=i.id"
                + " where i.enrollment_id=? order by i.name,i.id",
            id,
            id,
            id));
  }

  private BigDecimal serviceFeeConsumed(UUID id) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) from enrollment.service_fee_consumption"
                    + " where enrollment_id=? and status='APPROVED'",
                id)
            .get(0, BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private ServiceFeeItemView serviceFeeItemView(Record row, BigDecimal available) {
    var amount = row.get("amount", BigDecimal.class);
    var refundable =
        amount
            .subtract(row.get("refunded", BigDecimal.class))
            .subtract(row.get("consumed_amount", BigDecimal.class))
            .min(available)
            .max(BigDecimal.ZERO);
    return new ServiceFeeItemView(
        row.get("id", UUID.class),
        row.get("name", String.class),
        money(amount),
        money(refundable),
        row.get("refund_policy", String.class),
        row.get("policy_version", UUID.class));
  }

  private BigDecimal serviceFeeReduced(UUID id) {
    return sql.fetchOne(
            "select coalesce(sum(coalesce(service_share,case when action='SERVICE_FEE_REDUCTION' then amount else 0 end)),0) from enrollment.discount where enrollment_id=?",
            id)
        .get(0, BigDecimal.class);
  }

  private void insertServiceFeeItem(
      UUID tenant,
      UUID enrollment,
      UUID id,
      String name,
      BigDecimal amount,
      UUID policyVersion,
      String policy) {
    sql.execute(
        "insert into enrollment.service_fee_item(tenant_id,enrollment_id,id,name,amount,policy_version,refund_policy) values (?,?,?,?,?,?,?)",
        tenant,
        enrollment,
        id,
        name,
        amount,
        policyVersion,
        policy);
  }

  private BigDecimal nonnegativeMoney(String value, String label) {
    if (value == null || value.isBlank()) return BigDecimal.ZERO.setScale(2);
    var text = value.strip();
    if (!DECIMAL.matcher(text).matches())
      throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() < 0) throw new IllegalArgumentException(label + "不能为负数");
    return amount;
  }

  @Override
  public EnrollmentView applyDiscount(UUID id, ApplyDiscount command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null) throw new IllegalArgumentException("需要报名减免参数");
      return applyReductionWithTrace(
          id,
          command.requestId(),
          "ENROLLMENT_DISCOUNT",
          command.amount(),
          command.reason(),
          command.expectedVersion(),
          command.approvalId());
    }
  }

  @Override
  public EnrollmentView applyReduction(UUID id, ApplyReduction command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null) throw new IllegalArgumentException("需要报名减款参数");
      var action =
          command.action() == null ? "" : command.action().strip().toUpperCase(Locale.ROOT);
      if (!Set.of("ENROLLMENT_REDUCTION", "SERVICE_FEE_REDUCTION").contains(action))
        throw new IllegalArgumentException("减款动作无效");
      return applyReductionWithTrace(
          id,
          command.requestId(),
          action,
          command.amount(),
          command.reason(),
          command.expectedVersion(),
          command.approvalId());
    }
  }

  /**
   * 登记一次性减免。
   *
   * <p>优惠使用独立权限和审批策略；历史调整追加版本事实，不覆盖既有消费或退款。
   */
  private EnrollmentView applyReductionWithTrace(
      UUID id,
      UUID requestId,
      String action,
      String amountText,
      String reasonText,
      Long expectedVersion,
      UUID approvalId) {
    if (id == null || requestId == null) throw new IllegalArgumentException("需要报名、请求身份与减免金额");
    var amount = positiveHours(amountText);
    var reason = text(reasonText, 200, "减免原因");
    var scope = actors.requireAction("ENROLLMENT_DISCOUNT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireActionInTransaction("ENROLLMENT_DISCOUNT");
          var row = requireEnrollmentForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的优惠登记权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能登记减免");
          if (!"ACTIVE".equals(row.get("status", String.class)))
            throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
          if ("ENROLLMENT_DISCOUNT".equals(action)
              && row.get("hours", BigDecimal.class).signum() == 0)
            throw new EnrollmentConflict("SERVICE_FEE_ONLY_DISCOUNT_NOT_SUPPORTED");
          var digest =
              fingerprint(
                  action,
                  id.toString(),
                  amount.toPlainString(),
                  String.valueOf(reason),
                  String.valueOf(expectedVersion),
                  String.valueOf(approvalId));
          var previous = previousRequest(verified, requestId, digest);
          if (previous != null)
            return view(
                requireEnrollmentByTenant(previous),
                students.require(row.get("student_id", UUID.class)).name());
          periods.requireOpen(schoolId, LocalDate.now());
          if (expectedVersion != null && !row.get("version", Long.class).equals(expectedVersion))
            throw new EnrollmentConflict("VERSION_CONFLICT");
          if (cancelledHours(id).signum() > 0)
            throw new EnrollmentConflict("DISCOUNT_AFTER_REFUND");
          if ("SERVICE_FEE_REDUCTION".equals(action)) {
            var alreadyReduced = serviceFeeReduced(id);
            var remainingFee =
                row.get("service_fee", BigDecimal.class)
                    .subtract(serviceFeeRefunded(id))
                    .subtract(alreadyReduced);
            if (amount.compareTo(remainingFee) > 0)
              throw new EnrollmentConflict("SERVICE_FEE_REDUCTION_EXCEEDS_REMAINING");
          }
          var outstanding = netAmount(id);
          if (amount.compareTo(outstanding) > 0)
            throw new EnrollmentConflict("DISCOUNT_EXCEED_RECEIVABLE");
          var newNetAmount = outstanding.subtract(amount);
          for (var guard : discountGuards)
            guard.requireAllowed(id, schoolId, row.get("student_id", UUID.class), newNetAmount);
          var pricing =
              discountApproval.priceDiscount(
                  schoolId,
                  id,
                  action,
                  "SERVICE_FEE_REDUCTION".equals(action) ? "SERVICE_FEE" : "TUITION",
                  amount);
          if (!"ENROLLMENT_DISCOUNT".equals(action))
            discountApproval.consumeReduction(action, schoolId, id, amount, approvalId, reason);
          else discountApproval.consume(action, schoolId, id, amount, approvalId);
          var discountVersion =
              sql.fetchOne(
                      "select coalesce(max(version_no),0)+1 from enrollment.discount"
                          + " where enrollment_id=?",
                      id)
                  .get(0, Long.class);
          sql.execute(
              "insert into enrollment.discount(tenant_id,enrollment_id,amount,reason,created_by,"
                  + "version_no,previous_total,new_total,approval_id,action,service_share,pricing_snapshot)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?::jsonb)",
              scope.tenantId(),
              id,
              amount,
              reason,
              scope.accountId(),
              discountVersion,
              outstanding,
              newNetAmount,
              approvalId,
              action,
              pricing.serviceShare(),
              pricing.snapshot());
          sql.execute(
              "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason)"
                  + " values (?,?,'ADJUSTMENT',?,?)",
              scope.tenantId(),
              id,
              amount.negate(),
              "ENROLLMENT_DISCOUNT".equals(action) ? "优惠减免" : "批准减款:" + action);
          sql.execute("update enrollment.enrollment set version=version+1 where id=?", id);
          rememberRequest(verified, requestId, id, digest);
          audit(scope, "DISCOUNT_ADDED", id, schoolId, amount.toPlainString());
          return view(
              requireEnrollmentByTenant(id),
              students.require(row.get("student_id", UUID.class)).name());
        });
  }

  @Override
  public List<ConsultantPerformance> consultantPerformance(UUID schoolId, String from, String to) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var start = businessDate(from);
    var end = businessDate(to);
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    var scope = actors.requireResourceScope("ENROLLMENT");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          requireReadable(verified, schoolId);
          return sql.fetch(
                  "select e.consultant_id,coalesce(emp.name,'未指定顾问') as consultant_name,"
                      + "count(*) as enrollments,"
                      + "coalesce(sum(e.price + e.service_fee),0) as amount,"
                      + "coalesce(sum(e.hours),0) as hours"
                      + " from enrollment.enrollment e"
                      + " left join organization.employee emp"
                      + " on emp.tenant_id=e.tenant_id and emp.id=e.consultant_id"
                      + " where e.school_id=? and e.created_at::date between ? and ?"
                      + " group by e.consultant_id,emp.name order by amount desc limit 200",
                  schoolId,
                  start,
                  end)
              .map(
                  row ->
                      new ConsultantPerformance(
                          row.get("consultant_id", UUID.class),
                          row.get("consultant_name", String.class),
                          row.get("enrollments", Integer.class),
                          money(row.get("amount", BigDecimal.class)),
                          hours(row.get("hours", BigDecimal.class))));
        });
  }

  @Override
  public List<CampusOption> campuses(UUID schoolId) {
    var scope = actors.requireResourceScope("ENROLLMENT");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () ->
            sql.fetch(
                    "select id,name from organization.unit"
                        + " where tenant_id=? and school_id=? and kind='CAMPUS' order by name limit 200",
                    scope.tenantId(),
                    schoolId)
                .map(r -> new CampusOption(r.get("id", UUID.class), r.get("name", String.class))));
  }

  @Override
  public List<ConsultantOption> consultants(UUID schoolId) {
    var scope = actors.requireResourceScope("ENROLLMENT");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () ->
            sql.fetch(
                    "select id,name from organization.employee"
                        + " where tenant_id=? and school_id=? and active order by name limit 500",
                    scope.tenantId(),
                    schoolId)
                .map(
                    r ->
                        new ConsultantOption(
                            r.get("id", UUID.class), r.get("name", String.class))));
  }

  @Override
  public String exportCsv(UUID schoolId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("ENROLLMENT");
      if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
        throw new AccessDeniedException("无该学校的报名读取权限");
      return tx.execute(
          scope.tenantId(),
          () -> {
            if (!actors
                    .requireResourceScopeInTransaction("ENROLLMENT")
                    .readableSchoolIds()
                    .contains(schoolId)
                || !actors
                    .requireActionInTransaction("ENROLLMENT_EXPORT")
                    .schools()
                    .contains(schoolId)) throw new AccessDeniedException("无本校导出权限");

            var rows =
                sql.fetch(
                    "select e.id,e.enrollment_no,e.product_name,e.curriculum_name,e.price,e.hours,"
                        + "coalesce((select sum(c.amount) from enrollment.charge c"
                        + " where c.enrollment_id=e.id),0) as net_amount,"
                        + "e.status,e.created_at,s.student_no,s.name as student_name"
                        + " from enrollment.enrollment e"
                        + " join archive.student s on s.id=e.student_id and s.tenant_id=e.tenant_id"
                        + " where e.school_id=? order by e.created_at desc limit 5001",
                    schoolId);
            org.teraschool.platform.api.CsvExport.requireComplete(rows.size());
            var csv = new StringBuilder();
            csv.append("报名号,学员号,学员姓名,产品,课程,价格,课时,净应收,状态,报名时间").append(NEWLINE);
            for (var row : rows) {
              csv.append(cell(row.get("enrollment_no", String.class)))
                  .append(',')
                  .append(cell(row.get("student_no", String.class)))
                  .append(',')
                  .append(cell(row.get("student_name", String.class)))
                  .append(',')
                  .append(cell(row.get("product_name", String.class)))
                  .append(',')
                  .append(cell(row.get("curriculum_name", String.class)))
                  .append(',')
                  .append(cell(money(row.get("price", BigDecimal.class))))
                  .append(',')
                  .append(cell(hours(row.get("hours", BigDecimal.class))))
                  .append(',')
                  .append(cell(money(row.get("net_amount", BigDecimal.class))))
                  .append(',')
                  .append(cell(row.get("status", String.class)))
                  .append(',')
                  .append(
                      cell(
                          row.get("created_at", java.time.OffsetDateTime.class) == null
                              ? null
                              : row.get("created_at", java.time.OffsetDateTime.class)
                                  .toInstant()
                                  .toString()))
                  .append(NEWLINE);
            }
            audit(scope, "ENROLLMENTS_EXPORTED", schoolId, schoolId, "rows=" + rows.size());
            return csv.toString();
          });
    }
  }

  private static final char NEWLINE = (char) 10;

  private String cell(String value) {
    return org.teraschool.platform.api.CsvExport.cell(value);
  }

  // ---------------------------------------------------------------- 内部

  private boolean hasAction(String action) {
    try {
      return !actors.requireAction(action).schools().isEmpty();
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private void requireSellable(PriceSnapshot snapshot, LocalDate on, UUID campusId) {
    if (!"PUBLISHED".equals(snapshot.status()))
      throw new EnrollmentConflict("PRICE_VERSION_NOT_SELLABLE");
    var from = LocalDate.parse(snapshot.effectiveFrom());
    if (on.isBefore(from)) throw new EnrollmentConflict("PRICE_VERSION_NOT_SELLABLE");
    if (snapshot.effectiveTo() != null && on.isAfter(LocalDate.parse(snapshot.effectiveTo())))
      throw new EnrollmentConflict("PRICE_VERSION_NOT_SELLABLE");
    if (campusId != null) {
      var scoped =
          sql.fetchOne(
              "select 1 from product.product_campus where product_id=? limit 1",
              snapshot.productId());
      if (scoped != null
          && sql.fetchOne(
                  "select 1 from product.product_campus where product_id=? and campus_id=?",
                  snapshot.productId(),
                  campusId)
              == null) throw new EnrollmentConflict("PRODUCT_NOT_SELLABLE_AT_CAMPUS");
    }
  }

  private void requireReadable(ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的报名读取权限");
  }

  private Record requireEnrollment(ResourceScope scope, UUID id) {
    var row = requireEnrollmentByTenant(id);
    if (!scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("报名不存在或不可访问");
    return row;
  }

  private Record requireEnrollmentByTenant(UUID id) {
    var row =
        sql.fetchOne(
            "select e.id,e.enrollment_no,e.school_id,e.student_id,e.product_id,e.price_version_id,e.curriculum_name,"
                + "e.product_name,e.price,e.hours,e.service_fee,e.settlement_mode,e.status,e.version,"
                + "e.created_at,e.valid_until,e.campus_id,e.consultant_id,e.one_on_one,"
                + "u.name as campus_name,emp.name as consultant_name,"
                + "(select coalesce(sum(c.amount),0) from enrollment.charge c where c.enrollment_id=e.id)"
                + " as net_amount from enrollment.enrollment e"
                + " left join organization.unit u on u.tenant_id=e.tenant_id and u.id=e.campus_id"
                + " left join organization.employee emp"
                + " on emp.tenant_id=e.tenant_id and emp.id=e.consultant_id"
                + " where e.id=?",
            id);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    return row;
  }

  /** 报名累计优惠：减免记录加上原售价纠错调整过的优惠差额（冲减退课时不在内）。 */
  private BigDecimal discountAmount(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select (select coalesce(sum(amount-coalesce(service_share,0)),0) from enrollment.discount where enrollment_id=?)"
                    + " + (select coalesce(sum(corrected_discount-previous_discount),0)"
                    + " from enrollment.price_correction where enrollment_id=?) as total",
                enrollmentId,
                enrollmentId)
            .get("total", java.math.BigDecimal.class);
    return value == null ? java.math.BigDecimal.ZERO : value;
  }

  private BigDecimal netAmount(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from enrollment.charge where enrollment_id=?",
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private EnrollmentView view(Record row, String studentName) {
    return new EnrollmentView(
        row.get("id", UUID.class),
        row.get("enrollment_no", String.class),
        row.get("school_id", UUID.class),
        row.get("student_id", UUID.class),
        studentName,
        row.get("product_id", UUID.class),
        row.get("price_version_id", UUID.class),
        row.get("curriculum_name", String.class),
        row.get("product_name", String.class),
        money(row.get("price", BigDecimal.class)),
        money(row.get("hours", BigDecimal.class)),
        money(row.get("service_fee", BigDecimal.class)),
        row.get("settlement_mode", Integer.class),
        row.get("status", String.class),
        money(row.get("net_amount", BigDecimal.class)),
        row.get("version", Long.class),
        row.get("created_at", java.time.OffsetDateTime.class) == null
            ? null
            : row.get("created_at", java.time.OffsetDateTime.class).toInstant().toString(),
        row.get("valid_until", LocalDate.class) == null
            ? null
            : row.get("valid_until", LocalDate.class).toString(),
        courseViews(row.get("id", UUID.class)),
        row.get("campus_id", UUID.class),
        row.get("campus_name", String.class),
        row.get("consultant_id", UUID.class),
        row.get("consultant_name", String.class),
        Boolean.TRUE.equals(row.get("one_on_one", Boolean.class)));
  }

  private List<CourseView> courseViews(UUID enrollmentId) {
    return sql.fetch(
            "select c.curriculum_id,cur.name,c.hours,c.amount,c.cancelled_hours,c.cancelled_amount"
                + " from enrollment.enrollment_course c"
                + " join product.curriculum cur on cur.id=c.curriculum_id"
                + " where c.enrollment_id=? order by c.created_at,c.id",
            enrollmentId)
        .map(
            row ->
                new CourseView(
                    row.get("curriculum_id", UUID.class),
                    row.get("name", String.class),
                    money(row.get("hours", BigDecimal.class)),
                    money(row.get("amount", BigDecimal.class)),
                    money(row.get("cancelled_hours", BigDecimal.class)),
                    money(row.get("cancelled_amount", BigDecimal.class))));
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private LocalDate businessDate(String value) {
    if (value == null || value.isBlank()) return LocalDate.now();
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("报名日期须为 YYYY-MM-DD");
    }
  }

  private UUID previousRequest(ResourceScope scope, UUID requestId, String fingerprint) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint from enrollment.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            scope.tenantId(),
            scope.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class)))
      throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private UUID previousRequest(Actor actor, UUID requestId, String fingerprint) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint from enrollment.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class)))
      throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private UUID previousRequest(Actor actor, UUID requestId, String fingerprint, String kind) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint,kind from enrollment.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class))
        || !kind.equals(row.get("kind", String.class)))
      throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      ResourceScope scope, UUID requestId, UUID resource, String fingerprint) {
    sql.execute(
        "insert into enrollment.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,'ENROLLMENT',?,?)",
        scope.tenantId(),
        scope.accountId(),
        requestId,
        resource,
        fingerprint);
  }

  private void rememberRequest(Actor actor, UUID requestId, UUID resource, String fingerprint) {
    sql.execute(
        "insert into enrollment.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,'DISCOUNT',?,?)",
        actor.tenantId(),
        actor.accountId(),
        requestId,
        resource,
        fingerprint);
  }

  private void rememberRequest(
      Actor actor, UUID requestId, String kind, UUID resource, String fingerprint) {
    sql.execute(
        "insert into enrollment.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        requestId,
        kind,
        resource,
        fingerprint);
  }

  /**
   * 跨校区报名开关：目标校区与学员所属校区不同且学校（含角色覆盖）关闭该开关时拒绝。
   *
   * <p>学员未归属校区时不受限制，避免历史无校区档案无法报名。
   */
  private void requireCrossCampusAllowed(
      UUID tenantId, UUID accountId, UUID schoolId, UUID studentCampusId, UUID targetCampusId) {
    if (targetCampusId == null || studentCampusId == null || studentCampusId.equals(targetCampusId))
      return;
    if (!displayOptions.effective(tenantId, accountId, schoolId).choice().crossCampusEnrollment())
      throw new EnrollmentConflict("CROSS_CAMPUS_ENROLLMENT_DISABLED");
  }

  private String fingerprint(String... parts) {
    var text = String.join("\u001f", parts);
    try {
      var digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      var hex = new StringBuilder(digest.length * 2);
      for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value));
      return hex.toString();
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("无法计算请求摘要", unavailable);
    }
  }

  private void audit(
      ResourceScope scope, String action, UUID resource, UUID school, String fields) {
    audit(scope.reader(), action, resource, school, fields);
  }

  private void audit(Actor actor, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.enrollment_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        fields,
        RequestTrace.id());
  }

  /** 供 SQL 层复用的唯一约束判断（当前仅用于明确记录，不吞掉其他错误）。 */
  private boolean uniqueViolation(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    return false;
  }

  public void reverseHours(UUID id, UUID original) {
    var actor = actors.requireActionInTransaction("HOURS_REVERSAL_EXECUTE");
    var row = requireEnrollmentForUpdate(id);
    if (!actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("无冲正权限");
    if (!"ACTIVE".equals(row.get("status"))) throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
    var r =
        sql.fetchOne(
            "select * from enrollment.hours_cancellation where id=? and enrollment_id=? and reversal_of is null and not transfer_out",
            original,
            id);
    if (r == null) throw new EnrollmentConflict("CANCELLATION_NOT_FOUND");
    var hours = r.get("hours", BigDecimal.class);
    var amount = r.get("amount", BigDecimal.class);
    var course = r.get("curriculum_id", UUID.class);
    if (course != null
        && sql.execute(
                "update enrollment.enrollment_course set cancelled_hours=cancelled_hours-?,cancelled_amount=cancelled_amount-?,version=version+1 where enrollment_id=? and curriculum_id=? and cancelled_hours>=? and cancelled_amount>=?",
                hours,
                amount,
                id,
                course,
                hours,
                amount)
            != 1) throw new EnrollmentConflict("CANCELLATION_CHANGED");
    if (sql.execute(
            "insert into enrollment.hours_cancellation(tenant_id,enrollment_id,hours,amount,reason,curriculum_id,requested_by,reversal_of,applied_at) select tenant_id,enrollment_id,-hours,-amount,'退课整笔冲正',curriculum_id,?,id,applied_at from enrollment.hours_cancellation where id=? on conflict do nothing",
            actor.accountId(),
            original)
        != 1) throw new EnrollmentConflict("CANCELLATION_REVERSED");
    sql.execute(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason) values (?,?,'ADJUSTMENT',?,'退课整笔冲正')",
        actor.tenantId(),
        id,
        amount);
  }

  public BigDecimal remainingServiceFee(UUID id) {
    var e = require(id);
    return e.serviceFee()
        .subtract(e.serviceFeeRefunded())
        .subtract(serviceFeeReduced(id))
        .subtract(serviceFeeConsumed(id))
        .max(BigDecimal.ZERO);
  }

  public Discounts discounts(UUID id) {
    var r =
        sql.fetchOne(
            "select coalesce(sum(amount) filter(where action='ENROLLMENT_DISCOUNT'),0) manual,coalesce(sum(amount) filter(where action='PROMOTION'),0) standard,coalesce(sum(amount-coalesce(service_share,0)) filter(where action='PROMOTION'),0) tuition_promotion,coalesce(sum(amount) filter(where action not in ('PROMOTION','ENROLLMENT_DISCOUNT')),0)+(select abs(coalesce(sum(corrected_discount-previous_discount),0)) from enrollment.price_correction where enrollment_id=?) special from enrollment.discount where enrollment_id=?",
            id,
            id);
    return new Discounts(
        r.get("manual", BigDecimal.class),
        r.get("standard", BigDecimal.class),
        r.get("special", BigDecimal.class),
        r.get("tuition_promotion", BigDecimal.class));
  }

  public UUID couponCampaign(UUID school, String code) {
    var r =
        sql.fetchOne(
            "select campaign_id from enrollment.promotion_coupon where school_id=? and code=? and status='ISSUED'",
            school,
            code);
    return r == null ? null : r.get(0, UUID.class);
  }

  @Override
  public Integer promotionVersion(UUID school, UUID promotion) {
    var r =
        sql.fetchOne(
            "select version from enrollment.promotion_campaign where school_id=? and id=? and status='ACTIVE' and reviewed_by is not null",
            school,
            promotion);
    return r == null ? null : r.get(0, Integer.class);
  }

  @Override
  public FeePolicy feePolicy(UUID enrollment, UUID item) {
    for (var r : feeItems(enrollment))
      if (item.equals(r.get("id")))
        return new FeePolicy(
            r.get("policy_version", UUID.class),
            r.get("refund_policy", String.class),
            r.get("amount", BigDecimal.class),
            r.get("refunded", BigDecimal.class),
            r.get("consumed_amount", BigDecimal.class),
            r.get("consumed", Boolean.class),
            serviceFeeReduced(enrollment));
    return null;
  }

  @Override
  public List<UUID> feeItemIds(UUID id) {
    return feeItems(id).stream().map(r -> r.get("id", UUID.class)).toList();
  }
}
