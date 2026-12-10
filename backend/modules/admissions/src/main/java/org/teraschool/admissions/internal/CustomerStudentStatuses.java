package org.teraschool.admissions.internal;

import java.util.List;
import org.teraschool.admissions.api.StatusOption;

/** 签约与在读状态沿用旧系统 6 个固定口径，列表、详情与维护视图共用同一份标签。 */
final class CustomerStudentStatuses {
  private static final List<StatusOption> OPTIONS =
      List.of(
          new StatusOption(0, "未签约"),
          new StatusOption(1, "已签约"),
          new StatusOption(2, "在读（未续费）"),
          new StatusOption(3, "已结课"),
          new StatusOption(4, "预约/定金"),
          new StatusOption(5, "在读（已续费）"));

  private CustomerStudentStatuses() {}

  static List<StatusOption> options() {
    return OPTIONS;
  }

  static String label(Integer value) {
    if (value == null) return OPTIONS.getFirst().label();
    return OPTIONS.stream()
        .filter(option -> option.value() == value)
        .map(StatusOption::label)
        .findFirst()
        .orElse("未知状态");
  }
}
