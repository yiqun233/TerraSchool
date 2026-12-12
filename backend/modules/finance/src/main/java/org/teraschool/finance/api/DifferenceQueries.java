package org.teraschool.finance.api;

import java.util.List;
import java.util.UUID;

/** 差额台账查询：按学校、状态、财务月区间与来源类型筛选。 */
public interface DifferenceQueries {
  List<DifferenceView> list(
      UUID schoolId, String status, String from, String to, String sourceType);

  String exportCsv(UUID schoolId, String status, String from, String to, String sourceType);
}
