package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 反馈：授课反馈（LESSON，按课次）与结课反馈（CLOSING，按课次或班级）。
 *
 * <p>模板内置，登记即生效（不做多级审核）；visibility 为 CLASS 时按分班范围查阅，SCHOOL 时全校教务可查。
 */
public interface LessonFeedback {
  /**
   * @param kind LESSON 或 CLOSING；@param visibility CLASS 或 SCHOOL
   */
  record FeedbackView(
      UUID id,
      UUID classId,
      String className,
      UUID lessonId,
      String lessonDate,
      UUID teacherId,
      String teacherName,
      String kind,
      String template,
      String content,
      String visibility,
      UUID createdBy,
      String createdAt) {}

  /**
   * @param template 模板编码；留空按 STANDARD
   */
  record CreateLessonFeedback(
      UUID requestId,
      UUID classId,
      UUID lessonId,
      UUID teacherId,
      String kind,
      String template,
      String content,
      String visibility) {}

  /** 内置模板。 */
  record FeedbackTemplate(String kind, String code, String label) {}

  List<FeedbackTemplate> templates();

  /** 按班级、课次或类型筛选；都不给时返回当前账号可见范围内的最近反馈。 */
  List<FeedbackView> list(UUID classId, UUID lessonId, String kind);

  FeedbackView create(CreateLessonFeedback command);
}
