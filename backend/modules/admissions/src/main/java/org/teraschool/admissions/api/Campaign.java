package org.teraschool.admissions.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** 市场活动视图：成本只有预算与实际两列；转化与单客成本由汇总接口按客户归属实时计算。 */
public record Campaign(
    UUID id,
    UUID schoolId,
    String name,
    UUID channelId,
    String channelName,
    LocalDate startDate,
    LocalDate endDate,
    String status,
    BigDecimal budgetAmount,
    BigDecimal actualAmount,
    int participantCount,
    UUID ownerId,
    String ownerName,
    String note,
    long version,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt) {}
