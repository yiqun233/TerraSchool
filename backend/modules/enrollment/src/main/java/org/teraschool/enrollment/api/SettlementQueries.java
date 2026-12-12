package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/** 结算试算与调整留痕的只读查询，供报名详情与财务区共用。 */
public interface SettlementQueries {
  /** 按模式 4/5 试算退课后实际费用；锁月不阻断预览，只在结果里标记锁定月份。 */
  SettlementPreview settlementPreview(UUID enrollmentId, String mode);

  /** 该报名按时间倒序的结算调整记录。 */
  List<SettlementAdjustmentView> settlementAdjustments(UUID enrollmentId);
}
