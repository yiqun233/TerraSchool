package org.teraschool.teaching.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/**
 * 家长/学员门户课表（G10-01）：只读，按当前门户账号绑定的学员过滤。
 *
 * <p>返回课次、教室、教师与状态，不返回其他学员的数据；草稿课次不可见。 可见学员由档案域的 {@link org.teraschool.archive.api.PortalStudents}
 * 决定，本接口不接受任意学员编号， 调用方只能在自己的绑定范围内再按学员筛选。
 */
public interface PortalTimetable {
  List<PortalLesson> lessons(UUID studentId, LocalDate from, LocalDate to);

  record PortalLesson(
      UUID studentId,
      String studentName,
      UUID classId,
      String className,
      LocalDate lessonDate,
      LocalTime startsAt,
      LocalTime endsAt,
      String topic,
      String teacherName,
      String roomName,
      String status,
      UUID lessonId,
      UUID enrollmentId) {}

  record Material(String title, String body, List<Task> tasks) {}

  record Task(
      UUID id,
      String title,
      String requirement,
      String dueAt,
      String answer,
      String status,
      String score,
      String comment) {}

  Material material(UUID lessonId, UUID enrollmentId);
}
