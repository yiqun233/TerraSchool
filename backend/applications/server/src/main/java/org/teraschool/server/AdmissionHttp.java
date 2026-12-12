package org.teraschool.server;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.teraschool.enrollment.api.AdmissionPolicy;
import org.teraschool.enrollment.api.EnrollmentContracts;

@RestController
@RequestMapping(produces = "application/json")
class AdmissionHttp {
  private final AdmissionPolicy policies;
  private final EnrollmentContracts contracts;

  AdmissionHttp(AdmissionPolicy policies, EnrollmentContracts contracts) {
    this.policies = policies;
    this.contracts = contracts;
  }

  @GetMapping("/api/enrollment/schools/{school}/admission-policy")
  AdmissionPolicy.AdmissionPolicyView policy(@PathVariable UUID school) {
    return policies.policy(school);
  }

  @PutMapping(
      value = "/api/enrollment/schools/{school}/admission-policy",
      consumes = "application/json")
  AdmissionPolicy.AdmissionPolicyView savePolicy(
      @PathVariable UUID school, @RequestBody AdmissionPolicy.AdmissionPolicyUpdate input) {
    return policies.update(school, input);
  }

  @PostMapping(
      value = "/api/enrollment/schools/{school}/admission-policy/impact-preview",
      consumes = "application/json")
  AdmissionPolicy.AdmissionPolicyImpact previewPolicy(
      @PathVariable UUID school, @RequestBody AdmissionPolicy.AdmissionPolicyUpdate input) {
    return policies.preview(school, input);
  }

  @GetMapping("/api/enrollment/tenant/admission-policy")
  AdmissionPolicy.AdmissionPolicyView tenantAdmissionPolicy() {
    return policies.tenantDefaults();
  }

  @PutMapping(value = "/api/enrollment/tenant/admission-policy", consumes = "application/json")
  AdmissionPolicy.AdmissionPolicyView saveTenantAdmissionPolicy(
      @RequestBody AdmissionPolicy.AdmissionPolicyUpdate input) {
    return policies.updateTenantDefaults(input);
  }

  @PostMapping(
      value = "/api/enrollment/tenant/admission-policy/impact-preview",
      consumes = "application/json")
  AdmissionPolicy.AdmissionPolicyImpact previewTenantAdmissionPolicy(
      @RequestBody AdmissionPolicy.AdmissionPolicyUpdate input) {
    return policies.previewTenantDefaults(input);
  }

  @PostMapping(
      value = "/api/enrollment/schools/{school}/admission-policy/inherit",
      consumes = "application/json")
  AdmissionPolicy.AdmissionPolicyView inheritTenantAdmissionPolicy(
      @PathVariable UUID school, @RequestBody InheritAdmissionPolicy input) {
    return policies.inheritTenantDefaults(school, input.expectedVersion());
  }

  @GetMapping("/api/enrollment/schools/{school}/admission-policy/history")
  List<AdmissionPolicy.AdmissionPolicyVersion> admissionPolicyHistory(@PathVariable UUID school) {
    return policies.history(school);
  }

  @PostMapping(
      value = "/api/enrollment/schools/{school}/admission-policy/history/{historyId}/restore",
      consumes = "application/json")
  AdmissionPolicy.AdmissionPolicyView restoreAdmissionPolicy(
      @PathVariable UUID school,
      @PathVariable UUID historyId,
      @RequestBody RestoreAdmissionPolicy input) {
    return policies.restore(school, historyId, input.expectedVersion());
  }

  @GetMapping("/api/enrollment/tenant/admission-policy/history")
  List<AdmissionPolicy.AdmissionPolicyVersion> tenantAdmissionPolicyHistory() {
    return policies.tenantHistory();
  }

  @PostMapping(
      value = "/api/enrollment/tenant/admission-policy/history/{historyId}/restore",
      consumes = "application/json")
  AdmissionPolicy.AdmissionPolicyView restoreTenantAdmissionPolicy(
      @PathVariable UUID historyId, @RequestBody RestoreAdmissionPolicy input) {
    return policies.restoreTenant(historyId, input.expectedVersion());
  }

  record InheritAdmissionPolicy(Long expectedVersion) {}

  record RestoreAdmissionPolicy(Long expectedVersion) {}

  @GetMapping("/api/enrollment/schools/{school}/contract-templates")
  EnrollmentContracts.ContractTemplateCatalog templateCatalog(@PathVariable UUID school) {
    return contracts.templateCatalog(school);
  }

  @PutMapping(
      value = "/api/enrollment/schools/{school}/contract-templates/{templateId}/draft",
      consumes = "application/json")
  EnrollmentContracts.ContractTemplateVersion saveTemplateDraft(
      @PathVariable UUID school,
      @PathVariable UUID templateId,
      @RequestBody EnrollmentContracts.SaveContractTemplateDraft input) {
    if (input == null || !templateId.equals(input.templateId()))
      throw new IllegalArgumentException("模板路径与请求身份不一致");
    return contracts.saveTemplateDraft(school, input);
  }

  @PostMapping(
      value = "/api/enrollment/schools/{school}/contract-templates/{templateId}/publish",
      consumes = "application/json")
  EnrollmentContracts.ContractTemplateVersion publishTemplate(
      @PathVariable UUID school,
      @PathVariable UUID templateId,
      @RequestBody EnrollmentContracts.PublishContractTemplateVersion input) {
    return contracts.publishTemplate(school, templateId, input);
  }

  @PostMapping(
      value = "/api/enrollment/schools/{school}/contract-templates/preview",
      consumes = "application/json",
      produces = "application/pdf")
  ResponseEntity<byte[]> previewTemplate(
      @PathVariable UUID school,
      @RequestBody EnrollmentContracts.ContractTemplatePreviewRequest input) {
    var file = contracts.previewTemplate(school, input);
    return pdf(file.fileName(), file.content(), false);
  }

  @PutMapping(
      value = "/api/enrollment/schools/{school}/contract-signing-parties/{unitId}",
      consumes = "application/json")
  EnrollmentContracts.ContractSigningParty updateSigningParty(
      @PathVariable UUID school,
      @PathVariable UUID unitId,
      @RequestBody EnrollmentContracts.SaveContractSigningParty input) {
    return contracts.updateSigningParty(school, unitId, input);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/payment-rules")
  AdmissionPolicy.EnrollmentRules rules(@PathVariable UUID id) {
    return policies.enrollmentRules(id);
  }

  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/payment-exceptions",
      consumes = "application/json")
  AdmissionPolicy.PaymentExceptionView grantException(
      @PathVariable UUID id, @RequestBody AdmissionPolicy.PaymentExceptionInput input) {
    return policies.grant(id, input);
  }

  @DeleteMapping("/api/enrollment/enrollments/{id}/payment-exceptions/{exceptionId}")
  ResponseEntity<Void> revokeException(@PathVariable UUID id, @PathVariable UUID exceptionId) {
    policies.revoke(id, exceptionId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/api/enrollment/enrollments/{id}/contracts")
  EnrollmentContracts.ContractContext contracts(@PathVariable UUID id) {
    return contracts.context(id);
  }

  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/precontracts",
      consumes = "application/json")
  EnrollmentContracts.ContractSummary precontract(
      @PathVariable UUID id, @RequestBody EnrollmentContracts.CreatePrecontract input) {
    return contracts.precontract(id, input);
  }

  @PostMapping(value = "/api/enrollment/contracts/{id}/convert", consumes = "application/json")
  EnrollmentContracts.ContractSummary convert(
      @PathVariable UUID id, @RequestBody EnrollmentContracts.ConvertPrecontract input) {
    return contracts.convert(id, input);
  }

  @GetMapping("/api/enrollment/contracts")
  EnrollmentContracts.ContractArchivePage archive(
      @RequestParam(required = false) UUID school,
      @RequestParam(required = false) String kind,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String search,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return contracts.archive(school, kind, status, search, page, size);
  }

  @PostMapping(value = "/api/enrollment/enrollments/{id}/contracts", consumes = "application/json")
  EnrollmentContracts.ContractSummary generate(
      @PathVariable UUID id, @RequestBody EnrollmentContracts.CreateContract input) {
    return contracts.generate(id, input);
  }

  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/external-contract",
      consumes = "multipart/form-data")
  EnrollmentContracts.ContractSummary attach(
      @PathVariable UUID id,
      @RequestParam UUID requestId,
      @RequestParam List<UUID> enrollmentIds,
      @RequestParam String signedOn,
      @RequestParam String externalNumber,
      @RequestPart MultipartFile pdf)
      throws IOException {
    return contracts.importSigned(
        id, requestId, enrollmentIds, signedOn, externalNumber, pdf.getBytes());
  }

  @PostMapping(value = "/api/enrollment/contracts/{id}/signature", consumes = "multipart/form-data")
  EnrollmentContracts.ContractSummary signature(
      @PathVariable UUID id, @RequestParam String signedOn, @RequestPart MultipartFile pdf)
      throws IOException {
    return contracts.recordSignature(id, signedOn, pdf.getBytes());
  }

  @PostMapping(value = "/api/enrollment/contracts/{id}/prints", consumes = "application/json")
  EnrollmentContracts.ContractPrintRecord recordPrint(
      @PathVariable UUID id, @RequestBody EnrollmentContracts.RecordContractPrint input) {
    return contracts.recordPrint(id, input);
  }

  @GetMapping("/api/enrollment/contracts/{id}/prints")
  List<EnrollmentContracts.ContractPrintRecord> prints(@PathVariable UUID id) {
    return contracts.prints(id);
  }

  @GetMapping(value = "/api/enrollment/contracts/{id}/original", produces = "application/pdf")
  ResponseEntity<byte[]> download(
      @PathVariable UUID id, @RequestParam(defaultValue = "false") boolean signed) {
    var file = contracts.download(id, signed);
    return pdf(file.fileName(), file.content(), signed);
  }

  static ResponseEntity<byte[]> pdf(String name, byte[] bytes, boolean attachment) {
    var content = attachment ? ContentDisposition.attachment() : ContentDisposition.inline();
    return ResponseEntity.ok()
        .contentType(MediaType.APPLICATION_PDF)
        .cacheControl(CacheControl.noStore())
        .header(HttpHeaders.CONTENT_DISPOSITION, content.filename(name).build().toString())
        .header("Content-Security-Policy", "sandbox")
        .header("X-Content-Type-Options", "nosniff")
        .body(bytes);
  }
}
