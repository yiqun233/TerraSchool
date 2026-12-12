package org.teraschool.admissions.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 公转私与共享申请：提交、审批、撤回、撤销共享。 */
public interface CustomerAccessRequestCommands {
  record TransferCreate(
      UUID requestId,
      UUID customerId,
      UUID targetOwnerId,
      String reason,
      LocalDate requestedUntil) {}

  record ShareCreate(
      UUID requestId,
      UUID customerId,
      List<UUID> employeeIds,
      String reason,
      LocalDate requestedUntil) {}

  record Decision(long expectedVersion, boolean approve, String reason) {}

  record Version(long expectedVersion) {}

  CustomerAccessRequest createTransfer(TransferCreate command);

  CustomerAccessRequest createShare(ShareCreate command);

  CustomerAccessRequest decideTransfer(UUID requestId, Decision command);

  CustomerAccessRequest decideShare(UUID requestId, Decision command);

  CustomerAccessRequest withdrawTransfer(UUID requestId, long expectedVersion);

  CustomerAccessRequest withdrawShare(UUID requestId, long expectedVersion);

  /** 撤销一条生效中的共享；负责人或具备审核动作者可执行。 */
  void revokeShare(UUID customerId, UUID employeeId);
}
