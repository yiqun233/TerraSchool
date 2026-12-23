package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.funds.api.*;

/** 实收缴费审核台的 HTTP 适配：汇总/明细、批量审核、审核日期更正与导出。 */
@RestController
@RequestMapping(produces = "application/json")
class ReceiptReviewHttp {
  private final ReceiptReviewQueries queries;
  private final ReceiptReviewCommands commands;

  ReceiptReviewHttp(ReceiptReviewQueries queries, ReceiptReviewCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  /** mode=SUMMARY 按日期/方式/校区汇总；mode=DETAIL 返回收款明细。 */
  @GetMapping("/api/funds/receipt-reviews")
  ResponseEntity<?> reviews(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "SUMMARY") String mode) {
    if ("SUMMARY".equalsIgnoreCase(mode))
      return ResponseEntity.ok(queries.summaries(schoolId, from, to));
    if ("DETAIL".equalsIgnoreCase(mode))
      return ResponseEntity.ok(queries.details(schoolId, from, to));
    throw new IllegalArgumentException("模式须为 SUMMARY 或 DETAIL");
  }

  @GetMapping(value = "/api/funds/receipt-reviews/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam UUID schoolId,
      @RequestParam String from,
      @RequestParam String to,
      @RequestParam(defaultValue = "SUMMARY") String mode) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"receipt-reviews.csv\"")
        .body(queries.exportCsv(schoolId, from, to, mode));
  }

  /** 批量确认收款审核；重复请求按首次结果回放，已审核的收款不重复记审计。 */
  @PostMapping(value = "/api/funds/receipt-reviews/batch", consumes = "application/json")
  ReceiptReviewBatchResult confirmBatch(@RequestBody ConfirmReceiptReviews command) {
    return commands.confirmBatch(command);
  }

  @PostMapping(value = "/api/funds/receipt-reviews/delegate", consumes = "application/json")
  ReceiptReviewDetail delegate(@RequestBody DelegateReview command) {
    return commands.delegate(command);
  }

  @PostMapping(value = "/api/funds/receipt-reviews/withdraw", consumes = "application/json")
  ReceiptReviewDetail withdraw(@RequestBody WithdrawReceiptReview command) {
    return commands.withdraw(command);
  }

  /** 审核日期更正需要独立敏感权限，前后值、操作人与原因写审计。 */
  @PostMapping(value = "/api/funds/receipts/{id}/review-date", consumes = "application/json")
  ReceiptReviewDetail correctReviewDate(
      @PathVariable UUID id, @RequestBody CorrectReceiptReviewDate command) {
    return commands.correctReviewDate(
        new CorrectReceiptReviewDate(
            command.requestId(), id, command.reviewedOn(), command.reason()));
  }
}
