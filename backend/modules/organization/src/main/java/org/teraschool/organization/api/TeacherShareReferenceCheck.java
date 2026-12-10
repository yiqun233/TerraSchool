package org.teraschool.organization.api;

import java.util.UUID;

/** 教务模块提供的只读阻断计数；组织模块不直接读取课次表。 */
public interface TeacherShareReferenceCheck {
  long futureAssignedLessons(UUID teacherId, UUID targetSchoolId);

  long futureUnqualifiedLessons(UUID teacherId, UUID targetSchoolId, UUID removedCurriculumId);
}
