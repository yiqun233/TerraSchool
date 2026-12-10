package org.teraschool.server;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/business-attachments")
class BusinessAttachmentHttp {
  private final BusinessAttachmentService attachments;

  BusinessAttachmentHttp(BusinessAttachmentService attachments) {
    this.attachments = attachments;
  }

  @GetMapping("/{kind}/{owner}")
  List<BusinessAttachmentService.BusinessAttachmentView> list(
      @PathVariable BusinessAttachmentService.OwnerKind kind, @PathVariable UUID owner) {
    return attachments.list(kind, owner);
  }

  @PostMapping(
      value = "/{kind}/{owner}",
      consumes = "multipart/form-data",
      produces = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  BusinessAttachmentService.BusinessAttachmentView upload(
      @PathVariable BusinessAttachmentService.OwnerKind kind,
      @PathVariable UUID owner,
      @RequestParam UUID requestId,
      @RequestParam(required = false) UUID slotId,
      @RequestParam(required = false) Integer expectedVersion,
      @RequestPart("file") MultipartFile file)
      throws java.io.IOException {
    if (file.getSize() > 5 * 1024 * 1024) throw new IllegalArgumentException("附件超过 5 MB");
    return attachments.upload(
        kind,
        owner,
        new BusinessAttachmentService.Upload(
            requestId, slotId, expectedVersion, file.getOriginalFilename(), file.getBytes()));
  }

  @GetMapping("/{kind}/{owner}/{id}")
  ResponseEntity<byte[]> read(
      @PathVariable BusinessAttachmentService.OwnerKind kind,
      @PathVariable UUID owner,
      @PathVariable UUID id) {
    var file = attachments.read(kind, owner, id);
    boolean inline =
        file.contentType().equals("application/pdf") || file.contentType().startsWith("image/");
    var disposition = inline ? ContentDisposition.inline() : ContentDisposition.attachment();
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(file.contentType()))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            disposition.filename(file.name(), StandardCharsets.UTF_8).build().toString())
        .header("Content-Security-Policy", "sandbox")
        .header("X-Content-Type-Options", "nosniff")
        .cacheControl(CacheControl.noStore())
        .body(file.content());
  }

  @PostMapping(value = "/{kind}/{owner}/{id}/remove", consumes = "application/json")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void remove(
      @PathVariable BusinessAttachmentService.OwnerKind kind,
      @PathVariable UUID owner,
      @PathVariable UUID id,
      @RequestBody BusinessAttachmentService.Remove input) {
    attachments.remove(kind, owner, id, input);
  }
}
