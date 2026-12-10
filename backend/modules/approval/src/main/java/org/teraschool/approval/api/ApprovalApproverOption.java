package org.teraschool.approval.api;

import java.util.UUID;

/** 当前学校具备审批权限的角色或指定账号。 */
public record ApprovalApproverOption(String type, UUID id, String name) {}
