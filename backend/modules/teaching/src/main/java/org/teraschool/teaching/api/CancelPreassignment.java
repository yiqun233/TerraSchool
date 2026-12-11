package org.teraschool.teaching.api;

import java.util.UUID;

/** 撤销待审核的预进班：需要幂等身份与打开记录时读取的版本。 */
public record CancelPreassignment(UUID requestId, Long expectedVersion) {}
