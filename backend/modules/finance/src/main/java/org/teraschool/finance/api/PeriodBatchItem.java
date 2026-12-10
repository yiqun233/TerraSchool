package org.teraschool.finance.api;

import java.util.UUID;

/** 单个学校月份的批量锁定或解锁结果。 */
public record PeriodBatchItem(
    UUID schoolId, String period, boolean success, String code, PeriodView result) {}
