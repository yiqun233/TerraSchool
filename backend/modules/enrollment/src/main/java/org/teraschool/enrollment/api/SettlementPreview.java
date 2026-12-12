package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 结算试算：按模式 4/5 把报名原价、优惠、已消费课时与历史退款还原成“退课后实际费用”，
 * 并把剩余应收与尾差摊开给财务核对。本记录只读，不改变任何账面金额。
 *
 * <p>模式 4 以报名为范围：单价＝（原价−优惠−已退金额）÷（总课时−已退课时）；
 * 模式 5 以课程行为范围：单价＝（课程行金额−该行已退金额）÷（课程课时−该行已退课时），
 * 报名级优惠不摊进模式 5 的课程单价。两种口径与退课时金额算法保持一致，试算只复算不复写。
 */
public record SettlementPreview(
    UUID enrollmentId,
    UUID schoolId,
    UUID studentId,
    int mode,
    String modeLabel,
    String originalPrice,
    String discount,
    String netPrice,
    String purchasedHours,
    String cancelledHours,
    String consumedHours,
    String remainingHours,
    String consumedAmount,
    String refundedAmount,
    String unitPrice,
    String actualFee,
    String receivable,
    String difference,
    String serviceFee,
    String serviceFeeRefunded,
    boolean periodLocked,
    String financePeriod,
    List<CourseBasis> courses,
    List<RefundBasis> refunds) {
  public SettlementPreview {
    courses = List.copyOf(courses);
    refunds = List.copyOf(refunds);
  }

  /** 模式 5 的课程行依据：净课时、净金额与该行折算单价；模式 4 也返回行明细供对照。 */
  public record CourseBasis(
      UUID curriculumId,
      String curriculumName,
      String hours,
      String amount,
      String cancelledHours,
      String cancelledAmount,
      String netHours,
      String netAmount,
      String unitPrice) {}

  /** 每笔退款的计算依据：退款前后的净金额与该范围当时的折算单价。 */
  public record RefundBasis(
      UUID cancellationId,
      String appliedOn,
      String hours,
      String amount,
      String reason,
      String basis,
      String unitPrice,
      String amountBefore,
      String amountAfter) {}
}
