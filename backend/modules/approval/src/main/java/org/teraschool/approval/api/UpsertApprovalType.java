package org.teraschool.approval.api;

import java.util.UUID;

/** 维护某学校的审批类型目录；{@code requestId} 为幂等请求号，{@code expectedVersion} 为空表示新建。 */
public record UpsertApprovalType(
    UUID requestId,
    UUID schoolId,
    String action,
    String name,
    String description,
    String domain,
    Boolean active,
    Long expectedVersion) {}
