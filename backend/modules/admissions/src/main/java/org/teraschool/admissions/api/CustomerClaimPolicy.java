package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

/** 学校级公海认领方式、角色范围和数量限制。零表示不限制。 */
public record CustomerClaimPolicy(
    UUID schoolId,
    String mode,
    List<Role> availableRoles,
    List<UUID> eligibleRoleIds,
    int maxOwned,
    int dailyClaimLimit,
    long version) {
  public record Role(UUID id, String name) {}
}
