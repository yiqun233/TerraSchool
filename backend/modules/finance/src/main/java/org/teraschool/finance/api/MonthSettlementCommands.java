package org.teraschool.finance.api;

import java.util.UUID;

/**
 * 月结命令（H08-01）：固化、确认、重开。
 *
 * <p>三个命令都带 request_id，重复提交必须幂等返回同一结果；
 * 确认后快照只读，重开需要独立的 FINANCE_SETTLEMENT_REOPEN 动作，且已锁月时拒绝重开。
 */
public interface MonthSettlementCommands {

  /** 固化当月预结算为 DRAFT 快照；同校同月已有快照时直接返回已有记录。 */
  record CreateMonthSettlement(UUID requestId, UUID schoolId, String period) {}

  /** 确认快照：DRAFT → CONFIRMED，确认后只读；expectedVersion 非空时做乐观并发校验。 */
  record ConfirmMonthSettlement(UUID requestId, Long expectedVersion) {}

  /** 重开快照：CONFIRMED → DRAFT，必须给出原因；已锁月时拒绝。 */
  record ReopenMonthSettlement(UUID requestId, String reason, Long expectedVersion) {}

  MonthSettlementView create(CreateMonthSettlement command);

  MonthSettlementView confirm(UUID id, ConfirmMonthSettlement command);

  MonthSettlementView reopen(UUID id, ReopenMonthSettlement command);
}
