package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

public interface AdmissionPolicy {
  record PaymentGateRule(
      String classKind, AdmissionGate.Checkpoint checkpoint, String mode, String minimum) {}

  record AdmissionPolicyView(
      long version,
      boolean depositBeforeSign,
      boolean tuitionRequiresSigned,
      boolean receiptRequiresReview,
      boolean canManage,
      List<PaymentGateRule> gates,
      boolean blockConsumedServiceFeeRefund,
      String policySource,
      String paymentGateSource,
      String serviceFeeRefundSource,
      long tenantVersion,
      boolean canManageTenantDefaults) {}

  record AdmissionPolicyUpdate(
      Long expectedVersion,
      boolean depositBeforeSign,
      boolean tuitionRequiresSigned,
      boolean receiptRequiresReview,
      List<PaymentGateRule> gates,
      Boolean blockConsumedServiceFeeRefund) {
    public AdmissionPolicyUpdate(
        Long expectedVersion,
        boolean depositBeforeSign,
        boolean tuitionRequiresSigned,
        boolean receiptRequiresReview,
        List<PaymentGateRule> gates) {
      this(
          expectedVersion,
          depositBeforeSign,
          tuitionRequiresSigned,
          receiptRequiresReview,
          gates,
          null);
    }
  }

  record AdmissionPolicyVersion(
      UUID id, long version, String action, String occurredAt, UUID restoredFrom) {}

  record AdmissionPolicyImpact(
      List<SchoolImpact> affectedSchools, List<String> changedSettings, String effectBoundary) {}

  record SchoolImpact(UUID id, String name) {}

  record PaymentExceptionInput(
      String classKind,
      AdmissionGate.Checkpoint checkpoint,
      String expiresOn,
      Integer lessonLimit,
      String reason) {}

  record PaymentExceptionView(
      UUID id,
      String classKind,
      AdmissionGate.Checkpoint checkpoint,
      String expiresOn,
      Integer lessonLimit,
      int used,
      String reason,
      boolean active) {}

  record EnrollmentRules(boolean signed, boolean canGrant, List<PaymentExceptionView> exceptions) {}

  AdmissionPolicyView policy(UUID schoolId);

  AdmissionPolicyView tenantDefaults();

  AdmissionPolicyView update(UUID schoolId, AdmissionPolicyUpdate input);

  AdmissionPolicyView updateTenantDefaults(AdmissionPolicyUpdate input);

  AdmissionPolicyView inheritTenantDefaults(UUID schoolId, Long expectedVersion);

  List<AdmissionPolicyVersion> history(UUID schoolId);

  List<AdmissionPolicyVersion> tenantHistory();

  AdmissionPolicyView restore(UUID schoolId, UUID historyId, Long expectedVersion);

  AdmissionPolicyView restoreTenant(UUID historyId, Long expectedVersion);

  AdmissionPolicyImpact preview(UUID schoolId, AdmissionPolicyUpdate input);

  AdmissionPolicyImpact previewTenantDefaults(AdmissionPolicyUpdate input);

  EnrollmentRules enrollmentRules(UUID enrollmentId);

  PaymentExceptionView grant(UUID enrollmentId, PaymentExceptionInput input);

  void revoke(UUID enrollmentId, UUID exceptionId);
}
