package org.teraschool.organization.api;

import java.util.List;

/**
 * 员工从启用改为停用时仍有账号、教师或 Admissions 客户阻断。
 *
 * <p>错误码固定为 {@code EMPLOYEE_DEACTIVATION_BLOCKED}，并附带可安全展示的分类、数量和处理方向；异常不携带客户
 * 姓名、电话、跟进内容或客户主键。处理完阻断后可原样重试，服务端会重新检查，不能复用预览结果。
 */
public class EmployeeOffboardingBlocked extends RuntimeException {
  public static final String CODE = "EMPLOYEE_DEACTIVATION_BLOCKED";

  private final List<EmployeeOffboardingBlocker> blockers;

  public EmployeeOffboardingBlocked(List<EmployeeOffboardingBlocker> blockers) {
    super(CODE);
    this.blockers = List.copyOf(blockers == null ? List.of() : blockers);
  }

  public String code() {
    return CODE;
  }

  public List<EmployeeOffboardingBlocker> blockers() {
    return blockers;
  }
}
