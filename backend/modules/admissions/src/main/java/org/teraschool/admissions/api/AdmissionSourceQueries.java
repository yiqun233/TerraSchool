package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

/** 客户来源分类树及学校可用项；与招生渠道实体分别维护。 */
public interface AdmissionSourceQueries {
  record AdmissionSourceCategoryView(
      UUID id,
      UUID parentId,
      int level,
      String code,
      String name,
      int displayOrder,
      boolean active,
      boolean availableInSchool,
      long version) {}

  record AdmissionSourceTreeView(
      List<AdmissionSourceCategoryView> items,
      long schoolConfigurationVersion,
      boolean canManageCatalog) {}

  record CustomerSourceOption(UUID id, UUID parentId, int level, String code, String name) {}

  /** 移动分类前的影响预览；只返回数量，不暴露客户身份。 */
  record CategoryMoveImpact(
      UUID categoryId,
      UUID currentParentId,
      UUID targetParentId,
      int currentLevel,
      int targetLevel,
      int subtreeCategoryCount,
      long affectedCustomerCount,
      long expectedVersion) {}

  /** 批量调整客户历史归因的预览；返回数量，不暴露客户身份。 */
  record CustomerSourceReassignmentImpact(
      long affectedCustomerCount,
      long unavailableSchoolCustomerCount,
      long sourceCategoryVersion,
      long targetCategoryVersion) {}

  record CustomerSourceReassignmentResult(
      UUID sourceCategoryId,
      UUID targetCategoryId,
      long reassignedCustomerCount,
      boolean replayed) {}

  record SourceCategoryImportRow(
      String code, String parentCode, String name, String displayOrder) {}

  record SourceCategoryImportPreviewRequest(List<SourceCategoryImportRow> rows) {}

  record SourceCategoryImportRowResult(
      int rowNumber,
      String code,
      String parentCode,
      String name,
      int displayOrder,
      Integer level,
      List<String> issues) {}

  record SourceCategoryImportPreview(
      int totalRows,
      int validRows,
      int invalidRows,
      String previewToken,
      List<SourceCategoryImportRowResult> rows) {}

  record SourceCategoryImportResult(int importedCount, boolean replayed) {}

  AdmissionSourceTreeView tree(UUID schoolId);

  List<CustomerSourceOption> customerOptions(UUID schoolId);

  /** 角色配置选项：授权管理员可查看本校全部可用分类，不受操作者本人客户数据范围缩窄。 */
  List<CustomerSourceOption> roleCustomerOptions(UUID schoolId);

  CategoryMoveImpact previewMove(UUID id, UUID targetParentId);

  CustomerSourceReassignmentImpact previewCustomerReassignment(
      UUID sourceCategoryId, UUID targetCategoryId);

  SourceCategoryImportPreview previewImport(SourceCategoryImportPreviewRequest request);
}
