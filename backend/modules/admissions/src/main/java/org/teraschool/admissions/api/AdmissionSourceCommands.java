package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

/** 来源分类维护与学校可用项配置。 */
public interface AdmissionSourceCommands {
  record AdmissionSourceCategoryCreate(
      UUID requestId, UUID parentId, String code, String name, int displayOrder) {}

  record AdmissionSourceCategoryUpdate(
      String name, Boolean active, Integer displayOrder, Long expectedVersion) {}

  record AdmissionSourceOptionsReplace(
      UUID schoolId, Long expectedVersion, List<UUID> categoryIds) {}

  /** 移动来源分类树节点；调用方须先展示影响预览并提交确认数量。 */
  record AdmissionSourceCategoryMove(
      UUID targetParentId, Long expectedVersion, Long confirmedAffectedCustomerCount) {}

  /** 按单个来源分类批量改客户历史归因；调用方须展示影响并提交确认数量。 */
  record CustomerSourceReassignment(
      UUID requestId,
      UUID targetCategoryId,
      Long expectedSourceCategoryVersion,
      Long expectedTargetCategoryVersion,
      Long confirmedAffectedCustomerCount) {}

  /** 批量导入必须携带刚预览的令牌，并一次确认全部有效行。 */
  record SourceCategoryImport(
      UUID requestId,
      List<AdmissionSourceQueries.SourceCategoryImportRow> rows,
      String previewToken,
      Integer confirmedRows) {}

  AdmissionSourceQueries.AdmissionSourceCategoryView create(AdmissionSourceCategoryCreate command);

  AdmissionSourceQueries.AdmissionSourceCategoryView update(
      UUID id, AdmissionSourceCategoryUpdate command);

  long replaceSchoolOptions(AdmissionSourceOptionsReplace command);

  AdmissionSourceQueries.AdmissionSourceCategoryView move(
      UUID id, AdmissionSourceCategoryMove command);

  AdmissionSourceQueries.CustomerSourceReassignmentResult reassignCustomers(
      UUID sourceCategoryId, CustomerSourceReassignment command);

  AdmissionSourceQueries.SourceCategoryImportResult importCategories(SourceCategoryImport command);
}
