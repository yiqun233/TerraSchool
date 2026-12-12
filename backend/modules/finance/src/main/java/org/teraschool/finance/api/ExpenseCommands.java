package org.teraschool.finance.api;

import java.util.UUID;

/**
 * 成本与支出命令（H13-01）：登记与作废。
 *
 * <p>登记与作废都校验 occurred_on 所在月是否已锁月；作废必须给原因，只改状态、不物理删除。
 * 两个命令都带 request_id，重复提交幂等返回同一结果。
 */
public interface ExpenseCommands {

  record RecordExpense(
      UUID requestId,
      UUID schoolId,
      UUID campusId,
      String category,
      String amount,
      String occurredOn,
      String supplier,
      String memo,
      String voucherNo) {}

  record VoidExpense(UUID requestId, String reason, Long expectedVersion) {}

  ExpenseView record(RecordExpense command);

  /** 作废：方法名避开 Java 关键字 void，HTTP 路径仍为 /{id}/void。 */
  ExpenseView voidExpense(UUID id, VoidExpense command);
}
