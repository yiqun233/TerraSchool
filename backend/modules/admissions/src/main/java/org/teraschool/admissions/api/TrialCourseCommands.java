package org.teraschool.admissions.api;

import java.util.UUID;

/** 试听课程维护命令：新建按请求号幂等，更新按版本号乐观锁。 */
public interface TrialCourseCommands {
  /** 新建试听课程；同一请求号重放返回同一课程，换内容重放报 IDEMPOTENCY_MISMATCH。 */
  record CreateTrialCourse(
      UUID requestId,
      UUID schoolId,
      String name,
      String subject,
      Integer durationMinutes,
      Integer capacity) {}

  /** 修改课程；字段为 null 表示不改，status 只接受 ACTIVE/INACTIVE。 */
  record UpdateTrialCourse(Long expectedVersion, String name, Integer capacity, String status) {}

  TrialCourse create(CreateTrialCourse command);

  TrialCourse update(UUID id, UpdateTrialCourse command);
}
