package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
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
import org.teraschool.enrollment.api.AdmissionPolicy.AdmissionPolicyVersion;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentAccess.EnrollmentRef;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.EnrollmentPaymentEvidence;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessDocumentFiles;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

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
  private final JsonMapper json = JsonMapper.builder().build();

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
          var verified = actors.requireActionInTransaction("ENROLLMENT_READ");
          requireScope(verified, schoolId);
          return view(verified.tenantId(), schoolId, false);
        });
  }

  @Override
  public AdmissionPolicyView tenantDefaults() {
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(MANAGE);
          requireTenantScope(verified);
          return view(verified.tenantId(), null, true);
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
                  + " (tenant_id,school_id,deposit_before_sign,tuition_requires_signed,receipt_requires_review,inherit_tenant_default)"
                  + " values (?,?,?,?,?,false) on conflict (tenant_id,school_id) do update set"
                  + " deposit_before_sign=excluded.deposit_before_sign,"
                  + " tuition_requires_signed=excluded.tuition_requires_signed,"
                  + " receipt_requires_review=excluded.receipt_requires_review,"
                  + " inherit_tenant_default=false,"
                  + " version=enrollment.admission_policy.version+1",
              verified.tenantId(),
              schoolId,
              input.depositBeforeSign(),
              input.tuitionRequiresSigned(),
              input.receiptRequiresReview());
          if (input.blockConsumedServiceFeeRefund() != null)
            sql.execute(
                "update organization.unit set block_consumed_service_fee_refund=?,"
                    + "block_consumed_service_fee_refund_override=true where id=?",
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
          saveHistory(
              verified.tenantId(),
              "SCHOOL",
              schoolId,
              version + 1,
              "SAVE",
              schoolSnapshot(schoolId),
              verified.accountId(),
              null);
          documents.audit(
              verified.tenantId(),
              schoolId,
              verified.accountId(),
              schoolId,
              "ADMISSION_POLICY_SAVED",
              "version=" + (version + 1));
          return view(verified.tenantId(), schoolId, false);
        });
  }

  @Override
  public AdmissionPolicyView updateTenantDefaults(AdmissionPolicyUpdate input) {
    validate(input);
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE);
          requireTenantScope(verified);
          var current = tenantRules(verified.tenantId());
          var version = current == null ? 0L : current.get("version", Long.class);
          if (!input.expectedVersion().equals(version))
            throw new EnrollmentConflict("VERSION_CONFLICT");
          var blockFee =
              input.blockConsumedServiceFeeRefund() != null
                  ? input.blockConsumedServiceFeeRefund()
                  : current != null
                      && current.get("block_consumed_service_fee_refund", Boolean.class);
          sql.execute(
              "insert into enrollment.tenant_admission_policy"
                  + " (tenant_id,deposit_before_sign,tuition_requires_signed,receipt_requires_review,"
                  + "block_consumed_service_fee_refund,version) values (?,?,?,?,?,1)"
                  + " on conflict (tenant_id) do update set"
                  + " deposit_before_sign=excluded.deposit_before_sign,"
                  + " tuition_requires_signed=excluded.tuition_requires_signed,"
                  + " receipt_requires_review=excluded.receipt_requires_review,"
                  + " block_consumed_service_fee_refund=excluded.block_consumed_service_fee_refund,"
                  + " version=enrollment.tenant_admission_policy.version+1,"
                  + " updated_at=CURRENT_TIMESTAMP",
              verified.tenantId(),
              input.depositBeforeSign(),
              input.tuitionRequiresSigned(),
              input.receiptRequiresReview(),
              blockFee);
          sql.execute(
              "delete from enrollment.tenant_payment_gate where tenant_id=?", verified.tenantId());
          for (var gate : validatedGates(input)) {
            if ("NONE".equals(gate.mode())) continue;
            sql.execute(
                "insert into enrollment.tenant_payment_gate"
                    + " (tenant_id,class_kind,checkpoint,mode,minimum) values (?,?,?,?,?)",
                verified.tenantId(),
                gate.classKind(),
                gate.checkpoint().name(),
                gate.mode(),
                minimum(gate));
          }
          sql.execute(
              "insert into audit.tenant_admission_event(id,tenant_id,actor_id,action,detail)"
                  + " values (?,?,?,'TENANT_ADMISSION_DEFAULTS_SAVED',?)",
              UUID.randomUUID(),
              verified.tenantId(),
              verified.accountId(),
              "version=" + (version + 1));
          saveHistory(
              verified.tenantId(),
              "TENANT",
              verified.tenantId(),
              version + 1,
              "SAVE",
              tenantSnapshot(verified.tenantId()),
              verified.accountId(),
              null);
          return view(verified.tenantId(), null, true);
        });
  }

  @Override
  public AdmissionPolicyView inheritTenantDefaults(UUID schoolId, Long expectedVersion) {
    if (expectedVersion == null) throw new IllegalArgumentException("需要学校规则版本");
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE);
          requireWrite(verified, schoolId);
          var current = rules(schoolId);
          var version = current == null ? 0L : current.get("version", Long.class);
          if (!expectedVersion.equals(version)) throw new EnrollmentConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into enrollment.admission_policy"
                  + " (tenant_id,school_id,deposit_before_sign,tuition_requires_signed,"
                  + "receipt_requires_review,inherit_tenant_default) values (?,?,true,false,false,true)"
                  + " on conflict (tenant_id,school_id) do update set inherit_tenant_default=true,"
                  + "version=enrollment.admission_policy.version+1",
              verified.tenantId(),
              schoolId);
          sql.execute(
              "update organization.unit set block_consumed_service_fee_refund_override=false"
                  + " where id=? and kind='SCHOOL'",
              schoolId);
          sql.execute("delete from enrollment.payment_gate where school_id=?", schoolId);
          saveHistory(
              verified.tenantId(),
              "SCHOOL",
              schoolId,
              version + 1,
              "INHERIT",
              schoolSnapshot(schoolId),
              verified.accountId(),
              null);
          documents.audit(
              verified.tenantId(),
              schoolId,
              verified.accountId(),
              schoolId,
              "ADMISSION_POLICY_INHERITED",
              "version=" + (version + 1));
          return view(verified.tenantId(), schoolId, false);
        });
  }

  @Override
  public List<AdmissionPolicyVersion> history(UUID schoolId) {
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(MANAGE);
          requireScope(verified, schoolId);
          return historyRows(verified.tenantId(), "SCHOOL", schoolId);
        });
  }

  @Override
  public List<AdmissionPolicyVersion> tenantHistory() {
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(MANAGE);
          requireTenantScope(verified);
          return historyRows(verified.tenantId(), "TENANT", verified.tenantId());
        });
  }

  @Override
  public AdmissionPolicyView restore(UUID schoolId, UUID historyId, Long expectedVersion) {
    if (historyId == null || expectedVersion == null)
      throw new IllegalArgumentException("需要历史版本及当前版本");
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE);
          requireWrite(verified, schoolId);
          var current = rules(schoolId);
          var version = current == null ? 0L : current.get("version", Long.class);
          if (!expectedVersion.equals(version)) throw new EnrollmentConflict("VERSION_CONFLICT");
          var saved =
              sql.fetchOne(
                  "select snapshot::text from enrollment.admission_policy_history"
                      + " where id=? and tenant_id=? and scope_kind='SCHOOL' and scope_id=?",
                  historyId,
                  verified.tenantId(),
                  schoolId);
          if (saved == null) throw new IllegalArgumentException("历史版本不存在");
          var snapshot = parseSnapshot(saved.get("snapshot", String.class));
          sql.execute(
              "insert into enrollment.admission_policy"
                  + " (tenant_id,school_id,deposit_before_sign,tuition_requires_signed,"
                  + "receipt_requires_review,inherit_tenant_default,version)"
                  + " values (?,?,?,?,?,?,?) on conflict (tenant_id,school_id) do update set"
                  + " deposit_before_sign=excluded.deposit_before_sign,"
                  + " tuition_requires_signed=excluded.tuition_requires_signed,"
                  + " receipt_requires_review=excluded.receipt_requires_review,"
                  + " inherit_tenant_default=excluded.inherit_tenant_default,"
                  + " version=enrollment.admission_policy.version+1",
              verified.tenantId(),
              schoolId,
              snapshot.depositBeforeSign(),
              snapshot.tuitionRequiresSigned(),
              snapshot.receiptRequiresReview(),
              snapshot.inheritTenantDefault(),
              version + 1);
          sql.execute(
              "update organization.unit set block_consumed_service_fee_refund=?,"
                  + "block_consumed_service_fee_refund_override=? where id=? and kind='SCHOOL'",
              snapshot.blockConsumedServiceFeeRefund(),
              snapshot.serviceFeeOverride(),
              schoolId);
          replaceSchoolGates(verified.tenantId(), schoolId, snapshot.gates());
          saveHistory(
              verified.tenantId(),
              "SCHOOL",
              schoolId,
              version + 1,
              "RESTORE",
              schoolSnapshot(schoolId),
              verified.accountId(),
              historyId);
          documents.audit(
              verified.tenantId(),
              schoolId,
              verified.accountId(),
              schoolId,
              "ADMISSION_POLICY_RESTORED",
              "source=" + historyId + ",version=" + (version + 1));
          return view(verified.tenantId(), schoolId, false);
        });
  }

  @Override
  public AdmissionPolicyView restoreTenant(UUID historyId, Long expectedVersion) {
    if (historyId == null || expectedVersion == null)
      throw new IllegalArgumentException("需要历史版本及当前版本");
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE);
          requireTenantScope(verified);
          var current = tenantRules(verified.tenantId());
          var version = current == null ? 0L : current.get("version", Long.class);
          if (!expectedVersion.equals(version)) throw new EnrollmentConflict("VERSION_CONFLICT");
          var saved =
              sql.fetchOne(
                  "select snapshot::text from enrollment.admission_policy_history"
                      + " where id=? and tenant_id=? and scope_kind='TENANT' and scope_id=?",
                  historyId,
                  verified.tenantId(),
                  verified.tenantId());
          if (saved == null) throw new IllegalArgumentException("历史版本不存在");
          var snapshot = parseSnapshot(saved.get("snapshot", String.class));
          sql.execute(
              "insert into enrollment.tenant_admission_policy"
                  + " (tenant_id,deposit_before_sign,tuition_requires_signed,receipt_requires_review,"
                  + "block_consumed_service_fee_refund,version) values (?,?,?,?,?,?)"
                  + " on conflict (tenant_id) do update set"
                  + " deposit_before_sign=excluded.deposit_before_sign,"
                  + " tuition_requires_signed=excluded.tuition_requires_signed,"
                  + " receipt_requires_review=excluded.receipt_requires_review,"
                  + " block_consumed_service_fee_refund=excluded.block_consumed_service_fee_refund,"
                  + " version=enrollment.tenant_admission_policy.version+1,"
                  + " updated_at=CURRENT_TIMESTAMP",
              verified.tenantId(),
              snapshot.depositBeforeSign(),
              snapshot.tuitionRequiresSigned(),
              snapshot.receiptRequiresReview(),
              snapshot.blockConsumedServiceFeeRefund(),
              version + 1);
          replaceTenantGates(verified.tenantId(), snapshot.gates());
          saveHistory(
              verified.tenantId(),
              "TENANT",
              verified.tenantId(),
              version + 1,
              "RESTORE",
              tenantSnapshot(verified.tenantId()),
              verified.accountId(),
              historyId);
          sql.execute(
              "insert into audit.tenant_admission_event(id,tenant_id,actor_id,action,detail)"
                  + " values (?,?,?,'TENANT_ADMISSION_DEFAULTS_RESTORED',?)",
              UUID.randomUUID(),
              verified.tenantId(),
              verified.accountId(),
              "source=" + historyId + ",version=" + (version + 1));
          return view(verified.tenantId(), null, true);
        });
  }

  @Override
  public AdmissionPolicyImpact preview(UUID schoolId, AdmissionPolicyUpdate input) {
    validate(input);
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(MANAGE);
          requireWrite(verified, schoolId);
          var current = view(verified.tenantId(), schoolId, false);
          var changed = changedSettings(current, input);
          var row = rules(schoolId);
          if (row == null || row.get("inherit_tenant_default", Boolean.class))
            changed.add("签约与付款规则改为学校覆盖");
          var fee = serviceFeeOverride(schoolId);
          if (input.blockConsumedServiceFeeRefund() != null
              && !fee.get("block_consumed_service_fee_refund_override", Boolean.class))
            changed.add("消费服务费退款规则改为学校覆盖");
          var affected =
              changed.isEmpty()
                  ? List.<SchoolImpact>of()
                  : List.of(
                      new SchoolImpact(schoolId, schools.names(Set.of(schoolId)).get(schoolId)));
          return impact(affected, changed);
        });
  }

  @Override
  public AdmissionPolicyImpact previewTenantDefaults(AdmissionPolicyUpdate input) {
    validate(input);
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(MANAGE);
          requireTenantScope(verified);
          var current = view(verified.tenantId(), null, true);
          var changed = changedSettings(current, input);
          var serviceFeeChanged =
              input.blockConsumedServiceFeeRefund() != null
                  && input.blockConsumedServiceFeeRefund()
                      != current.blockConsumedServiceFeeRefund();
          var ruleChanged = changed.stream().anyMatch(name -> !"消费服务费退款".equals(name));
          var affectedIds = new HashSet<UUID>();
          if (ruleChanged || serviceFeeChanged) {
            for (var schoolId : schools.allSchoolIds()) {
              var schoolRules = rules(schoolId);
              var inheritsRules =
                  schoolRules == null || schoolRules.get("inherit_tenant_default", Boolean.class);
              var service = serviceFeeOverride(schoolId);
              var inheritsFee =
                  !service.get("block_consumed_service_fee_refund_override", Boolean.class);
              if (ruleChanged && inheritsRules || serviceFeeChanged && inheritsFee)
                affectedIds.add(schoolId);
            }
          }
          var names = schools.names(affectedIds);
          var affected =
              affectedIds.stream().sorted().map(id -> new SchoolImpact(id, names.get(id))).toList();
          return impact(affected, changed);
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
    var policy = effectiveRules(schoolId);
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
    var policy = effectiveRules(enrollment.schoolId());
    if (policy != null
        && policy.get("tuition_requires_signed", Boolean.class)
        && !hasSigned(enrollment.id())) throw new EnrollmentConflict("SIGNED_CONTRACT_REQUIRED");
  }

  @Override
  public boolean receiptNeedsReview(UUID schoolId) {
    var row = effectiveRules(schoolId);
    return row != null && row.get("receipt_requires_review", Boolean.class);
  }

  @Override
  public boolean blocksConsumedServiceFeeRefund(UUID schoolId) {
    var school = serviceFeeOverride(schoolId);
    if (school.get("block_consumed_service_fee_refund_override", Boolean.class))
      return school.get("block_consumed_service_fee_refund", Boolean.class);
    var tenant = tenantRules(school.get("tenant_id", UUID.class));
    return tenant != null && tenant.get("block_consumed_service_fee_refund", Boolean.class);
  }

  @Override
  public boolean permits(
      EnrollmentRef enrollment,
      String classType,
      Checkpoint checkpoint,
      LocalDate on,
      UUID lessonId) {
    var kind = "ONE_ON_ONE".equals(classType) ? "ONE_ON_ONE" : "GROUP";
    var schoolRules = rules(enrollment.schoolId());
    var useSchoolRules =
        schoolRules != null && !schoolRules.get("inherit_tenant_default", Boolean.class);
    var school = serviceFeeOverride(enrollment.schoolId());
    var gate =
        useSchoolRules
            ? sql.fetchOne(
                "select mode,minimum from enrollment.payment_gate"
                    + " where school_id=? and class_kind=? and checkpoint=?",
                enrollment.schoolId(),
                kind,
                checkpoint.name())
            : sql.fetchOne(
                "select mode,minimum from enrollment.tenant_payment_gate"
                    + " where tenant_id=? and class_kind=? and checkpoint=?",
                school.get("tenant_id", UUID.class),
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

  private AdmissionPolicyView view(UUID tenantId, UUID schoolId, boolean tenantTarget) {
    var tenant = tenantRules(tenantId);
    var tenantVersion = tenant == null ? 0L : tenant.get("version", Long.class);
    var schoolRules = tenantTarget ? null : rules(schoolId);
    var useTenantRules =
        tenantTarget
            || schoolRules == null
            || schoolRules.get("inherit_tenant_default", Boolean.class);
    var effective = useTenantRules ? tenant : schoolRules;
    var policySource = tenantTarget || useTenantRules ? (tenant == null ? "系统默认" : "租户默认") : "学校覆盖";
    var gates = paymentGates(useTenantRules, tenantId, schoolId);
    var serviceFee = tenantTarget ? null : serviceFeeOverride(schoolId);
    var serviceFeeInherited =
        tenantTarget
            || !serviceFee.get("block_consumed_service_fee_refund_override", Boolean.class);
    var serviceFeeSource =
        tenantTarget || serviceFeeInherited ? (tenant == null ? "系统默认" : "租户默认") : "学校覆盖";
    var blockFeeRefund =
        serviceFeeInherited
            ? tenant != null && tenant.get("block_consumed_service_fee_refund", Boolean.class)
            : serviceFee.get("block_consumed_service_fee_refund", Boolean.class);
    var canManage = tenantTarget ? canManageTenantDefaults() : granted(MANAGE, schoolId);
    return new AdmissionPolicyView(
        tenantTarget
            ? tenantVersion
            : schoolRules == null ? 0L : schoolRules.get("version", Long.class),
        effective == null || effective.get("deposit_before_sign", Boolean.class),
        effective != null && effective.get("tuition_requires_signed", Boolean.class),
        effective != null && effective.get("receipt_requires_review", Boolean.class),
        canManage,
        gates,
        blockFeeRefund,
        policySource,
        policySource,
        serviceFeeSource,
        tenantVersion,
        canManageTenantDefaults());
  }

  private List<PaymentGateRule> paymentGates(boolean tenantScope, UUID tenantId, UUID schoolId) {
    var rows =
        tenantScope
            ? sql.fetch(
                "select class_kind,checkpoint,mode,minimum from enrollment.tenant_payment_gate"
                    + " where tenant_id=? order by class_kind,checkpoint",
                tenantId)
            : sql.fetch(
                "select class_kind,checkpoint,mode,minimum from enrollment.payment_gate"
                    + " where school_id=? order by class_kind,checkpoint",
                schoolId);
    return rows.map(
        gate -> {
          var floor = gate.get("minimum", BigDecimal.class);
          return new PaymentGateRule(
              gate.get("class_kind", String.class),
              Checkpoint.valueOf(gate.get("checkpoint", String.class)),
              gate.get("mode", String.class),
              floor == null ? null : floor.toPlainString());
        });
  }

  private Record effectiveRules(UUID schoolId) {
    var school = rules(schoolId);
    if (school != null && !school.get("inherit_tenant_default", Boolean.class)) return school;
    return tenantRules(tenantIdForSchool(schoolId));
  }

  private Record tenantRules(UUID tenantId) {
    return sql.fetchOne(
        "select * from enrollment.tenant_admission_policy where tenant_id=?", tenantId);
  }

  private Record serviceFeeOverride(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select tenant_id,block_consumed_service_fee_refund,"
                + "block_consumed_service_fee_refund_override from organization.unit"
                + " where id=? and kind='SCHOOL'",
            schoolId);
    if (row == null) throw new AccessDeniedException("学校不可访问");
    return row;
  }

  private UUID tenantIdForSchool(UUID schoolId) {
    return serviceFeeOverride(schoolId).get("tenant_id", UUID.class);
  }

  private boolean canManageTenantDefaults() {
    try {
      var actor = actors.requireActionInTransaction(MANAGE);
      return actor.schools().containsAll(schools.allSchoolIds());
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private void requireTenantScope(Actor actor) {
    if (!actor.schools().containsAll(schools.allSchoolIds()))
      throw new AccessDeniedException("维护租户默认规则需要覆盖租户内全部学校");
  }

  private static void validate(AdmissionPolicyUpdate input) {
    if (input == null || input.expectedVersion() == null)
      throw new IllegalArgumentException("需要规则及版本");
    validatedGates(input);
  }

  private static List<PaymentGateRule> validatedGates(AdmissionPolicyUpdate input) {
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
    return gates;
  }

  private Record rules(UUID schoolId) {
    return sql.fetchOne("select * from enrollment.admission_policy where school_id=?", schoolId);
  }

  private List<AdmissionPolicyVersion> historyRows(UUID tenantId, String scopeKind, UUID scopeId) {
    return sql.fetch(
            "select id,version,action,occurred_at::text as occurred_at,restored_from"
                + " from enrollment.admission_policy_history"
                + " where tenant_id=? and scope_kind=? and scope_id=? order by version desc",
            tenantId,
            scopeKind,
            scopeId)
        .map(
            row ->
                new AdmissionPolicyVersion(
                    row.get("id", UUID.class),
                    row.get("version", Long.class),
                    row.get("action", String.class),
                    row.get("occurred_at", String.class),
                    row.get("restored_from", UUID.class)));
  }

  private static List<String> changedSettings(
      AdmissionPolicyView current, AdmissionPolicyUpdate input) {
    var changed = new ArrayList<String>();
    if (current.depositBeforeSign() != input.depositBeforeSign()) changed.add("签约前收定金");
    if (current.tuitionRequiresSigned() != input.tuitionRequiresSigned()) changed.add("学费签约要求");
    if (current.receiptRequiresReview() != input.receiptRequiresReview()) changed.add("收据审核");
    if (!normalizedGates(current.gates()).equals(normalizedGates(input.gates())))
      changed.add("各阶段付款门槛");
    if (input.blockConsumedServiceFeeRefund() != null
        && current.blockConsumedServiceFeeRefund() != input.blockConsumedServiceFeeRefund())
      changed.add("消费服务费退款");
    return changed;
  }

  private static List<PaymentGateRule> normalizedGates(List<PaymentGateRule> gates) {
    if (gates == null) return List.of();
    return gates.stream()
        .filter(gate -> gate != null && !"NONE".equals(gate.mode()))
        .map(
            gate ->
                new PaymentGateRule(
                    gate.classKind(),
                    gate.checkpoint(),
                    gate.mode(),
                    gate.minimum() == null
                        ? null
                        : new BigDecimal(gate.minimum()).stripTrailingZeros().toPlainString()))
        .sorted(
            java.util.Comparator.comparing(PaymentGateRule::classKind)
                .thenComparing(rule -> rule.checkpoint().name()))
        .toList();
  }

  private static AdmissionPolicyImpact impact(List<SchoolImpact> affected, List<String> changed) {
    return new AdmissionPolicyImpact(
        affected,
        List.copyOf(changed),
        "规则从下一次相关业务校验开始生效；已生成的合同、收据、课时及资金记录保留原快照。" + "学校覆盖项不受租户默认修改影响。");
  }

  private PolicySnapshot schoolSnapshot(UUID schoolId) {
    var row = rules(schoolId);
    var service = serviceFeeOverride(schoolId);
    if (row == null)
      return new PolicySnapshot(
          true,
          true,
          false,
          false,
          service.get("block_consumed_service_fee_refund", Boolean.class),
          service.get("block_consumed_service_fee_refund_override", Boolean.class),
          List.of());
    return new PolicySnapshot(
        row.get("inherit_tenant_default", Boolean.class),
        row.get("deposit_before_sign", Boolean.class),
        row.get("tuition_requires_signed", Boolean.class),
        row.get("receipt_requires_review", Boolean.class),
        service.get("block_consumed_service_fee_refund", Boolean.class),
        service.get("block_consumed_service_fee_refund_override", Boolean.class),
        paymentGates(false, null, schoolId));
  }

  private PolicySnapshot tenantSnapshot(UUID tenantId) {
    var row = tenantRules(tenantId);
    if (row == null) return new PolicySnapshot(true, true, false, false, false, false, List.of());
    return new PolicySnapshot(
        false,
        row.get("deposit_before_sign", Boolean.class),
        row.get("tuition_requires_signed", Boolean.class),
        row.get("receipt_requires_review", Boolean.class),
        row.get("block_consumed_service_fee_refund", Boolean.class),
        false,
        paymentGates(true, tenantId, null));
  }

  private void saveHistory(
      UUID tenantId,
      String scopeKind,
      UUID scopeId,
      long version,
      String action,
      PolicySnapshot snapshot,
      UUID actorId,
      UUID restoredFrom) {
    try {
      sql.execute(
          "insert into enrollment.admission_policy_history"
              + " (id,tenant_id,scope_kind,scope_id,version,action,snapshot,restored_from,actor_id)"
              + " values (?,?,?,?,?,?,?::jsonb,?,?)",
          UUID.randomUUID(),
          tenantId,
          scopeKind,
          scopeId,
          version,
          action,
          json.writeValueAsString(snapshot),
          restoredFrom,
          actorId);
    } catch (Exception invalid) {
      throw new IllegalStateException("签约与收费规则历史快照写入失败", invalid);
    }
  }

  private PolicySnapshot parseSnapshot(String source) {
    try {
      return json.readValue(source, PolicySnapshot.class);
    } catch (Exception invalid) {
      throw new IllegalStateException("签约与收费规则历史快照无法解析", invalid);
    }
  }

  private void replaceSchoolGates(UUID tenantId, UUID schoolId, List<PaymentGateRule> gates) {
    sql.execute("delete from enrollment.payment_gate where school_id=?", schoolId);
    for (var gate : gates) {
      if ("NONE".equals(gate.mode())) continue;
      sql.execute(
          "insert into enrollment.payment_gate"
              + " (tenant_id,school_id,class_kind,checkpoint,mode,minimum) values (?,?,?,?,?,?)",
          tenantId,
          schoolId,
          gate.classKind(),
          gate.checkpoint().name(),
          gate.mode(),
          minimum(gate));
    }
  }

  private void replaceTenantGates(UUID tenantId, List<PaymentGateRule> gates) {
    sql.execute("delete from enrollment.tenant_payment_gate where tenant_id=?", tenantId);
    for (var gate : gates) {
      if ("NONE".equals(gate.mode())) continue;
      sql.execute(
          "insert into enrollment.tenant_payment_gate"
              + " (tenant_id,class_kind,checkpoint,mode,minimum) values (?,?,?,?,?)",
          tenantId,
          gate.classKind(),
          gate.checkpoint().name(),
          gate.mode(),
          minimum(gate));
    }
  }

  private record PolicySnapshot(
      boolean inheritTenantDefault,
      boolean depositBeforeSign,
      boolean tuitionRequiresSigned,
      boolean receiptRequiresReview,
      boolean blockConsumedServiceFeeRefund,
      boolean serviceFeeOverride,
      List<PaymentGateRule> gates) {
    private PolicySnapshot {
      gates = gates == null ? List.of() : List.copyOf(gates);
    }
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
