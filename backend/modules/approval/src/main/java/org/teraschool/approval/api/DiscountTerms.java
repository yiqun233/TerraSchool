package org.teraschool.approval.api;

import java.util.List;
import java.util.UUID;

public record DiscountTerms(
    String mode,
    boolean allowAfterPromotion,
    List<RoleFloor> floors,
    Boolean allowSpecialStack,
    List<PriceFloor> priceFloors) {
  public record PriceFloor(
      String scope,
      UUID targetId,
      String minimumAmount,
      String minimumRate,
      boolean allowException) {}

  public DiscountTerms(String mode, boolean allowAfterPromotion, List<RoleFloor> floors) {
    this(mode, allowAfterPromotion, floors, false, List.of());
  }

  public record RoleFloor(UUID roleId, String minimumRate) {}

  public record DiscountRole(UUID id, String name) {}

  public DiscountTerms {
    allowSpecialStack = Boolean.TRUE.equals(allowSpecialStack);
    priceFloors = priceFloors == null ? List.of() : List.copyOf(priceFloors);
    floors = floors == null ? List.of() : List.copyOf(floors);
  }
}
