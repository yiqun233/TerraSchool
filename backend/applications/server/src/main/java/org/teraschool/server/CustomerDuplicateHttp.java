package org.teraschool.server;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.admissions.api.CustomerDuplicateExceptions;
import org.teraschool.admissions.api.CustomerDuplicates;

/** 客户判重与重复录入例外审计；权限与学校范围由服务层校验。 */
@RestController
@RequestMapping(value = "/api/admissions/customers", produces = "application/json")
class CustomerDuplicateHttp {
  private final CustomerDuplicates duplicates;
  private final CustomerDuplicateExceptions exceptions;

  CustomerDuplicateHttp(
      CustomerDuplicates duplicates, CustomerDuplicateExceptions exceptions) {
    this.duplicates = duplicates;
    this.exceptions = exceptions;
  }

  /** 只返回 NONE/SAME_SCHOOL/OTHER_SCHOOL，不返回他校客户任何标识。 */
  @GetMapping("/duplicate-check")
  ResponseEntity<CustomerDuplicates.DuplicateCheck> check(
      @RequestParam UUID schoolId, @RequestParam String phone) {
    return noStore(duplicates.check(schoolId, phone));
  }

  @GetMapping("/duplicate-exceptions")
  ResponseEntity<CustomerDuplicateExceptions.DuplicateExceptionPage> exceptions(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(required = false) UUID operatorId,
      @RequestParam(required = false) String source,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(exceptions.search(schoolId, from, to, operatorId, source, page, size));
  }

  @GetMapping(value = "/duplicate-exceptions/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(required = false) UUID operatorId,
      @RequestParam(required = false) String source) {
    var export = exceptions.exportCsv(schoolId, from, to, operatorId, source);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(export.fileName(), StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(export.csv());
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
