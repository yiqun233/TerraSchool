package org.teraschool.finance.api;

import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

/** 由业务事实所有模块提供的财务期间待办计数。 */
public interface PeriodWorkItemsProvider {
  /** 读取这些待办所需的业务权限。 */
  String requiredAction();

  List<PeriodWorkItem> pending(UUID schoolId, YearMonth period);
}
