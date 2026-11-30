package org.teraschool.funds.api;

import java.util.UUID;

public interface FormalReceipts {
  record FormalReceiptTemplate(long revision, String title, String footer) {}

  record PublishReceiptTemplate(Long expectedRevision, String title, String footer) {}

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

  FormalReceiptView receipt(UUID id);

  FormalReceiptView review(UUID id);

  FormalReceiptView issueReceipt(UUID id);

  FormalReceiptView refund(UUID id);

  FormalReceiptView issueRefund(UUID id);

  ReceiptOriginal download(UUID id, boolean refund);
}
