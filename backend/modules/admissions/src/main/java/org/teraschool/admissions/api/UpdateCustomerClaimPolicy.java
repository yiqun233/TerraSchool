package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

/** 版本化修改学校级公海认领策略。 */
public record UpdateCustomerClaimPolicy(
    UUID requestId,
    long expectedVersion,
    String mode,
    List<UUID> eligibleRoleIds,
    int maxOwned,
    int dailyClaimLimit,
    String reason) {}
