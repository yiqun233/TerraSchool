package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/** 整体替换某价格版本的校区差异价；课程明细为空时按主课程生成一条。 */
public record SaveCampusPrices(
    UUID requestId, Long expectedVersion, List<CampusPriceInput> campuses) {
  public SaveCampusPrices {
    campuses = campuses == null ? List.of() : List.copyOf(campuses);
  }

  public record CampusPriceInput(
      UUID campusId,
      String price,
      String hours,
      String serviceFee,
      List<CampusCourseInput> courses) {
    public CampusPriceInput {
      courses = courses == null ? List.of() : List.copyOf(courses);
    }
  }

  public record CampusCourseInput(UUID curriculumId, String hours, String amount) {}
}
