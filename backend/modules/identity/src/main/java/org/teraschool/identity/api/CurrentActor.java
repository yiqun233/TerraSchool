package org.teraschool.identity.api;

public interface CurrentActor {
  CurrentPermissions permissions();

  /**
   * 当前账号每个已开启动作的有效学校范围，用于“我的权限”只读呈现。
   *
   * <p>与 permissions() 使用同一快照口径；不返回未开启动作，也不返回其他账号数据。
   */
  java.util.List<ActionGrant> actionGrants();

  /** 会话呈现上下文：身份、租户名与强制改密状态；不含业务权限。 */
  SessionContext sessionContext();

  /** 使用当前业务事务连接复核会话，不隐含任何业务范围。 */
  Actor requireIdentityInTransaction();

  Actor requireOrganizationReader();

  Actor requireOrganizationMaintainer();

  Actor requireOrganizationMaintainerInTransaction();

  /** 指定资源各自的查看/维护动作；维护范围与该资源查看范围相交。 */
  Actor requireResource(String kind, boolean maintenance);

  /** 在已设置租户的业务事务中读取同一连接，调用方须先取得机构授权锁。 */
  Actor requireResourceInTransaction(String kind, boolean maintenance);

  /** 一次快照取得查看、维护与敏感字段范围；不得在同一请求内拼接多次读取。 */
  ResourceScope requireResourceScope(String kind);

  /** 事务内复核，用于写入前重新确认权限未被撤销。 */
  ResourceScope requireResourceScopeInTransaction(String kind);

  /** 单独的功能动作（例如发布定价），返回该动作的学校范围；不与普通维护范围合并。 */
  Actor requireAction(String action);

  /** 事务内复核同一动作，用于写入前重新确认。 */
  Actor requireActionInTransaction(String action);

  /** 返回当前角色在指定学校、资源上的显式团队成员；调用方仍须执行资源与学校授权。 */
  java.util.Set<java.util.UUID> teamMemberAccounts(
      String kind, java.util.UUID schoolId, boolean maintenance);

  /** 事务内读取团队成员并重新校验当前会话与资源学校范围。 */
  java.util.Set<java.util.UUID> teamMemberAccountsInTransaction(
      String kind, java.util.UUID schoolId, boolean maintenance);

  /** 指定业务动作在学校中的金额类型代码范围；scope 仍按该动作角色逐条计算。 */
  CodedValueScope requireAmountTypeScope(
      java.util.UUID schoolId, String action, boolean maintenance);

  /** 事务内复核金额类型范围，调用方应先取得机构授权锁。 */
  CodedValueScope requireAmountTypeScopeInTransaction(
      java.util.UUID schoolId, String action, boolean maintenance);

  /** 指定学校的招生渠道实体范围；未配置的历史角色保持原学校级访问语义。 */
  EntityIdScope requireChannelEntityScope(java.util.UUID schoolId, boolean maintenance);

  /** 事务内复核招生渠道实体范围，调用方应先取得机构授权锁。 */
  EntityIdScope requireChannelEntityScopeInTransaction(
      java.util.UUID schoolId, boolean maintenance);

  /** 指定学校和业务动作的教学项目范围；旧角色未配置时保持原学校级访问语义。 */
  EntityIdScope requireCurriculumScope(java.util.UUID schoolId, String action, boolean maintenance);

  /** 事务内复核教学项目范围，写操作前应重新检查授权。 */
  EntityIdScope requireCurriculumScopeInTransaction(
      java.util.UUID schoolId, String action, boolean maintenance);

  default CodedValueScope requireAmountTypeScope(java.util.UUID schoolId, boolean maintenance) {
    return requireAmountTypeScope(
        schoolId, maintenance ? "FUNDS_RECEIPT" : "FUNDS_READ", maintenance);
  }

  default CodedValueScope requireAmountTypeScopeInTransaction(
      java.util.UUID schoolId, boolean maintenance) {
    return requireAmountTypeScopeInTransaction(
        schoolId, maintenance ? "FUNDS_RECEIPT" : "FUNDS_READ", maintenance);
  }

  java.util.Optional<AuditSubject> auditSubject();
}
