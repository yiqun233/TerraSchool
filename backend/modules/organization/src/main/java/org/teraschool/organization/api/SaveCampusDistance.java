package org.teraschool.organization.api;

import java.util.UUID;

/** 单独保存一对校区之间的通勤分钟数；分钟数 0 表示删除这条距离（回到未配置）。 */
public record SaveCampusDistance(
    UUID requestId, UUID fromCampusId, UUID toCampusId, Integer minutes) {}
