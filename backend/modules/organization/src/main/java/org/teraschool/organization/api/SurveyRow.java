package org.teraschool.organization.api;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 问卷模板列表行：带当前版本题目数、下发次数与答卷总数，便于列表直接判读使用情况。 */
public record SurveyRow(
    UUID id,
    UUID schoolId,
    String schoolName,
    String name,
    String status,
    int version,
    long revision,
    int questionCount,
    int publishCount,
    int responseCount,
    OffsetDateTime publishedAt,
    OffsetDateTime updatedAt) {}
