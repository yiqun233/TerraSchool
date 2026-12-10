package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 教室临时不可用登记前的有限影响预览。
 *
 * <p>只统计同一教室、同一日期、时段重叠且尚未结束的 DRAFT/PUBLISHED 课次。items 最多 200 条，但 impactToken
 * 绑定全部命中的课次版本和数量；执行时按同一事实和业务时区重算，任何变化都必须重新预览。
 *
 * <p>detailsVisible 表示当前账号对目标学校是否有教务读取资格。没有读取资格时数量为 null、截断为 false、 明细为空，避免仅凭维护权限读取课程是否存在；教室预约的
 * impactToken 仍始终返回不透明令牌， 空集也一样，供写入前确认同一轮影响。
 */
public record ResourceBlockPreview(
    UUID schoolId,
    UUID roomId,
    String roomName,
    String blockDate,
    String startsAt,
    String endsAt,
    Long affectedLessonCount,
    boolean truncated,
    List<AffectedLesson> lessons,
    boolean detailsVisible,
    String impactToken) {
  public ResourceBlockPreview {
    lessons = List.copyOf(lessons);
  }

  public record AffectedLesson(
      UUID lessonId,
      UUID classId,
      String className,
      String lessonDate,
      String startsAt,
      String endsAt,
      String status,
      long version) {}
}
