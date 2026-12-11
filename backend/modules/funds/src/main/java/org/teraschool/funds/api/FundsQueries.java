package org.teraschool.funds.api;

import java.util.List;
import java.util.UUID;

public interface FundsQueries {
  FundsCapabilities capabilities();

  StudentBalance balance(UUID studentId);

  List<Receipt> receipts(UUID studentId);

  /** 某条收款的冲正记录；用于界面标记与对账。 */
  List<ReceiptReversal> receiptReversals(UUID receiptId);

  List<Allocation> allocations(UUID enrollmentId);

  /** 收款 CSV 导出（学校 + 日期范围），导出写审计。 */
  String exportReceiptsCsv(UUID schoolId, String from, String to);

  /** 同报名未收金额 = 净应收 − 有效分配。 */
  String outstanding(UUID enrollmentId);

  List<CashRefundView> cashRefunds(UUID enrollmentId);

  List<ServiceFeeRefundView> serviceFeeRefunds(UUID enrollmentId);

  /** 指定学校的收款银行账号目录；默认账号排在前面。 */
  List<BankAccount> bankAccounts(UUID schoolId);
}
