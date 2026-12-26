package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 报名原售价纠错：更正课程行原价与整单优惠，差额回记原报名月。
 *
 * <p>差额写入 finance.difference_ledger 的 PRICE_CORRECTION 来源，跨期锁月直接拒绝；每次更正 留操作人、原因与前后值。
 */
public interface PriceCorrections {
  PriceCorrectionView correct(UUID enrollmentId, CorrectEnrollmentPrice command);

  List<PriceCorrectionView> corrections(UUID enrollmentId);

  record CorrectEnrollmentPrice(
      UUID requestId,
      Long expectedVersion,
      UUID courseId,
      String correctedAmount,
      String correctedDiscount,
      String reason,
      UUID approvalId) {
    public CorrectEnrollmentPrice(
        UUID requestId,
        Long expectedVersion,
        UUID courseId,
        String correctedAmount,
        String correctedDiscount,
        String reason) {
      this(requestId, expectedVersion, courseId, correctedAmount, correctedDiscount, reason, null);
    }
  }

  record PriceCorrectionView(
      UUID id,
      UUID enrollmentId,
      UUID courseId,
      String courseName,
      String previousAmount,
      String correctedAmount,
      String previousDiscount,
      String correctedDiscount,
      String differenceAmount,
      String differencePeriod,
      String reason,
      UUID correctedBy,
      String correctedAt) {}
}
