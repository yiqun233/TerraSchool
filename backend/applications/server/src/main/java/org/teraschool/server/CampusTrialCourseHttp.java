package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.admissions.api.CampusTrialCourses;

/** 校区可预约试听课程范围接口：读取覆盖本校全部课程，PUT 为集合替换。 */
@RestController
@RequestMapping(value = "/api/admissions", produces = "application/json")
class CampusTrialCourseHttp {
  private final CampusTrialCourses courses;

  CampusTrialCourseHttp(CampusTrialCourses courses) {
    this.courses = courses;
  }

  @GetMapping("/campuses/{campusId}/trial-courses")
  ResponseEntity<CampusTrialCourses.CampusTrialCoursesView> list(
      @PathVariable UUID campusId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(courses.list(campusId));
  }

  /** 集合替换天然幂等：请求体是替换后的完整课程标识列表，响应返回最新勾选视图。 */
  @PutMapping(value = "/campuses/{campusId}/trial-courses", consumes = "application/json")
  CampusTrialCourses.CampusTrialCoursesView save(
      @PathVariable UUID campusId,
      @RequestBody CampusTrialCourses.SaveCampusTrialCourses input) {
    return courses.save(campusId, input);
  }
}
