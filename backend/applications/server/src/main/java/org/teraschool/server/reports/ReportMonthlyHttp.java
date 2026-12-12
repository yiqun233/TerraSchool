package org.teraschool.server.reports;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.report.api.MonthlyFinalizeInput;
import org.teraschool.report.api.MonthlyReport;
import org.teraschool.report.api.MonthlyReportQueries;

/** K03-01 月度运营报告：预览、定稿与 CSV 导出；权限、快照与审计都在报表服务内处理。 */
@RestController
@RequestMapping(value = "/api/reports/monthly", produces = "application/json")
class ReportMonthlyHttp {
  private final MonthlyReportQueries reports;

  ReportMonthlyHttp(MonthlyReportQueries reports) {
    this.reports = reports;
  }

  /** 未定稿月份实时计算并标 provisional；定稿月份返回定稿时保存的快照。 */
  @GetMapping
  ResponseEntity<MonthlyReport> monthly(@RequestParam UUID schoolId, @RequestParam String period) {
    return noStore(reports.monthly(schoolId, period));
  }

  /** 定稿当月报告；同一 requestId 重放返回同一份快照。 */
  @PostMapping(value = "/finalize", consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<MonthlyReport> finalize(@RequestBody MonthlyFinalizeInput input) {
    return noStore(reports.finalizeMonthly(input.schoolId(), input.period(), input.requestId()));
  }

  @GetMapping(value = "/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(@RequestParam UUID schoolId, @RequestParam String period) {
    var content = reports.exportMonthlyCsv(schoolId, period);
    return csvResponse("月度运营报告-" + period + ".csv", content);
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  static ResponseEntity<String> csvResponse(String fileName, String content) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(fileName, StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(content);
  }
}
