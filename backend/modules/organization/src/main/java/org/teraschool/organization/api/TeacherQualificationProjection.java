package org.teraschool.organization.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/** 组织到教务的只读投影：教师资质变化或开启学校资质校验后会失效的未来课次。 */
public interface TeacherQualificationProjection {
  record FutureLesson(
      UUID lessonId,
      UUID teacherId,
      String teacherName,
      UUID classId,
      String className,
      UUID curriculumId,
      String curriculumName,
      LocalDate lessonDate,
      LocalTime startsAt,
      LocalTime endsAt,
      String status,
      long version) {}

  /** digest 覆盖全部命中课次；items 最多 200 条。 */
  record FutureLessons(List<FutureLesson> items, long total, String digest) {
    public FutureLessons {
      items = List.copyOf(items);
    }
  }

  /** 资质校验已开启时，移除指定教师的课程关系将导致不合格的未来课次。 */
  FutureLessons futureUnqualifiedAfterRemoval(
      UUID schoolId, UUID teacherId, List<UUID> removedCurriculumIds);

  /** 开启资质校验后，当前已有的全部不合格未来课次。 */
  FutureLessons futureUnqualifiedInSchool(UUID schoolId);

  /** 停用教师将直接影响的全部未来已排课次，与学校资质校验开关无关。 */
  FutureLessons futureAssignedToTeacher(UUID schoolId, UUID teacherId);

  String source();
}
