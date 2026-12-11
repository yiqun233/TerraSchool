package org.teraschool.enrollment.api;

import java.util.List;

public interface DepositQueries {
  /** 定金单列表：到期只标逾期，不改状态。 */
  DepositPage list(
      java.util.UUID schoolId,
      String status,
      String expiringBefore,
      java.util.UUID customerId,
      int page,
      int size);

  record DepositPage(List<DepositView> items, int page, int size, long total) {
    public DepositPage {
      items = List.copyOf(items);
    }
  }
}
