package org.teraschool.teaching.api;

import java.util.UUID;

/** 确认预进班并正式入班：需要幂等身份与打开记录时读取的版本。 */
public record ConfirmPreassignment(UUID requestId, Long expectedVersion) {}
