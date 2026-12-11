package org.teraschool.admissions.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * 客户资源与转化统计：按渠道或归属员工分组，返回登记数、有效咨询数、转学员数与转化率。
 *
 * <p>统计区间按学校本地日历日含首含尾；登记数取客户创建时间、有效咨询数取有效咨询时间、转学员数取转学员关系创建时间落在区间内的去重客户。
 * 数据范围与该账号看到的客户列表同一口径，不包含已合并删除的客户。
 */
public record CustomerStatistics(
    String groupBy, String from, String to, List<Group> groups, Group total) {

  public CustomerStatistics {
    groups = groups == null ? List.of() : List.copyOf(groups);
  }

  /** 一行统计；key 为空表示「未登记渠道」或「未分配」分组，合计行的 key 也为空。 */
  public record Group(
      UUID key,
      String label,
      long registered,
      long effectiveConsult,
      long converted,
      BigDecimal conversionRate) {}

  public interface Queries {
    /** groupBy 仅接受 CHANNEL 或 OWNER；from/to 为 YYYY-MM-DD，缺省为当月第一天至今天。 */
    CustomerStatistics statistics(UUID schoolId, String from, String to, String groupBy);
  }

  /** 导出结果：文件名为业务可读名称，csv 已含 UTF-8 BOM 与转义。 */
  public record Export(String fileName, String csv) {}

  public interface Exports {
    /** 与查询同一口径、同一区间校验；导出动作写客户审计。 */
    Export exportCsv(UUID schoolId, String from, String to, String groupBy);
  }
}
