package org.teraschool.teaching.api;

import java.util.UUID;

/**
 * 全校冲突中心的一行：哪节课、和哪节课、什么类型的冲突。
 *
 * <p>severity 只区分两种情况：ERROR 表示保存时会被阻断的冲突；WARN 表示不阻断、但排课人需要知道的提示
 * （目前只有跨校教师通勤时间不足）。
 */
public record SchoolConflict(
    UUID lessonId,
    String className,
    String lessonDate,
    String startsAt,
    String endsAt,
    String teacherName,
    String roomName,
    String type,
    String message,
    UUID otherLessonId,
    String otherClassName,
    String otherLessonDate,
    String otherStartsAt,
    String severity) {}
