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
import org.teraschool.admissions.api.TrialCourseQueries;

/** 试听体验课闭环：课程维护、预约签到、容量门禁、转报名与幂等。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TrialTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      OTHER_TENANT = UUID.randomUUID(),
      OTHER_TENANT_SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      OTHER_USER = UUID.randomUUID(),
      ADMIN_EMPLOYEE = UUID.randomUUID();

  @Autowired TrialCourseCommands courses;
  @Autowired TrialCourseQueries courseQueries;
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
    update("insert into identity.tenant(id,name) values (?,'试听机构')", TENANT);
    update("insert into identity.tenant(id,name) values (?,'别家机构')", OTHER_TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          school,
          TENANT,
          school,
          "试听学校" + school.toString().substring(0, 4));
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','试听校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','别家学校')",
        OTHER_TENANT_SCHOOL,
        OTHER_TENANT,
        OTHER_TENANT_SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'试听课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'试听转化产品',1)",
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
    for (var user : List.of(ADMIN, OUTSIDER))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,'unused')",
          user,
          TENANT,
          "trial-" + user);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,'unused')",
        OTHER_USER,
        OTHER_TENANT,
        "trial-" + OTHER_USER);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,'试听顾问',?)",
        ADMIN_EMPLOYEE,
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
    grant(TENANT, OUTSIDER, SCHOOL, "CUSTOMER_READ");
    grant(OTHER_TENANT, OTHER_USER, OTHER_TENANT_SCHOOL, "TRIAL_READ");
    grant(OTHER_TENANT, OTHER_USER, OTHER_TENANT_SCHOOL, "TRIAL_MAINTAIN");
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
                    "试听" + UUID.randomUUID().toString().substring(0, 6),
                    "数学",
                    60,
                    capacity)));
  }

  Customer newCustomer() {
    var phone =
        String.format(
            Locale.ROOT,
            "139%08d",
            Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
    var result =
        as(
            ADMIN,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        UUID.randomUUID(), SCHOOL, "试听家长", phone, null, null)));
    return result.customer();
  }

  TrialBooking newBooking(UUID customerId, UUID courseId, String scheduledAt) {
    return as(
        ADMIN,
        () ->
            bookings.book(
                new TrialBookingCommands.CreateTrialBooking(
                    UUID.randomUUID(), SCHOOL, customerId, courseId, scheduledAt, null)));
  }

  ConvertTrialBooking convertCommand(TrialBooking booking, Customer customer) {
    return new ConvertTrialBooking(
        UUID.randomUUID(),
        booking.version(),
        customer.version(),
        PRICE,
        "2026-12-05",
        CAMPUS,
        "试听学员" + UUID.randomUUID().toString().substring(0, 4),
        null,
        "UNKNOWN",
        null,
        null,
        null,
        null,
        null,
        "GUARDIAN",
        false);
  }

  @Test
  void courseCanBeMaintainedAndListedPerSchool() throws Exception {
    var requestId = UUID.randomUUID();
    var name = "试听" + UUID.randomUUID().toString().substring(0, 6);
    var created =
        as(
            ADMIN,
            () ->
                courses.create(
                    new TrialCourseCommands.CreateTrialCourse(
                        requestId, SCHOOL, name, "数学", 60, 8)));
    assertThat(created.status()).isEqualTo("ACTIVE");
    assertThat(created.capacity()).isEqualTo(8);
    assertThat(
            count(
                "select count(*) from admissions.trial_course where tenant_id=? and id=?",
                TENANT,
                created.id()))
        .isEqualTo(1);
    var replay =
        as(
            ADMIN,
            () ->
                courses.create(
                    new TrialCourseCommands.CreateTrialCourse(
                        requestId, SCHOOL, name, "数学", 60, 8)));
    assertThat(replay.id()).isEqualTo(created.id());
    assertThat(
            count(
                "select count(*) from admissions.trial_course where tenant_id=? and name=?",
                TENANT,
                created.name()))
        .isEqualTo(1);
    var resized =
        as(
            ADMIN,
            () ->
                courses.update(
                    created.id(),
                    new TrialCourseCommands.UpdateTrialCourse(created.version(), null, 12, null)));
    assertThat(resized.capacity()).isEqualTo(12);
    var deactivated =
        as(
            ADMIN,
            () ->
                courses.update(
                    created.id(),
                    new TrialCourseCommands.UpdateTrialCourse(
                        resized.version(), null, null, "INACTIVE")));
    assertThat(deactivated.status()).isEqualTo("INACTIVE");
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.update(
                            created.id(),
                            new TrialCourseCommands.UpdateTrialCourse(
                                created.version(), null, 20, null))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThat(as(ADMIN, () -> courseQueries.list(SCHOOL)))
        .extracting(TrialCourse::id)
        .contains(created.id());
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        courses.create(
                            new TrialCourseCommands.CreateTrialCourse(
                                UUID.randomUUID(), SCHOOL, "时间异常", null, 5, 4))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void capacityGateRejectsWhenSlotIsFull() {
    var course = newCourse(1);
    var first = newCustomer();
    var second = newCustomer();
    var slot = "2026-12-20T10:00:00+08:00";
    var booked = newBooking(first.id(), course.id(), slot);
    assertThat(booked.status()).isEqualTo("BOOKED");
    assertThatThrownBy(() -> newBooking(second.id(), course.id(), slot))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_CAPACITY_FULL");
    assertThat(newBooking(second.id(), course.id(), "2026-12-20T14:00:00+08:00").status())
        .isEqualTo("BOOKED");
    var inactive =
        as(
            ADMIN,
            () ->
                courses.update(
                    course.id(),
                    new TrialCourseCommands.UpdateTrialCourse(
                        course.version(), null, null, "INACTIVE")));
    assertThat(inactive.status()).isEqualTo("INACTIVE");
    assertThatThrownBy(() -> newBooking(first.id(), course.id(), "2026-12-21T10:00:00+08:00"))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_COURSE_INACTIVE");
  }

  @Test
  void bookingReplayAndStatusFlowAreControlled() throws Exception {
    var course = newCourse(5);
    var customer = newCustomer();
    var slot = "2026-12-22T09:30:00+08:00";
    var requestId = UUID.randomUUID();
    var created =
        as(
            ADMIN,
            () ->
                bookings.book(
                    new TrialBookingCommands.CreateTrialBooking(
                        requestId, SCHOOL, customer.id(), course.id(), slot, null)));
    var replay =
        as(
            ADMIN,
            () ->
                bookings.book(
                    new TrialBookingCommands.CreateTrialBooking(
                        requestId, SCHOOL, customer.id(), course.id(), slot, null)));
    assertThat(replay.id()).isEqualTo(created.id());
    assertThat(
            count(
                "select count(*) from admissions.trial_booking where tenant_id=? and request_id=?",
                TENANT,
                requestId))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        bookings.book(
                            new TrialBookingCommands.CreateTrialBooking(
                                requestId,
                                SCHOOL,
                                customer.id(),
                                course.id(),
                                "2026-12-22T15:30:00+08:00",
                                null))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(() -> newBooking(customer.id(), course.id(), slot))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_BOOKING_DUPLICATE");
    var statusRequest = UUID.randomUUID();
    var attended =
        as(
            ADMIN,
            () ->
                bookings.changeStatus(
                    created.id(),
                    new TrialBookingCommands.UpdateTrialStatus(
                        statusRequest, created.version(), "ATTENDED", "讲解到位")));
    assertThat(attended.status()).isEqualTo("ATTENDED");
    var statusReplay =
        as(
            ADMIN,
            () ->
                bookings.changeStatus(
                    created.id(),
                    new TrialBookingCommands.UpdateTrialStatus(
                        statusRequest, created.version(), "ATTENDED", "讲解到位")));
    assertThat(statusReplay.version()).isEqualTo(attended.version());
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        bookings.changeStatus(
                            created.id(),
                            new TrialBookingCommands.UpdateTrialStatus(
                                UUID.randomUUID(), attended.version(), "NO_SHOW", null))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_BOOKING_STATE_INVALID");
    var cancelable = newBooking(customer.id(), course.id(), "2026-12-23T09:30:00+08:00");
    var canceled =
        as(
            ADMIN,
            () ->
                bookings.changeStatus(
                    cancelable.id(),
                    new TrialBookingCommands.UpdateTrialStatus(
                        UUID.randomUUID(), cancelable.version(), "CANCELED", "家长临时有事")));
    assertThat(canceled.status()).isEqualTo("CANCELED");
    assertThat(as(ADMIN, () -> bookingQueries.list(SCHOOL, "2026-12-22", "2026-12-22", null)))
        .extracting(TrialBooking::id)
        .contains(created.id());
    assertThat(as(ADMIN, () -> bookingQueries.list(SCHOOL, null, null, "CANCELED")))
        .extracting(TrialBooking::id)
        .contains(cancelable.id())
        .doesNotContain(created.id());
  }

  @Test
  void convertCreatesStudentAndEnrollmentThenMarksBookingConverted() throws Exception {
    var course = newCourse(5);
    var customer = newCustomer();
    var booking = newBooking(customer.id(), course.id(), "2026-12-26T10:00:00+08:00");
    var command = convertCommand(booking, customer);
    var converted = as(ADMIN, () -> conversions.convert(booking.id(), command));
    assertThat(converted.booking().status()).isEqualTo("CONVERTED");
    assertThat(converted.booking().enrollmentId()).isEqualTo(converted.enrollmentId());
    assertThat(converted.studentId()).isNotNull();
    assertThat(converted.enrollmentNo()).isNotBlank();
    assertThat(
            count(
                "select count(*) from archive.student where tenant_id=? and id=?",
                TENANT,
                converted.studentId()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from enrollment.enrollment where tenant_id=? and id=? and student_id=? and consultant_id=?",
                TENANT,
                converted.enrollmentId(),
                converted.studentId(),
                ADMIN_EMPLOYEE))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from admissions.customer_student_link where tenant_id=? and customer_id=?",
                TENANT,
                customer.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.trial_event where tenant_id=? and trial_booking_id=? and action='CONVERTED'",
                TENANT,
                booking.id()))
        .isEqualTo(1);
    var replay = as(ADMIN, () -> conversions.convert(booking.id(), command));
    assertThat(replay.enrollmentId()).isEqualTo(converted.enrollmentId());
    assertThat(replay.studentId()).isEqualTo(converted.studentId());
    assertThat(
            count(
                "select count(*) from enrollment.enrollment where tenant_id=? and student_id=?",
                TENANT,
                converted.studentId()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () -> conversions.convert(booking.id(), convertCommand(booking, customer))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_ALREADY_CONVERTED");
  }

  @Test
  void convertRejectsCustomerWithExistingStudentProfile() {
    var first = newCourse(5);
    var second = newCourse(5);
    var customer = newCustomer();
    var firstBooking = newBooking(customer.id(), first.id(), "2026-12-27T10:00:00+08:00");
    var secondBooking = newBooking(customer.id(), second.id(), "2026-12-27T15:00:00+08:00");
    as(ADMIN, () -> conversions.convert(firstBooking.id(), convertCommand(firstBooking, customer)));
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        conversions.convert(
                            secondBooking.id(), convertCommand(secondBooking, customer))))
        .isInstanceOf(TrialConflict.class)
        .hasMessage("TRIAL_CUSTOMER_ALREADY_STUDENT");
  }

  @Test
  void trialActionsRequirePermissionAndStayInsideTenant() {
    var course = newCourse(4);
    assertThatThrownBy(() -> as(OUTSIDER, () -> courseQueries.list(SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                as(
                    OUTSIDER,
                    () ->
                        courses.create(
                            new TrialCourseCommands.CreateTrialCourse(
                                UUID.randomUUID(), SCHOOL, "越权课程", null, 60, 4))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> as(ADMIN, () -> courseQueries.list(OTHER_SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(as(OTHER_USER, () -> courseQueries.list(OTHER_TENANT_SCHOOL))).isEmpty();
    assertThat(as(ADMIN, () -> courseQueries.list(SCHOOL)))
        .extracting(TrialCourse::id)
        .contains(course.id());
  }

  @Test
  void httpEndpointsReturnNoStoreAndFilterBookings() {
    var course = newCourse(6);
    var customer = newCustomer();
    newBooking(customer.id(), course.id(), "2026-12-28T11:00:00+08:00");
    var http = new TrialHttp(courses, courseQueries, bookings, bookingQueries, conversions);
    var response = as(ADMIN, () -> http.courses(SCHOOL));
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    assertThat(response.getBody()).extracting(TrialCourse::id).contains(course.id());
    var bookingsResponse = as(ADMIN, () -> http.bookings(SCHOOL, "2026-12-28", "2026-12-28", null));
    assertThat(bookingsResponse.getHeaders().getCacheControl()).contains("no-store");
    assertThat(bookingsResponse.getBody()).extracting(TrialBooking::id).isNotEmpty();
    var created =
        as(
            ADMIN,
            () ->
                http.createCourse(
                    new TrialCourseCommands.CreateTrialCourse(
                        UUID.randomUUID(), SCHOOL, "接口课程", "英语", 45, 3)));
    assertThat(created.name()).isEqualTo("接口课程");
  }

  private long count(String query, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }
}
