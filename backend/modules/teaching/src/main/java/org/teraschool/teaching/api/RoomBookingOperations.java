package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

/**
 * 教室预订（F15-01）：按教室 + 日期登记独立于排课的教室占用，撤销即释放。
 *
 * <p>预订是行政占位，不接审批：登记即生效，撤销即释放，重复撤销返回同一条已撤销记录。预订与既有占用互斥，
 * 同教室同日只要与在用课次、已登记不可用时间或其他有效预订有时间重叠就整体拒绝；反过来，新建课次或登记教室 不可用时间时也会把有效预订算作占用。
 *
 * <p>读取用 TEACHING_READ 的学校范围，登记与撤销用 TEACHING_MAINTAIN，写前先取机构锁再复核授权与学校状态。
 * 登记按“请求号 + 完整指纹”幂等：原样重试返回首次结果，同一请求号换了事实抛 IDEMPOTENCY_MISMATCH。
 */
public interface RoomBookingOperations {
  /** 一条教室预订；时间均为 HH:mm，状态的取值是 ACTIVE（有效）或 CANCELED（已撤销）。 */
  record RoomBookingView(
      UUID id,
      UUID schoolId,
      String schoolName,
      UUID roomId,
      String roomName,
      String roomCode,
      String campusName,
      String bookDate,
      String startsAt,
      String endsAt,
      String purpose,
      String reservedBy,
      String contact,
      UUID departmentId,
      String departmentName,
      String source,
      String status,
      String memo,
      UUID createdBy,
      String createdByLogin,
      String createdAt,
      String canceledByLogin,
      String canceledAt,
      long version) {}

  /** 登记预订；departmentId 可空，其余必填项由服务端校验长度与时间先后。 */
  record CreateRoomBooking(
      UUID schoolId,
      UUID roomId,
      String bookDate,
      String startsAt,
      String endsAt,
      String purpose,
      String reservedBy,
      String contact,
      UUID departmentId,
      String memo,
      UUID requestId) {}

  /** 日期段预订列表；from/to 省略时默认今天起 30 天，跨度最多 62 天。status 省略只看有效预订。 */
  List<RoomBookingView> bookings(
      UUID schoolId, String from, String to, UUID roomId, String status);

  RoomBookingView create(CreateRoomBooking command);

  RoomBookingView cancel(UUID id);

  /** 与列表同一过滤条件的 CSV；UTF-8 BOM、单次最多 5000 行，导出写审计。 */
  String exportCsv(UUID schoolId, String from, String to, UUID roomId, String status);
}
