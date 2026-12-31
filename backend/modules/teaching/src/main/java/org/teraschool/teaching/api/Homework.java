package org.teraschool.teaching.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * 作业：教师按班级或具体课次布置，学员提交，教师批改或退回重交。
 *
 * <p>逾期提交只打标记不阻断；同一作业每名学员一条提交记录，退回后原行重交。
 */
public interface Homework {
  /**
   * @param submissions 已提交人数，用于列表展示；@param lessonDate 关联课次的日期，未关联为空
   */
  record HomeworkView(
      UUID id,
      UUID classId,
      String className,
      UUID lessonId,
      String lessonDate,
      String title,
      String requirement,
      String dueAt,
      String status,
      int submissions,
      String createdAt) {}

  /**
   * 提交/批改结果。
   *
   * @param late 提交时间晚于截止时间；仅标记
   * @param status SUBMITTED、GRADED 或 RETURNED
   */
  record SubmissionView(
      UUID id,
      UUID homeworkId,
      UUID enrollmentId,
      String studentName,
      String content,
      String status,
      boolean late,
      BigDecimal score,
      String comment,
      UUID submittedBy,
      String submittedAt,
      UUID gradedBy,
      String gradedAt,
      long version) {}

  /**
   * @param dueAt 截止时间，格式 yyyy-MM-dd HH:mm，留空表示不设截止
   */
  record CreateHomework(
      UUID requestId,
      UUID classId,
      UUID lessonId,
      String title,
      String requirement,
      String dueAt) {}

  record SubmitHomework(UUID requestId, UUID enrollmentId, String content) {}

  /**
   * @param score 0 到 100；退回时可为空，评语必填
   */
  record GradeSubmission(UUID requestId, Long expectedVersion, BigDecimal score, String comment) {}

  List<HomeworkView> list(UUID classId);

  HomeworkView get(UUID id);

  List<SubmissionView> submissions(UUID homeworkId);

  HomeworkView create(CreateHomework command);

  /** 学员提交；已批改或已退回的提交拒绝覆盖，退回后的重交走同一方法。 */
  void submitOwn(UUID homeworkId, SubmitHomework command);

  SubmissionView submit(UUID homeworkId, SubmitHomework command);

  SubmissionView grade(UUID submissionId, GradeSubmission command);

  /** 退回重交：必须填写评语，清除评分，学员可再次提交。 */
  SubmissionView returnSubmission(UUID submissionId, GradeSubmission command);
}
