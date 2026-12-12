package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 课堂内容：按课次维护一份可编辑草稿，发布后形成不可变版本记录。
 *
 * <p>课次备注（teaching.lesson.memo）记录临时说明，与课堂内容分开：内容面向学员/家长，发布即留版本；备注只面向教务。
 */
public interface LessonContent {
  /**
   * 课堂内容。
   *
   * @param versionNo 0 为草稿；已发布版本从 1 起递增
   * @param status DRAFT 或 PUBLISHED
   */
  record LessonContentView(
      UUID id,
      UUID lessonId,
      String className,
      String lessonDate,
      int versionNo,
      String title,
      String body,
      String status,
      UUID createdBy,
      UUID publishedBy,
      String createdAt,
      String publishedAt,
      long version) {}

  record SaveLessonContent(UUID requestId, Long expectedVersion, String title, String body) {}

  record PublishLessonContent(UUID requestId, Long expectedVersion) {}

  /** 当前内容：有草稿返回草稿，否则返回最新发布版本，都没有返回 null。 */
  LessonContentView current(UUID lessonId);

  /** 历史版本：草稿在最前，已发布版本按版本号倒序。 */
  List<LessonContentView> history(UUID lessonId);

  /** 指定版本内容；草稿只对持有内容维护动作的账号可见。 */
  LessonContentView version(UUID versionId);

  /** 保存草稿：首次保存创建草稿行，之后覆盖同一行；发布过的内容不受影响。 */
  LessonContentView saveDraft(UUID lessonId, SaveLessonContent command);

  /** 发布草稿：占用该课次的下一个版本号，写入发布人与发布时间，并记审计。 */
  LessonContentView publish(UUID versionId, PublishLessonContent command);
}
