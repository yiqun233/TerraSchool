package org.teraschool.teaching.api;

import java.util.UUID;

/** 站内信按账号呈现；历史广播消息仍保留原有学校级已读语义。 */
public record NotificationView(
    UUID id,
    String kind,
    String title,
    String body,
    String createdAt,
    boolean read,
    String businessUrl,
    String todoStatus,
    UUID studentId) {}
