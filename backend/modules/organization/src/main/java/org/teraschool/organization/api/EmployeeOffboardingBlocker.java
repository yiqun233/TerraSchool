package org.teraschool.organization.api;

/**
 * 员工离职停用的一类阻断摘要。
 *
 * <p>只承载模块、稳定分类/原因码、数量和处理方向，不返回客户姓名、电话、跟进内容或客户主键等业务明细。 页面按 {@code module} 分组展示，按 {@code category}
 * 保持稳定顺序；真正处理仍进入各业务模块自己的授权入口。 {@code count} 为命中的阻断对象数量：账号/教师为 0 或 1，客户为当前负责人名下未合并、不在公海的客户数。
 */
public record EmployeeOffboardingBlocker(
    String category, String code, String module, String summary, long count, String direction) {}
