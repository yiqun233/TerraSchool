package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.*;
import org.teraschool.teaching.api.RoomBookingOperations.CreateRoomBooking;
import org.teraschool.teaching.api.RoomBookingOperations.RoomBookingView;

/**
 * 教室预订（F15-01）：登记、重叠拒绝、跨教室并存、撤销释放、与课次/不可用时间双向互斥、导出与幂等。
 *
 * <p>预订与排课共用同一份教室事实，因此冲突用例两个方向都验证：先有预订则排课被拒（ROOM_BOOKED），
 * 先有课次/不可用时间则预订被拒（ROOM_BOOKING_LESSON_CONFLICT / ROOM_BOOKING_BLOCK_CONFLICT）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RoomBookingTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      DEPARTMENT = UUID.randomUUID(),
      ROOM_A = UUID.randomUUID(),
      ROOM_B = UUID.randomUUID(),
      ROOM_C = UUID.randomUUID(),
      ROOM_D = UUID.randomUUID(),
      ROOM_E = UUID.randomUUID(),
      ROOM_F = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID();

  /** 固定用后天：既躲开“历史日期”判定，也在默认 31 天窗口内。 */
  static final LocalDate DAY = LocalDate.now().plusDays(2);

  static final LocalDate OTHER_DAY = LocalDate.now().plusDays(3);

  @Autowired RoomBookingOperations bookings;
  @Autowired TeachingCommands teaching;
  @Autowired SchedulingOperations scheduling;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "预订机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','预订学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'DEPARTMENT','教务部')",
        DEPARTMENT,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'预订课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    for (var room : List.of(ROOM_A, ROOM_B, ROOM_C, ROOM_D, ROOM_E, ROOM_F))
      update(
          "insert into organization.room(id,tenant_id,school_id,name,capacity) values (?,?,?,?,30)",
          room,
          TENANT,
          SCHOOL,
          "预订教室-" + room.toString().substring(0, 4));
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        List.of(
            new Object[] {OPS, "room-booking-ops"}, new Object[] {VIEWER, "room-booking-viewer"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[1],
          encoder.encode(UUID.randomUUID().toString()));
    for (var action :
        new String[] {
          "TEACHING_READ", "TEACHING_MAINTAIN", "ROOM_BOOKING_READ", "ROOM_BOOKING_MAINTAIN"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL,
        "TEACHING_READ");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL,
        "ROOM_BOOKING_READ");
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  private RoomBookingView create(
      UUID roomId,
      LocalDate day,
      String startsAt,
      String endsAt,
      String purpose,
      UUID departmentId) {
    return asActor(
        OPS,
        () ->
            bookings.create(
                new CreateRoomBooking(
                    SCHOOL,
                    roomId,
                    day.toString(),
                    startsAt,
                    endsAt,
                    purpose,
                    "张老师",
                    "13800000000",
                    departmentId,
                    "教研会",
                    UUID.randomUUID())));
  }

  private static CreateRoomBooking command(
      UUID roomId, LocalDate day, String startsAt, String endsAt, String purpose) {
    return new CreateRoomBooking(
        SCHOOL,
        roomId,
        day.toString(),
        startsAt,
        endsAt,
        purpose,
        "张老师",
        null,
        null,
        null,
        UUID.randomUUID());
  }

  private List<RoomBookingView> list(LocalDate from, LocalDate to, UUID roomId) {
    return asActor(
        OPS, () -> bookings.bookings(SCHOOL, from.toString(), to.toString(), roomId, "ALL"));
  }

  /** 用 admin 连接直查，绕过 RLS 核对落库与审计事实。 */
  private static int count(String sqlText, Object... args) {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(sqlText)) {
      for (var index = 0; index < args.length; index++) statement.setObject(index + 1, args[index]);
      try (var rows = statement.executeQuery()) {
        assertThat(rows.next()).isTrue();
        return rows.getInt(1);
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  UUID newClass() {
    var created =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "预订班" + UUID.randomUUID())));
    activateTestClass(created.id());
    return created.id();
  }

  private LessonView draftLesson(
      UUID classId, LocalDate day, String startsAt, String endsAt, UUID roomId) {
    return asActor(
        OPS,
        () ->
            teaching.createLesson(
                new CreateLesson(
                    UUID.randomUUID(),
                    classId,
                    day.toString(),
                    startsAt,
                    endsAt,
                    null,
                    null,
                    "预订冲突课",
                    "1.00",
                    null,
                    roomId)));
  }

  @Test
  void createStoresBookingAndAudits() {
    var day = LocalDate.now().plusDays(2);
    var created = create(ROOM_A, day, "09:00", "10:00", "教研会", DEPARTMENT);

    assertThat(created.status()).isEqualTo("ACTIVE");
    assertThat(created.source()).isEqualTo("BOOKING");
    assertThat(created.schoolId()).isEqualTo(SCHOOL);
    assertThat(created.roomId()).isEqualTo(ROOM_A);
    assertThat(created.bookDate()).isEqualTo(day.toString());
    assertThat(created.startsAt()).isEqualTo("09:00");
    assertThat(created.endsAt()).isEqualTo("10:00");
    assertThat(created.purpose()).isEqualTo("教研会");
    assertThat(created.reservedBy()).isEqualTo("张老师");
    assertThat(created.contact()).isEqualTo("13800000000");
    assertThat(created.departmentId()).isEqualTo(DEPARTMENT);
    assertThat(created.departmentName()).isEqualTo("教务部");
    assertThat(created.createdByLogin()).isEqualTo("room-booking-ops");
    assertThat(created.roomName()).isNotBlank();

    var listed = list(day, day, ROOM_A);
    assertThat(listed).extracting(RoomBookingView::id).containsExactly(created.id());
    assertThat(
            count(
                "select count(*) from audit.teaching_event"
                    + " where action=? and resource_id=? and tenant_id=?",
                "ROOM_BOOKING_CREATED",
                created.id(),
                TENANT))
        .isEqualTo(1);
  }

  @Test
  void overlappingSameRoomRejectedButAdjacentAllowed() {
    var day = LocalDate.now().plusDays(3);
    create(ROOM_B, day, "13:00", "14:00", "第一场", null);

    assertThatThrownBy(
            () ->
                asActor(OPS, () -> bookings.create(command(ROOM_B, day, "13:30", "14:30", "重叠场"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_BOOKING_OVERLAP");

    var adjacent = create(ROOM_B, day, "14:00", "15:00", "紧接下一场", null);
    assertThat(adjacent.status()).isEqualTo("ACTIVE");
  }

  @Test
  void differentRoomsSameSlotBothAllowed() {
    var day = LocalDate.now().plusDays(4);
    var left = create(ROOM_C, day, "09:00", "10:00", "分组教研", null);
    var right = create(ROOM_D, day, "09:00", "10:00", "另一个会议室", null);

    assertThat(right.id()).isNotEqualTo(left.id());
    assertThat(list(day, day, ROOM_C)).extracting(RoomBookingView::id).containsExactly(left.id());
    assertThat(list(day, day, ROOM_D)).extracting(RoomBookingView::id).containsExactly(right.id());
  }

  @Test
  void cancelReleasesSlotAndIsIdempotent() {
    var day = LocalDate.now().plusDays(5);
    var first = create(ROOM_E, day, "09:00", "10:00", "临时占用", null);

    var canceled = asActor(OPS, () -> bookings.cancel(first.id()));
    assertThat(canceled.status()).isEqualTo("CANCELED");
    assertThat(canceled.canceledAt()).isNotBlank();
    assertThat(canceled.canceledByLogin()).isEqualTo("room-booking-ops");
    assertThat(
            count(
                "select count(*) from audit.teaching_event where action=? and resource_id=?",
                "ROOM_BOOKING_CANCELED",
                first.id()))
        .isEqualTo(1);

    var again = asActor(OPS, () -> bookings.cancel(first.id()));
    assertThat(again.status()).isEqualTo("CANCELED");
    assertThat(
            count(
                "select count(*) from audit.teaching_event where action=? and resource_id=?",
                "ROOM_BOOKING_CANCELED",
                first.id()))
        .isEqualTo(1);

    // 撤销即释放：同一教室同一时段可以重新预订。
    var rebooked = create(ROOM_E, day, "09:00", "10:00", "重新预订", null);
    assertThat(rebooked.id()).isNotEqualTo(first.id());
    assertThat(rebooked.status()).isEqualTo("ACTIVE");
  }

  @Test
  void lessonAndBookingExcludeEachOther() {
    var classId = newClass();
    var lessonDay = LocalDate.now().plusDays(6);
    draftLesson(classId, lessonDay, "09:00", "10:00", ROOM_F);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS, () -> bookings.create(command(ROOM_F, lessonDay, "09:00", "10:00", "撞课"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_BOOKING_LESSON_CONFLICT");

    var bookingDay = LocalDate.now().plusDays(7);
    var booking = create(ROOM_A, bookingDay, "14:00", "15:00", "先预订", null);
    assertThatThrownBy(() -> draftLesson(classId, bookingDay, "14:00", "15:00", ROOM_A))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_BOOKED");

    asActor(OPS, () -> bookings.cancel(booking.id()));
    var lesson = draftLesson(classId, bookingDay, "14:00", "15:00", ROOM_A);
    assertThat(lesson.id()).isNotNull();
  }

  @Test
  void blockAndBookingExcludeEachOther() {
    var blockDay = LocalDate.now().plusDays(8);
    asActor(
        OPS,
        () ->
            scheduling.createBlock(
                new ResourceBlock(
                    SCHOOL,
                    null,
                    ROOM_B,
                    blockDay.toString(),
                    "09:00",
                    "10:00",
                    "教研占用",
                    UUID.randomUUID(),
                    null,
                    null)));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> bookings.create(command(ROOM_B, blockDay, "09:00", "10:00", "撞不可用"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_BOOKING_BLOCK_CONFLICT");

    var bookingDay = LocalDate.now().plusDays(9);
    create(ROOM_C, bookingDay, "15:00", "16:00", "先预订", null);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                ROOM_C,
                                bookingDay.toString(),
                                "15:00",
                                "16:00",
                                "撞预订",
                                UUID.randomUUID(),
                                null,
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("ROOM_BOOKING_CONFLICT");
  }

  @Test
  void exportCsvHasBomHeaderAndAuditsExport() {
    var day = LocalDate.now().plusDays(10);
    create(ROOM_D, day, "10:00", "11:00", "导出验证", null);
    var canceled = create(ROOM_D, day, "12:00", "13:00", "导出撤销", null);
    asActor(OPS, () -> bookings.cancel(canceled.id()));

    var csv =
        asActor(
            OPS, () -> bookings.exportCsv(SCHOOL, day.toString(), day.toString(), ROOM_D, "ALL"));
    assertThat(csv).startsWith("\ufeff");
    var lines = csv.replace("\ufeff", "").split("\r\n");
    assertThat(lines[0]).contains("教室,教室编码,校区,日期,开始,结束,用途,预订人");
    assertThat(lines.length).isEqualTo(3);
    assertThat(lines[1]).contains("导出验证").contains("有效");
    assertThat(lines[2]).contains("导出撤销").contains("已撤销");
    assertThat(
            count(
                "select count(*) from audit.teaching_event"
                    + " where action=? and resource_id=? and tenant_id=?",
                "ROOM_BOOKING_EXPORTED",
                SCHOOL,
                TENANT))
        .isEqualTo(1);
  }

  @Test
  void sameRequestIdReplaysAndChangedContentIsRejected() {
    var day = LocalDate.now().plusDays(11);
    var requestId = UUID.randomUUID();
    var command =
        new CreateRoomBooking(
            SCHOOL,
            ROOM_E,
            day.toString(),
            "09:00",
            "10:00",
            "幂等会",
            "张老师",
            null,
            null,
            null,
            requestId);

    var first = asActor(OPS, () -> bookings.create(command));
    var replayed = asActor(OPS, () -> bookings.create(command));
    assertThat(replayed.id()).isEqualTo(first.id());
    assertThat(
            count(
                "select count(*) from teaching.room_booking where tenant_id=? and request_id=?",
                TENANT,
                requestId))
        .isEqualTo(1);

    var changed =
        new CreateRoomBooking(
            SCHOOL,
            ROOM_E,
            day.toString(),
            "09:00",
            "10:00",
            "改过的用途",
            "张老师",
            null,
            null,
            null,
            requestId);
    assertThatThrownBy(() -> asActor(OPS, () -> bookings.create(changed)))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void windowAndRangeValidation() {
    var from = LocalDate.now().plusDays(12);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        bookings.bookings(
                            SCHOOL, from.toString(), from.plusDays(62).toString(), null, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("一次最多查看 62 天");
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        bookings.bookings(
                            SCHOOL, from.toString(), from.minusDays(1).toString(), null, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("结束日期不能早于开始日期");
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        bookings.bookings(SCHOOL, from.toString(), from.toString(), null, "DONE")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("预订状态只能是 ACTIVE、CANCELED 或 ALL");
  }

  @Test
  void readOnlyAccountCannotBook() {
    var day = LocalDate.now().plusDays(13);
    assertThat(
            asActor(
                VIEWER,
                () -> bookings.bookings(SCHOOL, day.toString(), day.toString(), null, null)))
        .isEmpty();
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER, () -> bookings.create(command(ROOM_F, day, "09:00", "10:00", "越权"))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(VIEWER, () -> bookings.cancel(UUID.randomUUID())))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void missingRoomIsReported() {
    var day = LocalDate.now().plusDays(14);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        bookings.create(command(UUID.randomUUID(), day, "09:00", "10:00", "无教室"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_NOT_FOUND");
    assertThatThrownBy(() -> asActor(OPS, () -> bookings.cancel(UUID.randomUUID())))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_BOOKING_NOT_FOUND");
  }
}
