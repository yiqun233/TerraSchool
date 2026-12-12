package org.teraschool.archive.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * 学习跟进回访（学员档案域）。
 *
 * <p>记录只追加、不修改：一次回访就是一条事实，改写历史会让跟进记录失去追溯价值。 到期待办按每条记录最近一次的 nextFollowUpOn 计算，取每个学员的最后一条。
 */
public interface StudentFollowups {
  StudentFollowupView create(UUID studentId, CreateStudentFollowup command);

  /** 某学员的回访时间线，最近一次在前。 */
  List<StudentFollowupView> list(UUID studentId, int limit);

  /** 到期待办：存在 nextFollowUpOn 不晚于 until 的最后一条记录，且该条未被后续回访覆盖。 */
  List<DueFollowupView> due(UUID schoolId, LocalDate until, int limit);

  record StudentFollowupView(
      UUID id,
      UUID studentId,
      UUID schoolId,
      String kind,
      String summary,
      LocalDate followedOn,
      LocalDate nextFollowUpOn,
      Instant createdAt) {}

  record DueFollowupView(
      UUID studentId,
      String studentNo,
      String studentName,
      UUID schoolId,
      LocalDate nextFollowUpOn,
      String lastSummary) {}

  record CreateStudentFollowup(
      String kind,
      String summary,
      LocalDate followedOn,
      LocalDate nextFollowUpOn,
      UUID requestId) {}
}
