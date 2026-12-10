package org.teraschool.finance.api;

import java.util.UUID;

/** 批量锁月/解锁中的一个学校月份；解锁须携带预览时的版本。 */
public record PeriodTarget(UUID schoolId, String period, Long expectedVersion) {}
