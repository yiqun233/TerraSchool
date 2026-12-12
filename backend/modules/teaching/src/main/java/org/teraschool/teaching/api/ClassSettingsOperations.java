package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 班级设置：基本信息与责任人、续期、名册统计与成员历史、课程计划、教师候选、取消影响与重新开班。
 *
 * <p>读写都落在教务资源范围（TEACHING_READ / TEACHING_MAINTAIN），生命周期动作（重新开班）沿用 CLASS_LIFECYCLE。所有写命令都带
 * requestId 与 expectedVersion：同一请求号只应用一次，版本不符直接拒绝。
 */
public interface ClassSettingsOperations {
  /** 课程计划行：课时（hours）与计划课次（plannedLessons）分开，scheduledLessons 是已排课次。 */
  record CurriculumPlanRow(
      UUID curriculumId, String name, String hours, int plannedLessons, int scheduledLessons) {}

  /** 班级设置视图；ownerAccountName 取账号登录名，curricula 按课程名排序。 */
  record ClassSettingsView(
      UUID id,
      UUID schoolId,
      String name,
      String status,
      String beginsOn,
      String endsOn,
      Integer capacity,
      UUID ownerAccountId,
      String ownerAccountName,
      String note,
      long version,
      List<CurriculumPlanRow> curricula) {}

  /** 责任人候选：同校启用且具备 TEACHING_READ 的账号。 */
  record OwnerOption(UUID accountId, String login) {}

  /**
   * 更新班级设置。
   *
   * <p>字段为 null 表示保持不变；note 与 ownerAccountId 传空串表示清空（责任人传空串即取消责任人，null 才是不改）。
   */
  record UpdateClassSettings(
      UUID requestId, long expectedVersion, String name, String ownerAccountId, String note) {}

  /** 班级续期：只改结束日，不改已排课次、不阻断排课。 */
  record ExtendClassPlan(UUID requestId, long expectedVersion, String newEndsOn, String reason) {}

  /** 按退出类型分组的人数。 */
  record LeftKindCount(String leftKind, int count) {}

  /** 课程计划进度：计划课次与已排课次（不含已取消课次）。 */
  record CurriculumProgress(
      UUID curriculumId, String name, int plannedLessons, int scheduledLessons) {}

  /** 名册统计：在班、已退出、预进班、名额与课程计划进度。 */
  record RosterStats(
      int activeMembers,
      int leftMembers,
      int pendingMembers,
      Integer capacity,
      Integer remainingSeats,
      List<LeftKindCount> leftKinds,
      List<CurriculumProgress> curricula) {}

  /** 成员历史一行：退出日/类型/原因对历史行可能为空。 */
  record MemberHistoryEntry(
      UUID enrollmentId,
      String studentName,
      String joinedOn,
      String leftOn,
      String leftKind,
      String leftReason,
      boolean active) {}

  /** 成员历史分页；页码从 0 开始，size 最大 200。 */
  record MemberHistoryPage(List<MemberHistoryEntry> items, int total, int page, int size) {}

  /** 取消班级影响预览：只读，不写库。 */
  record CancelImpact(
      int activeMembers, int futureLessons, int settledLessons, boolean requiresCloseFirst) {}

  /** 重新开班：已结班 → 新班，不恢复成员，需重新审核与开班。 */
  record ReopenClass(UUID requestId, String reason) {}

  /** 课程计划的一项：课程必须本校可见。 */
  record CurriculumPlanItem(UUID curriculumId, String hours, int plannedLessons) {}

  /** 课程计划集合替换；有课次引用的课程不能删除。 */
  record SaveCurriculumPlan(UUID requestId, long expectedVersion, List<CurriculumPlanItem> items) {}

  /** 教师候选：shared 表示经跨校共用关系命中。 */
  record TeacherCandidate(UUID teacherId, String name, boolean shared) {}

  /** 教师候选集合替换；候选为空表示不限制。 */
  record SaveTeacherCandidates(UUID requestId, List<UUID> teacherIds) {}

  ClassSettingsView classSettings(UUID classId);

  ClassSettingsView updateClassSettings(UUID classId, UpdateClassSettings command);

  ClassSettingsView extendClassPlan(UUID classId, ExtendClassPlan command);

  RosterStats rosterStats(UUID classId);

  MemberHistoryPage memberHistory(UUID classId, int page, int size);

  CancelImpact cancelImpact(UUID classId);

  ClassSettingsView reopenClass(UUID classId, ReopenClass command);

  List<CurriculumPlanRow> curriculumPlan(UUID classId);

  List<CurriculumPlanRow> saveCurriculumPlan(UUID classId, SaveCurriculumPlan command);

  List<TeacherCandidate> teacherCandidates(UUID classId);

  List<TeacherCandidate> saveTeacherCandidates(UUID classId, SaveTeacherCandidates command);

  List<OwnerOption> ownerOptions(UUID classId);
}
