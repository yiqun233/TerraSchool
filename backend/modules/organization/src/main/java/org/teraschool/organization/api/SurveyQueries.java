package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

public interface SurveyQueries {
  /** 当前账号可读学校的问卷选项；maintainable 表示可管理问卷。 */
  SurveyCapabilities capabilities();

  /** schoolId 为空时按可读学校合并分页；status 只接受 DRAFT/PUBLISHED/ARCHIVED。 */
  SurveyPage list(UUID schoolId, String keyword, String status, int page, int size);

  Survey detail(UUID surveyId);

  List<SurveyPublishView> publishes(UUID surveyId);

  /** 填写页信息：只按登录身份与发布目标校验可见性，不要求问卷管理权限。 */
  SurveyForm form(UUID publishId);

  SurveyResult summary(UUID publishId);

  /** 按学员名单回收：名单内每名学员的作答状态；匿名问卷不记录作答人，只给已答份数。 */
  SurveyPublishRecipient recipients(UUID publishId);

  /** 结果导出：CSV 带 BOM，导出成功写审计。 */
  SurveyCsv export(UUID publishId);

  record SurveyCsv(String filename, String content) {}
}
