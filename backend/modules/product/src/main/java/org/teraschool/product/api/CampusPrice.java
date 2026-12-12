package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/** 价格版本的校区差异价：同一版本按校区覆盖课程、课时与金额。 */
public record CampusPrice(
    UUID priceVersionId,
    UUID campusId,
    String campusName,
    String price,
    String hours,
    String serviceFee,
    List<PriceCourse> courses) {
  public CampusPrice {
    courses = courses == null ? List.of() : List.copyOf(courses);
  }
}
