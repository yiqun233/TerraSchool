package org.teraschool.organization.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 问卷结果：每题给答题人数与分布，评分题另给均值，文本题只给答题人数。 */
public record SurveyResult(
    UUID publishId,
    UUID surveyId,
    String surveyName,
    int version,
    String status,
    String targetType,
    UUID classId,
    String className,
    boolean anonymous,
    OffsetDateTime opensAt,
    OffsetDateTime closesAt,
    int responseCount,
    List<QuestionResult> questions) {

  /** 单题结果：distribution 对单选/多选按选项计数，评分题按分值计数。 */
  public record QuestionResult(
      UUID questionId,
      int seq,
      String type,
      String title,
      boolean required,
      int answeredCount,
      Double average,
      List<OptionCount> distribution) {}

  public record OptionCount(String code, String label, int count) {}
}
