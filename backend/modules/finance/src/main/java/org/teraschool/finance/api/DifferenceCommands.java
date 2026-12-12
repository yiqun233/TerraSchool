package org.teraschool.finance.api;

import java.util.UUID;

/** 差额台账复核：批准按原财务月追加，核销保留原因；锁月时拒绝并提示解锁。 */
public interface DifferenceCommands {
  DifferenceView review(UUID id, ReviewDifference command);

  /** decision 取 APPROVE 或 WRITE_OFF；version 为乐观锁版本。 */
  record ReviewDifference(String decision, String reason, Long version) {}
}
