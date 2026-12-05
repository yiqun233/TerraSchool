package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 课次视图。
 *
 * <p>日期与起止时间分开表达，{@code hours} 是本次授课课时（SC01 为 1.00），与钟表分钟数不是同一件事。 教师与教室同时给出实体 id 与名称快照：id
 * 用于冲突检测，名称用于历史展示。
 */
public record LessonView(
    UUID id,
    UUID classId,
    String lessonDate,
    String startsAt,
    String endsAt,
    String teacherName,
    String roomName,
    String topic,
    String hours,
    String status,
    long version,
    int attendanceCount,
    UUID teacherId,
    UUID roomId,
    UUID makeupSourceLessonId,
    List<UUID> makeupEnrollmentIds,
    UUID actualTeacherId,
    UUID actualRoomId,
    String actualTeacherName,
    String actualRoomName,
    String memo,
    /** 保存时记录的非阻断冲突码（分号分隔，如 TEACHER_DISTANCE_CLASH）；null 表示无冲突。DEC-030。 */
    String clashFlags,
    boolean cancellationSettlementPending,
    boolean makeupAvailable,
    List<ClassMemberView> makeupGuests) {}
