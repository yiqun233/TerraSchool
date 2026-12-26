package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.ClassWithdrawals;
import org.teraschool.enrollment.api.CustomQuotes;
import org.teraschool.enrollment.api.DeferralRequests;
import org.teraschool.enrollment.api.DiscountApproval;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.EnrollmentCorrections;
import org.teraschool.enrollment.api.EnrollmentPaymentEvidence;
import org.teraschool.enrollment.api.SuspensionRequests;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 报名变更：报名更正、退班、延期与自选课一次性报价。
 *
 * <p>四类动作都把「请求身份 + 内容指纹」写进 enrollment.creation_request，重放同一 requestId 返回原结果； 内容不同返回 {@code
 * IDEMPOTENCY_MISMATCH}。金额与优惠一律不在本服务内修改：报名更正只改白名单字段，退班只结束在班关系并给出建议退费， 延期只顺延有效期，自选课报价金额由服务端按 课时 × 单价
 * 计算。
 */
@Service
class EnrollmentChangeService
    implements EnrollmentCorrections,
        ClassWithdrawals,
        DeferralRequests,
        CustomQuotes,
        SuspensionRequests {
  private static final String CORRECT = "ENROLLMENT_CORRECT";
  private static final String WITHDRAW = "ENROLLMENT_WITHDRAW";
  private static final String DEFER = "ENROLLMENT_DEFER";
  private static final String SUSPEND = "ENROLLMENT_SUSPEND";
  private static final String CUSTOM_QUOTE = "ENROLLMENT_CUSTOM_QUOTE";

  /** 同一报名的延期应用次数上限；超过后要求重新评估有效期而不是无限顺延。 */
  private static final int DEFERRAL_LIMIT = 3;

  private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999.99");
  private static final BigDecimal MAX_HOURS = new BigDecimal("2000");
  private static final java.util.regex.Pattern MONEY =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final java.util.regex.Pattern HOURS =
      java.util.regex.Pattern.compile("\\d{1,4}(\\.\\d{1,2})?");
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final StudentAccess students;
  private final EnrollmentPaymentEvidence payments;
  private final DiscountApproval approvals;

  EnrollmentChangeService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      StudentAccess students,
      EnrollmentPaymentEvidence payments,
      DiscountApproval approvals) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.students = students;
    this.payments = payments;
    this.approvals = approvals;
  }

  // ---------------------------------------------------------------- 报名更正

  @Override
  public CorrectionView correct(UUID enrollmentId, CorrectEnrollment command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名与请求身份");
    if (command.expectedVersion() == null) throw new IllegalArgumentException("需要报名版本");
    var reason = text(command.reason(), 200, "更正原因");
    if (reason == null) throw new IllegalArgumentException("需要更正原因");
    var enrolledOn =
        command.enrolledOn() == null || command.enrolledOn().isBlank()
            ? null
            : businessDate(command.enrolledOn());
    var remark = command.remark() == null ? null : text(command.remark(), 500, "报名备注");
    var courseHours = command.courseHours();
    if (courseHours != null) {
      if (courseHours.isEmpty()) throw new IllegalArgumentException("课程课时更正不能为空");
      var seen = new java.util.HashSet<UUID>();
      for (var line : courseHours) {
        if (line == null || line.curriculumId() == null)
          throw new IllegalArgumentException("课程课时更正需要课程");
        if (!seen.add(line.curriculumId())) throw new IllegalArgumentException("同一课程不能重复更正课时");
        hoursValue(line.hours());
      }
    }
    if (enrolledOn == null
        && command.consultantId() == null
        && command.campusId() == null
        && remark == null
        && courseHours == null) throw new IllegalArgumentException("没有需要更正的字段");
    var actor = actors.requireAction(CORRECT);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(CORRECT);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名更正权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var status = enrollment.get("status", String.class);
            // 幂等优先于状态与版本：同一 requestId 的原始结果必须能在版本前进后照旧重放。
            var digest =
                fingerprint(
                    "ENROLLMENT_CORRECTION",
                    enrollmentId.toString(),
                    command.expectedVersion().toString(),
                    reason,
                    enrolledOn == null ? "" : enrolledOn.toString(),
                    command.consultantId() == null ? "" : command.consultantId().toString(),
                    command.campusId() == null ? "" : command.campusId().toString(),
                    remark == null ? "" : remark,
                    courseHours == null ? "" : courseHoursJson(courseHours));
            var prior =
                previousRequest(verified, command.requestId(), "ENROLLMENT_CORRECTION", digest);
            if (prior != null) return view(prior);
            if (!"ACTIVE".equals(status) && !"PENDING_AUDIT".equals(status))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            var version = enrollment.get("version", Long.class);
            if (version != command.expectedVersion())
              throw new EnrollmentConflict("VERSION_CONFLICT");
            var campusId = command.campusId();
            if (campusId != null) schools.requireCampus(schoolId, campusId);
            var consultantId = command.consultantId();
            if (consultantId != null
                && sql.fetchOne(
                        "select id from organization.employee"
                            + " where tenant_id=? and id=? and school_id=? and active",
                        actor.tenantId(),
                        consultantId,
                        schoolId)
                    == null) throw new IllegalArgumentException("课程顾问不属于该校或已停用");
            var facts = hasFacts(enrollmentId);
            if (facts && (enrolledOn != null || courseHours != null))
              throw new EnrollmentConflict("ENROLLMENT_HAS_FACTS");
            var changes = new LinkedHashMap<String, Object>();
            var previousOn = enrollment.get("enrolled_on", LocalDate.class);
            if (enrolledOn != null && !enrolledOn.equals(previousOn))
              changes.put("enrolledOn", change(previousOn, enrolledOn));
            var previousConsultant = enrollment.get("consultant_id", UUID.class);
            if (consultantId != null && !consultantId.equals(previousConsultant))
              changes.put("consultantId", change(previousConsultant, consultantId));
            var previousCampus = enrollment.get("campus_id", UUID.class);
            if (campusId != null && !campusId.equals(previousCampus))
              changes.put("campusId", change(previousCampus, campusId));
            var previousRemark = enrollment.get("remark", String.class);
            if (remark != null && !remark.equals(previousRemark))
              changes.put("remark", change(previousRemark, remark));
            if (courseHours != null) {
              var updates = new ArrayList<Map<String, Object>>();
              for (var line : courseHours) {
                var course =
                    sql.fetchOne(
                        "select id,hours,cancelled_hours from enrollment.enrollment_course"
                            + " where tenant_id=? and enrollment_id=? and curriculum_id=? for update",
                        actor.tenantId(),
                        enrollmentId,
                        line.curriculumId());
                if (course == null) throw new EnrollmentConflict("ENROLLMENT_COURSE_NOT_FOUND");
                var newHours = hoursValue(line.hours());
                var previousHours = course.get("hours", BigDecimal.class);
                sql.execute(
                    "update enrollment.enrollment_course set hours=?,version=version+1 where id=?",
                    newHours,
                    course.get("id", UUID.class));
                var item = new LinkedHashMap<String, Object>();
                item.put("curriculumId", line.curriculumId().toString());
                item.put("from", previousHours.toPlainString());
                item.put("to", newHours.toPlainString());
                updates.add(item);
              }
              changes.put("courseHours", updates);
            }
            if (changes.isEmpty()) throw new EnrollmentConflict("ENROLLMENT_NO_CHANGE");
            var newOn = enrolledOn == null ? previousOn : enrolledOn;
            var newConsultant = consultantId == null ? previousConsultant : consultantId;
            var newCampus = campusId == null ? previousCampus : campusId;
            var newRemark = remark == null ? previousRemark : remark;
            var newHours = enrollment.get("hours", BigDecimal.class);
            if (courseHours != null) newHours = totalHours(actor.tenantId(), enrollmentId);
            int updated =
                sql.execute(
                    "update enrollment.enrollment set enrolled_on=?,consultant_id=?,campus_id=?,remark=?,"
                        + "hours=?,version=version+1 where id=? and version=?",
                    newOn,
                    newConsultant,
                    newCampus,
                    newRemark,
                    newHours,
                    enrollmentId,
                    command.expectedVersion());
            if (updated != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.enrollment_change"
                    + "(id,tenant_id,school_id,enrollment_id,actor_id,request_id,fingerprint,"
                    + "previous_version,reason,changes) values (?,?,?,?,?,?,?,?,?,?::jsonb)",
                id,
                actor.tenantId(),
                schoolId,
                enrollmentId,
                actor.accountId(),
                command.requestId().toString(),
                digest,
                command.expectedVersion(),
                reason,
                json(changes));
            rememberRequest(verified, command.requestId(), "ENROLLMENT_CORRECTION", id, digest);
            audit(
                actor,
                "ENROLLMENT_CORRECTED",
                id,
                schoolId,
                truncate("fields=" + String.join(",", changes.keySet()), 400));
            return view(id);
          });
    }
  }

  @Override
  public List<CorrectionView> corrections(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, enrollmentId);
          return sql.fetch(
                  "select id,enrollment_id,previous_version,reason,changes::text as changes,actor_id,"
                      + "created_at from enrollment.enrollment_change where enrollment_id=?"
                      + " order by created_at desc",
                  enrollmentId)
              .map(this::correctionView);
        });
  }

  private CorrectionView view(UUID id) {
    var row =
        sql.fetchOne(
            "select id,enrollment_id,previous_version,reason,changes::text as changes,actor_id,"
                + "created_at from enrollment.enrollment_change where id=?",
            id);
    if (row == null) throw new IllegalArgumentException("报名更正记录不存在");
    return correctionView(row);
  }

  private CorrectionView correctionView(Record row) {
    return new CorrectionView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("previous_version", Long.class),
        row.get("previous_version", Long.class) + 1,
        row.get("reason", String.class),
        row.get("changes", String.class),
        row.get("actor_id", UUID.class),
        timestamp(row.get("created_at", OffsetDateTime.class)));
  }

  // ---------------------------------------------------------------- 退班

  @Override
  public WithdrawalView request(UUID enrollmentId, RequestWithdrawal command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名与请求身份");
    if (command.classId() == null) throw new IllegalArgumentException("需要退出的班级");
    var reason = text(command.reason(), 200, "退班原因");
    if (reason == null) throw new IllegalArgumentException("需要退班原因");
    var effectiveOn =
        command.effectiveOn() == null || command.effectiveOn().isBlank()
            ? LocalDate.now(BUSINESS_ZONE)
            : businessDate(command.effectiveOn());
    var approvalId = command.approvalId();
    var actor = actors.requireAction(WITHDRAW);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(WITHDRAW);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的退班权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            var klass =
                sql.fetchOne(
                    "select id,name,status from teaching.class where tenant_id=? and id=? and school_id=?",
                    actor.tenantId(),
                    command.classId(),
                    schoolId);
            if (klass == null) throw new EnrollmentConflict("CLASS_NOT_FOUND");
            var membership =
                sql.fetchOne(
                    "select 1 from teaching.enrollment_class"
                        + " where enrollment_id=? and class_id=? and active",
                    enrollmentId,
                    command.classId());
            if (membership == null) throw new EnrollmentConflict("CLASS_MEMBERSHIP_NOT_ACTIVE");
            var digest =
                fingerprint(
                    "CLASS_WITHDRAWAL",
                    enrollmentId.toString(),
                    command.classId().toString(),
                    reason,
                    effectiveOn.toString(),
                    approvalId == null ? "" : approvalId.toString());
            var prior = previousRequest(verified, command.requestId(), "CLASS_WITHDRAWAL", digest);
            if (prior != null) return withdrawalView(prior);
            var open =
                sql.fetchOne(
                    "select id from enrollment.class_withdrawal"
                        + " where enrollment_id=? and class_id=? and status in ('PENDING','APPROVED')",
                    enrollmentId,
                    command.classId());
            if (open != null) throw new EnrollmentConflict("WITHDRAWAL_ALREADY_OPEN");
            // 建议退费按既有退课时单价口径预览，不落账、不退款；真正退款仍走既有退费申请链。
            var remaining = remainingHours(enrollmentId);
            var suggested = suggestedRefund(enrollment, remaining);
            var status = "PENDING";
            if (approvalId != null) {
              approvals.consumeWithdrawal(schoolId, enrollmentId, approvalId);
              status = "APPROVED";
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.class_withdrawal"
                    + "(id,tenant_id,school_id,enrollment_id,class_id,request_id,fingerprint,reason,"
                    + "effective_on,status,approval_id,remaining_hours,suggested_refund,requested_by)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                schoolId,
                enrollmentId,
                command.classId(),
                command.requestId().toString(),
                digest,
                reason,
                effectiveOn,
                status,
                approvalId,
                remaining,
                suggested,
                actor.accountId());
            if (approvalId != null)
              audit(actor, "WITHDRAWAL_APPROVED", id, schoolId, "approval=" + approvalId);
            rememberRequest(verified, command.requestId(), "CLASS_WITHDRAWAL", id, digest);
            audit(
                actor,
                "WITHDRAWAL_REQUESTED",
                id,
                schoolId,
                truncate(
                    "class="
                        + command.classId()
                        + ",effectiveOn="
                        + effectiveOn
                        + ",remainingHours="
                        + remaining.toPlainString()
                        + ",suggestedRefund="
                        + suggested.toPlainString(),
                    400));
            return withdrawalView(id);
          });
    }
  }

  @Override
  public WithdrawalView execute(UUID withdrawalId, ExecuteWithdrawal command) {
    if (withdrawalId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要退班申请与请求身份");
    var actor = actors.requireAction(WITHDRAW);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(WITHDRAW);
            var row = requireWithdrawalForUpdate(withdrawalId);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的退班执行权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var digest = fingerprint("CLASS_WITHDRAWAL_EXECUTE", withdrawalId.toString());
            var prior =
                previousRequest(verified, command.requestId(), "CLASS_WITHDRAWAL_EXECUTE", digest);
            if (prior != null) return withdrawalView(prior);
            var status = row.get("status", String.class);
            if (!"PENDING".equals(status) && !"APPROVED".equals(status))
              throw new EnrollmentConflict("WITHDRAWAL_NOT_PENDING");
            var enrollmentId = row.get("enrollment_id", UUID.class);
            var classId = row.get("class_id", UUID.class);
            // 有资金事实时必须先取得 ENROLLMENT_WITHDRAWAL 审批，申请时已消费审批即进入 APPROVED。
            var paid =
                payments.allocated(enrollmentId).add(payments.unallocatedDeposit(enrollmentId));
            if (paid.signum() > 0 && !"APPROVED".equals(status))
              throw new EnrollmentConflict("ENROLLMENT_WITHDRAWAL_APPROVAL_REQUIRED");
            var effectiveOn = row.get("effective_on", LocalDate.class);
            int ended =
                sql.execute(
                    "update teaching.enrollment_class set active=false,left_on=?,left_kind='WITHDRAWN',"
                        + "left_reason=? where enrollment_id=? and class_id=? and active",
                    effectiveOn,
                    row.get("reason", String.class),
                    enrollmentId,
                    classId);
            if (ended != 1) throw new EnrollmentConflict("CLASS_MEMBERSHIP_NOT_ACTIVE");
            sql.execute(
                "update enrollment.class_withdrawal set status='EXECUTED',executed_by=?,"
                    + "executed_at=CURRENT_TIMESTAMP,version=version+1 where id=?",
                actor.accountId(),
                withdrawalId);
            rememberRequest(
                verified, command.requestId(), "CLASS_WITHDRAWAL_EXECUTE", withdrawalId, digest);
            audit(
                actor,
                "WITHDRAWAL_EXECUTED",
                withdrawalId,
                schoolId,
                truncate(
                    "class=" + classId + ",leftOn=" + effectiveOn + ",enrollment=" + enrollmentId,
                    400));
            return withdrawalView(withdrawalId);
          });
    }
  }

  @Override
  public List<WithdrawalView> withdrawals(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, enrollmentId);
          return sql.fetch(
                  WITHDRAWAL_SELECT + " where w.enrollment_id=? order by w.created_at desc",
                  enrollmentId)
              .map(this::withdrawalRow);
        });
  }

  private static final String WITHDRAWAL_SELECT =
      "select w.*,c.name as class_name from enrollment.class_withdrawal w"
          + " left join teaching.class c on c.tenant_id=w.tenant_id and c.id=w.class_id";

  private WithdrawalView withdrawalView(UUID id) {
    var row = sql.fetchOne(WITHDRAWAL_SELECT + " where w.id=?", id);
    if (row == null) throw new IllegalArgumentException("退班申请不存在");
    return withdrawalRow(row);
  }

  private WithdrawalView withdrawalRow(Record row) {
    return new WithdrawalView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("class_name", String.class),
        row.get("reason", String.class),
        row.get("effective_on", LocalDate.class).toString(),
        row.get("status", String.class),
        row.get("approval_id", UUID.class),
        row.get("remaining_hours", BigDecimal.class).toPlainString(),
        money(row.get("suggested_refund", BigDecimal.class)),
        row.get("requested_by", UUID.class),
        row.get("executed_by", UUID.class),
        timestamp(row.get("created_at", OffsetDateTime.class)),
        timestamp(row.get("executed_at", OffsetDateTime.class)));
  }

  private Record requireWithdrawalForUpdate(UUID id) {
    var row = sql.fetchOne("select * from enrollment.class_withdrawal where id=? for update", id);
    if (row == null) throw new AccessDeniedException("退班申请不存在或不可访问");
    return row;
  }

  // ---------------------------------------------------------------- 延期

  @Override
  public DeferralView request(UUID enrollmentId, RequestDeferral command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名与请求身份");
    var requestedUntil = date(command.requestedUntil(), "顺延后的有效期");
    var reason = text(command.reason(), 200, "延期原因");
    if (reason == null) throw new IllegalArgumentException("需要延期原因");
    var actor = actors.requireAction(DEFER);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(DEFER);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名延期权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            var currentUntil = enrollment.get("valid_until", LocalDate.class);
            if (currentUntil == null)
              throw new EnrollmentConflict("ENROLLMENT_TERM_NOT_CONFIGURED");
            if (!requestedUntil.isAfter(currentUntil))
              throw new EnrollmentConflict("DEFERRAL_DATE_MUST_EXTEND_TERM");
            if (appliedDeferrals(enrollmentId) >= DEFERRAL_LIMIT)
              throw new EnrollmentConflict("DEFERRAL_LIMIT_EXCEEDED");
            var digest =
                fingerprint(
                    "DEFERRAL_REQUEST",
                    enrollmentId.toString(),
                    currentUntil.toString(),
                    requestedUntil.toString(),
                    reason);
            var prior = previousRequest(verified, command.requestId(), "DEFERRAL_REQUEST", digest);
            if (prior != null) return deferralView(prior);
            var open =
                sql.fetchOne(
                    "select id from enrollment.deferral_request"
                        + " where enrollment_id=? and status in ('PENDING','APPROVED')",
                    enrollmentId);
            if (open != null) throw new EnrollmentConflict("DEFERRAL_ALREADY_OPEN");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.deferral_request"
                    + "(id,tenant_id,school_id,enrollment_id,request_id,fingerprint,reason,"
                    + "current_valid_until,requested_valid_until,requested_by)"
                    + " values (?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                schoolId,
                enrollmentId,
                command.requestId().toString(),
                digest,
                reason,
                currentUntil,
                requestedUntil,
                actor.accountId());
            rememberRequest(verified, command.requestId(), "DEFERRAL_REQUEST", id, digest);
            audit(
                actor,
                "DEFERRAL_REQUESTED",
                id,
                schoolId,
                truncate("until=" + currentUntil + "->" + requestedUntil, 400));
            return deferralView(id);
          });
    }
  }

  @Override
  public DeferralView apply(UUID deferralId, ApplyDeferral command) {
    if (deferralId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要延期申请与请求身份");
    if (command.approvalId() == null) throw new EnrollmentConflict("DEFERRAL_APPROVAL_REQUIRED");
    var actor = actors.requireAction(DEFER);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(DEFER);
            var row = requireDeferralForUpdate(deferralId);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名延期权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var digest =
                fingerprint(
                    "DEFERRAL_APPLY", deferralId.toString(), command.approvalId().toString());
            var prior = previousRequest(verified, command.requestId(), "DEFERRAL_APPLY", digest);
            if (prior != null) return deferralView(prior);
            if (!"PENDING".equals(row.get("status", String.class)))
              throw new EnrollmentConflict("DEFERRAL_NOT_PENDING");
            var enrollmentId = row.get("enrollment_id", UUID.class);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var currentUntil = enrollment.get("valid_until", LocalDate.class);
            if (currentUntil == null)
              throw new EnrollmentConflict("ENROLLMENT_TERM_NOT_CONFIGURED");
            // 申请后有效期被其他动作改过时不允许按旧基准顺延，避免覆盖别人的延期结果。
            if (!currentUntil.equals(row.get("current_valid_until", LocalDate.class)))
              throw new EnrollmentConflict("DEFERRAL_ENROLLMENT_CHANGED");
            var requestedUntil = row.get("requested_valid_until", LocalDate.class);
            if (!requestedUntil.isAfter(currentUntil))
              throw new EnrollmentConflict("DEFERRAL_DATE_MUST_EXTEND_TERM");
            if (approvals.consumeDefer(
                schoolId, enrollmentId, requestedUntil, command.approvalId()))
              throw new EnrollmentConflict("APPROVAL_ALREADY_USED");
            int updatedEnrollment =
                sql.execute(
                    "update enrollment.enrollment set valid_until=?,version=version+1"
                        + " where id=? and version=?",
                    requestedUntil,
                    enrollmentId,
                    enrollment.get("version", Long.class));
            if (updatedEnrollment != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
            sql.execute(
                "update enrollment.deferral_request set status='APPLIED',approval_id=?,"
                    + "applied_by=?,applied_at=CURRENT_TIMESTAMP,version=version+1 where id=?",
                command.approvalId(),
                actor.accountId(),
                deferralId);
            rememberRequest(verified, command.requestId(), "DEFERRAL_APPLY", deferralId, digest);
            audit(
                actor,
                "DEFERRAL_APPLIED",
                deferralId,
                schoolId,
                truncate("until=" + currentUntil + "->" + requestedUntil, 400));
            return deferralView(deferralId);
          });
    }
  }

  @Override
  public List<DeferralView> deferrals(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, enrollmentId);
          return sql.fetch(
                  "select * from enrollment.deferral_request where enrollment_id=?"
                      + " order by created_at desc",
                  enrollmentId)
              .map(this::deferralRow);
        });
  }

  private DeferralView deferralView(UUID id) {
    var row = sql.fetchOne("select * from enrollment.deferral_request where id=?", id);
    if (row == null) throw new IllegalArgumentException("延期申请不存在");
    return deferralRow(row);
  }

  private DeferralView deferralRow(Record row) {
    return new DeferralView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("current_valid_until", LocalDate.class).toString(),
        row.get("requested_valid_until", LocalDate.class).toString(),
        row.get("reason", String.class),
        row.get("status", String.class),
        row.get("approval_id", UUID.class),
        row.get("requested_by", UUID.class),
        row.get("applied_by", UUID.class),
        timestamp(row.get("created_at", OffsetDateTime.class)),
        timestamp(row.get("applied_at", OffsetDateTime.class)));
  }

  private Record requireDeferralForUpdate(UUID id) {
    var row = sql.fetchOne("select * from enrollment.deferral_request where id=? for update", id);
    if (row == null) throw new AccessDeniedException("延期申请不存在或不可访问");
    return row;
  }

  private int appliedDeferrals(UUID enrollmentId) {
    Integer count =
        sql.fetchOne(
                "select count(*) from enrollment.deferral_request"
                    + " where enrollment_id=? and status='APPLIED'",
                enrollmentId)
            .get(0, Integer.class);
    return count == null ? 0 : count;
  }

  // ---------------------------------------------------------------- 停课

  @Override
  public SuspensionView request(UUID enrollmentId, RequestSuspension command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名与请求身份");
    var suspendFrom = date(command.suspendFrom(), "停课开始日");
    var plannedResumeOn = date(command.plannedResumeOn(), "计划复课日");
    if (!plannedResumeOn.isAfter(suspendFrom))
      throw new EnrollmentConflict("SUSPENSION_RESUME_MUST_FOLLOW_START");
    if (plannedResumeOn.toEpochDay() - suspendFrom.toEpochDay() > 365)
      throw new IllegalArgumentException("单次停课不能超过 365 天");
    var reasonKind = suspensionReason(command.reasonKind());
    var reason = text(command.reason(), 200, "停课原因");
    if (reason == null) throw new IllegalArgumentException("需要停课原因");
    var actor = actors.requireAction(SUSPEND);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(SUSPEND);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名停课权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            var currentUntil = enrollment.get("valid_until", LocalDate.class);
            if (currentUntil == null)
              throw new EnrollmentConflict("ENROLLMENT_TERM_NOT_CONFIGURED");
            var digest =
                fingerprint(
                    "SUSPENSION_REQUEST",
                    enrollmentId.toString(),
                    suspendFrom.toString(),
                    plannedResumeOn.toString(),
                    reasonKind,
                    reason,
                    currentUntil.toString());
            var prior =
                previousRequest(verified, command.requestId(), "SUSPENSION_REQUEST", digest);
            if (prior != null) return suspensionView(prior);
            var open =
                sql.fetchOne(
                    "select id,status from enrollment.enrollment_suspension"
                        + " where enrollment_id=? and status in ('PENDING','ACTIVE') for update",
                    enrollmentId);
            if (open != null) {
              if ("ACTIVE".equals(open.get("status", String.class)))
                throw new EnrollmentConflict("SUSPENSION_ALREADY_ACTIVE");
              throw new EnrollmentConflict("SUSPENSION_ALREADY_OPEN");
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.enrollment_suspension"
                    + "(id,tenant_id,school_id,enrollment_id,request_id,fingerprint,reason_kind,reason,"
                    + "suspend_from,planned_resume_on,status,valid_until_before,extension_days,requested_by)"
                    + " values (?,?,?,?,?,?,?,?,?,?,'PENDING',?,?,?)",
                id,
                actor.tenantId(),
                schoolId,
                enrollmentId,
                command.requestId().toString(),
                digest,
                reasonKind,
                reason,
                suspendFrom,
                plannedResumeOn,
                currentUntil,
                (int) (plannedResumeOn.toEpochDay() - suspendFrom.toEpochDay()),
                actor.accountId());
            rememberRequest(verified, command.requestId(), "SUSPENSION_REQUEST", id, digest);
            audit(
                actor,
                "SUSPENSION_REQUESTED",
                id,
                schoolId,
                truncate(
                    "window=" + suspendFrom + "~" + plannedResumeOn + ";reason=" + reasonKind,
                    400));
            return suspensionView(id);
          });
    }
  }

  @Override
  public SuspensionView apply(UUID suspensionId, ApplySuspension command) {
    if (suspensionId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要停课登记与请求身份");
    if (command.approvalId() == null) throw new EnrollmentConflict("SUSPENSION_APPROVAL_REQUIRED");
    var actor = actors.requireAction(SUSPEND);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(SUSPEND);
            var row = requireSuspensionForUpdate(suspensionId);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名停课权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var digest =
                fingerprint(
                    "SUSPENSION_APPLY", suspensionId.toString(), command.approvalId().toString());
            var prior = previousRequest(verified, command.requestId(), "SUSPENSION_APPLY", digest);
            if (prior != null) return suspensionView(prior);
            if (!"PENDING".equals(row.get("status", String.class)))
              throw new EnrollmentConflict("SUSPENSION_NOT_PENDING");
            var enrollmentId = row.get("enrollment_id", UUID.class);
            var suspendFrom = row.get("suspend_from", LocalDate.class);
            var plannedResumeOn = row.get("planned_resume_on", LocalDate.class);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var currentUntil = enrollment.get("valid_until", LocalDate.class);
            if (currentUntil == null)
              throw new EnrollmentConflict("ENROLLMENT_TERM_NOT_CONFIGURED");
            // 申请后有效期被其他动作改过时不允许按旧基准顺延，避免覆盖别人的延期结果。
            if (!currentUntil.equals(row.get("valid_until_before", LocalDate.class)))
              throw new EnrollmentConflict("SUSPENSION_ENROLLMENT_CHANGED");
            if (approvals.consumeSuspend(
                schoolId, enrollmentId, suspendFrom, plannedResumeOn, command.approvalId()))
              throw new EnrollmentConflict("APPROVAL_ALREADY_USED");
            var days = (int) (plannedResumeOn.toEpochDay() - suspendFrom.toEpochDay());
            var extendedUntil = currentUntil.plusDays(days);
            int updatedEnrollment =
                sql.execute(
                    "update enrollment.enrollment set valid_until=?,version=version+1"
                        + " where id=? and version=?",
                    extendedUntil,
                    enrollmentId,
                    enrollment.get("version", Long.class));
            if (updatedEnrollment != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
            sql.execute(
                "update enrollment.enrollment_suspension set status='ACTIVE',approval_id=?,"
                    + "valid_until_after=?,applied_by=?,applied_at=CURRENT_TIMESTAMP,"
                    + "version=version+1 where id=?",
                command.approvalId(),
                extendedUntil,
                actor.accountId(),
                suspensionId);
            rememberRequest(
                verified, command.requestId(), "SUSPENSION_APPLY", suspensionId, digest);
            audit(
                actor,
                "SUSPENSION_APPLIED",
                suspensionId,
                schoolId,
                truncate("until=" + currentUntil + "->" + extendedUntil + ";days=" + days, 400));
            return suspensionView(suspensionId);
          });
    }
  }

  @Override
  public SuspensionView resume(UUID suspensionId, ResumeSuspension command) {
    if (suspensionId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要停课登记与请求身份");
    var resumedOn = date(command.resumedOn(), "实际复课日期");
    var actor = actors.requireAction(SUSPEND);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(SUSPEND);
            var row = requireSuspensionForUpdate(suspensionId);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名停课权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var digest =
                fingerprint("SUSPENSION_RESUME", suspensionId.toString(), resumedOn.toString());
            var prior = previousRequest(verified, command.requestId(), "SUSPENSION_RESUME", digest);
            if (prior != null) return suspensionView(prior);
            if (!"ACTIVE".equals(row.get("status", String.class)))
              throw new EnrollmentConflict("SUSPENSION_NOT_ACTIVE");
            var suspendFrom = row.get("suspend_from", LocalDate.class);
            var plannedResumeOn = row.get("planned_resume_on", LocalDate.class);
            if (!resumedOn.isAfter(suspendFrom))
              throw new EnrollmentConflict("SUSPENSION_RESUME_MUST_FOLLOW_START");
            if (resumedOn.isAfter(plannedResumeOn))
              throw new EnrollmentConflict("SUSPENSION_RESUME_AFTER_PLAN");
            var enrollmentId = row.get("enrollment_id", UUID.class);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var before = row.get("valid_until_before", LocalDate.class);
            var plannedDays = (int) (plannedResumeOn.toEpochDay() - suspendFrom.toEpochDay());
            var plannedUntil = before.plusDays(plannedDays);
            if (!plannedUntil.equals(enrollment.get("valid_until", LocalDate.class)))
              throw new EnrollmentConflict("SUSPENSION_ENROLLMENT_CHANGED");
            // 提前复课按实际停课天数收缩顺延，顺延前/后都留在登记行上。
            var actualDays = (int) (resumedOn.toEpochDay() - suspendFrom.toEpochDay());
            var resumedUntil = before.plusDays(actualDays);
            int updatedEnrollment =
                sql.execute(
                    "update enrollment.enrollment set valid_until=?,version=version+1"
                        + " where id=? and version=?",
                    resumedUntil,
                    enrollmentId,
                    enrollment.get("version", Long.class));
            if (updatedEnrollment != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
            sql.execute(
                "update enrollment.enrollment_suspension set status='RESUMED',resumed_on=?,"
                    + "extension_days=?,valid_until_after=?,resumed_by=?,"
                    + "resumed_at=CURRENT_TIMESTAMP,version=version+1 where id=?",
                resumedOn,
                actualDays,
                resumedUntil,
                actor.accountId(),
                suspensionId);
            rememberRequest(
                verified, command.requestId(), "SUSPENSION_RESUME", suspensionId, digest);
            audit(
                actor,
                "SUSPENSION_RESUMED",
                suspensionId,
                schoolId,
                truncate(
                    "resumed=" + resumedOn + ";until=" + plannedUntil + "->" + resumedUntil, 400));
            return suspensionView(suspensionId);
          });
    }
  }

  @Override
  public SuspensionView cancel(UUID suspensionId, CancelSuspension command) {
    if (suspensionId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要停课登记与请求身份");
    var reason = text(command.reason(), 200, "撤销原因");
    if (reason == null) throw new IllegalArgumentException("需要撤销原因");
    var actor = actors.requireAction(SUSPEND);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(SUSPEND);
            var row = requireSuspensionForUpdate(suspensionId);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名停课权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var digest = fingerprint("SUSPENSION_CANCEL", suspensionId.toString(), reason);
            var prior = previousRequest(verified, command.requestId(), "SUSPENSION_CANCEL", digest);
            if (prior != null) return suspensionView(prior);
            if (!"PENDING".equals(row.get("status", String.class)))
              throw new EnrollmentConflict("SUSPENSION_NOT_PENDING");
            sql.execute(
                "update enrollment.enrollment_suspension set status='CANCELED',"
                    + "version=version+1 where id=?",
                suspensionId);
            rememberRequest(
                verified, command.requestId(), "SUSPENSION_CANCEL", suspensionId, digest);
            audit(
                actor,
                "SUSPENSION_CANCELED",
                suspensionId,
                schoolId,
                truncate("reason=" + reason, 400));
            return suspensionView(suspensionId);
          });
    }
  }

  @Override
  public List<SuspensionView> suspensions(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          requireReadable(scope, enrollmentId);
          return sql.fetch(
                  "select * from enrollment.enrollment_suspension where enrollment_id=?"
                      + " order by suspend_from desc,created_at desc",
                  enrollmentId)
              .map(this::suspensionRow);
        });
  }

  private SuspensionView suspensionView(UUID id) {
    var row = sql.fetchOne("select * from enrollment.enrollment_suspension where id=?", id);
    if (row == null) throw new IllegalArgumentException("停课登记不存在");
    return suspensionRow(row);
  }

  private SuspensionView suspensionRow(Record row) {
    return new SuspensionView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("suspend_from", LocalDate.class).toString(),
        row.get("planned_resume_on", LocalDate.class).toString(),
        row.get("resumed_on", LocalDate.class) == null
            ? null
            : row.get("resumed_on", LocalDate.class).toString(),
        row.get("reason_kind", String.class),
        row.get("reason", String.class),
        row.get("status", String.class),
        row.get("approval_id", UUID.class),
        row.get("valid_until_before", LocalDate.class) == null
            ? null
            : row.get("valid_until_before", LocalDate.class).toString(),
        row.get("valid_until_after", LocalDate.class) == null
            ? null
            : row.get("valid_until_after", LocalDate.class).toString(),
        row.get("extension_days", Integer.class),
        row.get("requested_by", UUID.class),
        row.get("applied_by", UUID.class),
        timestamp(row.get("applied_at", OffsetDateTime.class)),
        row.get("resumed_by", UUID.class),
        timestamp(row.get("resumed_at", OffsetDateTime.class)),
        timestamp(row.get("created_at", OffsetDateTime.class)));
  }

  private Record requireSuspensionForUpdate(UUID id) {
    var row =
        sql.fetchOne("select * from enrollment.enrollment_suspension where id=? for update", id);
    if (row == null) throw new AccessDeniedException("停课登记不存在或不可访问");
    return row;
  }

  private String suspensionReason(String value) {
    var kind = value == null ? null : value.strip().toUpperCase(java.util.Locale.ROOT);
    if (kind == null || !java.util.Set.of("ILLNESS", "ABROAD", "OTHER").contains(kind))
      throw new IllegalArgumentException("停课原因须为疾病(ILLNESS)、出国(ABROAD)或其他(OTHER)");
    return kind;
  }

  // ---------------------------------------------------------------- 自选课一次性报价

  @Override
  public CustomQuoteView create(CreateCustomQuote command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求身份");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.studentId() == null) throw new IllegalArgumentException("需要学员");
    if (command.curriculumId() == null) throw new IllegalArgumentException("需要课程");
    var hours = hoursValue(command.hours());
    var unitPrice = positiveMoney(command.unitPrice(), "课时单价");
    var amount = hours.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP);
    if (amount.signum() <= 0) throw new IllegalArgumentException("报价金额须大于零");
    if (amount.compareTo(MAX_AMOUNT) > 0) throw new IllegalArgumentException("报价金额超出上限");
    var reason = text(command.reason(), 200, "报价原因");
    if (reason == null) throw new IllegalArgumentException("需要报价原因");
    var actor = actors.requireAction(CUSTOM_QUOTE);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(CUSTOM_QUOTE);
            var schoolId = command.schoolId();
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的自选课报价权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var student = students.require(command.studentId());
            if (!schoolId.equals(student.schoolId()))
              throw new EnrollmentConflict("STUDENT_SCHOOL_MISMATCH");
            var curriculum =
                sql.fetchOne(
                    "select id,name,active from product.curriculum"
                        + " where tenant_id=? and id=? and school_id=?",
                    actor.tenantId(),
                    command.curriculumId(),
                    schoolId);
            if (curriculum == null) throw new EnrollmentConflict("CURRICULUM_NOT_FOUND");
            if (!curriculum.get("active", Boolean.class))
              throw new EnrollmentConflict("CURRICULUM_INACTIVE");
            var digest =
                fingerprint(
                    "CUSTOM_QUOTE",
                    schoolId.toString(),
                    command.studentId().toString(),
                    command.curriculumId().toString(),
                    hours.toPlainString(),
                    unitPrice.toPlainString(),
                    reason);
            var prior = previousRequest(verified, command.requestId(), "CUSTOM_QUOTE", digest);
            if (prior != null) return customQuoteView(prior);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.custom_quote"
                    + "(id,tenant_id,school_id,student_id,curriculum_id,request_id,fingerprint,hours,"
                    + "unit_price,amount,reason,created_by) values (?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                schoolId,
                command.studentId(),
                command.curriculumId(),
                command.requestId().toString(),
                digest,
                hours,
                unitPrice,
                amount,
                reason,
                actor.accountId());
            rememberRequest(verified, command.requestId(), "CUSTOM_QUOTE", id, digest);
            audit(
                actor,
                "CUSTOM_QUOTE_CREATED",
                id,
                schoolId,
                truncate(
                    "hours=" + hours.toPlainString() + ",amount=" + amount.toPlainString(), 400));
            return customQuoteView(id);
          });
    }
  }

  @Override
  public CustomQuoteView confirm(UUID quoteId, ConfirmCustomQuote command) {
    if (quoteId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报价与请求身份");
    var actor = actors.requireAction(CUSTOM_QUOTE);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(CUSTOM_QUOTE);
            var quote = requireQuoteForUpdate(quoteId);
            var schoolId = quote.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的自选课报价权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var digest = fingerprint("CUSTOM_QUOTE_CONFIRM", quoteId.toString());
            var prior =
                previousRequest(verified, command.requestId(), "CUSTOM_QUOTE_CONFIRM", digest);
            if (prior != null) return customQuoteView(prior);
            if (!"DRAFT".equals(quote.get("status", String.class)))
              throw new EnrollmentConflict("CUSTOM_QUOTE_NOT_DRAFT");
            sql.execute(
                "update enrollment.custom_quote set status='CONFIRMED',approved_by=?,"
                    + "confirmed_at=CURRENT_TIMESTAMP,version=version+1 where id=? and status='DRAFT'",
                actor.accountId(),
                quoteId);
            rememberRequest(verified, command.requestId(), "CUSTOM_QUOTE_CONFIRM", quoteId, digest);
            audit(
                actor,
                "CUSTOM_QUOTE_CONFIRMED",
                quoteId,
                schoolId,
                truncate("amount=" + money(quote.get("amount", BigDecimal.class)), 400));
            return customQuoteView(quoteId);
          });
    }
  }

  @Override
  public List<CustomQuoteView> quotes(UUID schoolId, UUID studentId) {
    var scope = actors.requireResourceScope("ENROLLMENT");
    if (schoolId != null && !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的自选课报价查看权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var conditions = new ArrayList<String>();
          var args = new ArrayList<Object>();
          if (schoolId != null) {
            conditions.add("q.school_id=?");
            args.add(schoolId);
          } else if (!scope.readableSchoolIds().isEmpty()) {
            // jOOQ 的 DSLContext 没有 JDBC 的 createArrayOf；按可读学校数量展开占位符。
            conditions.add(
                "q.school_id in (" + "?" + ",?".repeat(scope.readableSchoolIds().size() - 1) + ")");
            args.addAll(scope.readableSchoolIds());
          }
          if (studentId != null) {
            conditions.add("q.student_id=?");
            args.add(studentId);
          }
          var where = conditions.isEmpty() ? "" : " where " + String.join(" and ", conditions);
          args.add(500);
          return sql.fetch(
                  CUSTOM_QUOTE_SELECT + where + " order by q.created_at desc limit ?",
                  args.toArray())
              .map(this::customQuoteRow);
        });
  }

  private static final String CUSTOM_QUOTE_SELECT =
      "select q.*,s.name as student_name,cu.name as curriculum_name from enrollment.custom_quote q"
          + " left join archive.student s on s.tenant_id=q.tenant_id and s.id=q.student_id"
          + " left join product.curriculum cu on cu.tenant_id=q.tenant_id and cu.id=q.curriculum_id";

  private CustomQuoteView customQuoteView(UUID id) {
    var row = sql.fetchOne(CUSTOM_QUOTE_SELECT + " where q.id=?", id);
    if (row == null) throw new IllegalArgumentException("自选课报价不存在");
    return customQuoteRow(row);
  }

  private CustomQuoteView customQuoteRow(Record row) {
    return new CustomQuoteView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("student_id", UUID.class),
        row.get("student_name", String.class),
        row.get("curriculum_id", UUID.class),
        row.get("curriculum_name", String.class),
        row.get("hours", BigDecimal.class).toPlainString(),
        money(row.get("unit_price", BigDecimal.class)),
        money(row.get("amount", BigDecimal.class)),
        row.get("reason", String.class),
        row.get("status", String.class),
        row.get("approved_by", UUID.class),
        row.get("enrollment_id", UUID.class),
        timestamp(row.get("created_at", OffsetDateTime.class)),
        timestamp(row.get("confirmed_at", OffsetDateTime.class)));
  }

  private Record requireQuoteForUpdate(UUID id) {
    var row = sql.fetchOne("select * from enrollment.custom_quote where id=? for update", id);
    if (row == null) throw new AccessDeniedException("自选课报价不存在或不可访问");
    return row;
  }

  // ---------------------------------------------------------------- 事实判定与工具

  /** 资金或教务事实：任一存在时报名更正只允许改备注、顾问与校区。 */
  private boolean hasFacts(UUID enrollmentId) {
    if (payments.allocated(enrollmentId).add(payments.unallocatedDeposit(enrollmentId)).signum()
        > 0) return true;
    if (cancelledHours(enrollmentId).signum() > 0) return true;
    Integer memberships =
        sql.fetchOne(
                "select count(*) from teaching.enrollment_class"
                    + " where enrollment_id=? and active",
                enrollmentId)
            .get(0, Integer.class);
    if (memberships != null && memberships > 0) return true;
    Integer consumptions =
        sql.fetchOne(
                "select count(*) from teaching.consumption where enrollment_id=?", enrollmentId)
            .get(0, Integer.class);
    return consumptions != null && consumptions > 0;
  }

  private BigDecimal cancelledHours(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(hours),0) from enrollment.hours_cancellation where enrollment_id=?",
                enrollmentId)
            .get(0, BigDecimal.class);
    return value == null ? BigDecimal.ZERO.setScale(2) : value;
  }

  private BigDecimal remainingHours(UUID enrollmentId) {
    var row = sql.fetchOne("select hours from enrollment.enrollment where id=?", enrollmentId);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    var remaining = row.get("hours", BigDecimal.class).subtract(cancelledHours(enrollmentId));
    return remaining.signum() < 0 ? BigDecimal.ZERO.setScale(2) : remaining.setScale(2);
  }

  /** 建议退费：沿用退课时单价口径 净应收 ÷ 总课时，再乘剩余课时；只预览，不落账。 */
  private BigDecimal suggestedRefund(Record enrollment, BigDecimal remaining) {
    var enrollmentId = enrollment.get("id", UUID.class);
    var netPrice = enrollment.get("price", BigDecimal.class).subtract(discountAmount(enrollmentId));
    // 单价口径为「净应收 ÷ 原始总课时」，已经退掉的课时在乘剩余课时时自然被扣除。
    var totalHours = enrollment.get("hours", BigDecimal.class);
    if (totalHours.signum() <= 0 || netPrice.signum() <= 0) return BigDecimal.ZERO.setScale(2);
    var unit = netPrice.divide(totalHours, 6, RoundingMode.HALF_UP);
    var amount = unit.multiply(remaining).setScale(2, RoundingMode.HALF_UP);
    return amount.signum() < 0 ? BigDecimal.ZERO.setScale(2) : amount;
  }

  private BigDecimal discountAmount(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select (select coalesce(sum(amount-coalesce(service_share,0)),0) from enrollment.discount where enrollment_id=?)"
                    + " + (select coalesce(sum(corrected_discount-previous_discount),0)"
                    + " from enrollment.price_correction where enrollment_id=?) as total",
                enrollmentId,
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private BigDecimal totalHours(UUID tenantId, UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(hours),0) from enrollment.enrollment_course"
                    + " where tenant_id=? and enrollment_id=?",
                tenantId,
                enrollmentId)
            .get(0, BigDecimal.class);
    return value == null ? BigDecimal.ZERO.setScale(2) : value.setScale(2);
  }

  private Record requireEnrollmentForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,student_id,product_id,price_version_id,curriculum_name,product_name,"
                + "price,hours,service_fee,settlement_mode,status,version,created_at,valid_until,"
                + "enrolled_on,remark,campus_id,consultant_id from enrollment.enrollment"
                + " where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    return row;
  }

  private void requireReadable(ResourceScope scope, UUID enrollmentId) {
    var row =
        sql.fetchOne(
            "select school_id from enrollment.enrollment where tenant_id=? and id=?",
            scope.tenantId(),
            enrollmentId);
    if (row == null) throw new IllegalArgumentException("报名不存在");
    if (!scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("无该报名的查看权限");
  }

  private LocalDate businessDate(String value) {
    return date(value, "报名日期");
  }

  private LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      return LocalDate.parse(value.strip());
    } catch (java.time.format.DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private BigDecimal hoursValue(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要课时");
    var text = value.strip();
    if (!HOURS.matcher(text).matches()) throw new IllegalArgumentException("课时须为最多两位小数的十进制数");
    var hours = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (hours.compareTo(BigDecimal.ONE) < 0 || hours.compareTo(MAX_HOURS) > 0)
      throw new IllegalArgumentException("课时须在 1 到 2000 之间");
    return hours;
  }

  private BigDecimal positiveMoney(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    var text = value.strip();
    if (!MONEY.matcher(text).matches()) throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() <= 0) throw new IllegalArgumentException(label + "须大于零");
    if (amount.compareTo(MAX_AMOUNT) > 0) throw new IllegalArgumentException(label + "超出上限");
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

  private String timestamp(OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  private String truncate(String value, int max) {
    return value == null || value.length() <= max ? value : value.substring(0, max);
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

  private UUID previousRequest(Actor actor, UUID requestId, String kind, String fingerprint) {
    var row =
        sql.fetchOne(
            "select resource_id,kind,fingerprint from enrollment.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!kind.equals(row.get("kind", String.class))
        || !fingerprint.equals(row.get("fingerprint", String.class)))
      throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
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

  private String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(String.join("\u001f", parts).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unsupported) {
      throw new IllegalStateException(unsupported);
    }
  }

  private String courseHoursJson(List<CourseHours> lines) {
    var parts = new ArrayList<String>();
    for (var line : lines) parts.add(line.curriculumId() + ":" + line.hours());
    parts.sort(String::compareTo);
    return String.join("|", parts);
  }

  private Map<String, Object> change(Object from, Object to) {
    var entry = new LinkedHashMap<String, Object>();
    entry.put("from", from == null ? null : from.toString());
    entry.put("to", to == null ? null : to.toString());
    return entry;
  }

  private String json(Map<String, Object> value) {
    var out = new StringBuilder("{");
    var first = true;
    for (var entry : value.entrySet()) {
      if (!first) out.append(",");
      first = false;
      out.append(jsonString(entry.getKey())).append(":").append(jsonValue(entry.getValue()));
    }
    return out.append("}").toString();
  }

  private String jsonValue(Object value) {
    if (value == null) return "null";
    if (value instanceof Map<?, ?> map) {
      var out = new StringBuilder("{");
      var first = true;
      for (var entry : map.entrySet()) {
        if (!first) out.append(",");
        first = false;
        out.append(jsonString(String.valueOf(entry.getKey())))
            .append(":")
            .append(jsonValue(entry.getValue()));
      }
      return out.append("}").toString();
    }
    if (value instanceof List<?> list) {
      var out = new StringBuilder("[");
      for (int index = 0; index < list.size(); index++) {
        if (index > 0) out.append(",");
        out.append(jsonValue(list.get(index)));
      }
      return out.append("]").toString();
    }
    return jsonString(String.valueOf(value));
  }

  private String jsonString(String value) {
    if (value == null) return "null";
    var out = new StringBuilder("\"");
    for (char c : value.toCharArray()) {
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
          else out.append(c);
        }
      }
    }
    return out.append("\"").toString();
  }
}
