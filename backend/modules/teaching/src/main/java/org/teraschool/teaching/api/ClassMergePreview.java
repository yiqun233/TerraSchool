package org.teraschool.teaching.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** 整班合并预览：人数、容量、未消课时、未来课次与阻断原因。 */
public record ClassMergePreview(
    UUID sourceClassId,
    String sourceName,
    String sourceStatus,
    UUID targetClassId,
    String targetName,
    String targetStatus,
    int sourceMemberCount,
    int targetMemberCount,
    Integer targetCapacity,
    Integer targetRemainingCapacity,
    int migratableMemberCount,
    BigDecimal unconsumedHours,
    int futureLessonCount,
    List<MergeLessonView> futureLessons,
    int migratableLessonCount,
    List<String> blockers) {
  public ClassMergePreview {
    futureLessons = List.copyOf(futureLessons);
    blockers = List.copyOf(blockers);
  }
}
