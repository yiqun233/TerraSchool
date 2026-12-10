package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/** 教师身份跨学校共享；目标校课程资格独立维护，不改变教师原学校归属或账号权限。 */
public interface TeacherSharing {
  enum Operation {
    SHARE,
    REVOKE
  }

  record TargetSchool(UUID id, String name, boolean active) {}

  record SharedSchool(UUID id, String name, long version) {}

  record Shares(UUID teacherId, UUID ownerSchoolId, List<SharedSchool> schools) {
    public Shares {
      schools = List.copyOf(schools);
    }
  }

  record TeacherShareBlocker(String code, String summary, long count) {}

  record Preview(
      UUID teacherId,
      UUID ownerSchoolId,
      UUID targetSchoolId,
      boolean shared,
      long teacherVersion,
      List<TeacherShareBlocker> blockers) {
    public Preview {
      blockers = List.copyOf(blockers);
    }
  }

  record Change(
      UUID requestId,
      UUID teacherId,
      long expectedVersion,
      UUID targetSchoolId,
      Operation operation) {}

  record ChangeResult(
      UUID teacherId, UUID ownerSchoolId, UUID targetSchoolId, Operation operation, long version) {}

  record CourseOption(UUID id, String name, boolean active) {}

  record Courses(
      UUID teacherId,
      UUID targetSchoolId,
      long shareVersion,
      boolean courseCheck,
      List<UUID> curriculumIds,
      List<CourseOption> options) {
    public Courses {
      curriculumIds = List.copyOf(curriculumIds);
      options = List.copyOf(options);
    }
  }

  record UpdateCourses(UUID requestId, Long expectedShareVersion, List<UUID> curriculumIds) {}

  List<TargetSchool> targetTeacherSchools(UUID ownerSchoolId);

  Shares teacherShares(UUID teacherId);

  Preview preview(UUID teacherId, UUID targetSchoolId, Operation operation, Long expectedVersion);

  ChangeResult change(Change input);

  Courses courses(UUID teacherId, UUID targetSchoolId);

  Courses updateCourses(UUID teacherId, UUID targetSchoolId, UpdateCourses input);
}
