package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/** 教师资质简介；与教师基本资料共用乐观版本。 */
public interface TeacherQualifications {
  record CourseOption(UUID id, String name, boolean active) {}

  record QualificationView(
      UUID teacherId,
      UUID schoolId,
      String qualification,
      long version,
      List<UUID> curriculumIds,
      List<CourseOption> courses,
      boolean courseCheck) {
    @Override
    public String toString() {
      return "QualificationView[teacherId="
          + teacherId
          + ", qualification=<redacted>, version="
          + version
          + "]";
    }
  }

  record UpdateQualification(Long expectedVersion, String qualification, List<UUID> curriculumIds) {
    public UpdateQualification(Long expectedVersion, String qualification) {
      this(expectedVersion, qualification, null);
    }

    @Override
    public String toString() {
      return "UpdateQualification[expectedVersion="
          + expectedVersion
          + ", qualification=<redacted>]";
    }
  }

  QualificationView getQualification(UUID teacherId);

  QualificationView updateQualification(UUID teacherId, UpdateQualification input);
}
