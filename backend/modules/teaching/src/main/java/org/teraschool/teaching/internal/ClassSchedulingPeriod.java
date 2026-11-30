package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import org.jooq.Record;

/** 班级的计划日期为学校当地业务日，区间两端都包含当天。 */
record ClassSchedulingPeriod(LocalDate beginsOn, LocalDate endsOn) {
  static ClassSchedulingPeriod parse(String start, String end, String classType) {
    var beginsOn = parseDate(start);
    var endsOn = parseDate(end);
    if (!"ONE_ON_ONE".equals(classType) && (beginsOn == null) != (endsOn == null))
      throw new IllegalArgumentException("多人班的计划开始与结束日期须一起填写");
    if (beginsOn != null && endsOn != null && endsOn.isBefore(beginsOn))
      throw new IllegalArgumentException("计划结束日期不能早于开始日期");
    return new ClassSchedulingPeriod(beginsOn, endsOn);
  }

  static ClassSchedulingPeriod saved(Record row) {
    return new ClassSchedulingPeriod(
        row.get("begins_on", LocalDate.class), row.get("ends_on", LocalDate.class));
  }

  boolean contains(LocalDate date) {
    return (beginsOn == null || !date.isBefore(beginsOn))
        && (endsOn == null || !date.isAfter(endsOn));
  }

  String startText() {
    return beginsOn == null ? null : beginsOn.toString();
  }

  String endText() {
    return endsOn == null ? null : endsOn.toString();
  }

  private static LocalDate parseDate(String date) {
    if (date == null || date.isBlank()) return null;
    try {
      return LocalDate.parse(date.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("计划日期格式为 yyyy-MM-dd");
    }
  }
}
