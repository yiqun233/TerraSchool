package org.teraschool.archive.api;

import java.util.UUID;

/**
 * 撤销审核前的跨域事实检查。
 *
 * <p>已经产生报名等业务事实的学员不能被改回待审或标记无效，否则历史数据会与新规则自相矛盾。 各域在自己的模块内实现本契约并返回阻断原因，档案模块不直接读取其它域的 schema。
 */
public interface StudentReviewGuard {
  /** 返回阻断原因，没有事实阻断时返回 null。 */
  String blockReason(UUID studentId);
}
