package org.teraschool.teaching.api;

import java.util.UUID;

/**
 * 日课表定时推送（F18-01）。
 *
 * <p>按学校配置的推送时间（缺省每日 20:00）把当天课次清单以站内通知推给当日有课教师；同一学校同一天 同一账号只发一次（事件键含日期），重复触发不重复投递。开关与接收对象（教师 /
 * 学习顾问）可按校配置。
 */
public interface TeachingDigestOperations {
  /** 推送配置；学校没有配置记录时返回默认值（开启、20:00、只推教师）。 */
  record DailyDigestSettingView(
      UUID schoolId,
      boolean enabled,
      String digestTime,
      String recipients,
      String lastDigestDay,
      String updatedAt,
      long version) {}

  /** 保存推送配置；digestTime 形如 20:00，recipients 取 TEACHER、ADVISOR 或 BOTH。 */
  record SaveDailyDigestSetting(
      UUID schoolId, Boolean enabled, String digestTime, String recipients, UUID requestId) {}

  /** 一次推送结果：lessons 为当日课次行数，notifications 为实际新增的站内消息条数。 */
  record DigestRunResult(
      String day, int schools, int lessons, int notifications, boolean disabled) {}

  DailyDigestSettingView setting(UUID schoolId);

  DailyDigestSettingView save(SaveDailyDigestSetting command);

  /** 手工触发今天的推送（教务维护权限）；一天一次，重复触发不重复投递。 */
  DigestRunResult run(UUID schoolId, UUID requestId);

  /** 定时任务入口：按租户遍历本校已到推送时间的学校，逐校推送今天；无请求号，靠事件键去重。 */
  DigestRunResult dispatchDue(UUID tenantId, String day);
}
