package org.teraschool.server;

import org.springframework.http.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
class Errors {
  private final RejectedRequestAudit audit;

  Errors(RejectedRequestAudit audit) {
    this.audit = audit;
  }

  @ExceptionHandler(org.teraschool.platform.api.AuditUnavailable.class)
  ResponseEntity<ProblemDetail> auditUnavailable() {
    return problem(503, "AUDIT_UNAVAILABLE");
  }

  @ExceptionHandler(org.teraschool.platform.api.DocumentUnavailable.class)
  ResponseEntity<ProblemDetail> documentUnavailable() {
    return problem(503, "BUSINESS_DOCUMENT_UNAVAILABLE");
  }

  @ExceptionHandler(org.teraschool.platform.api.ExportLimitExceeded.class)
  ResponseEntity<ProblemDetail> exportLimitExceeded() {
    return problem(409, "EXPORT_LIMIT_EXCEEDED");
  }

  @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
  ResponseEntity<ProblemDetail> unsupported(jakarta.servlet.http.HttpServletRequest request) {
    return contractRejected(request, 415, "UNSUPPORTED_MEDIA_TYPE");
  }

  @ExceptionHandler(org.springframework.web.HttpMediaTypeNotAcceptableException.class)
  ResponseEntity<ProblemDetail> unacceptable(jakarta.servlet.http.HttpServletRequest request) {
    return contractRejected(request, 406, "NOT_ACCEPTABLE");
  }

  private ResponseEntity<ProblemDetail> contractRejected(
      jakarta.servlet.http.HttpServletRequest request, int status, String code) {
    try {
      audit.record(request, code);
    } catch (org.teraschool.platform.api.AuditUnavailable unavailable) {
      return problem(503, "AUDIT_UNAVAILABLE");
    }
    return problem(status, code);
  }

  @ExceptionHandler(RuntimeException.class)
  ResponseEntity<ProblemDetail> unexpected(RuntimeException error) {
 
    if (error instanceof org.springframework.web.ErrorResponse response)
      return problem(response.getStatusCode().value(), "REQUEST_REJECTED");
    return problem(500, "OPERATION_FAILED");
  }

  @ExceptionHandler(org.teraschool.organization.api.OrganizationBlocked.class)
  ResponseEntity<ProblemDetail> organizationBlocked(
      org.teraschool.organization.api.OrganizationBlocked error) {
    // 沿用统一 ProblemDetail 的 type/code/traceId，再附加部门/校区停用阻断明细；
    // 不改变其他 409 的全局返回结构，也不把阻断写入请求正文或异常消息。
    var response = problem(409, error.code());
    response.getBody().setProperty("blockers", error.blockers());
    return response;
  }

  @ExceptionHandler(org.teraschool.organization.api.EmployeeOffboardingBlocked.class)
  ResponseEntity<ProblemDetail> employeeOffboardingBlocked(
      org.teraschool.organization.api.EmployeeOffboardingBlocked error) {
    // 员工停用阻断与学校/校区阻断共用稳定 409 响应，但 blockers 只含安全摘要和数量，不含客户个人信息。
    var response = problem(409, error.code());
    response.getBody().setProperty("blockers", error.blockers());
    return response;
  }

  @ExceptionHandler(org.teraschool.organization.api.OrganizationConflict.class)
  ResponseEntity<ProblemDetail> conflict(
      org.teraschool.organization.api.OrganizationConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.identity.api.AuthorizationConflict.class)
  ResponseEntity<ProblemDetail> authorizationConflict(
      org.teraschool.identity.api.AuthorizationConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.archive.api.StudentConflict.class)
  ResponseEntity<ProblemDetail> studentConflict(org.teraschool.archive.api.StudentConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.product.api.ProductConflict.class)
  ResponseEntity<ProblemDetail> productConflict(org.teraschool.product.api.ProductConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.enrollment.api.EnrollmentConflict.class)
  ResponseEntity<ProblemDetail> enrollmentConflict(
      org.teraschool.enrollment.api.EnrollmentConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.enrollment.api.PromotionConflict.class)
  ResponseEntity<ProblemDetail> promotionConflict(
      org.teraschool.enrollment.api.PromotionConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.funds.api.FundsConflict.class)
  ResponseEntity<ProblemDetail> fundsConflict(org.teraschool.funds.api.FundsConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.report.api.ReportConflict.class)
  ResponseEntity<ProblemDetail> reportConflict(org.teraschool.report.api.ReportConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.finance.api.PeriodConflict.class)
  ResponseEntity<ProblemDetail> periodConflict(org.teraschool.finance.api.PeriodConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.approval.api.ApprovalConflict.class)
  ResponseEntity<ProblemDetail> approvalConflict(
      org.teraschool.approval.api.ApprovalConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.teaching.api.TeachingConflict.class)
  ResponseEntity<ProblemDetail> teachingConflict(
      org.teraschool.teaching.api.TeachingConflict error) {
    if ("SWAP_SEARCH_TIMEOUT".equals(error.code())) return problem(503, error.code());
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.servicerecords.api.ServiceRecordsConflict.class)
  ResponseEntity<ProblemDetail> serviceRecordsConflict(
      org.teraschool.servicerecords.api.ServiceRecordsConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.teaching.api.ClassOperationConflict.class)
  ResponseEntity<ProblemDetail> classOperationConflict(
      org.teraschool.teaching.api.ClassOperationConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.teaching.api.ScheduleConflict.class)
  ResponseEntity<ProblemDetail> scheduleConflict(
      org.teraschool.teaching.api.ScheduleConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.migration.api.MigrationConflict.class)
  ResponseEntity<ProblemDetail> migrationConflict(
      org.teraschool.migration.api.MigrationConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.admissions.api.ChannelConflict.class)
  ResponseEntity<ProblemDetail> channelConflict(
      org.teraschool.admissions.api.ChannelConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.admissions.api.AdmissionSourceConflict.class)
  ResponseEntity<ProblemDetail> admissionSourceConflict(
      org.teraschool.admissions.api.AdmissionSourceConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.admissions.api.CustomerConflict.class)
  ResponseEntity<ProblemDetail> customerConflict(
      org.teraschool.admissions.api.CustomerConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.admissions.api.TrialConflict.class)
  ResponseEntity<ProblemDetail> trialConflict(org.teraschool.admissions.api.TrialConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.admissions.api.TrialRequestConflict.class)
  ResponseEntity<ProblemDetail> trialRequestConflict(
      org.teraschool.admissions.api.TrialRequestConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(org.teraschool.admissions.api.CampaignConflict.class)
  ResponseEntity<ProblemDetail> campaignConflict(
      org.teraschool.admissions.api.CampaignConflict error) {
    return problem(409, error.code());
  }

  @ExceptionHandler(AccessDeniedException.class)
  ResponseEntity<ProblemDetail> denied() {
    return problem(403, "ACCESS_DENIED");
  }

  @ExceptionHandler({
    IllegalArgumentException.class,
    org.springframework.http.converter.HttpMessageNotReadableException.class,
    org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class
  })
  ResponseEntity<ProblemDetail> invalid(
      Exception error, jakarta.servlet.http.HttpServletRequest request) {

    if (!(error instanceof IllegalArgumentException)) {
      try {
        audit.record(request, "INVALID_INPUT");
      } catch (org.teraschool.platform.api.AuditUnavailable unavailable) {
        return problem(503, "AUDIT_UNAVAILABLE");
      }
    }
    return problem(400, "INVALID_INPUT");
  }

  static ResponseEntity<ProblemDetail> problem(int status, String code) {
    var p = ProblemDetail.forStatus(status);
    p.setType(java.net.URI.create("urn:teraschool:error:" + code.toLowerCase()));
    p.setProperty("code", code);
    p.setProperty("traceId", org.teraschool.platform.api.RequestTrace.id());
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);
  }
}
