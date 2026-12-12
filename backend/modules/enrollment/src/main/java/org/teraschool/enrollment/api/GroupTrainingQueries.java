package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/** 团体培训付款与分摊的只读查询。 */
public interface GroupTrainingQueries {
  /** 班级的团体付款单，按发生日期倒序；班级不是团体培训时拒绝。 */
  List<GroupPaymentView> groupPayments(UUID classId);

  /** 单张付款单的分摊明细。 */
  List<GroupAllocationView> groupAllocations(UUID paymentId);

  /** 按当前成员重算的分摊影响预览，不改变账面。 */
  GroupImpactPreview groupImpact(UUID paymentId, String method);
}
