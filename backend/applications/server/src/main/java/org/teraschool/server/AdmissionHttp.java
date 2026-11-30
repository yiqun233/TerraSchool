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

  @GetMapping("/api/enrollment/schools/{school}/contract-template")
  EnrollmentContracts.ContractTemplate template(@PathVariable UUID school) {
    return contracts.template(school);
  }

  @PutMapping(
      value = "/api/enrollment/schools/{school}/contract-template",
      consumes = "application/json")
  EnrollmentContracts.ContractTemplate publish(
      @PathVariable UUID school, @RequestBody EnrollmentContracts.PublishContractTemplate input) {
    return contracts.publish(school, input);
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
