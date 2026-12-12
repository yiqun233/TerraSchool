package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.finance.api.*;

/** 财务期间的 HTTP 适配：锁月与解锁都在应用服务内做权限、状态与审计处理。 */
@RestController
@RequestMapping(produces = "application/json")
class FinanceHttp {
  private final PeriodQueries queries;
  private final PeriodLockPreviewQueries previews;
  private final PeriodCommands commands;
  private final FinancialReportQueries reports;
  private final RevenueReportQueries revenue;
  private final BalanceCheckQueries balanceChecks;

  FinanceHttp(
      PeriodQueries queries,
      PeriodLockPreviewQueries previews,
      PeriodCommands commands,
      FinancialReportQueries reports,
      RevenueReportQueries revenue,
      BalanceCheckQueries balanceChecks) {
    this.queries = queries;
    this.previews = previews;
    this.commands = commands;
    this.reports = reports;
    this.revenue = revenue;
    this.balanceChecks = balanceChecks;
  }

  @GetMapping("/api/finance/capabilities")
  FinanceCapabilities capabilities() {
    return queries.capabilities();
  }

  @GetMapping("/api/finance/reports/funds-reconciliation")
  FundsReconciliation fundsReconciliation(@RequestParam UUID schoolId) {
    return reports.fundsReconciliation(schoolId);
  }

  @GetMapping("/api/finance/reports/receipt-daily")
  List<ReceiptDailyTotal> receiptDailyTotals(
      @RequestParam UUID schoolId, @RequestParam String from, @RequestParam String to) {
    return reports.receiptDailyTotals(schoolId, from, to);
  }

  /** 收款汇总：groupBy=DAY/METHOD/CAMPUS，净额 = 已确认实收 − 已支付现金退款。 */
  @GetMapping("/api/finance/reports/collection-summary")
  CollectionSummary collectionSummary(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "CAMPUS") String groupBy) {
    return reports.collectionSummary(schoolId, from, to, groupBy);
  }

  @GetMapping(
      value = "/api/finance/reports/collection-summary/export",
      produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportCollectionSummary(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "CAMPUS") String groupBy) {
    return ResponseEntity.ok()
        .header(
            "Content-Disposition",
            "attachment; filename=\"collection-summary.csv\"")
        .body(reports.exportCollectionSummaryCsv(schoolId, from, to, groupBy));
  }


  /** 班级收入：四类收入汇总 + 逐笔明细；权限为 FINANCE_REPORT_READ 与 PERIOD_READ。 */
  @GetMapping("/api/finance/reports/class-revenue")
  ClassRevenueReport classRevenue(
      @RequestParam UUID schoolId,
      @RequestParam UUID classId,
      @RequestParam String from,
      @RequestParam String to) {
    return revenue.classRevenue(schoolId, classId, from, to);
  }

  @GetMapping(
      value = "/api/finance/reports/class-revenue/export",
      produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportClassRevenue(
      @RequestParam UUID schoolId,
      @RequestParam UUID classId,
      @RequestParam String from,
      @RequestParam String to) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"class-revenue.csv\"")
        .body(revenue.exportClassRevenueCsv(schoolId, classId, from, to));
  }

  /** 学校收入：groupBy=MONTH/CAMPUS/CLASS，分组小计 + 下钻明细。 */
  @GetMapping("/api/finance/reports/school-revenue")
  SchoolRevenueReport schoolRevenue(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "CLASS") String groupBy) {
    return revenue.schoolRevenue(schoolId, from, to, groupBy);
  }

  @GetMapping(
      value = "/api/finance/reports/school-revenue/export",
      produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportSchoolRevenue(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "CLASS") String groupBy) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"school-revenue.csv\"")
        .body(revenue.exportSchoolRevenueCsv(schoolId, from, to, groupBy));
  }

  /** 资金课时对账：filter=mismatch 只返回有差异的报名，all 返回全部；汇总不受分页影响。 */
  @GetMapping("/api/finance/reports/balance-check")
  BalanceCheckReport balanceCheck(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "mismatch") String filter,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "50") int size) {
    return balanceChecks.balanceCheck(schoolId, from, to, filter, page, size);
  }

  /** 对账差异明细 CSV：UTF-8 BOM、单次最多 5000 行，导出写审计。 */
  @GetMapping(
      value = "/api/finance/reports/balance-check/export",
      produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportBalanceCheck(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "mismatch") String filter) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"balance-check.csv\"")
        .body(balanceChecks.exportBalanceCheckCsv(schoolId, from, to, filter));
  }

  @GetMapping("/api/finance/reports/daily-overview")
  DailyOverview dailyOverview(@RequestParam UUID schoolId, @RequestParam String day) {
    return reports.dailyOverview(schoolId, day);
  }

  @GetMapping("/api/finance/periods")
  List<PeriodView> periods(
      @RequestParam UUID schoolId, @RequestParam(defaultValue = "") String year) {
    return queries.periods(schoolId, year);
  }

  @GetMapping("/api/finance/periods/{period}/preview")
  PeriodLockPreview preview(@RequestParam UUID schoolId, @PathVariable String period) {
    return previews.preview(schoolId, period);
  }

  @PostMapping(value = "/api/finance/periods/batch-preview", consumes = "application/json")
  List<PeriodLockPreview> previewBatch(@RequestBody PeriodBatchPreviewRequest request) {
    return previews.preview(request);
  }

  /** 锁定某月：之后该月的收款、分配、退费与课次消费一律拒绝写入。 */
  @PostMapping(value = "/api/finance/periods/{period}/lock", consumes = "application/json")
  PeriodView lock(@PathVariable String period, @RequestBody LockPeriod command) {
    return commands.lock(
        command.schoolId(),
        new LockPeriod(command.schoolId(), period, command.reason(), command.expectedVersion()));
  }

  /** 解锁需要版本与原因，并写审计。 */
  @PostMapping(value = "/api/finance/periods/{period}/unlock", consumes = "application/json")
  PeriodView unlock(@PathVariable String period, @RequestBody LockPeriod command) {
    return commands.unlock(
        command.schoolId(),
        new LockPeriod(command.schoolId(), period, command.reason(), command.expectedVersion()));
  }

  @PostMapping(value = "/api/finance/periods/batch-lock", consumes = "application/json")
  PeriodBatchResult batchLock(@RequestBody PeriodBatchRequest request) {
    return commands.batchLock(request);
  }

  @PostMapping(value = "/api/finance/periods/batch-unlock", consumes = "application/json")
  PeriodBatchResult batchUnlock(@RequestBody PeriodBatchRequest request) {
    return commands.batchUnlock(request);
  }
}
