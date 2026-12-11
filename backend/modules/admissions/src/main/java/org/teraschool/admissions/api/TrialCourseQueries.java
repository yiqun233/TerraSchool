package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

public interface TrialCourseQueries {
  /** 本校区的试听课程，按启停与名称排序；跨校不可见。 */
  List<TrialCourse> list(UUID schoolId);
}
