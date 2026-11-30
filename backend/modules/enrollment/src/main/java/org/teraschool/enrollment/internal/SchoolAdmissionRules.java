package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.AdmissionGate;
import org.teraschool.enrollment.api.AdmissionPolicy;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentAccess.EnrollmentRef;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.EnrollmentPaymentEvidence;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessDocumentFiles;
import org.teraschool.platform.api.TenantTransactions;

@Service
class SchoolAdmissionRules implements AdmissionGate, AdmissionPolicy {
  static final String MANAGE = "ADMISSION_POLICY_MANAGE";
  private static final String GRANT = "PAYMENT_EXCEPTION_GRANT";
  private static final Set<String> CLASS_KINDS = Set.of("GROUP", "ONE_ON_ONE");
  private static final Set<String> MODES = Set.of("NONE", "PARTIAL", "FULL", "MINIMUM");
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final EnrollmentAccess enrollments;
  private final EnrollmentPaymentEvidence payments;
  private final BusinessDocumentFiles documents;

  SchoolAdmissionRules(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      EnrollmentAccess enrollments,
      EnrollmentPaymentEvidence payments,
      BusinessDocumentFiles documents) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.enrollments = enrollments;
    this.payments = payments;
    this.documents = documents;
  }

  @Override
  public AdmissionPolicyView policy(UUID schoolId) {
    var actor = actors.requireAction("ENROLLMENT_READ");
    return tx.execute(
        actor.tenantId(),
        () -> {
          requireScope(actors.requireActionInTransaction("ENROLLMENT_READ"), schoolId);
          return view(schoolId);
        });
  }

  @Override
  public AdmissionPolicyView update(UUID schoolId, AdmissionPolicyUpdate input) {
    if (input == null || input.expectedVersion() == null)
      throw new IllegalArgumentException("需要学校规则及版本");
    var gates = input.gates() == null ? List.<PaymentGateRule>of() : input.gates();
    var keys = new HashSet<String>();
    for (var gate : gates) {
      if (gate == null
          || gate.classKind() == null
          || !CLASS_KINDS.contains(gate.classKind())
          || gate.checkpoint() == null
          || gate.mode() == null
          || !MODES.contains(gate.mode())
          || !keys.add(gate.classKind() + ":" + gate.checkpoint()))
        throw new IllegalArgumentException("付款门槛无效或重复");
      minimum(gate);
    }
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE);
          requireWrite(verified, schoolId);
          var current = rules(schoolId);
          var version = current == null ? 0L : current.get("version", Long.class);
          if (input.expectedVersion() != version) throw new EnrollmentConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into enrollment.admission_policy"
                  + " (tenant_id,school_id,deposit_before_sign,tuition_requires_signed,receipt_requires_review)"
                  + " values (?,?,?,?,?) on conflict (tenant_id,school_id) do update set"
                  + " deposit_before_sign=excluded.deposit_before_sign,"
                  + " tuition_requires_signed=excluded.tuition_requires_signed,"
                  + " receipt_requires_review=excluded.receipt_requires_review,"
                  + " version=enrollment.admission_policy.version+1",
              verified.tenantId(),
              schoolId,
              input.depositBeforeSign(),
              input.tuitionRequiresSigned(),
              input.receiptRequiresReview());
          if (input.blockConsumedServiceFeeRefund() != null)
            sql.execute(
                "update organization.unit set block_consumed_service_fee_refund=? where id=?",
                input.blockConsumedServiceFeeRefund(),
                schoolId);
          sql.execute("delete from enrollment.payment_gate where school_id=?", schoolId);
          for (var gate : gates) {
            if ("NONE".equals(gate.mode())) continue;
            sql.execute(
                "insert into enrollment.payment_gate"
                    + " (tenant_id,school_id,class_kind,checkpoint,mode,minimum) values (?,?,?,?,?,?)",
                verified.tenantId(),
                schoolId,
                gate.classKind(),
                gate.checkpoint().name(),
                gate.mode(),
                minimum(gate));
          }
          documents.audit(
              verified.tenantId(),
              schoolId,
              verified.accountId(),
              schoolId,
              "ADMISSION_POLICY_SAVED",
              "version=" + (version + 1));
          return view(schoolId);
        });
  }

  @Override
  public EnrollmentRules enrollmentRules(UUID enrollmentId) {
    var actor = actors.requireAction("ENROLLMENT_READ");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          requireScope(actors.requireActionInTransaction("ENROLLMENT_READ"), enrollment.schoolId());
          return new EnrollmentRules(
              hasSigned(enrollmentId),
              granted(GRANT, enrollment.schoolId()),
              sql.fetch(
                      exceptionQuery() + " where x.enrollment_id=? order by x.created_at desc,x.id",
                      enrollmentId)
                  .map(this::exceptionView));
        });
  }

  @Override
  public PaymentExceptionView grant(UUID enrollmentId, PaymentExceptionInput input) {
    if (input == null
        || input.classKind() == null
        || !CLASS_KINDS.contains(input.classKind())
        || input.checkpoint() == null) throw new IllegalArgumentException("需要班型与放行环节");
    var reason = text(input.reason(), 500);
    var expires = date(input.expiresOn());
    var limit = input.lessonLimit();
    if (expires.isBefore(LocalDate.now())
        || limit != null && (limit < 1 || limit > 100)
        || (input.checkpoint() == Checkpoint.START ? limit == null : limit != null))
      throw new IllegalArgumentException("放行到期日或课次数不合法");
    var actor = actors.requireAction(GRANT);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(GRANT);
          var enrollment = enrollments.require(enrollmentId);
          requireWrite(verified, enrollment.schoolId());
          var id = UUID.randomUUID();
          sql.execute(
              "update enrollment.payment_exception set revoked_at=current_timestamp,revoked_by=?"
                  + " where enrollment_id=? and class_kind=? and checkpoint=? and revoked_at is null",
              verified.accountId(),
              enrollmentId,
              input.classKind(),
              input.checkpoint().name());
          sql.execute(
              "insert into enrollment.payment_exception"
                  + " (id,tenant_id,enrollment_id,class_kind,checkpoint,expires_on,lesson_limit,reason,granted_by)"
                  + " values (?,?,?,?,?,?,?,?,?)",
              id,
              verified.tenantId(),
              enrollmentId,
              input.classKind(),
              input.checkpoint().name(),
              expires,
              limit,
              reason,
              verified.accountId());
          documents.audit(
              verified.tenantId(),
              enrollment.schoolId(),
              verified.accountId(),
              id,
              "PAYMENT_EXCEPTION_GRANTED",
              reason);
          return exceptionView(sql.fetchOne(exceptionQuery() + " where x.id=?", id));
        });
  }

  @Override
  public void revoke(UUID enrollmentId, UUID exceptionId) {
    var actor = actors.requireAction(GRANT);
    tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(GRANT);
          var enrollment = enrollments.require(enrollmentId);
          requireWrite(verified, enrollment.schoolId());
          if (sql.execute(
                  "update enrollment.payment_exception set revoked_at=current_timestamp,revoked_by=?"
                      + " where enrollment_id=? and id=? and revoked_at is null",
                  verified.accountId(),
                  enrollmentId,
                  exceptionId)
              == 1)
            documents.audit(
                verified.tenantId(),
                enrollment.schoolId(),
                verified.accountId(),
                exceptionId,
                "PAYMENT_EXCEPTION_REVOKED",
                "");
          return null;
        });
  }

  @Override
  public void verifyCollection(UUID schoolId, UUID studentId, UUID enrollmentId, String purpose) {
    if (enrollmentId != null) {
      var enrollment = enrollments.require(enrollmentId);
      if (!enrollment.schoolId().equals(schoolId) || !enrollment.studentId().equals(studentId))
        throw new AccessDeniedException("收款与报名需要同校且同一学员");
    }
    var policy = rules(schoolId);
    if (policy == null) return;
    var depositBeforeSign = policy.get("deposit_before_sign", Boolean.class);
    var tuitionRequiresSigned = policy.get("tuition_requires_signed", Boolean.class);
    if ("UNSPECIFIED".equals(purpose) && (!depositBeforeSign || tuitionRequiresSigned))
      throw new EnrollmentConflict("PAYMENT_PURPOSE_REQUIRED");
    if (("DEPOSIT".equals(purpose) && !depositBeforeSign
            || "TUITION".equals(purpose) && tuitionRequiresSigned)
        && !hasSigned(enrollmentId)) throw new EnrollmentConflict("SIGNED_CONTRACT_REQUIRED");
  }

  @Override
  public void verifyAllocation(EnrollmentRef enrollment) {
    var policy = rules(enrollment.schoolId());
    if (policy != null
        && policy.get("tuition_requires_signed", Boolean.class)
        && !hasSigned(enrollment.id())) throw new EnrollmentConflict("SIGNED_CONTRACT_REQUIRED");
  }

  @Override
  public boolean receiptNeedsReview(UUID schoolId) {
    var row = rules(schoolId);
    return row != null && row.get("receipt_requires_review", Boolean.class);
  }

  @Override
  public boolean permits(
      EnrollmentRef enrollment,
      String classType,
      Checkpoint checkpoint,
      LocalDate on,
      UUID lessonId) {
    var kind = "ONE_ON_ONE".equals(classType) ? "ONE_ON_ONE" : "GROUP";
    var gate =
        sql.fetchOne(
            "select mode,minimum from enrollment.payment_gate"
                + " where school_id=? and class_kind=? and checkpoint=?",
            enrollment.schoolId(),
            kind,
            checkpoint.name());
    if (gate == null || enrollment.netAmount().signum() <= 0) return true;
    var paid = payments.allocated(enrollment.id());
    if (checkpoint == Checkpoint.HOLD)
      paid = paid.add(payments.unallocatedDeposit(enrollment.id()));
    boolean satisfied =
        switch (gate.get("mode", String.class)) {
          case "PARTIAL" -> paid.signum() > 0;
          case "FULL" -> paid.compareTo(enrollment.netAmount()) >= 0;
          case "MINIMUM" ->
              paid.compareTo(gate.get("minimum", BigDecimal.class).min(enrollment.netAmount()))
                  >= 0;
          default -> true;
        };
    if (satisfied) return true;
    var exception =
        sql.fetchOne(
            exceptionQuery()
                + " where x.enrollment_id=? and x.class_kind=?"
                + " and x.checkpoint=? and x.revoked_at is null and x.expires_on>=?",
            enrollment.id(),
            kind,
            checkpoint.name(),
            on);
    if (exception == null) return false;
    if (checkpoint != Checkpoint.START) return true;
    if (lessonId == null)
      return exception.get("used", Integer.class) < exception.get("lesson_limit", Integer.class);
    var id = exception.get("id", UUID.class);
    if (sql.fetchExists(
        sql.selectOne()
            .from("enrollment.payment_exception_use")
            .where("exception_id=? and lesson_id=?", id, lessonId))) return true;
    if (exception.get("used", Integer.class) >= exception.get("lesson_limit", Integer.class))
      return false;
    sql.execute(
        "insert into enrollment.payment_exception_use(tenant_id,exception_id,lesson_id)"
            + " values (?,?,?)",
        exception.get("tenant_id", UUID.class),
        id,
        lessonId);
    return true;
  }

  private AdmissionPolicyView view(UUID schoolId) {
    var row = rules(schoolId);
    var canManage = granted(MANAGE, schoolId);
    var blockFeeRefund =
        Boolean.TRUE.equals(
            sql.fetchOne(
                    "select block_consumed_service_fee_refund from organization.unit where id=?",
                    schoolId)
                .get(0, Boolean.class));
    if (row == null)
      return new AdmissionPolicyView(0, true, false, false, canManage, List.of(), blockFeeRefund);
    var gates =
        sql.fetch(
                "select class_kind,checkpoint,mode,minimum from enrollment.payment_gate"
                    + " where school_id=? order by class_kind,checkpoint",
                schoolId)
            .map(
                gate -> {
                  var floor = gate.get("minimum", BigDecimal.class);
                  return new PaymentGateRule(
                      gate.get("class_kind", String.class),
                      Checkpoint.valueOf(gate.get("checkpoint", String.class)),
                      gate.get("mode", String.class),
                      floor == null ? null : floor.toPlainString());
                });
    return new AdmissionPolicyView(
        row.get("version", Long.class),
        row.get("deposit_before_sign", Boolean.class),
        row.get("tuition_requires_signed", Boolean.class),
        row.get("receipt_requires_review", Boolean.class),
        canManage,
        gates,
        blockFeeRefund);
  }

  private Record rules(UUID schoolId) {
    return sql.fetchOne("select * from enrollment.admission_policy where school_id=?", schoolId);
  }

  private boolean hasSigned(UUID enrollmentId) {
    return enrollmentId != null
        && sql.fetchOne(
                "select 1 from enrollment.contract_item i"
                    + " join enrollment.contract c on c.tenant_id=i.tenant_id and c.id=i.contract_id"
                    + " where i.enrollment_id=? and c.signed_on is not null limit 1",
                enrollmentId)
            != null;
  }

  private static String exceptionQuery() {
    return "select x.*, (select count(*)::integer from enrollment.payment_exception_use u"
        + " where u.tenant_id=x.tenant_id and u.exception_id=x.id) as used"
        + " from enrollment.payment_exception x";
  }

  private PaymentExceptionView exceptionView(Record row) {
    var expires = row.get("expires_on", LocalDate.class);
    var limit = row.get("lesson_limit", Integer.class);
    var used = row.get("used", Integer.class);
    return new PaymentExceptionView(
        row.get("id", UUID.class),
        row.get("class_kind", String.class),
        Checkpoint.valueOf(row.get("checkpoint", String.class)),
        expires.toString(),
        limit,
        used,
        row.get("reason", String.class),
        row.get("revoked_at") == null
            && !expires.isBefore(LocalDate.now())
            && (limit == null || used < limit));
  }

  private static BigDecimal minimum(PaymentGateRule gate) {
    if (!"MINIMUM".equals(gate.mode())) {
      if (gate.minimum() != null) throw new IllegalArgumentException("当前付款规则无固定最低金额");
      return null;
    }
    if (gate.minimum() == null || !gate.minimum().matches("\\d{1,12}(\\.\\d{1,2})?"))
      throw new IllegalArgumentException("最低收款金额无效");
    var amount = new BigDecimal(gate.minimum());
    if (amount.signum() <= 0) throw new IllegalArgumentException("最低收款金额须大于零");
    return amount;
  }

  private boolean granted(String action, UUID schoolId) {
    try {
      return actors.requireActionInTransaction(action).schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private void requireWrite(Actor actor, UUID schoolId) {
    requireScope(actor, schoolId);
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
  }

  static void requireScope(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校权限");
  }

  static LocalDate date(String value) {
    try {
      return LocalDate.parse(text(value, 10));
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("日期无效");
    }
  }

  static String text(String value, int limit) {
    if (value == null || value.isBlank() || value.strip().length() > limit)
      throw new IllegalArgumentException("内容为空或超过长度限制");
    return value.strip();
  }
}
