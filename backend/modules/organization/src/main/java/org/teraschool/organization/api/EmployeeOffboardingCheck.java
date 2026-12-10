package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/**
 * 业务模块向组织提供的员工停用阻断贡献接口。
 *
 * <p>依赖方向固定为业务模块实现、组织聚合：organization 不依赖 admissions，也不直接读客户表。调用方已在租户 事务内，员工停用提交由 organization
 * 在同一机构写锁内查询；预览只作提示，提交时必须重新聚合。
 *
 * <p>{@code accountId} 为空表示员工没有关联账号，业务模块不得再按空负责人统计或猜测关联。返回只允许数量和安全摘要，
 * 禁止包含客户姓名、电话、跟进内容或客户主键，详情仍走各模块自己的授权入口。
 */
public interface EmployeeOffboardingCheck {
  record Scope(UUID schoolId, UUID accountId) {}

  /** 贡献来源稳定代码，用于测试和排障，不展示给最终用户。 */
  String source();

  List<EmployeeOffboardingBlocker> blockers(Scope scope);
}
