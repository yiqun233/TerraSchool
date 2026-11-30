package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/**
 * 设置产品包含的课程（覆盖式）。
 *
 * <p>第一门课程成为产品主课程。各课程课时及费用在发布下一价格版本时校验并冻结。
 */
public record SetProductCurricula(
    UUID requestId, Long expectedVersion, List<CurriculumLine> items) {
  public SetProductCurricula {
    items = items == null ? List.of() : List.copyOf(items);
  }

  /** 一门课程及其课时。 */
  public record CurriculumLine(UUID curriculumId, String hours, String amount) {
    public CurriculumLine(UUID curriculumId, String hours) {
      this(curriculumId, hours, null);
    }
  }
}
