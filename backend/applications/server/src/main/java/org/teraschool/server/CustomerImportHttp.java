package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.admissions.api.CustomerImportCommands;
import org.teraschool.admissions.api.CustomerImportQueries;

/** 客户资源批量导入：预览不写库，提交按请求号幂等，批次详情按学校校验后返回。 */
@RestController
@RequestMapping(value = "/api/admissions/customers/imports", produces = "application/json")
class CustomerImportHttp {
  private final CustomerImportCommands commands;
  private final CustomerImportQueries queries;

  CustomerImportHttp(CustomerImportCommands commands, CustomerImportQueries queries) {
    this.commands = commands;
    this.queries = queries;
  }

  @PostMapping(value = "/preview", consumes = "application/json")
  ResponseEntity<CustomerImportCommands.ImportPreview> preview(
      @RequestParam UUID schoolId,
      @RequestBody CustomerImportCommands.ImportPreviewRequest command) {
    return noStore(commands.preview(command, schoolId));
  }

  @PostMapping(consumes = "application/json")
  ResponseEntity<CustomerImportQueries.ImportBatchView> commit(
      @RequestParam UUID schoolId, @RequestBody CustomerImportCommands.Commit command) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(commands.commit(command, schoolId));
  }

  @GetMapping("/{batchId}")
  ResponseEntity<CustomerImportQueries.ImportBatchView> batch(
      @PathVariable UUID batchId, @RequestParam UUID schoolId) {
    return noStore(queries.batch(batchId, schoolId));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
