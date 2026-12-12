package org.teraschool.organization.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 问卷模板详情：questions 为当前版本题目，历史版本题目只在答卷快照里保留。 */
public record Survey(
    UUID id,
    UUID schoolId,
    String schoolName,
    String name,
    String description,
    String status,
    int version,
    long revision,
    OffsetDateTime publishedAt,
    UUID publishedBy,
    String publishedByName,
    List<SurveyQuestion> questions,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt) {}
