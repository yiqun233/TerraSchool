package org.teraschool.organization.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 员工组织归属的批量维护：只改所选员工的校区和/或部门。
 *
 * <p>字段选择必须显式：{@code campusSelected=false} 表示校区保持不变，{@code true} 且 {@code campusId=null}
 * 才表示清空校区；部门同理。{@code expectedCount} 是确认框里显示的人数，服务端用它与实际所选集合复核。
 *
 * <p>批量只允许同一所学校，最多 100 名员工。同一请求身份重放会返回已成功项并只续办未成功项；换参数重放直接拒绝。 本批不改变员工启停、账号、教师或待办，也不读写人事敏感字段。
 */
public interface EmployeeAssignments {
  record EmployeeAssignmentMember(UUID employeeId, Long expectedVersion) {}

  record EmployeeAssignmentRequest(
      UUID requestId,
      UUID schoolId,
      List<EmployeeAssignmentMember> employees,
      Boolean campusSelected,
      UUID campusId,
      Boolean departmentSelected,
      UUID departmentId,
      Long expectedCount) {}

  record EmployeeAssignmentItem(
      UUID employeeId, boolean ok, String code, Long version, UUID campusId, UUID departmentId) {}

  record EmployeeAssignmentResult(
      int scopeCount, int succeeded, int failed, List<EmployeeAssignmentItem> items) {
    public EmployeeAssignmentResult {
      items = List.copyOf(items);
    }
  }

  /** 执行或原样重放同一请求；正常/部分成功均返回逐项结果。 */
  EmployeeAssignmentResult assign(EmployeeAssignmentRequest input);

  /**
   * 读取本账号历史请求的已成功项。
   *
   * <p>不存在的请求返回空；但当前账号已失去原学校维护权限时必须拒绝，不能凭旧请求号读取历史结果。
   */
  Optional<EmployeeAssignmentResult> history(UUID requestId);
}
