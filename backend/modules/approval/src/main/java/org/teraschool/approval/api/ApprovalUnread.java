package org.teraschool.approval.api;

/** 未读待办角标：当前账号「待我审批」且未读的审批单数量。 */
public record ApprovalUnread(long pending) {}
