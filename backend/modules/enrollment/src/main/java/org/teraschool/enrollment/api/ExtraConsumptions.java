package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 额外消费单据：登记后待审核，审核通过写应收调整，驳回或冲销不得保留应收。
 *
 * <p>类别取最小集合 MATERIAL（教材）、ACTIVITY（活动）、OTHER（其他）；旧系统字典证据不足，暂不扩类别。
 */
public interface ExtraConsumptions {
  ExtraConsumptionEntry registerExtra(UUID enrollmentId, ExtraConsumptionRegister command);

  ExtraConsumptionEntry reviewExtra(UUID id, ExtraConsumptionReview command);

  List<ExtraConsumptionEntry> listExtra(UUID schoolId, String status, String from, String to);

  List<ExtraConsumptionEntry> byEnrollmentExtra(UUID enrollmentId);

  /** classId/lessonId 可空；两者都填时必须属于同一班级且与报名同校。 */
  record ExtraConsumptionRegister(
      String category,
      UUID classId,
      UUID lessonId,
      String amount,
      String occurredOn,
      String memo,
      UUID requestId) {}

  record ExtraConsumptionReview(String decision, String reason, Long version) {}

  record ExtraConsumptionEntry(
      UUID id,
      UUID enrollmentId,
      UUID classId,
      UUID lessonId,
      String category,
      String amount,
      String occurredOn,
      String status,
      String memo,
      String reviewReason,
      UUID reviewedBy,
      String reviewedAt,
      UUID createdBy,
      String createdAt,
      long version) {}
}
