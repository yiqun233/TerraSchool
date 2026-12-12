package org.teraschool.identity.api;

import java.util.UUID;

/**
 * 学员/家长门户账号的身份侧契约。
 *
 * <p>门户账号与员工账号共用 identity.account 与会话链路，只有账号类型（account_kind）不同。本契约只负责账号行本身：
 * 创建、重置密码、停用与按编号读取；“谁可以给哪个学员或家长开账号”属于档案域的业务授权，由档案域先校验再调用。
 *
 * <p>所有方法都要求调用方已经开启租户事务：账号行与档案绑定必须同一事务提交，避免出现“账号建好了但没绑定”的半成品。
 */
public interface PortalAccountCommands {
  /** 账号类型：只允许 STAFF 之外的门户类型，员工账号走 {@link AccountLifecycle}。 */
  record CreatePortalAccount(String login, String password, String accountKind) {}

  /** 重置密码带期望版本，避免并发重置互相覆盖。 */
  record ResetPortalPassword(long expectedVersion, String password) {}

  record PortalAccount(UUID id, String login, boolean active, long version, String accountKind) {}

  PortalAccount create(CreatePortalAccount command);

  PortalAccount resetPassword(UUID accountId, String accountKind, ResetPortalPassword command);

  /** 解绑账号：只停用，不删除账号与登录历史。 */
  PortalAccount disable(UUID accountId, String accountKind);

  /** 按编号读取门户账号；不存在返回 null，调用方自行决定是否视为冲突。 */
  PortalAccount find(UUID accountId);
}
