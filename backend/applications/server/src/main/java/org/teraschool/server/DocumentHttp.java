package org.teraschool.server;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.teraschool.organization.api.DocumentLibrary;

/**
 * 共享文档库 HTTP 适配器。
 *
 * <p>分类与文档的写操作都要求带 {@code requestId}（放在请求体里）做幂等；上传新版本用 multipart，
 * 文件字段名固定为 {@code file}。下载按发布状态鉴权后流式返回，并写审计。
 */
@RestController
@RequestMapping(produces = "application/json")
class DocumentHttp {
  private final DocumentLibrary library;

  DocumentHttp(DocumentLibrary library) {
    this.library = library;
  }

  /** 列出学校的文档分类；默认只返回启用的分类。 */
  @GetMapping("/api/organization/document-categories")
  List<DocumentLibrary.CategoryView> categories(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    return library.listCategories(schoolId, includeInactive);
  }

  /** 新建分类。 */
  @PostMapping(value = "/api/organization/document-categories", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  DocumentLibrary.CategoryView createCategory(
      @RequestParam UUID schoolId, @RequestBody DocumentLibrary.CategoryCreate input) {
    return library.createCategory(schoolId, input);
  }

  /** 修改分类名称、排序或启停。 */
  @PutMapping(value = "/api/organization/document-categories/{id}", consumes = "application/json")
  DocumentLibrary.CategoryView updateCategory(
      @PathVariable UUID id, @RequestBody DocumentLibrary.CategoryUpdate input) {
    return library.updateCategory(id, input);
  }

  /** 列出学校的文档；可按分类和状态过滤。 */
  @GetMapping("/api/organization/documents")
  List<DocumentLibrary.DocumentView> documents(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) UUID categoryId,
      @RequestParam(required = false) String status) {
    return library.listDocuments(schoolId, categoryId, status);
  }

  /** 新建文档（初始为草稿）。 */
  @PostMapping(value = "/api/organization/documents", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  DocumentLibrary.DocumentView createDocument(
      @RequestParam UUID schoolId, @RequestBody DocumentLibrary.DocumentCreate input) {
    return library.createDocument(schoolId, input);
  }

  /** 修改文档标题、说明、分类或可见范围。 */
  @PutMapping(value = "/api/organization/documents/{id}", consumes = "application/json")
  DocumentLibrary.DocumentView updateDocument(
      @PathVariable UUID id, @RequestBody DocumentLibrary.DocumentUpdate input) {
    return library.updateDocument(id, input);
  }

  /** 列出文档的全部历史版本。 */
  @GetMapping("/api/organization/documents/{id}/versions")
  List<DocumentLibrary.VersionView> versions(@PathVariable UUID id) {
    return library.listVersions(id);
  }

  /** 上传一个新版本；上传后成为当前版本，历史版本保留。 */
  @PostMapping(value = "/api/organization/documents/{id}/versions", consumes = "multipart/form-data")
  @ResponseStatus(HttpStatus.CREATED)
  DocumentLibrary.VersionView uploadVersion(
      @PathVariable UUID id,
      @RequestParam UUID requestId,
      @RequestPart("file") MultipartFile file)
      throws java.io.IOException {
    if (file.getSize() > 5242880) throw new IllegalArgumentException("文档超过5MB");
    return library.uploadVersion(
        id,
        new DocumentLibrary.UploadVersion(
            requestId, file.getOriginalFilename(), file.getContentType(), file.getBytes()));
  }

  /** 下载指定版本；未发布或已归档的文档仅维护者可下载。 */
  @GetMapping("/api/organization/documents/{id}/versions/{versionId}/download")
  ResponseEntity<byte[]> download(@PathVariable UUID id, @PathVariable UUID versionId) {
    var file = library.download(id, versionId);
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(file.contentType()))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(file.name(), StandardCharsets.UTF_8)
                .build()
                .toString())
        .header("X-Content-Type-Options", "nosniff")
        .header("Content-Security-Policy", "sandbox")
        .cacheControl(CacheControl.noStore())
        .body(file.content());
  }

  /** 发布文档；草稿至少需要一个版本。 */
  @PostMapping(value = "/api/organization/documents/{id}/publish", consumes = "application/json")
  DocumentLibrary.DocumentView publish(
      @PathVariable UUID id, @RequestBody DocumentLibrary.StatusCommand input) {
    return library.publish(id, input);
  }

  /** 归档文档；归档后不再对普通查看者可见。 */
  @PostMapping(value = "/api/organization/documents/{id}/archive", consumes = "application/json")
  DocumentLibrary.DocumentView archive(
      @PathVariable UUID id, @RequestBody DocumentLibrary.StatusCommand input) {
    return library.archive(id, input);
  }
}
