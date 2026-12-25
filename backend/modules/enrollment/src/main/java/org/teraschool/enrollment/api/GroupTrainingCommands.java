package org.teraschool.enrollment.api;

import java.util.UUID;

/** 团体培训付款的登记与重算命令。 */
public interface GroupTrainingCommands {
  record GroupReturnLimit(UUID enrollmentId, String maximum, String evidence) {}

  void confirmReturnLimit(UUID paymentId, GroupReturnLimit command);

  /** 登记付款并立即按当前成员分摊；同一 request_id 重放返回原结果。 */
  GroupPaymentView recordGroupPayment(UUID classId, RecordGroupPayment command);

  /** 成员变动后按人数或课时重算分摊；同一 request_id 重放返回当前分摊。 */
  GroupPaymentView reallocateGroupPayment(UUID paymentId, ReallocateGroupPayment command);
}
