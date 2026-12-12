package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 退班申请与执行：先登记申请（含剩余课时与建议退费），再执行结束在班关系。
 *
 * <p>有资金事实时必须带已审批的 {@code ENROLLMENT_WITHDRAWAL} 审批；执行只结束在班关系并按既有退费链提示， 不自动退款，也不代为取消已排未上课次。
 */
public interface ClassWithdrawals {
  WithdrawalView request(UUID enrollmentId, RequestWithdrawal command);

  WithdrawalView execute(UUID withdrawalId, ExecuteWithdrawal command);

  List<WithdrawalView> withdrawals(UUID enrollmentId);

  record RequestWithdrawal(
      UUID requestId, UUID classId, String reason, String effectiveOn, UUID approvalId) {}

  /** 执行只要求请求身份：审批在执行前已由申请动作消费。 */
  record ExecuteWithdrawal(UUID requestId) {}

  record WithdrawalView(
      UUID id,
      UUID enrollmentId,
      UUID classId,
      String className,
      String reason,
      String effectiveOn,
      String status,
      UUID approvalId,
      String remainingHours,
      String suggestedRefund,
      UUID requestedBy,
      UUID executedBy,
      String createdAt,
      String executedAt) {}
}
