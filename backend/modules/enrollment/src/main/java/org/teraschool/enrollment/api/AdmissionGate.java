package org.teraschool.enrollment.api;

import java.time.LocalDate;
import java.util.UUID;

/** 签约、收款和教务共用的校规。业务写入方在学校授权锁及当前租户事务内调用。 */
public interface AdmissionGate {
  enum Checkpoint {
    HOLD,
    JOIN,
    START
  }

  void verifyCollection(UUID schoolId, UUID studentId, UUID enrollmentId, String purpose);

  void verifyAllocation(EnrollmentAccess.EnrollmentRef enrollment);

  boolean receiptNeedsReview(UUID schoolId);

  boolean blocksConsumedServiceFeeRefund(UUID schoolId);

  /** 草稿检查不计次。START 实际确认时传入课次，放行次数随授课确认一同提交。 */
  boolean permits(
      EnrollmentAccess.EnrollmentRef enrollment,
      String classType,
      Checkpoint checkpoint,
      LocalDate on,
      UUID lessonId);
}
