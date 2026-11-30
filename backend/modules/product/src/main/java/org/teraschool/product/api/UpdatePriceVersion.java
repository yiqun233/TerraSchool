package org.teraschool.product.api;

import java.util.List;

/** 修改仍为草稿的价格版本；已发布版本不可修改。 */
public record UpdatePriceVersion(
    Long expectedVersion,
    String price,
    String hours,
    String serviceFee,
    Integer settlementMode,
    Integer studyDays,
    String effectiveFrom,
    String effectiveTo,
    List<PriceServiceFee> serviceFeeItems) {
  public UpdatePriceVersion(
      Long expectedVersion,
      String price,
      String hours,
      String serviceFee,
      Integer settlementMode,
      Integer studyDays,
      String effectiveFrom,
      String effectiveTo) {
    this(
        expectedVersion,
        price,
        hours,
        serviceFee,
        settlementMode,
        studyDays,
        effectiveFrom,
        effectiveTo,
        null);
  }
}
