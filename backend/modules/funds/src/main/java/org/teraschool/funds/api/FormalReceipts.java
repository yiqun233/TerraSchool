package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

public interface FormalReceipts {
  record FormalReceiptTemplate(long revision, String title, String footer) {}

  record PublishReceiptTemplate(Long expectedRevision, String title, String footer) {}

  record ReceiptTemplateScope(
      UUID unitId,
      String unitName,
      String unitKind,
      long revision,
      String title,
      String contact,
      String footer,
      boolean inheritSchoolTemplate,
      boolean inheritContractParty,
      String signingParty) {}

  record ReceiptTemplateCatalog(ReceiptTemplateScope school, List<ReceiptTemplateScope> campuses) {
    public ReceiptTemplateCatalog {
      campuses = campuses == null ? List.of() : List.copyOf(campuses);
    }
  }

  record PublishReceiptTemplateVersion(
      Long expectedRevision,
      String title,
      String contact,
      String footer,
      boolean inheritSchoolTemplate,
      boolean inheritContractParty,
      String signingParty) {}

  record PreviewReceiptTemplate(
      String title,
      String contact,
      String footer,
      boolean inheritSchoolTemplate,
      boolean inheritContractParty,
      String signingParty) {}

  record FormalReceiptView(
      String number,
      String status,
      boolean requiresReview,
      boolean reviewed,
      boolean canIssue,
      boolean canReview,
      String voidReason,
      String refundedAmount,
      String sourceNumber) {}

  record ReceiptOriginal(String fileName, byte[] content) {}

  FormalReceiptTemplate template(UUID schoolId);

  FormalReceiptTemplate publish(UUID schoolId, PublishReceiptTemplate input);

  ReceiptTemplateCatalog catalog(UUID schoolId);

  ReceiptTemplateScope publish(UUID schoolId, UUID unitId, PublishReceiptTemplateVersion input);

  ReceiptOriginal preview(UUID schoolId, UUID unitId, PreviewReceiptTemplate input);

  FormalReceiptView receipt(UUID id);

  FormalReceiptView review(UUID id);

  FormalReceiptView issueReceipt(UUID id);

  FormalReceiptView refund(UUID id);

  FormalReceiptView issueRefund(UUID id);

  ReceiptOriginal download(UUID id, boolean refund);
}
