package org.teraschool.server.reports;

import java.util.List;
import java.util.UUID;

/** 顾问业绩对账（K19-01）的读模型：按顾问或校区汇总报名、实收、退费、净实收与提成。 */
public final class AdvisorPerformance {
  private AdvisorPerformance() {}

  /** 一行业绩；提成基数取报名金额（ENROLLED）或净实收（COLLECTED），没有规则时 commission 为 0 并标 noRule。 */
  public record AdvisorRow(
      String consultantId,
      String consultantName,
      String campusId,
      String campusName,
      int enrollments,
      String enrollAmount,
      String collected,
      String refunded,
      String netCollected,
      String commissionRate,
      String commission,
      boolean noRule) {}

  /** 一次对账结果；total* 为各行合计，basis 是本次实际使用的提成基数。 */
  public record AdvisorReport(
      UUID schoolId,
      String schoolName,
      String from,
      String to,
      String groupBy,
      String basis,
      List<AdvisorRow> rows,
      String totalEnrollAmount,
      String totalCollected,
      String totalRefunded,
      String totalNetCollected,
      String totalCommission,
      boolean noRule) {}

  /** 对账页学校下拉项；只有本人业绩权限的顾问也靠它选校。 */
  public record SchoolBrief(UUID id, String name) {}

  /** 一条顾问提成规则；rate 为 0~1 的比例。 */
  public record CommissionRuleView(
      UUID id,
      UUID schoolId,
      String schoolName,
      String rate,
      String basis,
      String effectiveFrom,
      UUID createdBy,
      String createdByLogin,
      String createdAt,
      long version) {}

  /** 新增或修改提成规则；新增要求 requestId，修改要求 expectedVersion。 */
  public record SaveCommissionRule(
      UUID schoolId,
      String rate,
      String basis,
      String effectiveFrom,
      UUID requestId,
      Long expectedVersion) {}
}
