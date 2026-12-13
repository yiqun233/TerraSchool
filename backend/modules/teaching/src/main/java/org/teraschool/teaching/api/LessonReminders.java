package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 逐人上课提醒配置（EX10-01）。
 *
 * <p>提醒按学员或家庭维度配置提前量与开关，只发校内消息：学员账号发本人，家长账号发绑定家长。渠道按 DEC-047 先落校内消息，短信与家长通知二期再接入。
 */
public interface LessonReminders {
  /** 提醒配置视图；guardianId 为空表示提醒学员本人。 */
  record ReminderSettingView(
      UUID id,
      UUID schoolId,
      String targetKind,
      UUID studentId,
      String studentNo,
      String studentName,
      UUID guardianId,
      String guardianName,
      int leadMinutes,
      boolean enabled,
      long version,
      String updatedAt) {}

  /** 新建配置：targetKind 取 STUDENT 或 GUARDIAN；提前量 5 到 10080 分钟，缺省 60。 */
  record SaveReminderSetting(
      UUID requestId,
      UUID schoolId,
      String targetKind,
      UUID studentId,
      UUID guardianId,
      Integer leadMinutes,
      Boolean enabled) {}

  /** 修改配置：提前量与开关可单独修改，按版本号防并发覆盖。 */
  record UpdateReminderSetting(
      UUID requestId, long expectedVersion, Integer leadMinutes, Boolean enabled) {}

  /** 选家长时的候选：该学员当前有效的监护人。 */
  record GuardianOption(UUID id, String name) {}

  /** 学员可选家长的列表；只返回与学员仍有有效监护关系的账号。 */
  List<GuardianOption> guardians(UUID schoolId, UUID studentId);

  List<ReminderSettingView> settings(UUID schoolId);

  /** 同一请求号重放返回同一条配置；同一学员同一接收人只允许一条配置。 */
  ReminderSettingView save(SaveReminderSetting command);

  ReminderSettingView update(UUID id, UpdateReminderSetting command);
}
