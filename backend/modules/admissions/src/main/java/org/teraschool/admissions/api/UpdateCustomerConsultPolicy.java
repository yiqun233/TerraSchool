package org.teraschool.admissions.api;

import java.util.UUID;

/** 版本化修改学校级有效咨询阈值；阈值只影响之后的跟进判定，不回改历史客户。 */
public record UpdateCustomerConsultPolicy(
    UUID requestId, long expectedVersion, int effectiveSeconds) {}
