package org.teraschool.funds.api;

public interface ReceiptReviewCommands {
  ReceiptReviewDetail delegate(DelegateReview command);

  ReceiptReviewDetail withdraw(WithdrawReceiptReview command);

  ReceiptReviewBatchResult confirmBatch(ConfirmReceiptReviews command);

  ReceiptReviewDetail correctReviewDate(CorrectReceiptReviewDate command);
}
