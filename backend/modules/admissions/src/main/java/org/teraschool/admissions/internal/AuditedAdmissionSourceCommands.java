package org.teraschool.admissions.internal;

import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.*;
import org.teraschool.identity.api.AuditSubject;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.FailureAudit;
import org.teraschool.platform.api.RequestTrace;

/** 失败来源分类操作独立留痕，不记录来源名称或客户信息。 */
@Service
class AuditedAdmissionSourceCommands implements AdmissionSourceCommands {
  private final AdmissionSourceService target;
  private final CurrentActor actors;
  private final FailureAudit failures;

  AuditedAdmissionSourceCommands(
      AdmissionSourceService target, CurrentActor actors, FailureAudit failures) {
    this.target = target;
    this.actors = actors;
    this.failures = failures;
  }

  @Override
  public AdmissionSourceQueries.AdmissionSourceCategoryView create(
      AdmissionSourceCategoryCreate command) {
    return invoke(null, () -> target.create(command));
  }

  @Override
  public AdmissionSourceQueries.AdmissionSourceCategoryView update(
      UUID id, AdmissionSourceCategoryUpdate command) {
    return invoke(id, () -> target.update(id, command));
  }

  @Override
  public long replaceSchoolOptions(AdmissionSourceOptionsReplace command) {
    return invoke(
        command == null ? null : command.schoolId(), () -> target.replaceSchoolOptions(command));
  }

  @Override
  public AdmissionSourceQueries.AdmissionSourceCategoryView move(
      UUID id, AdmissionSourceCategoryMove command) {
    return invoke(id, () -> target.move(id, command));
  }

  @Override
  public AdmissionSourceQueries.CustomerSourceReassignmentResult reassignCustomers(
      UUID sourceCategoryId, CustomerSourceReassignment command) {
    return invoke(sourceCategoryId, () -> target.reassignCustomers(sourceCategoryId, command));
  }

  @Override
  public AdmissionSourceQueries.SourceCategoryImportResult importCategories(
      SourceCategoryImport command) {
    return invoke(null, () -> target.importCategories(command));
  }

  private <T> T invoke(UUID resource, Supplier<T> operation) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      try {
        return operation.get();
      } catch (RuntimeException error) {
        AuditSubject subject = actors.auditSubject().orElse(null);
        var code =
            error instanceof AccessDeniedException
                ? "ACCESS_DENIED"
                : error instanceof IllegalArgumentException
                    ? "INVALID_INPUT"
                    : error instanceof AdmissionSourceConflict conflict
                        ? conflict.code()
                        : "OPERATION_FAILED";
        try {
          failures.append(
              new FailureAudit.Entry(
                  UUID.randomUUID(),
                  RequestTrace.id(),
                  subject == null ? null : subject.tenantId(),
                  subject == null ? null : subject.accountId(),
                  FailureAudit.Action.ADMISSION_SOURCE_MAINTAIN,
                  RequestTrace.source(),
                  error instanceof AccessDeniedException
                          || error instanceof IllegalArgumentException
                          || error instanceof AdmissionSourceConflict
                      ? FailureAudit.Result.REJECTED
                      : FailureAudit.Result.FAILED,
                  code,
                  resource));
        } catch (RuntimeException auditError) {
          org.slf4j.LoggerFactory.getLogger(getClass())
              .error("ADMISSION_SOURCE_FAILURE_AUDIT_FAILED trace={}", RequestTrace.id());
        }
        throw error;
      }
    }
  }
}
