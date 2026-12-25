package org.teraschool.enrollment.api;

import java.math.BigDecimal;
import java.util.UUID;

/** 同一租户锁内核对团培换人资金，按原付款逐张结转。 */
public interface GroupReplacement {
  String replacementSnapshot(
      UUID classId, UUID source, UUID target, BigDecimal expected, UUID operator, boolean post);
}
