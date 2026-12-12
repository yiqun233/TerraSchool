package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 自选课一次性报价：先报价（DRAFT）、再确认（CONFIRMED），确认后用于登记报名。
 *
 * <p>金额由服务端按 课时 × 单价 计算，不接受调用方另传；课时 1–2000、单价大于零，只允许本校课程。 同一报价只能用于一条报名。
 */
public interface CustomQuotes {
  CustomQuoteView create(CreateCustomQuote command);

  CustomQuoteView confirm(UUID quoteId, ConfirmCustomQuote command);

  List<CustomQuoteView> quotes(UUID schoolId, UUID studentId);

  record CreateCustomQuote(
      UUID requestId,
      UUID schoolId,
      UUID studentId,
      UUID curriculumId,
      String hours,
      String unitPrice,
      String reason) {}

  record ConfirmCustomQuote(UUID requestId) {}

  record CustomQuoteView(
      UUID id,
      UUID schoolId,
      UUID studentId,
      String studentName,
      UUID curriculumId,
      String curriculumName,
      String hours,
      String unitPrice,
      String amount,
      String reason,
      String status,
      UUID approvedBy,
      UUID enrollmentId,
      String createdAt,
      String confirmedAt) {}
}
