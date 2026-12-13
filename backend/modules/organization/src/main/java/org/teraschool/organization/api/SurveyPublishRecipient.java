package org.teraschool.organization.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 按学员名单下发的回收视图。
 *
 * <p>answerState 只有三种取值：ANSWERED 已答、UNANSWERED 未答、ANONYMOUS_UNTRACKED 匿名问卷不记录作答人。
 */
public record SurveyPublishRecipient(
    UUID publishId,
    UUID surveyId,
    String surveyName,
    String status,
    String targetType,
    boolean anonymous,
    int responseCount,
    int studentCount,
    int answeredCount,
    List<StudentState> students) {

  public record StudentState(
      UUID studentId,
      String studentNo,
      String studentName,
      String answerState,
      OffsetDateTime answeredAt) {}
}
