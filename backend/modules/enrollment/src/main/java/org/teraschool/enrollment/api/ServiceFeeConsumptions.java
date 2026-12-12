package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 服务费消费登记与独立审核。
 *
 * <p>消费必须落在具体服务费项目上，累计不得超过项目原额扣除已退与已批准消费后的余额；登记人与审核人必须不同。 金额与日期是十进制/YYYY-MM-DD 字符串，与报名域其它视图保持一致。
 */
public interface ServiceFeeConsumptions {
  ServiceFeeConsumptionEntry register(UUID enrollmentId, ServiceFeeConsumptionRegister command);

  ServiceFeeConsumptionEntry review(UUID id, ServiceFeeConsumptionReview command);

  List<ServiceFeeConsumptionEntry> list(UUID schoolId, String status, String from, String to);

  List<ServiceFeeConsumptionEntry> byEnrollment(UUID enrollmentId);

  /** itemId 为空时由服务端在唯一项目上推断；requestId 用于幂等重放。 */
  record ServiceFeeConsumptionRegister(
      UUID itemId, String amount, String consumedOn, String memo, UUID requestId) {}

  /** decision 取 APPROVE 或 REJECT；审核说明必填。 */
  record ServiceFeeConsumptionReview(String decision, String reason, Long version) {}

  record ServiceFeeConsumptionEntry(
      UUID id,
      UUID enrollmentId,
      UUID itemId,
      String itemName,
      String amount,
      String consumedOn,
      String status,
      String memo,
      String reviewReason,
      UUID reviewedBy,
      String reviewedAt,
      UUID createdBy,
      String createdAt,
      long version) {}
}
