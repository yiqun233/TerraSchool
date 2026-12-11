package org.teraschool.teaching.api;

import java.util.UUID;

/** 登记预进班：幂等身份、报名、目标班与备注。 */
public record CreatePreassignment(UUID requestId, UUID enrollmentId, UUID classId, String note) {}
