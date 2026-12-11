package org.teraschool.admissions.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * 主管团队工作跟踪看板：按客户负责人聚合区间内的登记、有效咨询、转学员与跟进。
 *
 * <p>可见范围与客户转化统计完全一致，因此顾问只看到自己、主管看到团队、租户管理员只看到本人与岗位范围； 跟进次数与最后跟进时间只统计区间内产生的跟进记录。
 */
public record CustomerTeamSummary(
    String from, String to, List<TeamSummaryRow> rows, TeamSummaryRow total) {
  public CustomerTeamSummary {
    rows = rows == null ? List.of() : List.copyOf(rows);
  }

  /** 一行一个负责人；ownerId 为空表示未分配客户，lastFollowupAt 为空表示区间内没有跟进。 */
  public record TeamSummaryRow(
      UUID ownerId,
      String ownerName,
      long registered,
      long effectiveConsult,
      long converted,
      BigDecimal conversionRate,
      long followupCount,
      String lastFollowupAt) {}

  public interface Queries {
    CustomerTeamSummary teamSummary(UUID schoolId, String from, String to);
  }

  /** 导出结果：文件名为业务可读名称，csv 已含 UTF-8 BOM 与转义。 */
  public record Export(String fileName, String csv) {}

  public interface Exports {
    Export exportCsv(UUID schoolId, String from, String to);
  }
}
