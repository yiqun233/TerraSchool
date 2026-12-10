package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;
import org.teraschool.organization.api.TeacherQualificationProjection.FutureLesson;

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

  record QualificationPreviewRequest(Long expectedVersion, List<UUID> curriculumIds) {}

  record QualificationPreview(
      UUID teacherId,
      UUID schoolId,
      long version,
      boolean courseCheck,
      boolean hasAffectedLessons,
      Long affectedLessonCount,
      boolean detailsVisible,
      boolean truncated,
      List<FutureLesson> lessons) {
    public QualificationPreview {
      lessons = List.copyOf(lessons);
    }
  }

  record SchoolCourseCheckView(UUID schoolId, boolean enabled, long version) {}

  record CourseCheckPreview(
      UUID schoolId,
      boolean currentEnabled,
      boolean targetEnabled,
      long version,
      Long affectedLessonCount,
      boolean detailsVisible,
      boolean truncated,
      List<FutureLesson> lessons,
      String impactToken) {
    public CourseCheckPreview {
      lessons = List.copyOf(lessons);
    }
  }

  record UpdateCourseCheck(Long expectedVersion, Boolean enabled, String impactToken) {}

  enum CourseBatchOperation {
    ADD,
    REMOVE
  }

  record CourseBatchMember(UUID teacherId, Long expectedVersion) {}

  record CourseBatchRequest(
      UUID requestId,
      List<CourseBatchMember> teachers,
      CourseBatchOperation operation,
      List<UUID> curriculumIds,
      Long expectedCount) {}

  record CourseBatchItem(
      UUID teacherId, boolean ok, String code, Long version, List<UUID> curriculumIds) {
    public CourseBatchItem {
      curriculumIds = curriculumIds == null ? List.of() : List.copyOf(curriculumIds);
    }
  }

  record CourseBatchResult(int scopeCount, int succeeded, int failed, List<CourseBatchItem> items) {
    public CourseBatchResult {
      items = List.copyOf(items);
    }
  }

  QualificationView getQualification(UUID teacherId);

  /** 预览改动课程资质后受影响的未来课次；不写入教师或课次。 */
  QualificationPreview previewQualification(UUID teacherId, QualificationPreviewRequest input);

  QualificationView updateQualification(UUID teacherId, UpdateQualification input);

  /** 读取学校显式的教师课程资质校验开关。 */
  SchoolCourseCheckView getCourseCheck(UUID schoolId);

  /** 预览开启资质校验后会变为不合格的未来课次。 */
  CourseCheckPreview previewCourseCheck(UUID schoolId, boolean enabled);

  /** 必须使用当前预览令牌；开启后仍有不合格未来课次时拒绝保存。 */
  SchoolCourseCheckView updateCourseCheck(UUID schoolId, UpdateCourseCheck input);

  /** 读取本校启用课程和已有保留课程，供教师批量增减选择。 */
  List<CourseOption> courseOptions(UUID schoolId);

  /** 对同校所选教师逐项增减可授课程；相同请求号原样重试只续办失败项。 */
  CourseBatchResult batchUpdateCourses(UUID schoolId, CourseBatchRequest input);
}
