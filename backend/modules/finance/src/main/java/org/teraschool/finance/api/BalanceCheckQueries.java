package org.teraschool.finance.api;

import java.util.UUID;

/** 资金、课时与差异核对（H14-01）：只读报表，不写账、不看锁月。 */
public interface BalanceCheckQueries {

  /** filter 取 mismatch（默认，只返回有差异的报名）或 all（全部报名）。 */
  BalanceCheckReport balanceCheck(
      UUID schoolId, String from, String to, String filter, int page, int size);

  /** 差异明细 CSV：UTF-8 BOM、单次最多 5000 行，导出写审计。 */
  String exportBalanceCheckCsv(UUID schoolId, String from, String to, String filter);
}
