package org.teraschool.teaching.api;

import java.util.UUID;

/** 同校即时转班指令。换价、跨课程与跨校须通过关联目标报名的转班计划办理。 */
public record TransferClassMember(
    UUID requestId,
    UUID expectedFromClassId,
    UUID toClassId,
    UUID toPriceVersionId,
    UUID approvalId,
    String reason) {}
