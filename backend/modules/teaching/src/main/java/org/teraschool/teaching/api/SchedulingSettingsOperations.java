package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 排课设置：班级休息日、教师可授时段模板与教师/教室空闲搜索。
 *
 * <p>班级休息日与学校整日停课叠加生效，排课写入遇到休息日直接拒绝；教师可授时段只作候选提示， 不硬阻断排课；空闲搜索只反查可用区间，不写入任何排课事实。
 */
public interface SchedulingSettingsOperations {
  /** 班级休息日：单班指定日期不排课。 */
  record ClassRestDayView(UUID id, UUID classId, String restDate, String note) {}

  /** 新增休息日；requestId 用于同一账号原样重试时返回同一条记录。 */
  record CreateClassRestDay(String restDate, String note, UUID requestId) {}

  /** 教师可授时段模板；weekday 为 ISO 周内序号 1=周一 … 7=周日。 */
  record TeacherAvailabilityView(
      UUID id,
      UUID teacherId,
      String teacherName,
      int weekday,
      String startsAt,
      String endsAt,
      String effectiveFrom,
      String effectiveTo,
      String note) {}

  /** 批量维护中的一条周内时段行。 */
  record AvailabilityRange(int weekday, String startsAt, String endsAt) {}

  /** 单条新增可授时段。 */
  record CreateTeacherAvailability(
      UUID schoolId,
      UUID teacherId,
      int weekday,
      String startsAt,
      String endsAt,
      String effectiveFrom,
      String effectiveTo,
      String note,
      UUID requestId) {}

  /** 批量新增：teachers × weekdayRanges 逐条落库，同一请求号重试返回原结果。 */
  record BatchTeacherAvailability(
      UUID schoolId,
      List<UUID> teacherIds,
      List<AvailabilityRange> weekdayRanges,
      String effectiveFrom,
      String effectiveTo,
      String note,
      UUID requestId) {}

  /** 把来源教师的全部未撤销模板复制给目标教师。 */
  record CopyTeacherAvailability(UUID fromTeacherId, List<UUID> toTeacherIds, UUID requestId) {}

  /** 空闲搜索条件；kind=TEACHER 时可用 teacherId 缩小到单个教师。 */
  record FreeSlotQuery(
      UUID campusId,
      String from,
      String to,
      Integer weekday,
      String fromTime,
      String toTime,
      int durationMinutes,
      UUID teacherId) {}

  /** 一段连续可用时间；templateCovered 只对教师有意义，表示整段落在可授时段内。 */
  record FreeSlot(
      String date,
      String start,
      String end,
      UUID resourceId,
      String resourceName,
      String campusName,
      boolean templateCovered) {}

  /** 学校上课时段模板：items 按 beginMinute 升序；version 每次整表替换加一，0 表示从未维护。 */
  record MinuteSpaceSettingsView(List<MinuteSpace> items, String note, long version) {}

  /** 整表替换学校上课时段模板；items 为空表示清空，即不对课次时间作限制。 */
  record UpdateMinuteSpaces(UUID requestId, List<MinuteSpace> items, String note) {}

  /** 按日期分组的可用区间。 */
  record FreeSlotDay(String date, List<FreeSlot> slots) {}

  List<ClassRestDayView> classRestDays(UUID classId);

  ClassRestDayView addClassRestDay(UUID classId, CreateClassRestDay command);

  void removeClassRestDay(UUID classId, UUID id);

  List<TeacherAvailabilityView> teacherAvailabilities(UUID teacherId, Integer weekday);

  TeacherAvailabilityView addTeacherAvailability(CreateTeacherAvailability command);

  List<TeacherAvailabilityView> addTeacherAvailabilities(BatchTeacherAvailability command);

  boolean revokeTeacherAvailability(UUID id);

  List<TeacherAvailabilityView> copyTeacherAvailabilities(CopyTeacherAvailability command);

  List<FreeSlotDay> freeSlots(String kind, FreeSlotQuery query);

  /** 学校上课时段模板与说明；学校范围按 TEACHING_READ 判定。 */
  MinuteSpaceSettingsView minuteSpaces(UUID schoolId);

  /** 整表替换学校上课时段模板；同一请求号原样重试返回首次保存的版本。 */
  MinuteSpaceSettingsView updateMinuteSpaces(UUID schoolId, UpdateMinuteSpaces command);
}
