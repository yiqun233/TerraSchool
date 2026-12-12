package org.teraschool.organization.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 答卷填写页所需的公开信息：题目取发布固化的版本，submitted 表示当前账号已交过。 */
public record SurveyForm(
    UUID publishId,
    UUID surveyId,
    String surveyName,
    String description,
    UUID schoolId,
    String schoolName,
    int version,
    String targetType,
    UUID classId,
    String className,
    OffsetDateTime opensAt,
    OffsetDateTime closesAt,
    boolean anonymous,
    String status,
    boolean submitted,
    List<SurveyQuestion> questions) {}
