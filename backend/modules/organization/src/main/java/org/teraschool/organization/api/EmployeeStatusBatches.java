package org.teraschool.organization.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 员工批量启停；每个员工独立复核、写入和续办。 */
public interface EmployeeStatusBatches {
  record EmployeeStatusMember(UUID employeeId, Long expectedVersion) {}

  record EmployeeStatusBatchPreviewRequest(
      UUID schoolId,
      List<EmployeeStatusMember> employees,
      Boolean targetActive,
      LocalDate effectiveDate,
      Long expectedCount) {}

  record EmployeeStatusBatchPreviewItem(
      UUID employeeId,
      long expectedVersion,
      long currentVersion,
      boolean currentActive,
      boolean eligible,
      String code,
      List<EmployeeOffboardingBlocker> blockers) {
    public EmployeeStatusBatchPreviewItem {
      blockers = List.copyOf(blockers == null ? List.of() : blockers);
    }
  }

  record EmployeeStatusBatchPreview(
      int scopeCount, int eligible, int blocked, List<EmployeeStatusBatchPreviewItem> items) {
    public EmployeeStatusBatchPreview {
      items = List.copyOf(items);
    }
  }

  record EmployeeStatusBatchRequest(
      UUID requestId,
      UUID schoolId,
      List<EmployeeStatusMember> employees,
      Boolean targetActive,
      LocalDate effectiveDate,
      Long expectedCount) {}

  record EmployeeStatusBatchItem(
      UUID employeeId,
      boolean ok,
      String code,
      Long version,
      Boolean active,
      LocalDate hireDate,
      LocalDate terminationDate,
      List<EmployeeOffboardingBlocker> blockers) {
    public EmployeeStatusBatchItem {
      blockers = List.copyOf(blockers == null ? List.of() : blockers);
    }
  }

  record EmployeeStatusBatchResult(
      int scopeCount, int succeeded, int failed, List<EmployeeStatusBatchItem> items) {
    public EmployeeStatusBatchResult {
      items = List.copyOf(items);
    }
  }

  EmployeeStatusBatchPreview preview(EmployeeStatusBatchPreviewRequest input);

  EmployeeStatusBatchResult apply(EmployeeStatusBatchRequest input);

  Optional<EmployeeStatusBatchResult> history(UUID requestId);
}
