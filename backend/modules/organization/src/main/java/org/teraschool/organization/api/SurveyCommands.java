package org.teraschool.organization.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface SurveyCommands {
  /** 题目输入：seq 由数组顺序决定，前端不传；options 只对单选/多选有效。 */
  record QuestionInput(
      String type, String title, boolean required, boolean enabled, List<SurveyOption> options) {}

  record SurveyCreate(
      UUID requestId,
      UUID schoolId,
      String name,
      String description,
      List<QuestionInput> questions) {}

  record SurveyUpdate(
      UUID requestId,
      UUID surveyId,
      long expectedRevision,
      String name,
      String description,
      List<QuestionInput> questions) {}

  /** 新建版本：复制当前版本题目为新草稿并 version+1，已发布版本保持不变。 */
  record SurveyVersionCreate(UUID requestId, UUID surveyId) {}

  /** 下发：SCHOOL 时 classId 与 studentIds 必须为空，CLASS 时必须给班级，STUDENTS 时必须给非空学员名单。 */
  record SurveyPublishCreate(
      UUID requestId,
      UUID surveyId,
      String targetType,
      UUID classId,
      OffsetDateTime opensAt,
      OffsetDateTime closesAt,
      boolean anonymous,
      List<UUID> studentIds) {}

  record SurveyPublishClose(UUID requestId, UUID publishId) {}

  record SurveyArchive(UUID requestId, UUID surveyId) {}

  /** 答卷答案：单选放 values 一个元素，多选放多个，评分放 score，文本放 text。 */
  record AnswerInput(UUID questionId, List<String> values, String text, Integer score) {}

  record SurveyResponseSubmit(UUID requestId, UUID publishId, List<AnswerInput> answers) {}

  Survey create(SurveyCreate command);

  Survey update(SurveyUpdate command);

  Survey createVersion(SurveyVersionCreate command);

  SurveyPublishView publish(SurveyPublishCreate command);

  SurveyPublishView close(SurveyPublishClose command);

  Survey archive(SurveyArchive command);

  SurveyResponseView submit(SurveyResponseSubmit command);

  record SurveyResponseView(
      UUID id, UUID publishId, int version, boolean anonymous, OffsetDateTime submittedAt) {}
}
