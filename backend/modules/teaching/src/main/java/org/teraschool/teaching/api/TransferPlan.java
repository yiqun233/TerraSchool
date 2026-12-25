package org.teraschool.teaching.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

public record TransferPlan(
    TransferClassMember transfer,
    UUID targetEnrollmentId,
    UUID targetApprovalId,
    LocalDate effectiveOn,
    String strategy,
    BigDecimal hours,
    boolean independent,
    String terms,
    UUID specialApprovalId,
    String debtTerms,
    BigDecimal settlement) {
  public TransferPlan(
      TransferClassMember transfer,
      UUID targetEnrollmentId,
      UUID targetApprovalId,
      LocalDate effectiveOn,
      String strategy,
      BigDecimal hours,
      boolean independent,
      String terms) {
    this(
        transfer,
        targetEnrollmentId,
        targetApprovalId,
        effectiveOn,
        strategy,
        hours,
        independent,
        terms,
        null,
        null,
        null);
  }

  public record TransferPlanView(
      UUID id,
      UUID enrollmentId,
      UUID targetEnrollmentId,
      UUID fromClass,
      UUID toClass,
      LocalDate effectiveOn,
      String strategy,
      BigDecimal outHours,
      BigDecimal inHours,
      BigDecimal credit,
      BigDecimal delta,
      BigDecimal debt,
      BigDecimal paidCredit,
      BigDecimal releasable,
      BigDecimal internalAmount,
      boolean independent,
      String terms,
      String reason,
      String state,
      UUID transferId,
      UUID applicant,
      UUID reviewer,
      String reference,
      UUID specialApprovalId,
      String debtTerms,
      BigDecimal settlement,
      UUID schoolId,
      UUID targetSchool,
      UUID approvalId,
      UUID targetApprovalId) {}

  public record TransferDecision(String action, String reference) {}
}
