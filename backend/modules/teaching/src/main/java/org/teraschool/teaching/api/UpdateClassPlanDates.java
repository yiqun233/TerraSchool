package org.teraschool.teaching.api;

import java.util.UUID;

/** 两个日期一并更新。null 表示清除该端的计划日期。 */
public record UpdateClassPlanDates(
    UUID requestId, Long expectedVersion, String beginsOn, String endsOn) {}
