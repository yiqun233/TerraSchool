package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.finance.api.*;

/** 成本与支出的 HTTP 适配：锁月校验、幂等与审计都在应用服务内处理。 */
@RestController
@RequestMapping(produces = "application/json")
class ExpenseHttp {
  private final ExpenseQueries queries;
  private final ExpenseCommands commands;

  ExpenseHttp(ExpenseQueries queries, ExpenseCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  /** 支出明细：page 从 0 开始，size 上限 100。 */
  @GetMapping("/api/finance/expenses")
  ExpenseReport expenses(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "") String category,
      @RequestParam(required = false) UUID campusId,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "50") int size) {
    return queries.expenses(schoolId, from, to, status, category, campusId, page, size);
  }

  /** 汇总：groupBy=CATEGORY/MONTH/CAMPUS，只统计 RECORDED。 */
  @GetMapping("/api/finance/expenses/summary")
  ExpenseSummary summary(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "CATEGORY") String groupBy) {
    return queries.summary(schoolId, from, to, groupBy);
  }

  /** 导出 CSV：上限 5000 行，超限报 EXPORT_LIMIT_EXCEEDED。 */
  @GetMapping(value = "/api/finance/expenses/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "") String category,
      @RequestParam(required = false) UUID campusId) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"expenses.csv\"")
        .body(queries.exportCsv(schoolId, from, to, status, category, campusId));
  }

  /** 登记支出：按 occurred_on 所在月校验锁月。 */
  @PostMapping(value = "/api/finance/expenses", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  ExpenseView record(@RequestBody ExpenseCommands.RecordExpense command) {
    return commands.record(command);
  }

  /** 作废：必须给原因，只改状态不物理删除。 */
  @PostMapping(value = "/api/finance/expenses/{id}/void", consumes = "application/json")
  ExpenseView voidExpense(@PathVariable UUID id, @RequestBody ExpenseCommands.VoidExpense command) {
    return commands.voidExpense(id, command);
  }
}
