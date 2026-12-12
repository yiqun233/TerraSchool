package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 教师课次签到、员工考勤台账与考勤申诉（G02-01）。
 *
 * <p>签到只记录“本人在某课次上的签到时间与来源”，不做定位与设备校验；课次开始后按签到时间与课次 起止时间结算「准时 / 迟到 /
 * 未签到」并写入员工考勤台账，未签到不阻断上课。教务更正与申诉通过都会 改写台账并保留更正人、原因与时间；申诉待处理期间台账保留原值。所有写入按“请求号 + 完整指纹”保证 原样重试幂等。
 */
public interface TeacherAttendanceOperations {
  /** 一次签到的结果；source=TEACHER 为教师本人自助，ADMIN 为教务补签。 */
  record TeacherCheckInView(
      UUID id,
      UUID lessonId,
      String lessonDate,
      String startsAt,
      String endsAt,
      String className,
      UUID teacherId,
      String teacherName,
      String checkInAt,
      String source,
      String status,
      int lateMinutes) {}

  /** 教师本人某天的签到情况；status 取 ON_TIME、LATE 或 NOT_CHECKED。 */
  record MyCheckInRow(
      UUID lessonId,
      UUID checkInId,
      String className,
      String lessonDate,
      String startsAt,
      String endsAt,
      String topic,
      String checkInAt,
      String status,
      int lateMinutes) {}

  /** 签到命令：checkInAt 留空表示以服务端当前时间签到（补签才由教务显式给出时间）。 */
  record LessonCheckIn(String checkInAt, UUID requestId) {}

  /** 员工考勤台账一行；appealPending 表示该课次存在待处理申诉。 */
  record TeacherAttendanceRow(
      UUID id,
      UUID lessonId,
      String className,
      UUID teacherId,
      String teacherName,
      String attendanceDate,
      String startsAt,
      String endsAt,
      String result,
      int lateMinutes,
      String source,
      String checkInAt,
      String correctedBy,
      String correctedAt,
      String correctionReason,
      boolean appealPending,
      long version) {}

  /** 某学校日期区间的考勤台账与汇总计数；范围缺省为最近 30 天。 */
  record TeacherAttendanceLedger(
      String from,
      String to,
      long onTime,
      long late,
      long absent,
      long pendingAppeals,
      List<TeacherAttendanceRow> rows) {}

  /** 教务更正：result 只能是 ON_TIME、LATE 或 ABSENT；expectedVersion 用于并发乐观锁校验。 */
  record CorrectTeacherAttendance(
      String result, String reason, Long expectedVersion, UUID requestId) {}

  /** 一条考勤申诉；requestedResult 是教师主张的结果。 */
  record AttendanceAppealView(
      UUID id,
      UUID schoolId,
      UUID lessonId,
      String lessonDate,
      String className,
      UUID teacherId,
      String teacherName,
      String currentResult,
      String requestedResult,
      String reason,
      String evidence,
      String status,
      String decidedBy,
      String decidedAt,
      String decisionNote,
      String createdAt,
      long version) {}

  /** 提交申诉：同一课次同一教师同时只能有一条待处理申诉。 */
  record CreateAttendanceAppeal(
      UUID schoolId,
      UUID lessonId,
      String reason,
      String evidence,
      String requestedResult,
      UUID requestId) {}

  /** 处理申诉：decision 取 APPROVED 或 REJECTED；通过时按 requestedResult 改写台账。 */
  record DecideAttendanceAppeal(String decision, String note, UUID requestId) {}

  /** 教师本人自助签到：课次必须是本人任教且尚未签到，重复签到原样返回首次结果。 */
  TeacherCheckInView checkIn(UUID lessonId, LessonCheckIn command);

  /** 教师本人日期区间内的签到情况（含未签到课次）；范围缺省为今天。 */
  List<MyCheckInRow> myCheckIns(UUID schoolId, String from, String to);

  /** 员工考勤台账：教务读取本校本范围，教师本人只读自己。 */
  TeacherAttendanceLedger teacherAttendance(UUID schoolId, String from, String to, UUID teacherId);

  /** 教务更正台账结果并留痕；同一请求号重试返回首次结果。 */
  TeacherAttendanceRow correct(UUID attendanceId, CorrectTeacherAttendance command);

  /** 申诉列表：教务查本校，教师本人只查自己的；status 留空表示全部。 */
  List<AttendanceAppealView> appeals(
      UUID schoolId, String status, String from, String to, UUID teacherId);

  /** 提交考勤申诉：教师本人或被代提的教务；未签到课次不能提申诉。 */
  AttendanceAppealView appeal(CreateAttendanceAppeal command);

  /** 处理申诉：通过时按主张结果改写台账（来源 APPEAL），驳回只改状态。 */
  AttendanceAppealView decideAppeal(UUID appealId, DecideAttendanceAppeal command);
}
