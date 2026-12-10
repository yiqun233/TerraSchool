package org.teraschool.organization.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.organization.api.EmployeeOffboardingBlocker;
import org.teraschool.organization.api.EmployeeOffboardingCheck;

/**
 * 聚合员工停用阻断：账号、教师由组织域按稳定关联检查，Admissions 客户数由业务模块贡献。
 *
 * <p>组织不直接读取客户表；账号只看 {@code organization.employee.account_id} 指向的账号是否启用，教师只看 {@code
 * organization.teacher.employee_id} 指向的教师是否启用。没有关联账号时，不调用任何依赖账号的业务贡献， 避免把“没有负责人”误算成离职阻断。
 *
 * <p>顺序固定为账号、教师、Admissions 客户，便于页面稳定展示；同一模块的多个贡献再按分类和原因码排序。预览和提交共用本类， 但只有提交方持有 {@code
 * authorization:<tenant>} 机构写锁并在同一事务中重新调用。
 */
@Service
public class EmployeeOffboardingChecks {
  private static final String CATEGORY_ACCOUNT = "ACCOUNT_ACTIVE";
  private static final String CATEGORY_TEACHER = "TEACHER_ACTIVE";
  private static final String CATEGORY_CUSTOMER = "CUSTOMER_OWNED";

  private static final Comparator<EmployeeOffboardingBlocker> ORDER =
      Comparator.comparingInt(EmployeeOffboardingChecks::moduleOrder)
          .thenComparing(
              EmployeeOffboardingBlocker::category, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparing(
              EmployeeOffboardingBlocker::code, Comparator.nullsLast(Comparator.naturalOrder()));

  private final DSLContext sql;
  private final List<EmployeeOffboardingCheck> contributions;

  public EmployeeOffboardingChecks(DSLContext sql, List<EmployeeOffboardingCheck> contributions) {
    this.sql = sql;
    this.contributions = contributions == null ? List.of() : List.copyOf(contributions);
  }

  /**
   * 聚合指定员工当前的停用阻断。
   *
   * <p>调用方必须已经完成员工维护权限与学校范围校验，并在租户事务内调用；提交路径还必须在机构写锁内调用。
   */
  public List<EmployeeOffboardingBlocker> blockers(UUID employeeId, UUID schoolId, UUID accountId) {
    if (employeeId == null || schoolId == null) throw new IllegalArgumentException("需要员工和学校");
    var result = new ArrayList<EmployeeOffboardingBlocker>();
    if (accountId != null
        && sql.fetchExists(
            sql.selectOne().from("identity.account").where("id=? and active", accountId)))
      result.add(
          new EmployeeOffboardingBlocker(
              CATEGORY_ACCOUNT,
              "ACCOUNT_MUST_BE_DISABLED",
              "ACCOUNT",
              "员工仍关联启用中的登录账号",
              1,
              "先停用或解除该员工关联的登录账号后重试"));
    if (sql.fetchExists(
        sql.selectOne().from("organization.teacher").where("employee_id=? and active", employeeId)))
      result.add(
          new EmployeeOffboardingBlocker(
              CATEGORY_TEACHER,
              "TEACHER_MUST_BE_DISABLED",
              "TEACHER",
              "员工仍关联启用中的教师",
              1,
              "先停用该员工关联的教师后重试"));
    // 没有关联账号时不向业务模块查询：负责人为空的客户不属于该员工的离职阻断。
    if (accountId != null)
      for (var contribution : contributions)
        result.addAll(
            contribution.blockers(new EmployeeOffboardingCheck.Scope(schoolId, accountId)));
    result.sort(ORDER);
    return List.copyOf(result);
  }

  /** 测试和排障用：当前装配的组织事实来源和业务贡献来源。 */
  public List<String> sources() {
    var result = new ArrayList<String>();
    result.add("organization.account");
    result.add("organization.teacher");
    result.addAll(contributions.stream().map(EmployeeOffboardingCheck::source).toList());
    result.sort(Comparator.naturalOrder());
    return List.copyOf(result);
  }

  private static int moduleOrder(EmployeeOffboardingBlocker blocker) {
    if (blocker == null || blocker.category() == null) return Integer.MAX_VALUE;
    return switch (blocker.category()) {
      case CATEGORY_ACCOUNT -> 0;
      case CATEGORY_TEACHER -> 1;
      case CATEGORY_CUSTOMER -> 2;
      default -> Integer.MAX_VALUE;
    };
  }
}
