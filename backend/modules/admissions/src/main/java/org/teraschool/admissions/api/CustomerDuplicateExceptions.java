package org.teraschool.admissions.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 重复录入例外审计：手工建档与批量导入的强制建档都来自 audit.customer_event 的 DUPLICATE_OVERRIDE。 */
public interface CustomerDuplicateExceptions {
  record DuplicateExceptionEvent(
      UUID id,
      Instant happenedAt,
      UUID customerId,
      String customerName,
      UUID operatorId,
      String operatorName,
      String reason,
      String source) {}

  record DuplicateExceptionOperator(UUID id, String name) {}

  record DuplicateExceptionPage(
      List<DuplicateExceptionEvent> items,
      List<DuplicateExceptionOperator> operators,
      int page,
      int size,
      boolean hasMore) {}

  record DuplicateExceptionExport(String fileName, String csv) {}

  /** source 取 MANUAL、IMPORT 或 null（全部）；from/to 为自然日（Asia/Shanghai），缺省最近 30 天。 */
  DuplicateExceptionPage search(
      UUID schoolId, String from, String to, UUID operatorId, String source, int page, int size);

  /** 按同一筛选条件导出最多 5000 行；导出不写审计，查看本身在授权范围内。 */
  DuplicateExceptionExport exportCsv(
      UUID schoolId, String from, String to, UUID operatorId, String source);
}
