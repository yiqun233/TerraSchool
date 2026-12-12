package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

public interface EnrollmentContracts {
  record ContractTemplateVersion(
      UUID templateId,
      UUID schoolId,
      String name,
      long revision,
      String title,
      String terms,
      boolean allCampuses,
      List<UUID> campusIds,
      boolean allProducts,
      List<UUID> productIds,
      String status,
      boolean active,
      String layout) {
    public ContractTemplateVersion {
      campusIds = campusIds == null ? List.of() : List.copyOf(campusIds);
      productIds = productIds == null ? List.of() : List.copyOf(productIds);
    }
  }

  record ContractCampusOption(UUID id, String name) {}

  record ContractProductOption(UUID id, String name) {}

  record ContractSigningParty(
      UUID unitId, String unitName, String displayName, boolean inherited, long version) {}

  /**
   * Receipt issuance calls this inside its authorized tenant transaction to inherit the effective
   * school/campus contract signer without granting receipt users access to contract originals.
   */
  String effectiveSigningPartyForReceipt(UUID schoolId, UUID campusId);

  record ContractTemplateCatalog(
      List<ContractTemplateVersion> templates,
      List<ContractCampusOption> campuses,
      List<ContractProductOption> products,
      List<ContractSigningParty> signingParties,
      boolean canEdit,
      boolean canPreview,
      boolean canPublish) {
    public ContractTemplateCatalog {
      templates = List.copyOf(templates);
      campuses = List.copyOf(campuses);
      products = List.copyOf(products);
      signingParties = List.copyOf(signingParties);
    }
  }

  record SaveContractSigningParty(
      Long expectedVersion, String displayName, boolean inheritSchool) {}

  record SaveContractTemplateDraft(
      UUID templateId,
      Long expectedRevision,
      String name,
      String title,
      String terms,
      boolean allCampuses,
      List<UUID> campusIds,
      boolean allProducts,
      List<UUID> productIds,
      String layout) {
    public SaveContractTemplateDraft {
      campusIds = campusIds == null ? List.of() : List.copyOf(campusIds);
      productIds = productIds == null ? List.of() : List.copyOf(productIds);
    }
  }

  record PublishContractTemplateVersion(Long expectedRevision) {}

  record ContractTemplatePreviewRequest(
      UUID templateId, long revision, UUID enrollmentId, List<UUID> enrollmentIds) {
    public ContractTemplatePreviewRequest {
      enrollmentIds = enrollmentIds == null ? List.of() : List.copyOf(enrollmentIds);
    }
  }

  record ContractEnrollmentOption(
      UUID id,
      String productName,
      String enrollmentDate,
      String amount,
      UUID productId,
      UUID campusId,
      String campusName) {}

  record ContractTemplateOption(UUID id, String name, long revision) {}

  record ContractSummary(
      UUID id,
      String number,
      String status,
      Long templateRevision,
      String signedOn,
      String externalNumber,
      boolean generated,
      List<ContractEnrollmentOption> covered,
      String layout,
      int printCount,
      String lastPrintedAt,
      String kind,
      UUID convertedFrom,
      UUID convertedContractId) {}

  record ContractContext(
      boolean canWrite,
      boolean canPrecontract,
      List<ContractEnrollmentOption> options,
      List<ContractSummary> contracts,
      List<ContractTemplateOption> templates,
      UUID schoolId) {}

  record CreateContract(
      UUID requestId, List<UUID> enrollmentIds, UUID templateId, Long templateRevision) {}

  /** 预合同生成：覆盖报名与模板要求同正式合同，但不占用正式合同号段。 */
  record CreatePrecontract(
      UUID requestId, List<UUID> enrollmentIds, UUID templateId, Long templateRevision) {}

  /** 预合同转正式：同一 requestId 重放返回首次转换结果，一份预合同只能转一次。 */
  record ConvertPrecontract(UUID requestId) {}

  record ContractArchiveItem(
      UUID id,
      String number,
      String kind,
      String status,
      UUID schoolId,
      String schoolName,
      UUID studentId,
      String studentName,
      String campusName,
      String totalAmount,
      String signedOn,
      String layout,
      int printCount,
      String lastPrintedAt,
      UUID convertedFrom,
      UUID convertedContractId,
      String createdAt,
      String createdBy,
      Long templateRevision) {}

  record ContractArchivePage(List<ContractArchiveItem> items, int page, int size, long total) {
    public ContractArchivePage {
      items = List.copyOf(items);
    }
  }

  record ContractOriginal(String fileName, byte[] content) {}

  /** 合同打印登记：份数与用途用于交付追溯，同一 requestId 重放必须指纹一致。 */
  record RecordContractPrint(UUID requestId, Integer copies, String purpose) {}

  record ContractPrintRecord(
      UUID id,
      UUID contractId,
      String layout,
      int copies,
      String purpose,
      String printedAt,
      String printedBy) {}

  ContractPrintRecord recordPrint(UUID contractId, RecordContractPrint input);

  List<ContractPrintRecord> prints(UUID contractId);

  ContractTemplateCatalog templateCatalog(UUID schoolId);

  ContractTemplateVersion saveTemplateDraft(UUID schoolId, SaveContractTemplateDraft input);

  ContractTemplateVersion publishTemplate(
      UUID schoolId, UUID templateId, PublishContractTemplateVersion input);

  ContractSigningParty updateSigningParty(
      UUID schoolId, UUID unitId, SaveContractSigningParty input);

  ContractOriginal previewTemplate(UUID schoolId, ContractTemplatePreviewRequest input);

  ContractContext context(UUID enrollmentId);

  ContractSummary generate(UUID enrollmentId, CreateContract input);

  ContractSummary precontract(UUID enrollmentId, CreatePrecontract input);

  ContractSummary convert(UUID contractId, ConvertPrecontract input);

  /** 合同档案：按学校、kind 与派生状态筛选，含预合同的转换关系。 */
  ContractArchivePage archive(
      UUID schoolId, String kind, String status, String search, int page, int size);

  ContractSummary importSigned(
      UUID enrollmentId,
      UUID requestId,
      List<UUID> enrollmentIds,
      String signedOn,
      String externalNumber,
      byte[] pdf);

  ContractSummary recordSignature(UUID contractId, String signedOn, byte[] pdf);

  ContractOriginal download(UUID contractId, boolean signed);
}
