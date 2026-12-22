package org.teraschool.funds.api;

import java.util.UUID;

public interface FundsCommands {
  Receipt createReceipt(CreateReceipt command);

  Receipt voidReceipt(UUID id, FundsVersion command);

  /** 现金已付纠错：冲正 + 重录；原收款不变，生成负向流水，锁月时拒绝。 */
  ReversalApplication reversalApplication(UUID id, ReversalApplication command);

  ReceiptReversal reverseReceipt(UUID id, ReverseReceipt command);

  Allocation allocate(AllocateReceipt command);

  /** 记一条期初余额（迁移用）；不产生实收，也不影响未收金额。 */
  StudentBalance openBalance(OpenBalance command);

  /** 释放分配只把状态从 ACTIVE 迁到 RELEASED，不需要额外版本。 */
  Allocation releaseAllocation(UUID id);

  /** 退课时并退到账户：需要 REFUND_APPLY。 */
  RefundResult cancelHoursAndReturnToAccount(
      UUID enrollmentId, CancelHoursAndReturnCommand command);

  /** 服务费独立退费并重排报名分配，差额留在学员账户。 */
  ServiceFeeRefundResult refundServiceFee(UUID enrollmentId, RefundServiceFeeCommand command);

  /** 冲正尚未锁月的服务费退费，写补偿记录并重新分配余额。 */
  ServiceFeeRefundResult reverseServiceFeeRefund(
      UUID enrollmentId, ReverseServiceFeeRefundCommand command);

  /** 准备现金退款并冻结资金：需要 REFUND_PAY。 */
  CashRefundView prepareCashRefund(PrepareCashRefund command);

  /** 确认已实际支付：核销冻结并记现金退出。 */
  CashRefundView confirmCashRefundPaid(UUID id, ConfirmCashRefund command);

  /** 取消尚未支付的退款单并释放冻结。 */
  CashRefundView cancelCashRefund(UUID id, FundsVersion command);

  /** 新增学校银行账号；requestId 幂等。 */
  BankAccount createBankAccount(CreateBankAccount command);

  /** 修改学校银行账号；expectedVersion 必填。 */
  BankAccount updateBankAccount(UUID id, UpdateBankAccount command);

  /** 把账号设为同校唯一默认；已是默认时原样返回。 */
  BankAccount setDefaultBankAccount(UUID id, FundsVersion command);

  /** 登记银行收款清账；同一收款只能清账一次。 */
  Receipt clearReceipt(UUID id, ClearReceipt command);

  java.util.List<HoursReversal> hoursReversals(UUID id);

  HoursReversal advanceHours(UUID id, UUID original, HoursReversal.ReversalStep step);

  void recordRecovery(UUID refundId, HoursReversal.Recovery recovery);
}
