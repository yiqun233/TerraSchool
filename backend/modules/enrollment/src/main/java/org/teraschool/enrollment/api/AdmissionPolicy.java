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
      boolean blockConsumedServiceFeeRefund) {}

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

  AdmissionPolicyView update(UUID schoolId, AdmissionPolicyUpdate input);

  EnrollmentRules enrollmentRules(UUID enrollmentId);

  PaymentExceptionView grant(UUID enrollmentId, PaymentExceptionInput input);

  void revoke(UUID enrollmentId, UUID exceptionId);
}
