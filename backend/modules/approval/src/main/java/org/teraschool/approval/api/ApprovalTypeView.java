package org.teraschool.approval.api;

import java.util.UUID;

/** 审批类型目录项：动作枚举语义、显示名、说明、业务域与启停状态。 */
public record ApprovalTypeView(
    UUID schoolId,
    String action,
    String name,
    String description,
    String domain,
    boolean active,
    long version,
    boolean configured) {}
