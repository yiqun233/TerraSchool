package org.teraschool.server;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.teraschool.organization.api.PersonnelAttachments;

@RestController
@RequestMapping("/api/organization/employees/{employee}/attachments")
class PersonnelAttachmentHttp {
  private final BusinessAttachmentService attachments;

  PersonnelAttachmentHttp(BusinessAttachmentService attachments) {
    this.attachments = attachments;
  }

  @GetMapping(produces = "application/json")
  List<PersonnelAttachments.AttachmentView> list(@PathVariable UUID employee) {
    return attachments.list(BusinessAttachmentService.OwnerKind.PERSONNEL, employee).stream()
        .filter(item -> item.status().equals("ACTIVE"))
        .map(item -> view(employee, item))
        .toList();
  }

  @PostMapping(consumes = "multipart/form-data", produces = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  PersonnelAttachments.AttachmentView upload(
      @PathVariable UUID employee,
      @RequestParam UUID requestId,
      @RequestPart("file") MultipartFile file)
      throws java.io.IOException {
    if (file.getSize() > 5242880) throw new IllegalArgumentException("附件超过5MB");
    return view(
        employee,
        attachments.upload(
            BusinessAttachmentService.OwnerKind.PERSONNEL,
            employee,
            new BusinessAttachmentService.Upload(
                requestId, null, null, file.getOriginalFilename(), file.getBytes())));
  }

  @GetMapping("/{id}")
  ResponseEntity<byte[]> download(@PathVariable UUID employee, @PathVariable UUID id) {
    var file = attachments.read(BusinessAttachmentService.OwnerKind.PERSONNEL, employee, id);
    boolean inline =
        file.contentType().equals("application/pdf") || file.contentType().startsWith("image/");
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(file.contentType()))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            (inline ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(file.name(), StandardCharsets.UTF_8)
                .build()
                .toString())
        .header("X-Content-Type-Options", "nosniff")
        .cacheControl(CacheControl.noStore())
        .body(file.content());
  }

  @PostMapping(value = "/{id}/remove", consumes = "application/json")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void remove(
      @PathVariable UUID employee,
      @PathVariable UUID id,
      @RequestBody PersonnelAttachments.RemoveAttachment input) {
    attachments.remove(
        BusinessAttachmentService.OwnerKind.PERSONNEL,
        employee,
        id,
        new BusinessAttachmentService.Remove(input.expectedVersion()));
  }

  private PersonnelAttachments.AttachmentView view(
      UUID employee, BusinessAttachmentService.BusinessAttachmentView item) {
    return new PersonnelAttachments.AttachmentView(
        item.id(), employee, item.name(), item.size(), item.version());
  }
}
