package org.teraschool.archive.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * 学员与家长的门户账号解析（供教学域按人推送上课提醒）。
 *
 * <p>只读绑定关系，不做功能授权：调用方须在自己的事务里保证租户一致，并只对配置了提醒的学员使用。没有 绑定有效账号的学员或家长不会出现在结果里。
 */
public interface PortalRecipients {
  /** 仅供租户事务内按当前收件账号校验提醒。本人绑定的 guardianId 为空。 */
  record ReminderBinding(UUID schoolId, UUID studentId, UUID guardianId) {}

  java.util.List<ReminderBinding> reminderBindings(UUID tenantId, UUID accountId);

  /** 学员当前有效的门户账号；同一学员最多一条。 */
  record StudentAccount(UUID studentId, UUID accountId, String login) {}

  java.util.List<StudentAccount> studentAccounts(UUID tenantId, Collection<UUID> studentIds);

  /** 家长当前有效的门户账号；未开通过账号的家长不出现在结果里。 */
  Map<UUID, UUID> guardianAccounts(UUID tenantId, Collection<UUID> guardianIds);

  /** 家长姓名，用于提醒配置展示。 */
  Map<UUID, String> guardianNames(UUID tenantId, Collection<UUID> guardianIds);

  /** 学员当前未解除监护关系的家长；用于校验“按家长提醒”的配置对象。 */
  java.util.Set<UUID> guardiansOf(UUID tenantId, UUID studentId);
}
