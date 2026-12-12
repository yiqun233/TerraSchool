package org.teraschool.teaching.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** 换课的原始课关系查询与导出：谁在什么时候把哪名学员从哪个课次换到了哪个课次。 */
public interface LessonSwap {
  /** 一条换课记录，换出/换入课次、时间与操作人都在内。 */
  record LessonSwapView(
      UUID id,
      UUID enrollmentId,
      String studentName,
      UUID sourceLessonId,
      String sourceClassName,
      String sourceLessonDate,
      String sourceStartsAt,
      BigDecimal sourceHours,
      UUID targetLessonId,
      String targetClassName,
      String targetLessonDate,
      String targetStartsAt,
      BigDecimal targetHours,
      BigDecimal hoursDelta,
      BigDecimal amountDelta,
      boolean overCapacity,
      String operatorLogin,
      String reason,
      String operatedAt) {}

  /**
   * 换课记录与导出数据。
   *
   * @param overCapacityAllowed 当前账号是否可超额换入（决定界面是否显示例外入口）
   */
  record LessonSwapJournal(
      String from, String to, List<LessonSwapView> swaps, boolean overCapacityAllowed) {
    public LessonSwapJournal {
      swaps = List.copyOf(swaps);
    }
  }

  /** 按换出课次日期区间查询换课记录。 */
  LessonSwapJournal journal(UUID schoolId, String from, String to);

  /** 同口径导出 CSV（UTF-8 BOM 由 HTTP 层补齐）。 */
  String exportCsv(UUID schoolId, String from, String to);
}
