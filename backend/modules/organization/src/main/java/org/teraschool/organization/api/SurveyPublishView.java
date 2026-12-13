package org.teraschool.organization.api;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 问卷下发视图：固化模板版本，记录目标与开放时间；linkToken 是填写链接标识。 */
public record SurveyPublishView(
    UUID id,
    UUID surveyId,
    UUID schoolId,
    int version,
    String targetType,
    UUID classId,
    String className,
    OffsetDateTime opensAt,
    OffsetDateTime closesAt,
    boolean anonymous,
    String status,
    String linkToken,
    int responseCount,
    int studentCount,
    OffsetDateTime closedAt,
    OffsetDateTime createdAt) {}
