package org.teraschool.teaching.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** 未进班报名行：应收/已收/未收与建议班级。 */
public record UnassignedEnrollmentRow(
    UUID enrollmentId,
    String enrollmentNo,
    UUID studentId,
    String studentName,
    String enrollmentDate,
    BigDecimal dueAmount,
    BigDecimal receivedAmount,
    BigDecimal outstandingAmount,
    String studentType,
    List<SuggestedClassView> suggestedClasses) {
  public UnassignedEnrollmentRow {
    suggestedClasses = List.copyOf(suggestedClasses);
  }
}
