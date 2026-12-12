package org.teraschool.server.reports;

import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.report.api.SalesReport;
import org.teraschool.report.api.SalesReportQueries;

/** K05-01 销售额与业务构成：按学校/校区/月份/产品/顾问五维汇总，并支持 CSV 导出。 */
@RestController
@RequestMapping(value = "/api/reports/sales", produces = "application/json")
class ReportSalesHttp {
  private final SalesReportQueries reports;

  ReportSalesHttp(SalesReportQueries reports) {
    this.reports = reports;
  }

  @GetMapping
  ResponseEntity<SalesReport> sales(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "SCHOOL") String groupBy) {
    return ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(reports.sales(schoolId, from, to, groupBy));
  }

  @GetMapping(value = "/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "SCHOOL") String groupBy) {
    var content = reports.exportSalesCsv(schoolId, from, to, groupBy);
    return ReportMonthlyHttp.csvResponse("销售额-" + from + "-" + to + ".csv", content);
  }
}
