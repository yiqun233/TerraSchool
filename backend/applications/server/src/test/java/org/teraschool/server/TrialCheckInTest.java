package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.admissions.api.Customer;
import org.teraschool.admissions.api.CustomerCommands;
import org.teraschool.admissions.api.TrialBooking;
import org.teraschool.admissions.api.TrialBookingCommands;
import org.teraschool.admissions.api.TrialBookingQueries;
import org.teraschool.admissions.api.TrialConflict;
import org.teraschool.admissions.api.TrialCourse;
import org.teraschool.admissions.api.TrialCourseCommands;

/**
 * 第六批流 4（G09-01）：试听预约签到与不到场。
 *
 * <p>签到和不到场沿用状态请求号做幂等；签到写入签到时间与签到人，不到场只记录结果备注。 已转化的预约保留报名单号，不能被再次签到覆盖。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TrialCheckInTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      ADMIN = UUID.randomUUID();

  @Autowired TrialCourseCommands courses;
  @Autowired TrialBookingCommands bookings;
  @Autowired TrialBookingQueries bookingQueries;
  @Autowired CustomerCommands customers;
  @Autowired TrialConversionService conversions;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'签到测试机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','签到学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','签到校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'签到课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'签到转化产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,'unused')",
        ADMIN,
        TENANT,
        "checkin-" + ADMIN);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,'签到顾问',?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        ADMIN);
    for (var action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "STUDENT_READ",
            "STUDENT_MAINTAIN",
            "ENROLLMENT_READ",
            "ENROLLMENT_MAINTAIN",
            "TRIAL_READ",
            "TRIAL_MAINTAIN")) grant(TENANT, ADMIN, SCHOOL, action);
  }

  static void grant(UUID tenant, UUID user, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW') on conflict do nothing",
        tenant,
        user,
        school,
        action);
  }

  <T> T as(UUID user, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(user), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  TrialCourse newCourse(int capacity) {
    return as(
        ADMIN,
        () ->
            courses.create(
                new TrialCourseCommands.CreateTrialCourse(
                    UUID.randomUUID(),
                    SCHOOL,
                    "签到试听" + UUID.randomUUID().toString().substring(0, 6),
                    "数学",
                    60,
                    capacity)));
  }

  Customer newCustomer() {
    var phone =
        String.format(
            Locale.ROOT,
            "137%08d",
            Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
    return as(
            ADMIN,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        UUID.randomUUID(), SCHOOL, "签到家长", phone, null, null)))
        .customer();
  }

  TrialBooking newBooking(UUID customerId, UUID courseId, String scheduledAt) {
    return as(
        ADMIN,
        () ->
            bookings.book(
                new TrialBookingCommands.CreateTrialBooking(
                    UUID.randomUUID(), SCHOOL, customerId, courseId, scheduledAt, null)));
  }

  @Test
  void checkInRecordsAttendanceOutcomeAndAudit() throws Exception {
    var course = newCourse(4);
    var customer = newCustomer();
    var booking = newBooking(customer.id(), course.id(), "2026-12-22T10:00:00+08:00");
    var requestId = UUID.randomUUID();
    var checked =
        as(
            ADMIN,
            () ->
                bookings.checkIn(
                    booking.id(),
                    new TrialBookingCommands.TrialCheckIn(requestId, booking.version(), "家长到场")));
    assertThat(checked.status()).isEqualTo("ATTENDED");
    assertThat(checked.checkedInAt()).isNotBlank();
    assertThat(checked.checkedInBy()).isEqualTo(ADMIN);
    assertThat(checked.outcomeNote()).isEqualTo("家长到场");
    assertThat(checked.resultNote()).isNull();
    assertThat(checked.enrollmentId()).isNull();
    assertThat(checked.version()).isEqualTo(booking.version() + 1);
    assertThat(
            count(
                "select count(*) from audit.trial_event where tenant_id=? and trial_booking_id=? and action='CHECKED_IN'",
                TENANT,
                booking.id()))
        .isEqualTo(1);
    var listed =
        as(ADMIN, () -> bookingQueries.list(SCHOOL, "2026-12-01", "2026-12-31", "ATTENDED"));
    var shown =
        listed.stream().filter(item -> item.id().equals(booking.id())).findFirst().orElseThrow();
    assertThat(shown.checkedInAt()).isNotBlank();
    assertThat(shown.outcomeNote()).isEqualTo("家长到场");
  }

  @Test
  void checkInIsIdempotentAndRejectsMismatch() throws Exception {
    var course = newCourse(4);
    var customer = newCustomer();
    var booking = newBooking(customer.id(), course.id(), "2026-12-22T11:00:00+08:00");
    var requestId = UUID.randomUUID();
    var first =
        as(
            ADMIN,
            () ->
                bookings.checkIn(
                    booking.id(),
                    new TrialBookingCommands.TrialCheckIn(requestId, booking.version(), "准时到")));
    var replay =
        as(
            ADMIN,
            () ->
                bookings.checkIn(
                    booking.id(),
                    new TrialBookingCommands.TrialCheckIn(requestId, booking.version(), "准时到")));
    assertThat(replay.version()).isEqualTo(first.version());
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        bookings.checkIn(
                            booking.id(),
                            new TrialBookingCommands.TrialCheckIn(
                                requestId, booking.version(), "换了备注"))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        bookings.checkIn(
                            booking.id(),
                            new TrialBookingCommands.TrialCheckIn(
                                UUID.randomUUID(), booking.version(), null))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        bookings.checkIn(
                            booking.id(),
                            new TrialBookingCommands.TrialCheckIn(
                                UUID.randomUUID(), first.version(), "长".repeat(501)))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("备注不能超过 500 个字符");
  }

  @Test
  void noShowKeepsOutcomeNoteWithoutCheckInAndBlocksLaterCheckIn() throws Exception {
    var course = newCourse(4);
    var customer = newCustomer();
    var booking = newBooking(customer.id(), course.id(), "2026-12-22T14:00:00+08:00");
    var missed =
        as(
            ADMIN,
            () ->
                bookings.noShow(
                    booking.id(),
                    new TrialBookingCommands.TrialCheckIn(
                        UUID.randomUUID(), booking.version(), "家长临时有事")));
    assertThat(missed.status()).isEqualTo("NO_SHOW");
    assertThat(missed.checkedInAt()).isNull();
    assertThat(missed.checkedInBy()).isNull();
    assertThat(missed.outcomeNote()).isEqualTo("家长临时有事");
    assertThat(
            count(
                "select count(*) from audit.trial_event where tenant_id=? and trial_booking_id=? and action='NO_SHOW'",
                TENANT,
                booking.id()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        bookings.checkIn(
                            booking.id(),
                            new TrialBookingCommands.TrialCheckIn(
                                UUID.randomUUID(), missed.version(), null))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_BOOKING_STATE_INVALID");
  }

  @Test
  void convertedBookingExposesEnrollmentAndRejectsCheckIn() throws Exception {
    var course = newCourse(4);
    var customer = newCustomer();
    var booking = newBooking(customer.id(), course.id(), "2026-12-22T15:00:00+08:00");
    var conversion =
        as(
            ADMIN,
            () ->
                conversions.convert(
                    booking.id(),
                    new ConvertTrialBooking(
                        UUID.randomUUID(),
                        booking.version(),
                        customer.version(),
                        PRICE,
                        "2026-12-05",
                        CAMPUS,
                        "签到学员" + UUID.randomUUID().toString().substring(0, 4),
                        null,
                        "UNKNOWN",
                        null,
                        null,
                        null,
                        null,
                        null,
                        "GUARDIAN",
                        false)));
    assertThat(conversion.booking().status()).isEqualTo("CONVERTED");
    assertThat(conversion.booking().enrollmentId()).isNotNull();
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        bookings.checkIn(
                            booking.id(),
                            new TrialBookingCommands.TrialCheckIn(
                                UUID.randomUUID(), conversion.booking().version(), null))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_BOOKING_STATE_INVALID");
  }

  int count(String query, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getInt(1);
      }
    }
  }
}
