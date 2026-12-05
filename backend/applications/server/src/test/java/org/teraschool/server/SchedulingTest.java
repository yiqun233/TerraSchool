package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.*;

/** 自动排课：按周几与固定时段生成课次，跳过同班/同教师/同教室冲突，确认幂等。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SchedulingTest {
  static final UUID TENANT = UUID.randomUUID(),
      OTHER_TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries teachingQueries;
  @Autowired org.teraschool.teaching.api.SchedulingOperations scheduling;
  @Autowired org.jooq.DSLContext sql;
  @Autowired TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update(
        "insert into identity.tenant(id,name) values (?,?),(?,?)",
        TENANT,
        "排课机构甲",
        OTHER_TENANT,
        "排课机构乙");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','排课学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'排课课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'排课产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + "service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry : Map.of(OPS, "schedule-ops", READER, "schedule-reader").entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action : new String[] {"TEACHING_READ", "TEACHING_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'TEACHING_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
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

  UUID newClass() {
    var view =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "排课班" + UUID.randomUUID())));
    return view.id();
  }

  @Test
  void swapSearchUsesAuthenticatedAsyncRequestAndTimesOutDuringSnapshotQuery() throws Exception {
    var classId = newClass();
    var day = LocalDate.now().plusDays(12);
    var lesson =
        asActor(
            OPS,
            () -> {
              var draft = createLessonFor(classId, day, "09:00", "10:00");
              return teaching.publishLesson(draft.id(), new LessonVersion(draft.version()));
            });
    var helper = new AccountLifecycleTest();
    helper.port = port;
    var client = helper.client();
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var loginToken = mapper.readTree(helper.get(client, "/api/session/csrf").body());
    var login =
        java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header(loginToken.get("headerName").asText(), loginToken.get("token").asText())
            .POST(
                java.net.http.HttpRequest.BodyPublishers.ofString(
                    "username=schedule-ops&password=" + PASSWORD))
            .build();
    assertThat(client.send(login, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(204);
    var csrf = mapper.readTree(helper.get(client, "/api/session/csrf").body());
    var endpoint =
        java.net.URI.create(
            "http://127.0.0.1:" + port + "/api/teaching/lessons/" + lesson.id() + "/swap-schemes");
    var request =
        java.net.http.HttpRequest.newBuilder(endpoint)
            .header("Content-Type", "application/json")
            .header(csrf.get("headerName").asText(), csrf.get("token").asText())
            .timeout(java.time.Duration.ofSeconds(9))
            .POST(
                java.net.http.HttpRequest.BodyPublishers.ofString(
                    mapper.writeValueAsString(
                        new SwapSchemeQuery(day.toString(), day.plusDays(1).toString()))))
            .build();
    var body = java.net.http.HttpResponse.BodyHandlers.ofString();
    var plans = client.send(request, body);
    assertThat(plans.statusCode()).isEqualTo(200);
    var decoded = mapper.readTree(plans.body());
    assertThat(decoded.isArray()).isTrue();
    assertThat(decoded.size()).isBetween(1, 20);
    try (var connection = EngineeringTest.admin();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement.execute("lock table teaching.school_minute_space in access exclusive mode");
      var timedOut = client.send(request, body);
      assertThat(timedOut.statusCode()).isEqualTo(503);
      assertThat(mapper.readTree(timedOut.body()).get("code").asText())
          .isEqualTo("SWAP_SEARCH_TIMEOUT");
      connection.rollback();
    }
    assertThat(client.send(request, body).statusCode()).isEqualTo(200);
  }

  @Test
  void datedGroupClassKeepsPlanAndUsesItWhenChoosingSlots() {
    asActor(
        OPS,
        () -> {
          var day = LocalDate.now().plusDays(48);
          var last = day.plusDays(7);
          var view =
              teaching.createClass(
                  new CreateClass(
                      UUID.randomUUID(),
                      SCHOOL,
                      CURRICULUM,
                      "计划班" + day,
                      "NORMAL",
                      false,
                      10,
                      null,
                      day.toString(),
                      last.toString()));
          assertThat(view.beginsOn()).isEqualTo(day.toString());
          assertThat(view.endsOn()).isEqualTo(last.toString());
          var outside = day.minusDays(1);
          assertThatThrownBy(() -> createLessonFor(view.id(), outside, "13:00", "14:00"))
              .isInstanceOf(TeachingConflict.class)
              .hasMessage("LESSON_OUTSIDE_CLASS_PLAN");
          assertThat(scheduling.preview(view.id(), timeRule(outside, "13:00", "14:00")).slots())
              .singleElement()
              .satisfies(slot -> assertThat(slot.reason()).isEqualTo("LESSON_OUTSIDE_CLASS_PLAN"));
          var lesson = createLessonFor(view.id(), day, "13:00", "14:00");
          var classSchedule =
              teachingQueries.dailyResourceSchedule(SCHOOL, day.toString(), 0, 10, view.id());
          assertThat(classSchedule.lessons())
              .singleElement()
              .satisfies(slot -> assertThat(slot.lessonId()).isEqualTo(lesson.id()));
          assertThatThrownBy(
                  () ->
                      teaching.updateClassPlanDates(
                          view.id(),
                          new UpdateClassPlanDates(
                              UUID.randomUUID(),
                              view.version(),
                              day.plusDays(1).toString(),
                              last.toString())))
              .isInstanceOf(TeachingConflict.class)
              .hasMessage("CLASS_PLAN_EXCLUDES_PENDING_LESSON");
          var update =
              new UpdateClassPlanDates(
                  UUID.randomUUID(), view.version(), day.toString(), last.plusDays(1).toString());
          assertThat(teaching.updateClassPlanDates(view.id(), update).endsOn())
              .isEqualTo(last.plusDays(1).toString());
          assertThat(teaching.updateClassPlanDates(view.id(), update).version())
              .isEqualTo(view.version() + 1);
          return null;
        });
  }

  @Test
  void sharedStudentAcrossSeparateEnrollmentsRespectsCampusTravelAndWarnings() throws Exception {
    var from = UUID.randomUUID();
    var to = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'CAMPUS','通勤甲校区'),(?,?,?,'CAMPUS','通勤乙校区')",
        from,
        TENANT,
        SCHOOL,
        to,
        TENANT,
        SCHOOL);
    var first =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "通勤先上班", "NORMAL", false, 8, from)));
    var second =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "通勤后上班", "NORMAL", false, 8, to)));
    var firstEnrollment = activeEnrollment();
    var secondEnrollment = UUID.randomUUID();
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + "curriculum_name,product_name,price,hours,service_fee,settlement_mode,status)"
            + " select ?,tenant_id,school_id,student_id,product_id,price_version_id,"
            + "curriculum_name,product_name,price,hours,service_fee,settlement_mode,status from enrollment.enrollment where id=?",
        secondEnrollment,
        firstEnrollment);
    var day = LocalDate.now().plusDays(53);
    update(
        "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on) values (?,?,?,?),(?,?,?,?)",
        TENANT,
        firstEnrollment,
        first.id(),
        day.minusDays(1),
        TENANT,
        secondEnrollment,
        second.id(),
        day.minusDays(1));
    var initial = asActor(OPS, () -> scheduling.policyOf(SCHOOL));
    try {
      asActor(
          OPS,
          () -> {
            createLessonFor(first.id(), day, "09:00", "10:00");
            assertThatThrownBy(() -> createLessonFor(second.id(), day, "09:30", "10:30"))
                .isInstanceOf(TeachingConflict.class)
                .hasMessage("STUDENT_CLASH");
            var rule = timeRule(day, "10:10", "11:10");
            assertThat(scheduling.preview(second.id(), rule).slots())
                .singleElement()
                .satisfies(
                    slot -> {
                      assertThat(slot.available()).isTrue();
                      assertThat(slot.reason()).isEqualTo("CAMPUS_DISTANCE_UNSET");
                    });
            var draft = createLessonFor(second.id(), day, "10:10", "11:10");
            assertThat(teachingQueries.lessonConflicts(draft.id()))
                .extracting(LessonConflict::type)
                .contains("CAMPUS_DISTANCE_UNSET");
            scheduling.savePolicy(
                SCHOOL, new SchedulePolicy(true, true, 0, initial.version(), 60, true));
            // DEC-030：通勤时间未维护不视为冲突，开关打开也不阻断发布。
            assertThat(
                    teaching.publishLesson(draft.id(), new LessonVersion(draft.version())).status())
                .isEqualTo("PUBLISHED");
            assertThat(scheduling.preview(second.id(), timeRule(day, "12:00", "13:00")).slots())
                .singleElement()
                .satisfies(
                    slot -> {
                      assertThat(slot.available()).isTrue();
                      assertThat(slot.reason()).isEqualTo("CAMPUS_DISTANCE_UNSET");
                    });
            return null;
          });
      update(
          "insert into organization.campus_distance(tenant_id,from_campus_id,to_campus_id,minutes)"
              + " values (?,least(?,?),greatest(?,?),30)",
          TENANT,
          from,
          to,
          from,
          to);
      asActor(
          OPS,
          () -> {
            assertThat(teachingQueries.lessons(second.id()).getFirst().status()).isEqualTo("PUBLISHED");
            // 通勤 30 分钟：11:20 距上一节 10:10–11:10 只有 10 分钟，保存放行但留痕，发布被开关拦住。
            var travel = createLessonFor(first.id(), day, "11:20", "12:20");
            assertThat(travel.clashFlags()).isEqualTo("STUDENT_DISTANCE_CLASH");
            assertThatThrownBy(
                    () -> teaching.publishLesson(travel.id(), new LessonVersion(travel.version())))
                .isInstanceOf(TeachingConflict.class)
                .hasMessage("STUDENT_DISTANCE_CLASH");
            var later = createLessonFor(second.id(), day, "13:00", "14:00");
            assertThat(
                    teaching.publishLesson(later.id(), new LessonVersion(later.version())).status())
                .isEqualTo("PUBLISHED");
            return null;
          });
    } finally {
      asActor(
          OPS,
          () ->
              scheduling.savePolicy(
                  SCHOOL,
                  new SchedulePolicy(
                      initial.blockTeacherUnavailable(),
                      initial.blockRoomUnavailable(),
                      initial.minGapMinutes(),
                      null,
                      initial.minutesPerHour(),
                      initial.requireCampusDistance())));
    }
  }

  private LessonView createLessonFor(UUID classId, LocalDate date, String start, String end) {
    return teaching.createLesson(
        new CreateLesson(
            UUID.randomUUID(), classId, date.toString(), start, end, null, null, null, "1.00"));
  }

  private static ScheduleRule timeRule(LocalDate day, String start, String end) {
    return new ScheduleRule(
        day.toString(),
        day.toString(),
        List.of(day.getDayOfWeek().getValue()),
        start,
        end,
        "1.00",
        null,
        null,
        null);
  }

  UUID activeEnrollment() {
    var id = UUID.randomUUID();
    var studentId = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id)"
              + " values (?,?,?,'排课学员','UNKNOWN',?)",
          studentId,
          TENANT,
          "SC" + id.toString().replace("-", "").substring(0, 8),
          SCHOOL);
      update(
          "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
              + "price_version_id,curriculum_name,product_name,price,hours,service_fee,settlement_mode,status)"
              + " values (?,?,?,?,?,?,'排课课程','排课产品',1000.00,10.00,0,1,'ACTIVE')",
          id,
          TENANT,
          SCHOOL,
          studentId,
          PRODUCT,
          PRICE);
      update(
          "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount)"
              + " values (?,?,'ORIGINAL',1000.00)",
          TENANT,
          id);
      update(
          "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount)"
              + " values (?,?,?,10.00,1000.00)",
          TENANT,
          id,
          CURRICULUM);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  /** 2026-05-02 是周六；再加 3 个周六。 */
  static ScheduleRule rule(String teacher, String room) {
    return new ScheduleRule(
        "2026-05-02", "2026-05-23", List.of(6), "09:00", "10:00", "1.00", teacher, room, "常规课");
  }

  @Test
  void generatesOneDraftLessonPerMatchingWeekday() {
    var classId = newClass();
    var preview = asActor(OPS, () -> scheduling.preview(classId, rule("张老师", "A101")));
    assertThat(preview.total()).isEqualTo(4);
    assertThat(preview.available()).isEqualTo(4);
    var result = asActor(OPS, () -> scheduling.confirm(classId, rule("张老师", "A101")));
    assertThat(result.created()).isEqualTo(4);
    var lessons = asActor(OPS, () -> teachingQueries.lessons(classId));
    assertThat(lessons).hasSize(4);
    assertThat(lessons).allSatisfy(lesson -> assertThat(lesson.status()).isEqualTo("DRAFT"));
  }

  @Test
  void automaticallySelectsActiveTeacherAndRoomAndConfirmsTheirReferences() throws Exception {
    var classId = newClass();
    var fixed = rule(null, null);
    var auto =
        new ScheduleRule(
            fixed.startDate(),
            fixed.endDate(),
            fixed.weekdays(),
            fixed.startsAt(),
            fixed.endsAt(),
            fixed.hours(),
            null,
            null,
            fixed.topic(),
            null,
            null,
            true);
    var unavailable = asActor(OPS, () -> scheduling.preview(classId, auto));
    assertThat(unavailable.available()).isZero();
    assertThat(unavailable.slots())
        .allSatisfy(slot -> assertThat(slot.reason()).isEqualTo("NO_TEACHER_CANDIDATE"));

    var teacherId = UUID.randomUUID();
    var roomId = UUID.randomUUID();
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name,qualification) values (?,?,?,?,?)",
        teacherId,
        TENANT,
        SCHOOL,
        "0自动教师",
        "英语");
    update(
        "insert into organization.room(id,tenant_id,school_id,name,capacity) values (?,?,?,?,?)",
        roomId,
        TENANT,
        SCHOOL,
        "0自动教室",
        30);
    var preview = asActor(OPS, () -> scheduling.preview(classId, auto));
    assertThat(preview.available()).isEqualTo(4);
    assertThat(preview.teacherName()).isEqualTo("0自动教师");
    assertThat(preview.roomName()).isEqualTo("0自动教室");
    assertThat(asActor(OPS, () -> scheduling.confirm(classId, auto)).created()).isEqualTo(4);
    var assigned =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select count(*) as total from teaching.lesson where class_id=? and teacher_id=? and room_id=?",
                    classId,
                    teacherId,
                    roomId));
    assertThat(assigned.get("total", Long.class)).isEqualTo(4);
  }

  @Test
  void fixedCatalogRoomCannotBeUsedWhenItsCapacityIsBelowCurrentClassSize() throws Exception {
    var classId = newClass();
    var enrollment = activeEnrollment();
    asActor(OPS, () -> teaching.addMember(classId, new AddClassMember(enrollment)));
    var teacherId = UUID.randomUUID();
    var roomId = UUID.randomUUID();
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'容量教师')",
        teacherId,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.room(id,tenant_id,school_id,name,capacity)"
            + " values (?,?,?,'容量不足教室',0)",
        roomId,
        TENANT,
        SCHOOL);
    var base = rule(null, null);
    var fixed =
        new ScheduleRule(
            base.startDate(),
            base.endDate(),
            base.weekdays(),
            base.startsAt(),
            base.endsAt(),
            base.hours(),
            null,
            null,
            base.topic(),
            teacherId,
            roomId);

    var preview = asActor(OPS, () -> scheduling.preview(classId, fixed));
    assertThat(preview.available()).isZero();
    assertThat(preview.slots())
        .allSatisfy(slot -> assertThat(slot.reason()).isEqualTo("ROOM_CAPACITY_INSUFFICIENT"));
    var result = asActor(OPS, () -> scheduling.confirm(classId, fixed));
    assertThat(result.created()).isZero();
    assertThat(result.skipped()).isEqualTo(preview.total());
  }

  @Test
  void multiClassPreviewReservesResourcesAndConfirmCreatesBothPlansAtomically() {
    for (var suffix : List.of("甲", "乙")) {
      var teacherId = UUID.randomUUID();
      var roomId = UUID.randomUUID();
      try {
        update(
            "insert into organization.teacher(id,tenant_id,school_id,name,qualification) values (?,?,?,?,?)",
            teacherId,
            TENANT,
            SCHOOL,
            "批量教师" + suffix,
            "英语");
        update(
            "insert into organization.room(id,tenant_id,school_id,name,capacity) values (?,?,?,?,?)",
            roomId,
            TENANT,
            SCHOOL,
            "批量教室" + suffix,
            30);
      } catch (Exception error) {
        throw new IllegalStateException(error);
      }
    }
    var first = newClass();
    var second = newClass();
    var fixed = rule(null, null);
    var automatic =
        new ScheduleRule(
            fixed.startDate(),
            fixed.endDate(),
            fixed.weekdays(),
            fixed.startsAt(),
            fixed.endsAt(),
            fixed.hours(),
            null,
            null,
            fixed.topic(),
            null,
            null,
            true);
    var request =
        new ScheduleBatchRequest(
            List.of(
                new ScheduleBatchItem(first, automatic), new ScheduleBatchItem(second, automatic)));
    var preview = asActor(OPS, () -> scheduling.previewBatch(request));
    assertThat(preview.classes()).extracting(SchedulePreview::available).containsExactly(4, 4);
    assertThat(preview.classes().getFirst().teacherName())
        .isNotEqualTo(preview.classes().get(1).teacherName());
    var result = asActor(OPS, () -> scheduling.confirmBatch(request));
    assertThat(result.created()).isEqualTo(8);
    assertThat(result.skipped()).isZero();
  }

  @Test
  void multiClassConfirmationRollsBackEarlierClassesWhenALaterClassIsInvalid() {
    var first = newClass();
    var request =
        new ScheduleBatchRequest(
            List.of(
                new ScheduleBatchItem(first, rule("王老师", "B201")),
                new ScheduleBatchItem(UUID.randomUUID(), rule("赵老师", "C301"))));

    assertThatThrownBy(() -> asActor(OPS, () -> scheduling.confirmBatch(request)))
        .isInstanceOf(AccessDeniedException.class);

    assertThat(asActor(OPS, () -> teachingQueries.lessons(first))).isEmpty();
  }

  @Test
  void confirmIsIdempotentOnRepeat() {
    var classId = newClass();
    assertThat(asActor(OPS, () -> scheduling.confirm(classId, rule("李老师", "A102"))).created())
        .isEqualTo(4);
    var again = asActor(OPS, () -> scheduling.confirm(classId, rule("李老师", "A102")));
    assertThat(again.created()).isZero();
    assertThat(again.skipped()).isEqualTo(4);
    assertThat(again.skippedDates()).allSatisfy(date -> assertThat(date).contains("DUPLICATE"));
  }

  @Test
  void skipsWhenTeacherIsBookedElsewhere() {
    var first = newClass();
    asActor(OPS, () -> scheduling.confirm(first, rule("王老师", "B201")));
    var second = newClass();
    var preview = asActor(OPS, () -> scheduling.preview(second, rule("王老师", "B202")));
    assertThat(preview.available()).isZero();
    assertThat(preview.slots())
        .allSatisfy(slot -> assertThat(slot.reason()).isEqualTo("TEACHER_CLASH"));
  }

  @Test
  void skipsWhenRoomIsTaken() {
    var first = newClass();
    asActor(OPS, () -> scheduling.confirm(first, rule("赵老师", "C301")));
    var second = newClass();
    var preview = asActor(OPS, () -> scheduling.preview(second, rule("钱老师", "C301")));
    assertThat(preview.slots())
        .allSatisfy(slot -> assertThat(slot.reason()).isEqualTo("ROOM_CLASH"));
  }

  @Test
  void previewDoesNotWriteLessons() {
    var classId = newClass();
    asActor(OPS, () -> scheduling.preview(classId, rule("孙老师", "D401")));
    assertThat(asActor(OPS, () -> teachingQueries.lessons(classId))).isEmpty();
  }

  @Test
  void rejectsInvalidRules() {
    var classId = newClass();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        scheduling.preview(
                            classId,
                            new ScheduleRule(
                                "2026-05-02",
                                "2026-05-02",
                                List.of(),
                                "09:00",
                                "10:00",
                                "1.00",
                                null,
                                null,
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("SCHEDULE_WEEKDAY_REQUIRED");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        scheduling.preview(
                            classId,
                            new ScheduleRule(
                                "2026-05-02",
                                "2026-05-02",
                                List.of(6),
                                "10:00",
                                "09:00",
                                "1.00",
                                null,
                                null,
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("SCHEDULE_TIME_INVALID");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        scheduling.preview(
                            classId,
                            new ScheduleRule(
                                "2026-01-01",
                                "2026-12-31",
                                List.of(6),
                                "09:00",
                                "10:00",
                                "1.00",
                                null,
                                null,
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("SCHEDULE_RANGE_TOO_LONG");
  }

  @Test
  void requiresMaintainPermission() {
    var classId = newClass();
    assertThatThrownBy(
            () -> asActor(READER, () -> scheduling.preview(classId, rule("周老师", "E501"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void crossTenantWriteRejectedByRls() {
    assertThatThrownBy(
            () ->
                tx.execute(
                    OTHER_TENANT,
                    () ->
                        sql.execute(
                            "insert into teaching.lesson(tenant_id,class_id,lesson_date,starts_at,"
                                + "ends_at,hours) values (?,?,'2026-06-01','09:00','10:00',1.00)",
                            TENANT,
                            UUID.randomUUID())))
        .satisfies(
            error -> {
              Throwable cause = error;
              while (cause.getCause() != null) cause = cause.getCause();
              assertThat(cause).isInstanceOf(java.sql.SQLException.class);
              assertThat(((java.sql.SQLException) cause).getSQLState()).isEqualTo("42501");
            });
  }
}
