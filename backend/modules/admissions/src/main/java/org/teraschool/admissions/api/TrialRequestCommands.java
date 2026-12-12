package org.teraschool.admissions.api;

import java.util.UUID;

/** 试听申请命令：创建、撤回、转预约分别按请求号幂等。 */
public interface TrialRequestCommands {
  /** 提交试听申请并生成审批单；同一请求号重放返回同一申请。 */
  TrialRequest create(CreateTrialRequest command);

  /** 申请人或本校具备试听维护权限的账号撤回待审批申请；版本不匹配报 VERSION_CONFLICT。 */
  TrialRequest cancel(UUID id, long expectedVersion);

  /**
   * 审批通过后转试听预约：可补课程与预约时间，预约成功后回填 bookingId。
   *
   * <p>同一 requestId 重放返回同一预约；换了参数报 IDEMPOTENCY_MISMATCH。
   */
  record ConvertTrialRequest(
      UUID requestId, UUID trialCourseId, String scheduledAt, UUID advisorId) {}

  TrialBooking convert(UUID id, ConvertTrialRequest command);
}
