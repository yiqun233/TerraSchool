package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/**
 * 业务模块向组织提供的“停用前阻断事项”贡献接口。
 *
 * <p>依赖方向固定为业务模块实现、组织聚合：organization 不依赖 finance/funds/teaching，也不直接读他域表。
 * 需要一致性的停用提交由调用方在同一事务和同一机构写锁内查询；只读阻断预览不持写锁，仅作提示，提交时必须 在锁内重新检查。返回的条目只含定位所需的稳定标识和展示字段，
 * 不代替业务模块自己的权限判断。
 *
 * <p>{@code Scope.campusId} 为 null 表示整所学校；非 null 时只统计直接归属该校区的事项。没有校区归属的
 * 学校级事项（例如学校退款单）仍只在整校检查中出现，避免把无法定位到校区的历史误算成某个校区。
 */
public interface OrganizationStateCheck {
  record Scope(UUID schoolId, UUID campusId) {}

  /**
   * 可定位的阻断事项。
   *
   * @param category 稳定分类，例如 CASH_REFUND_PREPARED、REFUND_APPROVAL_PENDING、LESSON_OPEN
   * @param code 分类内的稳定原因码
   * @param summary 面向操作人的简短说明
   * @param resourceId 业务资源主键，供按权限继续查看
   * @param reference 业务单号/课次定位文字；缺省时前端显示资源 id
   * @param status 业务当前状态原文
   */
  record Blocker(
      String category,
      String code,
      String summary,
      UUID resourceId,
      String reference,
      String status,
      UUID schoolId,
      UUID campusId) {}

  /** 贡献来源稳定代码，用于测试和排障，不展示给最终用户。 */
  String source();

  List<Blocker> blockers(Scope scope);
}
