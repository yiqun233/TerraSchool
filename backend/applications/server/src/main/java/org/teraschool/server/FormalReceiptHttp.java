package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.funds.api.FormalReceipts;

@RestController
@RequestMapping(produces = "application/json")
class FormalReceiptHttp {
  private final FormalReceipts documents;

  FormalReceiptHttp(FormalReceipts documents) {
    this.documents = documents;
  }

  @GetMapping("/api/funds/schools/{school}/receipt-template")
  FormalReceipts.FormalReceiptTemplate template(@PathVariable UUID school) {
    return documents.template(school);
  }

  @GetMapping("/api/funds/schools/{school}/receipt-templates")
  FormalReceipts.ReceiptTemplateCatalog catalog(@PathVariable UUID school) {
    return documents.catalog(school);
  }

  @PutMapping(value = "/api/funds/schools/{school}/receipt-template", consumes = "application/json")
  FormalReceipts.FormalReceiptTemplate publish(
      @PathVariable UUID school, @RequestBody FormalReceipts.PublishReceiptTemplate input) {
    return documents.publish(school, input);
  }

  @PutMapping(
      value = "/api/funds/schools/{school}/receipt-templates/{unitId}",
      consumes = "application/json")
  FormalReceipts.ReceiptTemplateScope publish(
      @PathVariable UUID school,
      @PathVariable UUID unitId,
      @RequestBody FormalReceipts.PublishReceiptTemplateVersion input) {
    return documents.publish(school, unitId, input);
  }

  @PostMapping(
      value = "/api/funds/schools/{school}/receipt-templates/{unitId}/preview",
      consumes = "application/json",
      produces = "application/pdf")
  ResponseEntity<byte[]> preview(
      @PathVariable UUID school,
      @PathVariable UUID unitId,
      @RequestBody FormalReceipts.PreviewReceiptTemplate input) {
    var file = documents.preview(school, unitId, input);
    return AdmissionHttp.pdf(file.fileName(), file.content(), false);
  }

  @GetMapping("/api/funds/receipts/{id}/document")
  FormalReceipts.FormalReceiptView receipt(@PathVariable UUID id) {
    return documents.receipt(id);
  }

  @PostMapping("/api/funds/receipts/{id}/document/review")
  FormalReceipts.FormalReceiptView review(@PathVariable UUID id) {
    return documents.review(id);
  }

  @PostMapping("/api/funds/receipts/{id}/document")
  FormalReceipts.FormalReceiptView issueReceipt(@PathVariable UUID id) {
    return documents.issueReceipt(id);
  }

  @GetMapping(value = "/api/funds/receipts/{id}/document/pdf", produces = "application/pdf")
  ResponseEntity<byte[]> receiptPdf(
      @PathVariable UUID id, @RequestParam(defaultValue = "false") boolean download) {
    var file = documents.download(id, false);
    return AdmissionHttp.pdf(file.fileName(), file.content(), download);
  }

  @GetMapping("/api/funds/refunds/{id}/document")
  FormalReceipts.FormalReceiptView refund(@PathVariable UUID id) {
    return documents.refund(id);
  }

  @PostMapping("/api/funds/refunds/{id}/document")
  FormalReceipts.FormalReceiptView issueRefund(@PathVariable UUID id) {
    return documents.issueRefund(id);
  }

  @GetMapping(value = "/api/funds/refunds/{id}/document/pdf", produces = "application/pdf")
  ResponseEntity<byte[]> refundPdf(
      @PathVariable UUID id, @RequestParam(defaultValue = "false") boolean download) {
    var file = documents.download(id, true);
    return AdmissionHttp.pdf(file.fileName(), file.content(), download);
  }
}
