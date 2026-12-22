package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

public record DiscountTerms(String mode, boolean allowAfterPromotion, List<RoleFloor> floors) {
  public record RoleFloor(UUID roleId, String minimumRate) {}

  public record DiscountRole(UUID id, String name) {}

  public DiscountTerms {
    floors = floors == null ? List.of() : List.copyOf(floors);
  }
}
