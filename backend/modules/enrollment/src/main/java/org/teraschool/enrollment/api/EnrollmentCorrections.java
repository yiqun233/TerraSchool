package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/**
 * 报名更正：只在白名单字段内更正报名日期、顾问、校区、备注与课程课时。
 *
 * <p>已有资金或教务事实（实付、定金占用、退课时、进班、课次消费）时只允许改备注、顾问与校区， 改日期与课时返回 {@code ENROLLMENT_HAS_FACTS}；金额与优惠一律不改。
 */
public interface EnrollmentCorrections {
  CorrectionView correct(UUID enrollmentId, CorrectEnrollment command);

  List<CorrectionView> corrections(UUID enrollmentId);

  /** 单门课程的课时更正；金额不变，只改课时。 */
  record CourseHours(UUID curriculumId, String hours) {}

  /** 更正命令：字段为 null 表示不修改，不做“清空”语义。 */
  record CorrectEnrollment(
      UUID requestId,
      Long expectedVersion,
      String reason,
      String enrolledOn,
      UUID consultantId,
      UUID campusId,
      String remark,
      List<CourseHours> courseHours) {
    public CorrectEnrollment {
      courseHours = courseHours == null ? null : List.copyOf(courseHours);
    }
  }

  record CorrectionView(
      UUID id,
      UUID enrollmentId,
      long previousVersion,
      long resultingVersion,
      String reason,
      String changes,
      UUID actorId,
      String createdAt) {}
}
