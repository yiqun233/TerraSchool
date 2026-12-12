package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.teraschool.finance.api.*;

/** 月结与预结算的 HTTP 适配：权限、锁月、幂等与审计都在应用服务内处理。 */
@RestController
@RequestMapping(produces = "application/json")
class MonthSettlementHttp {
  private final MonthSettlementQueries queries;
  private final MonthSettlementCommands commands;

  MonthSettlementHttp(MonthSettlementQueries queries, MonthSettlementCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  /** 月结单列表：period 为空返回最近 24 个月。 */
  @GetMapping("/api/finance/month-settlements")
  List<MonthSettlementView> list(
      @RequestParam UUID schoolId, @RequestParam(defaultValue = "") String period) {
    return queries.list(schoolId, period);
  }

  /** 预结算：现算应收/实收/退费/余额与课时三项，并写预览审计。 */
  @GetMapping("/api/finance/month-settlements/preview")
  MonthSettlementPreview preview(@RequestParam UUID schoolId, @RequestParam String period) {
    return queries.preview(schoolId, period);
  }

  /** 固化：把预结算写成 DRAFT 快照；同校同月已有快照时返回已有记录。 */
  @PostMapping(value = "/api/finance/month-settlements", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  MonthSettlementView create(
      @RequestBody MonthSettlementCommands.CreateMonthSettlement command) {
    return commands.create(command);
  }

  /** 确认：DRAFT → CONFIRMED，确认后只读。 */
  @PostMapping(
      value = "/api/finance/month-settlements/{id}/confirm",
      consumes = "application/json")
  MonthSettlementView confirm(
      @PathVariable UUID id, @RequestBody MonthSettlementCommands.ConfirmMonthSettlement command) {
    return commands.confirm(id, command);
  }

  /** 重开：需要独立权限，且已锁月的月份拒绝重开。 */
  @PostMapping(
      value = "/api/finance/month-settlements/{id}/reopen",
      consumes = "application/json")
  MonthSettlementView reopen(
      @PathVariable UUID id, @RequestBody MonthSettlementCommands.ReopenMonthSettlement command) {
    return commands.reopen(id, command);
  }
}
