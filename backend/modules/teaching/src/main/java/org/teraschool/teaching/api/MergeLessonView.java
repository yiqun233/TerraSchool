package org.teraschool.teaching.api;

import java.util.UUID;

/** 合并预览中的未来课次摘要。 */
public record MergeLessonView(
    UUID id,
    String lessonDate,
    String startsAt,
    String endsAt,
    String teacherName,
    String topic,
    String status) {}
