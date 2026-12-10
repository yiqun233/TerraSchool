package org.teraschool.migration.api;

import java.util.List;
import java.util.UUID;

/** 旧库迁移：暂存和干跑可用，主体确认导入在安全契约完成前停用。 */
public interface LegacyMigration {
  MigrationReport stage(UUID schoolId, List<StageStudent> students, List<StageReceipt> receipts);

  /** 暂存旧员工附件及文件元数据清单；不读取旧库、不传输文件正文。 */
  LegacyPersonnelAttachments.Report stagePersonnelAttachments(
      UUID schoolId, LegacyPersonnelAttachments.Manifest manifest);

  /** 检查附件员工归属、旧文件元数据和提取器计算的内容摘要，不写业务附件。 */
  LegacyPersonnelAttachments.Report preflightPersonnelAttachments(UUID schoolId);

  /** 校验提取文件的大小和 SHA-256 后，通过统一私有附件服务幂等导入单个旧附件。 */
  LegacyPersonnelAttachments.Report importPersonnelAttachment(
      UUID schoolId, String legacyCode, byte[] content);

  MigrationReport dryRun(UUID schoolId);

  MigrationReport commit(UUID schoolId);

  /** 不写暂存或业务事实，且不能作为提交授权。 */
  LegacyPreflight.PreflightReport previewLegacyLoad(
      UUID schoolId, LegacyPreflight.PreflightRequest request);

  /** 批量导入期初余额与期初课时；逐行返回结果，按 batchId 幂等。 */
  OpeningImport.Report importOpenings(UUID schoolId, OpeningImport request);

  /** 按批次对账：应有值 vs 系统当前实际值，差额逐行列出。 */
  OpeningReconciliation reconcileOpenings(UUID schoolId, String batchId);
}
