package org.teraschool.organization.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 员工保持原学校归属；共享只建立目标学校可用于业务关联的关系，不授予任何账号角色。 */
public interface EmployeeSharing {
  enum EmployeeShareOperation {
    SHARE,
    REVOKE
  }

  record EmployeeShareMember(UUID employeeId, Long expectedVersion) {}

  record EmployeeShareTarget(UUID id, String name, boolean active) {}

  record EmployeeSharedSchool(UUID id, String name, OffsetDateTime sharedAt) {}

  record EmployeeShares(UUID employeeId, UUID ownerSchoolId, List<EmployeeSharedSchool> schools) {
    public EmployeeShares {
      schools = List.copyOf(schools == null ? List.of() : schools);
    }
  }

  record EmployeeSharePreviewRequest(UUID targetSchoolId, List<EmployeeShareMember> employees) {
    public EmployeeSharePreviewRequest {
      employees = List.copyOf(employees == null ? List.of() : employees);
    }
  }

  record EmployeeShareBlocker(String module, String code, String summary, long count) {}

  record EmployeeSharePreviewItem(
      UUID employeeId,
      String employeeName,
      long version,
      boolean alreadyShared,
      List<EmployeeShareBlocker> blockers) {
    public EmployeeSharePreviewItem {
      blockers = List.copyOf(blockers == null ? List.of() : blockers);
    }
  }

  record EmployeeSharePreview(
      UUID sourceSchoolId, UUID targetSchoolId, List<EmployeeSharePreviewItem> employees) {
    public EmployeeSharePreview {
      employees = List.copyOf(employees == null ? List.of() : employees);
    }
  }

  record EmployeeShareBatchRequest(
      UUID requestId,
      UUID targetSchoolId,
      EmployeeShareOperation operation,
      List<EmployeeShareMember> employees,
      Long expectedCount) {
    public EmployeeShareBatchRequest {
      employees = List.copyOf(employees == null ? List.of() : employees);
    }
  }

  record EmployeeShareBatchResult(
      UUID sourceSchoolId,
      UUID targetSchoolId,
      EmployeeShareOperation operation,
      int succeeded,
      List<UUID> employeeIds) {
    public EmployeeShareBatchResult {
      employeeIds = List.copyOf(employeeIds == null ? List.of() : employeeIds);
    }
  }

  /** 来源员工与目标学校均由维护范围校验；跨学校员工选项仅包含 ID 与姓名。 */
  List<EmployeeShareTarget> targetSchools(UUID sourceSchoolId);

  /** 仅展示可管理学校内的共享关系，不返回人事敏感字段。 */
  EmployeeShares shares(UUID employeeId);

  /** 撤销预览只返回按模块归类的计数，不返回客户、学员或负责人详情。 */
  EmployeeSharePreview preview(EmployeeSharePreviewRequest input);

  /** 原子批量添加或撤销一个目标学校的共享；撤销时服务端会在锁内重新检查交接项。 */
  EmployeeShareBatchResult batch(EmployeeShareBatchRequest input);
}
