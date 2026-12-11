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
import org.teraschool.admissions.api.CustomerStatistics;

/** 客户资源与转化统计：只读汇总与 CSV 导出，权限与数据范围由统计服务按客户查看口径校验。 */
@RestController
@RequestMapping(value = "/api/admissions/customers/statistics", produces = "application/json")
class CustomerStatisticsHttp {
  private final CustomerStatistics.Queries queries;
  private final CustomerStatistics.Exports exports;

  CustomerStatisticsHttp(CustomerStatistics.Queries queries, CustomerStatistics.Exports exports) {
    this.queries = queries;
    this.exports = exports;
  }

  @GetMapping
  ResponseEntity<CustomerStatistics> statistics(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "CHANNEL") String groupBy) {
    return noStore(queries.statistics(schoolId, from, to, groupBy));
  }

  @GetMapping(value = "/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "CHANNEL") String groupBy) {
    var export = exports.exportCsv(schoolId, from, to, groupBy);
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
