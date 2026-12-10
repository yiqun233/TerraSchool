package org.teraschool.admissions.internal;

import java.util.List;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.EmployeeOffboardingBlocker;
import org.teraschool.organization.api.EmployeeOffboardingCheck;

/**
 * 员工离职停用时的 Admissions 客户阻断。
 *
 * <p>统计员工关联账号在租户内仍负责的、未合并且不在公海的客户，谓词固定为 {@code owner_id + in_pool=false + merged_into_id IS
 * NULL}。公海客户没有负责人，已合并来源客户已有 主档承接，都不阻断。
 *
 * <p>结果只返回数量和安全摘要，不返回客户姓名、电话、跟进内容或客户主键；客户详情仍走 Admissions 自己的授权入口。 调用方已在租户事务和机构写锁内，组织不直接读取客户表。
 */
@Component
public class CustomerEmployeeOffboardingCheck implements EmployeeOffboardingCheck {
  private final DSLContext sql;

  public CustomerEmployeeOffboardingCheck(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public String source() {
    return "admissions.customer";
  }

  @Override
  public List<EmployeeOffboardingBlocker> blockers(Scope scope) {
    if (scope == null || scope.schoolId() == null || scope.accountId() == null) return List.of();
    long count =
        sql.fetchOne(
                "select count(*) from admissions.customer where owner_id=?"
                    + " and in_pool=false and merged_into_id is null",
                scope.accountId())
            .get(0, Long.class);
    if (count == 0) return List.of();
    return List.of(
        new EmployeeOffboardingBlocker(
            "CUSTOMER_OWNED",
            "CUSTOMER_MUST_BE_REASSIGNED",
            "ADMISSIONS",
            "仍负责未合并的在册客户，需先改派负责人或放回公海",
            count,
            "在招生客户中改派负责人或放回公海后重试"));
  }
}
