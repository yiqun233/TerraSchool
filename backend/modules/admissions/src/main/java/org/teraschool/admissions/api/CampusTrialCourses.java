package org.teraschool.admissions.api;

import java.util.List;
import java.util.UUID;

/**
 * 校区可预约试听课程范围的读写契约。
 *
 * <p>读取返回本校全部试听课程（含已停用课程）并标出当前校区是否选中；保存是集合替换，天然幂等。
 * 读取要求 TRIAL_READ，保存要求 TRIAL_MAINTAIN，并受校区所属学校的可见范围限制。
 */
public interface CampusTrialCourses {
  /** 单门试听课程在校区配置中的视图；selected 表示该校区已勾选。 */
  record CampusTrialCourseView(UUID trialCourseId, String name, String status, boolean selected) {}

  /** 校区试听课程配置视图；items 覆盖本校全部试听课程，便于前端直接渲染勾选状态。 */
  record CampusTrialCoursesView(
      UUID campusId, String campusName, List<CampusTrialCourseView> items) {}

  /** 保存命令：trialCourseIds 是替换后的完整集合，空列表表示清空该校区的试听课程范围。 */
  record SaveCampusTrialCourses(List<UUID> trialCourseIds) {}

  CampusTrialCoursesView list(UUID campusId);

  CampusTrialCoursesView save(UUID campusId, SaveCampusTrialCourses input);
}
