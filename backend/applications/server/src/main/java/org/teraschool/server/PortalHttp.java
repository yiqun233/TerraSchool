package org.teraschool.server;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.archive.api.PortalStudents;
import org.teraschool.teaching.api.NotificationView;
import org.teraschool.teaching.api.PortalTimetable;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingQueries;

/**
 * 学员/家长门户端点（G10-01、I13-01）：课表与站内消息入口。
 *
 * <p>这些端点不要求任何资源权限：可见范围完全由当前账号的绑定关系决定， 学员账号只能看到本人，家长账号只能看到未解除监护关系的学员。
 */
@RestController
@RequestMapping(produces = "application/json")
public class PortalHttp {
  private final PortalStudents students;
  private final PortalTimetable timetable;
  private final TeachingQueries teaching;
  private final TeachingCommands teachingCommands;

  private final org.teraschool.teaching.api.Homework homework;

  public PortalHttp(
      org.teraschool.teaching.api.Homework homework,
      PortalStudents students,
      PortalTimetable timetable,
      TeachingQueries teaching,
      TeachingCommands teachingCommands) {
    this.homework = homework;
    this.students = students;
    this.timetable = timetable;
    this.teaching = teaching;
    this.teachingCommands = teachingCommands;
  }

  @GetMapping("/api/portal/material")
  public PortalTimetable.Material material(
      @RequestParam UUID lessonId, @RequestParam UUID enrollmentId) {
    return timetable.material(lessonId, enrollmentId);
  }

  @PostMapping("/api/portal/homework/{id}")
  @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
  public void submit(
      @PathVariable UUID id,
      @org.springframework.web.bind.annotation.RequestBody
          org.teraschool.teaching.api.Homework.SubmitHomework command) {
    homework.submitOwn(id, command);
  }

  @GetMapping("/api/portal/students")
  public List<PortalStudents.PortalStudentRef> students() {
    return students.visible();
  }

  @GetMapping("/api/portal/timetable")
  public List<PortalTimetable.PortalLesson> timetable(
      @RequestParam(required = false) UUID studentId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return timetable.lessons(
        studentId,
        from == null || from.isBlank() ? null : date(from, "开始日期"),
        to == null || to.isBlank() ? null : date(to, "结束日期"));
  }

  @GetMapping("/api/portal/notifications")
  public List<NotificationView> notifications(
      @RequestParam(defaultValue = "false") boolean unreadOnly) {
    return teaching.notifications(null, unreadOnly);
  }

  @PostMapping("/api/portal/notifications/{id}/read")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void markRead(@PathVariable UUID id) {
    teachingCommands.markNotificationRead(id);
  }

  private static LocalDate date(String value, String label) {
    try {
      return LocalDate.parse(value.strip());
    } catch (RuntimeException error) {
      throw new IllegalArgumentException(label + "格式须为 yyyy-MM-dd");
    }
  }
}
