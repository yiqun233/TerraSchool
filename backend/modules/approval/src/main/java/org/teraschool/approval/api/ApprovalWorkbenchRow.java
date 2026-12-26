package org.teraschool.approval.api;

import java.time.LocalDate;
import java.util.UUID;

/**
 * 工作台行：在审批单基础上补充申请人、学员、当前节点审批人与未读标记。
 *
 * <p>{@code unread} 只对「待我审批」有意义：当前节点派给我且我尚未在时间线中读过。
 */
public record ApprovalWorkbenchRow(
    UUID id,
    UUID schoolId,
    String action,
    UUID enrollmentId,
    String studentName,
    String amount,
    String reason,
    String status,
    UUID requestedBy,
    String requestedByName,
    UUID decidedBy,
    String decidedByName,
    String decisionNote,
    String usedAt,
    long version,
    String createdAt,
    LocalDate requestedUntil,
    int currentStage,
    int stageCount,
    Long policyVersion,
    UUID promotionId,
    String couponCode,
    String currentApprover,
    boolean unread,
    String executionStatus,
    java.util.List<RefundLifecycle.Payment> payments,
    String paymentStatus) {}
