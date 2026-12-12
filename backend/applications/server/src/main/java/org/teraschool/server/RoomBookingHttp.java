package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.RoomBookingOperations;
import org.teraschool.teaching.api.RoomBookingOperations.CreateRoomBooking;
import org.teraschool.teaching.api.RoomBookingOperations.RoomBookingView;

/** 教室预订（F15-01）的 HTTP 端点：日期段列表、登记、撤销与导出。 */
@RestController
@RequestMapping(value = "/api/teaching", produces = "application/json")
class RoomBookingHttp {
  private final RoomBookingOperations operations;

  RoomBookingHttp(RoomBookingOperations operations) {
    this.operations = operations;
  }

  /** 教室预订列表：from/to 省略时是今天起 31 天，跨度上限 62 天；status 省略只看有效预订，ALL 表示全部。 */
  @GetMapping("/room-bookings")
  List<RoomBookingView> bookings(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) UUID roomId,
      @RequestParam(required = false) String status) {
    return operations.bookings(schoolId, from, to, roomId, status);
  }

  /** 登记一条教室预订；同一 requestId 重复提交按指纹幂等，内容不同返回 IDEMPOTENCY_MISMATCH。 */
  @PostMapping(value = "/room-bookings", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  RoomBookingView create(@RequestBody CreateRoomBooking command) {
    return operations.create(command);
  }

  /** 撤销预订即释放教室；重复撤销返回同一条已撤销记录。 */
  @PostMapping("/room-bookings/{id}/cancel")
  RoomBookingView cancel(@PathVariable UUID id) {
    return operations.cancel(id);
  }

  /**
   * 导出预订 CSV（UTF-8 BOM，Excel 直接可读）。
   *
   * <p>查询条件与列表一致，超过 5000 行由 CsvExport 抛 EXPORT_LIMIT_EXCEEDED，避免一次导出拖垮进程。
   */
  @GetMapping(value = "/room-bookings/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) UUID roomId,
      @RequestParam(required = false) String status) {
    var csv = operations.exportCsv(schoolId, from, to, roomId, status);
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"room-bookings.csv\"")
        .body(csv);
  }
}
