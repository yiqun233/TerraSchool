package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 批量操作结果：成功的课次、被跳过的课次及原因码、以及已保存但需要提示的课次。
 *
 * <p>warnings 与 skipped 的区别：跳过是没做，警告是做了但要提醒（例如改派时通勤不足，教师留空）。
 */
public record BatchLessonOutcome(
    int done,
    List<UUID> doneIds,
    List<Skipped> skipped,
    List<Warning> warnings,
    int warningCount) {

  /** 没有警告时的快捷构造。 */
  public BatchLessonOutcome(int done, List<UUID> doneIds, List<Skipped> skipped) {
    this(done, doneIds, skipped, List.of(), 0);
  }

  public record Skipped(UUID lessonId, String code) {}

  public record Warning(UUID lessonId, String code, String message) {}
}
