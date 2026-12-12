package org.teraschool.finance.api;

import java.util.List;
import java.util.UUID;

/**
 * 月结与预结算查询（H08-01）。
 *
 * <p>预览按学校自然月现算应收、实收、退费、余额与课时三项，不读写历史月结快照；
 * 列表只返回已固化的月结单。所有金额与课时都以两位小数字符串返回，避免前端精度损失。
 */
public interface MonthSettlementQueries {

  /** 预结算：按 schoolId + period(YYYY-MM) 现算并写预览审计，settlement 为该月已固化快照（可为 null）。 */
  MonthSettlementPreview preview(UUID schoolId, String period);

  /** 该校月结单：period 为空时返回最近 24 个月的记录；period 非空时只返回该月。 */
  List<MonthSettlementView> list(UUID schoolId, String period);
}
