package org.teraschool.funds.api;

public interface ReceiptReviewCommands {
  ReceiptReviewBatchResult confirmBatch(ConfirmReceiptReviews command);

  ReceiptReviewDetail correctReviewDate(CorrectReceiptReviewDate command);
}
