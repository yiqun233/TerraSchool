package org.teraschool.admissions.api;

import java.util.UUID;

/** 试听预约命令：预约、签到状态流转、转报名三段各自按请求号幂等。 */
public interface TrialBookingCommands {
  /** 给本校客户预约本校课程；同一请求号重放返回同一预约。 */
  record CreateTrialBooking(
      UUID requestId,
      UUID schoolId,
      UUID customerId,
      UUID trialCourseId,
      String scheduledAt,
      UUID advisorId) {}

  /** 签到状态流转：只允许 BOOKED → ATTENDED/NO_SHOW/CANCELED。 */
  record UpdateTrialStatus(
      UUID requestId, Long expectedVersion, String status, String resultNote) {}

  /**
   * 试听到课签到或爽约：只允许 BOOKED 流转一次，note 是可选的到课/爽约说明。
   *
   * <p>requestId 命中同一预约的上一次签到请求时按指纹幂等；expectedVersion 不匹配报版本冲突。
   */
  record TrialCheckIn(UUID requestId, Long expectedVersion, String note) {}

  /**
   * 转报名前的预约状态快照。
   *
   * <p>enrollmentId 非空表示该预约已经转化过，调用方按 convertFingerprint 判定是否为同一请求重放。
   */
  record TrialConversionState(
      UUID bookingId,
      UUID schoolId,
      UUID customerId,
      UUID advisorId,
      String status,
      long version,
      UUID enrollmentId,
      UUID convertRequestId,
      String convertFingerprint) {}

  TrialBooking book(CreateTrialBooking command);

  TrialBooking changeStatus(UUID id, UpdateTrialStatus command);

  /** 到课签到：状态置 ATTENDED，同时记录签到时间与签到账号。 */
  TrialBooking checkIn(UUID id, TrialCheckIn command);

  /** 爽约登记：状态置 NO_SHOW，不记录签到时间。 */
  TrialBooking noShow(UUID id, TrialCheckIn command);

  /** 锁定预约行并校验转化前置条件；已转化时直接返回既有报名。 */
  TrialConversionState prepareConversion(UUID id, Long expectedVersion, String fingerprint);

  /** 写回转化结果：CONVERTED + 报名关联；同一请求号重放必须命中 prepareConversion 的已转化分支。 */
  TrialBooking completeConversion(UUID id, UUID enrollmentId, UUID requestId, String fingerprint);
}
