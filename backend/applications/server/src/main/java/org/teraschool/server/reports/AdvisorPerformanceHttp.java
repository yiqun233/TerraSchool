package org.teraschool.server.reports;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.platform.api.CsvExport;

/**
 * 顾问业绩对账（K19-01）的 HTTP 端点：按顾问/校区对账、CSV 导出与提成规则维护。
 *
 * <p>对账本身是只读查询，但导出与规则维护分别需要 REPORT_EXPORT 与 COMMISSION_RULE_MAINTAIN， 因此拆成同一路径下的三个入口，权限由服务层逐一复核。
 */
@RestController
@RequestMapping(value = "/api/reports/advisor-performance", produces = "application/json")
class AdvisorPerformanceHttp {
  private final AdvisorPerformanceService service;

  AdvisorPerformanceHttp(AdvisorPerformanceService service) {
    this.service = service;
  }

  /** 对账页学校下拉；无报道表权限时按招生读取范围返回。 */
  @GetMapping("/schools")
  List<AdvisorPerformance.SchoolBrief> schools() {
    return service.schools();
  }

  /** 业绩对账：groupBy 省略按顾问，CAMPUS 按校区；无报道表权限的顾问自动只看本人。 */
  @GetMapping
  AdvisorPerformance.AdvisorReport report(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "CONSULTANT") String groupBy) {
    return service.report(schoolId, from, to, groupBy);
  }

  /** 导出对账 CSV；超过 5000 行返回 409 EXPORT_LIMIT_EXCEEDED。 */
  @GetMapping(value = "/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "CONSULTANT") String groupBy) {
    var report = service.export(schoolId, from, to, groupBy);
    CsvExport.requireComplete(report.rows().size());
    var csv = new StringBuilder("\ufeff");
    csv.append("顾问,校区,报名数,报名金额,实收,退费,净实收,提成比例,提成\r\n");
    for (var row : report.rows())
      csv.append(CsvExport.cell(row.consultantName()))
          .append(",")
          .append(CsvExport.cell(row.campusName()))
          .append(",")
          .append(CsvExport.cell(String.valueOf(row.enrollments())))
          .append(",")
          .append(CsvExport.cell(row.enrollAmount()))
          .append(",")
          .append(CsvExport.cell(row.collected()))
          .append(",")
          .append(CsvExport.cell(row.refunded()))
          .append(",")
          .append(CsvExport.cell(row.netCollected()))
          .append(",")
          .append(CsvExport.cell(row.commissionRate()))
          .append(",")
          .append(CsvExport.cell(row.commission()))
          .append("\r\n");
    csv.append("合计,,")
        .append(CsvExport.cell(""))
        .append(",")
        .append(CsvExport.cell(report.totalEnrollAmount()))
        .append(",")
        .append(CsvExport.cell(report.totalCollected()))
        .append(",")
        .append(CsvExport.cell(report.totalRefunded()))
        .append(",")
        .append(CsvExport.cell(report.totalNetCollected()))
        .append(",")
        .append(CsvExport.cell(""))
        .append(",")
        .append(CsvExport.cell(report.totalCommission()))
        .append("\r\n");
    return ResponseEntity.ok()
        .header(
            "Content-Disposition",
            "attachment; filename=\"advisor-performance-"
                + report.from()
                + "-"
                + report.to()
                + ".csv\"")
        .body(csv.toString());
  }

  /** 当前提成规则；每校至多一条。 */
  @GetMapping("/commission-rules")
  List<AdvisorPerformance.CommissionRuleView> rules(@RequestParam UUID schoolId) {
    return service.commissionRules(schoolId);
  }

  /** 登记提成规则；同 requestId 幂等，内容不同返回 IDEMPOTENCY_MISMATCH，重复登记返回 COMMISSION_RULE_EXISTS。 */
  @PostMapping(value = "/commission-rules", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  AdvisorPerformance.CommissionRuleView create(
      @RequestBody AdvisorPerformance.SaveCommissionRule command) {
    return service.create(toRequest(command));
  }

  /** 修改提成规则；expectedVersion 不一致返回 VERSION_CONFLICT。 */
  @PutMapping(value = "/commission-rules/{id}", consumes = "application/json")
  AdvisorPerformance.CommissionRuleView update(
      @PathVariable UUID id, @RequestBody AdvisorPerformance.SaveCommissionRule command) {
    return service.update(id, toRequest(command));
  }

  private static AdvisorPerformanceService.SaveRequest toRequest(
      AdvisorPerformance.SaveCommissionRule command) {
    if (command == null) return null;
    return new AdvisorPerformanceService.SaveRequest(
        command.schoolId(),
        command.rate(),
        command.basis(),
        command.effectiveFrom(),
        command.requestId(),
        command.expectedVersion());
  }
}
