package org.teraschool.approval.api;

import java.util.UUID;

/** 审批审计事件行。 */
public record ApprovalEventRow(
    UUID id,
    UUID requestId,
    UUID schoolId,
    String action,
    UUID actorId,
    String actorName,
    String amount,
    String changedFields,
    String traceId,
    String at) {}
