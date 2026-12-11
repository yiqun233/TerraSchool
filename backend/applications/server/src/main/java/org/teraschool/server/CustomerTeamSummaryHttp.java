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
import org.teraschool.admissions.api.CustomerTeamSummary;

/** 主管团队工作跟踪看板：只读汇总与 CSV 导出，数据范围由看板服务按客户可见口径校验。 */
@RestController
@RequestMapping(value = "/api/admissions/customers/team-summary", produces = "application/json")
class CustomerTeamSummaryHttp {
  private final CustomerTeamSummary.Queries queries;
  private final CustomerTeamSummary.Exports exports;

  CustomerTeamSummaryHttp(
      CustomerTeamSummary.Queries queries, CustomerTeamSummary.Exports exports) {
    this.queries = queries;
    this.exports = exports;
  }

  @GetMapping
  ResponseEntity<CustomerTeamSummary> teamSummary(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return noStore(queries.teamSummary(schoolId, from, to));
  }

  @GetMapping(value = "/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    var export = exports.exportCsv(schoolId, from, to);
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
