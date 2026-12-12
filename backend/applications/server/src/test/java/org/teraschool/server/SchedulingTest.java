package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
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
import org.teraschool.organization.api.ResourceManagement;
import org.teraschool.organization.api.RoomAdministration;
import org.teraschool.organization.api.RoomAdministration.RoomCapacityImpact;
import org.teraschool.organization.api.RoomAdministration.RoomLifecycleImpact;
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
      READER = UUID.randomUUID(),
      MAINTAINER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries teachingQueries;
  @Autowired org.teraschool.teaching.api.SchedulingOperations scheduling;
  @Autowired org.teraschool.teaching.api.RoomAdjustmentOperations adjustments;
  @Autowired org.teraschool.organization.api.ResourceManagement resources;
  @Autowired org.teraschool.organization.api.RoomAdministration rooms;
  @Autowired org.teraschool.teaching.internal.TeachingRoomCapacityProjection capacityProjection;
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
    for (var entry :
        Map.of(OPS, "schedule-ops", READER, "schedule-reader", MAINTAINER, "schedule-maintainer")
            .entrySet())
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
    // 只授维护、不授读取：用于验证预览脱敏和写入确认不能被命中数侧漏。
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'TEACHING_MAINTAIN','ALLOW')",
        TENANT,
        MAINTAINER,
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
    activateTestClass(view.id());
    return view.id();
  }

  @Test
  void roleTeachingRoomScopeFiltersCandidatesAndGuardsDirectRoomWrites() throws Exception {
    grantRoomPermissions();
    for (var action : new String[] {"TEACHER_READ", "TEACHER_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW') on conflict do nothing",
          TENANT,
          OPS,
          SCHOOL,
          action);
    var allowedCampus = UUID.randomUUID();
    var excludedCampus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'CAMPUS','范围内校区'),(?,?,?,'CAMPUS','范围外校区')",
        allowedCampus,
        TENANT,
        SCHOOL,
        excludedCampus,
        TENANT,
        SCHOOL);
    var allowedRoom = roomNamed(allowedCampus, "范围内教室", "ROOM-IN-SCOPE");
    var excludedRoom = roomNamed(excludedCampus, "范围外教室", "ROOM-OUT-SCOPE");
    var teacher =
        asActor(
            OPS,
            () ->
                resources.create(
                    ResourceManagement.Kind.TEACHER,
                    new ResourceManagement.CreateResource(
                        UUID.randomUUID(),
                        SCHOOL,
                        "范围测试教师",
                        null,
                        null,
                        null,
                        null,
                        "TEACHER-SCOPE-" + UUID.randomUUID(),
                        null,
                        null)));
    var scopedAccount = scopedTeachingAccount(allowedCampus);
    var classId = newClass();
    var day = LocalDate.now().plusDays(12);
    var outOfScopeLesson =
        asActor(OPS, () -> createLessonForRoom(classId, day, "15:00", "16:00", excludedRoom.id()));

    assertThat(
            asActor(
                scopedAccount,
                () -> teachingQueries.roomOptions(classId, day.toString(), "09:00", "10:00")))
        .extracting(RoomOption::id)
        .contains(allowedRoom.id())
        .doesNotContain(excludedRoom.id());
    assertThat(
            asActor(scopedAccount, () -> teachingQueries.lessons(classId)).stream()
                .filter(lesson -> lesson.id().equals(outOfScopeLesson.id()))
                .findFirst()
                .orElseThrow())
        .satisfies(
            lesson -> {
              assertThat(lesson.roomId()).isNull();
              assertThat(lesson.roomName()).isNull();
            });
    assertThat(
            asActor(
                    scopedAccount,
                    () ->
                        teachingQueries.dailyResourceSchedule(
                            SCHOOL, day.toString(), 0, 20, classId))
                .lessons()
                .stream()
                .filter(slot -> slot.lessonId().equals(outOfScopeLesson.id()))
                .findFirst()
                .orElseThrow()
                .roomName())
        .isNull();
    var overlappingLessonId = UUID.randomUUID();
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,"
            + "room_name,hours,room_id,curriculum_id) values (?,?,?,?,?,?,?,?,?,?)",
        overlappingLessonId,
        TENANT,
        classId,
        day,
        java.time.LocalTime.of(15, 0),
        java.time.LocalTime.of(16, 0),
        "范围外教室",
        new java.math.BigDecimal("1.00"),
        excludedRoom.id(),
        CURRICULUM);
    var conflicts =
        asActor(
            scopedAccount,
            () ->
                teachingQueries.schoolConflicts(
                    SCHOOL, day.toString(), day.toString(), null, null, null, null, null));
    assertThat(
            asActor(
                    OPS,
                    () ->
                        teachingQueries.schoolConflicts(
                            SCHOOL,
                            day.toString(),
                            day.toString(),
                            "ROOM_CLASH",
                            null,
                            null,
                            null,
                            null))
                .stream()
                .map(SchoolConflict::type))
        .contains("ROOM_CLASH");
    assertThat(conflicts).extracting(SchoolConflict::type).doesNotContain("ROOM_CLASH");
    assertThat(
            conflicts.stream()
                .filter(conflict -> "CLASS_OVERLAP".equals(conflict.type()))
                .findFirst()
                .orElseThrow()
                .roomName())
        .isNull();
    var automatic =
        asActor(
            scopedAccount,
            () ->
                scheduling.preview(
                    classId,
                    new ScheduleRule(
                        day.toString(),
                        day.toString(),
                        List.of(day.getDayOfWeek().getValue()),
                        "13:00",
                        "14:00",
                        "1.00",
                        null,
                        null,
                        null,
                        teacher.id(),
                        null,
                        true)));
    assertThat(automatic.roomName()).isEqualTo("范围内教室");

    assertThatThrownBy(
            () ->
                asActor(
                    scopedAccount,
                    () ->
                        teaching.createLesson(
                            new CreateLesson(
                                UUID.randomUUID(),
                                classId,
                                day.toString(),
                                "09:00",
                                "10:00",
                                null,
                                null,
                                null,
                                "1.00",
                                null,
                                excludedRoom.id()))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    scopedAccount,
                    () -> scheduling.preview(classId, fixedRoomRule(day, excludedRoom.id()))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    scopedAccount,
                    () ->
                        scheduling.preview(
                            classId,
                            new ScheduleRule(
                                day.toString(),
                                day.toString(),
                                List.of(day.getDayOfWeek().getValue()),
                                "09:00",
                                "10:00",
                                "1.00",
                                null,
                                "未绑定实体的教室",
                                null))))
        .isInstanceOf(AccessDeniedException.class);

    var block =
        asActor(
            OPS,
            () ->
                scheduling.createBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        excludedRoom.id(),
                        day.toString(),
                        "11:00",
                        "12:00",
                        "范围外教室占用")));
    assertThat(
            asActor(scopedAccount, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString())))
        .extracting(ResourceBlockView::id)
        .doesNotContain(block.id());
    assertThatThrownBy(() -> asActor(scopedAccount, () -> scheduling.deleteBlock(block.id())))
        .isInstanceOf(AccessDeniedException.class);
  }

  private UUID scopedTeachingAccount(UUID campusId) throws Exception {
    var account = UUID.randomUUID();
    var role = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        account,
        TENANT,
        "room-scope-" + account.toString().replace("-", "").substring(0, 12),
        "{noop}unused");
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "ROOM_SCOPE_" + role.toString().replace("-", "").substring(0, 12),
        "教室范围教务角色");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect)"
            + " values (?,?,'TEACHING_READ','ALLOW'),(?,?,'TEACHING_MAINTAIN','ALLOW')",
        TENANT,
        role,
        TENANT,
        role);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        account,
        role,
        SCHOOL);
    for (var access : List.of("READ", "MAINTAIN")) {
      update(
          "insert into identity.role_campus_scope(tenant_id,role_id,school_id,resource_kind,access_level,scope_mode)"
              + " values (?,?,?,'ROOM',?,'SELECTED')",
          TENANT,
          role,
          SCHOOL,
          access);
      update(
          "insert into identity.role_campus_member(tenant_id,role_id,school_id,resource_kind,access_level,campus_id)"
              + " values (?,?,?,'ROOM',?,?)",
          TENANT,
          role,
          SCHOOL,
          access,
          campusId);
    }
    return account;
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
          activateTestClass(view.id());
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
    activateTestClass(first.id());
    var second =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "通勤后上班", "NORMAL", false, 8, to)));
    activateTestClass(second.id());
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
            assertThat(teachingQueries.lessons(second.id()).getFirst().status())
                .isEqualTo("PUBLISHED");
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

  // ---------------------------------------------------------------- 教室生命周期与临时不可用

  @Test
  void genericRoomUpdateCannotBypassLifecycleImpactAndCapacityMarksAdjustment() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("通用更新生命周期校区");
    var room = roomNamed(campus, "通用更新生命周期教室", "PATCH-" + UUID.randomUUID());
    var classId = classWithTwoMembers();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(80);
    var lesson = asActor(OPS, () -> createLessonForRoom(classId, day, "09:00", "10:00", room.id()));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        resources.update(
                            ResourceManagement.Kind.ROOM,
                            room.id(),
                            new ResourceManagement.UpdateResource(
                                room.version(),
                                room.name(),
                                campus,
                                null,
                                null,
                                room.capacity(),
                                false,
                                room.code(),
                                null,
                                null,
                                null,
                                null))))
        .isInstanceOf(org.teraschool.organization.api.OrganizationConflict.class)
        .hasMessage("LIFECYCLE_IMPACT_REQUIRED");
    var lifecycle =
        asActor(
            OPS,
            () ->
                rooms.previewLifecycle(
                    new RoomAdministration.RoomLifecyclePreviewRequest(
                        SCHOOL, List.of(room.id()), false, "KEEP", null, null)));
    var disabled =
        asActor(
            OPS,
            () ->
                resources.update(
                    ResourceManagement.Kind.ROOM,
                    room.id(),
                    new ResourceManagement.UpdateResource(
                        room.version(),
                        room.name(),
                        campus,
                        null,
                        null,
                        room.capacity(),
                        false,
                        room.code(),
                        null,
                        null,
                        null,
                        lifecycle.items().getFirst().impactToken())));
    assertThat(disabled.active()).isFalse();
    assertThat(
            asActor(
                    OPS,
                    () -> adjustments.adjustments(SCHOOL, "OPEN", room.id(), lesson.id(), 0, 20))
                .items())
        .singleElement()
        .satisfies(item -> assertThat(item.reason()).isEqualTo("ROOM_INACTIVE"));

    // 重新启用不扩大现有课次影响，可直接保存；再把容量从 30 降到 1 时仍必须走容量预览。
    var enabled =
        asActor(
            OPS,
            () ->
                resources.update(
                    ResourceManagement.Kind.ROOM,
                    room.id(),
                    new ResourceManagement.UpdateResource(
                        disabled.version(),
                        disabled.name(),
                        campus,
                        null,
                        null,
                        disabled.capacity(),
                        true,
                        disabled.code(),
                        null,
                        null,
                        null,
                        null)));
    assertThat(enabled.active()).isTrue();
    var capacityPreview =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new RoomAdministration.RoomCapacityPreviewRequest(
                        SCHOOL, List.of(room.id()), null, 1)));
    assertThat(capacityPreview.items())
        .singleElement()
        .satisfies(item -> assertThat(item.impactToken()).isNotBlank());
    var lowered =
        asActor(
            OPS,
            () ->
                resources.update(
                    ResourceManagement.Kind.ROOM,
                    room.id(),
                    new ResourceManagement.UpdateResource(
                        enabled.version(),
                        enabled.name(),
                        campus,
                        null,
                        null,
                        1,
                        true,
                        enabled.code(),
                        null,
                        null,
                        capacityPreview.items().getFirst().impactToken(),
                        null)));
    assertThat(lowered.capacity()).isEqualTo(1);
    assertThat(
            asActor(
                    OPS,
                    () -> adjustments.adjustments(SCHOOL, "OPEN", room.id(), lesson.id(), 0, 20))
                .items())
        .extracting(org.teraschool.teaching.api.RoomAdjustmentOperations.AdjustmentView::reason)
        .contains("ROOM_INACTIVE", "ROOM_CAPACITY_REDUCED");
  }

  @Test
  void roomLifecyclePreviewMarksFutureLessonsWithoutChangingLessonBody() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("生命周期校区");
    var room = roomNamed(campus, "生命周期教室", "LIFE-" + UUID.randomUUID());
    var classId = classWithTwoMembers();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(81);
    var lesson = asActor(OPS, () -> createLessonForRoom(classId, day, "09:00", "10:00", room.id()));
    var before =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select status,lesson_date,starts_at,ends_at,room_id,version from teaching.lesson where id=?",
                    lesson.id()));
    var preview =
        asActor(
            OPS,
            () ->
                rooms.previewLifecycle(
                    new RoomAdministration.RoomLifecyclePreviewRequest(
                        SCHOOL, List.of(room.id()), false, "KEEP", null, null)));
    assertThat(preview.items())
        .singleElement()
        .satisfies(
            impact -> {
              assertThat(impact.detailsVisible()).isTrue();
              assertThat(impact.affectedLessonCount()).isEqualTo(1);
              assertThat(impact.truncated()).isFalse();
              assertThat(impact.targetActive()).isFalse();
              assertThat(impact.impactToken()).isNotBlank();
              assertThat(impact.lessons())
                  .singleElement()
                  .satisfies(item -> assertThat(item.lessonId()).isEqualTo(lesson.id()));
            });
    var token = preview.items().getFirst().impactToken();
    var result =
        asActor(
            OPS,
            () ->
                rooms.batchLifecycle(
                    new RoomAdministration.RoomLifecycleRequest(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new RoomAdministration.RoomLifecycleTarget(
                                room.id(), room.version(), token)),
                        false,
                        "KEEP",
                        null,
                        null)));
    assertThat(result.succeeded()).isEqualTo(1);
    assertThat(result.items())
        .singleElement()
        .satisfies(item -> assertThat(item.active()).isFalse());
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne("select active from organization.room where id=?", room.id())
                        .get("active", Boolean.class)))
        .isFalse();

    var page =
        asActor(OPS, () -> adjustments.adjustments(SCHOOL, "OPEN", room.id(), lesson.id(), 0, 20));
    assertThat(page.items())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.lessonId()).isEqualTo(lesson.id());
              assertThat(item.roomId()).isEqualTo(room.id());
              assertThat(item.reason()).isEqualTo("ROOM_INACTIVE");
              assertThat(item.source()).isEqualTo("ROOM_LIFECYCLE");
              assertThat(item.lessonStatus()).isEqualTo("DRAFT");
            });
    var after =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select status,lesson_date,starts_at,ends_at,room_id,version from teaching.lesson where id=?",
                    lesson.id()));
    assertThat(after.get("status", String.class)).isEqualTo(before.get("status", String.class));
    assertThat(after.get("lesson_date", LocalDate.class))
        .isEqualTo(before.get("lesson_date", LocalDate.class));
    assertThat(after.get("starts_at", java.time.LocalTime.class))
        .isEqualTo(before.get("starts_at", java.time.LocalTime.class));
    assertThat(after.get("ends_at", java.time.LocalTime.class))
        .isEqualTo(before.get("ends_at", java.time.LocalTime.class));
    assertThat(after.get("room_id", UUID.class)).isEqualTo(before.get("room_id", UUID.class));
    assertThat(after.get("version", Long.class)).isEqualTo(before.get("version", Long.class));

    var adjustment = page.items().getFirst();
    var resolved =
        asActor(
            OPS,
            () ->
                adjustments.resolve(
                    adjustment.id(),
                    new org.teraschool.teaching.api.RoomAdjustmentOperations.ResolveAdjustment(
                        adjustment.version(), "已安排备用教室")));
    assertThat(resolved.status()).isEqualTo("RESOLVED");
    assertThat(resolved.resolveNote()).isEqualTo("已安排备用教室");
    assertThat(resolved.lessonStatus()).isEqualTo("DRAFT");
    var repeated =
        asActor(
            OPS,
            () ->
                adjustments.resolve(
                    resolved.id(),
                    new org.teraschool.teaching.api.RoomAdjustmentOperations.ResolveAdjustment(
                        resolved.version(), "重复点击")));
    assertThat(repeated.status()).isEqualTo("RESOLVED");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne("select status from teaching.lesson where id=?", lesson.id())
                        .get("status", String.class)))
        .isEqualTo("DRAFT");
  }

  @Test
  void roomLifecyclePeriodPreviewMarksLessonsOutsideTargetRange() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("有效期生命周期校区");
    var room = roomNamed(campus, "有效期生命周期教室", "LIFE-P-" + UUID.randomUUID());
    var classId = classWithTwoMembers();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(86);
    var lesson = asActor(OPS, () -> createLessonForRoom(classId, day, "09:00", "10:00", room.id()));
    var preview =
        asActor(
            OPS,
            () ->
                rooms.previewLifecycle(
                    new RoomAdministration.RoomLifecyclePreviewRequest(
                        SCHOOL,
                        List.of(room.id()),
                        null,
                        "PERIOD",
                        day.plusDays(10),
                        day.plusDays(20))));
    assertThat(preview.items())
        .singleElement()
        .satisfies(
            impact -> {
              assertThat(impact.targetActive()).isTrue();
              assertThat(impact.targetEffectiveFrom()).isEqualTo(day.plusDays(10));
              assertThat(impact.affectedLessonCount()).isEqualTo(1);
              assertThat(impact.impactToken()).isNotBlank();
            });
    var result =
        asActor(
            OPS,
            () ->
                rooms.batchLifecycle(
                    new RoomAdministration.RoomLifecycleRequest(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new RoomAdministration.RoomLifecycleTarget(
                                room.id(),
                                room.version(),
                                preview.items().getFirst().impactToken())),
                        null,
                        "PERIOD",
                        day.plusDays(10),
                        day.plusDays(20))));
    assertThat(result.succeeded()).isEqualTo(1);
    var saved =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select active,effective_from,effective_to from organization.room where id=?",
                    room.id()));
    assertThat(saved.get("active", Boolean.class)).isTrue();
    assertThat(saved.get("effective_from", LocalDate.class)).isEqualTo(day.plusDays(10));
    assertThat(saved.get("effective_to", LocalDate.class)).isEqualTo(day.plusDays(20));
    assertThat(
            asActor(
                    OPS,
                    () -> adjustments.adjustments(SCHOOL, "OPEN", room.id(), lesson.id(), 0, 20))
                .items())
        .singleElement()
        .satisfies(item -> assertThat(item.reason()).isEqualTo("ROOM_OUTSIDE_EFFECTIVE_PERIOD"));
  }

  @Test
  void roomLifecycleTokenRejectsChangedImpactAndBatchReplaysOnlyUnfinishedItems() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("生命周期批量校区");
    var firstRoom = roomNamed(campus, "批量生命周期甲", "LIFE-A-" + UUID.randomUUID());
    var secondRoom = roomNamed(campus, "批量生命周期乙", "LIFE-B-" + UUID.randomUUID());
    var firstClass = classWithTwoMembers();
    var secondClass = classWithTwoMembers();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(82);
    asActor(OPS, () -> createLessonForRoom(firstClass, day, "09:00", "10:00", firstRoom.id()));
    asActor(OPS, () -> createLessonForRoom(secondClass, day, "11:00", "12:00", secondRoom.id()));
    var preview =
        asActor(
            OPS,
            () ->
                rooms.previewLifecycle(
                    new RoomAdministration.RoomLifecyclePreviewRequest(
                        SCHOOL,
                        List.of(firstRoom.id(), secondRoom.id()),
                        false,
                        "KEEP",
                        null,
                        null)));
    assertThat(preview.items()).hasSize(2);
    var tokens =
        preview.items().stream()
            .collect(
                java.util.stream.Collectors.toMap(
                    RoomLifecycleImpact::roomId, RoomLifecycleImpact::impactToken));
    var request =
        new RoomAdministration.RoomLifecycleRequest(
            UUID.randomUUID(),
            SCHOOL,
            List.of(
                new RoomAdministration.RoomLifecycleTarget(
                    firstRoom.id(), firstRoom.version(), tokens.get(firstRoom.id())),
                new RoomAdministration.RoomLifecycleTarget(secondRoom.id(), 999L, null)),
            false,
            "KEEP",
            null,
            null);
    var result = asActor(OPS, () -> rooms.batchLifecycle(request));
    assertThat(result.succeeded()).isEqualTo(1);
    assertThat(result.failed()).isEqualTo(1);
    assertThat(result.items())
        .filteredOn(item -> !item.ok())
        .singleElement()
        .satisfies(item -> assertThat(item.code()).isEqualTo("VERSION_CONFLICT"));
    var replayed = asActor(OPS, () -> rooms.batchLifecycle(request));
    assertThat(replayed.succeeded()).isEqualTo(1);
    assertThat(replayed.items())
        .filteredOn(item -> !item.ok())
        .singleElement()
        .satisfies(item -> assertThat(item.code()).isEqualTo("VERSION_CONFLICT"));
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select count(*) from audit.resource_event where resource_id=?"
                    + " and kind='ROOM' and action='UPDATE'")) {
      statement.setObject(1, firstRoom.id());
      try (var rows = statement.executeQuery()) {
        rows.next();
        assertThat(rows.getLong(1)).isEqualTo(1);
      }
    }

    var thirdRoom = roomNamed(campus, "过期令牌教室", "LIFE-T-" + UUID.randomUUID());
    var thirdClass = classWithTwoMembers();
    var thirdDay = day.plusDays(1);
    asActor(OPS, () -> createLessonForRoom(thirdClass, thirdDay, "09:00", "10:00", thirdRoom.id()));
    var stalePreview =
        asActor(
            OPS,
            () ->
                rooms.previewLifecycle(
                    new RoomAdministration.RoomLifecyclePreviewRequest(
                        SCHOOL, List.of(thirdRoom.id()), false, "KEEP", null, null)));
    var staleToken = stalePreview.items().getFirst().impactToken();
    asActor(OPS, () -> createLessonForRoom(newClass(), thirdDay, "11:00", "12:00", thirdRoom.id()));
    var staleResult =
        asActor(
            OPS,
            () ->
                rooms.batchLifecycle(
                    new RoomAdministration.RoomLifecycleRequest(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new RoomAdministration.RoomLifecycleTarget(
                                thirdRoom.id(), thirdRoom.version(), staleToken)),
                        false,
                        "KEEP",
                        null,
                        null)));
    assertThat(staleResult.succeeded()).isZero();
    assertThat(staleResult.items())
        .singleElement()
        .satisfies(item -> assertThat(item.code()).isEqualTo("LIFECYCLE_IMPACT_CHANGED"));
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne("select active from organization.room where id=?", thirdRoom.id())
                        .get("active", Boolean.class)))
        .isTrue();
  }

  @Test
  void roomLifecyclePreviewHidesLessonDetailsWithoutTeachingRead() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("生命周期脱敏校区");
    var room = roomNamed(campus, "脱敏生命周期教室", "LIFE-HIDE-" + UUID.randomUUID());
    var classId = classWithTwoMembers();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(83);
    asActor(OPS, () -> createLessonForRoom(classId, day, "09:00", "10:00", room.id()));
    update(
        "delete from identity.account_permission where tenant_id=? and account_id=?"
            + " and school_id=? and action='TEACHING_READ' and effect='ALLOW'",
        TENANT,
        OPS,
        SCHOOL);
    try {
      var preview =
          asActor(
              OPS,
              () ->
                  rooms.previewLifecycle(
                      new RoomAdministration.RoomLifecyclePreviewRequest(
                          SCHOOL, List.of(room.id()), false, "KEEP", null, null)));
      assertThat(preview.items())
          .singleElement()
          .satisfies(
              impact -> {
                assertThat(impact.detailsVisible()).isFalse();
                assertThat(impact.affectedLessonCount()).isNull();
                assertThat(impact.truncated()).isFalse();
                assertThat(impact.lessons()).isEmpty();
                assertThat(impact.impactToken()).isNotBlank();
              });
    } finally {
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'TEACHING_READ','ALLOW') on conflict do nothing",
          TENANT,
          OPS,
          SCHOOL);
    }
  }

  @Test
  void roomLifecycleRejectsOtherSchoolAndTenantRooms() throws Exception {
    grantRoomPermissions();
    var otherSchool = UUID.randomUUID();
    var otherRoom = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'SCHOOL','生命周期他校')",
        otherSchool,
        TENANT,
        otherSchool);
    update(
        "insert into organization.room(id,tenant_id,school_id,name) values (?,?,?,'他校生命周期教室')",
        otherRoom,
        TENANT,
        otherSchool);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        rooms.previewLifecycle(
                            new RoomAdministration.RoomLifecyclePreviewRequest(
                                SCHOOL, List.of(otherRoom), false, "KEEP", null, null))))
        .isInstanceOf(AccessDeniedException.class);
    var foreignSchool = UUID.randomUUID();
    var foreignRoom = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'SCHOOL','跨租户生命周期学校')",
        foreignSchool,
        OTHER_TENANT,
        foreignSchool);
    update(
        "insert into organization.room(id,tenant_id,school_id,name) values (?,?,?,'跨租户生命周期教室')",
        foreignRoom,
        OTHER_TENANT,
        foreignSchool);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        rooms.batchLifecycle(
                            new RoomAdministration.RoomLifecycleRequest(
                                UUID.randomUUID(),
                                SCHOOL,
                                List.of(
                                    new RoomAdministration.RoomLifecycleTarget(
                                        foreignRoom, 0L, null)),
                                false,
                                "KEEP",
                                null,
                                null))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void roomLifecycleHardBlockCannotBeSoftenedByPolicy() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("硬阻断校区");
    var room = roomNamed(campus, "硬阻断教室", "HARD-" + UUID.randomUUID());
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(84);
    var initial = asActor(OPS, () -> scheduling.policyOf(SCHOOL));
    try {
      asActor(
          OPS,
          () ->
              scheduling.savePolicy(
                  SCHOOL,
                  new SchedulePolicy(
                      initial.blockTeacherUnavailable(),
                      false,
                      initial.minGapMinutes(),
                      initial.version(),
                      initial.minutesPerHour(),
                      initial.requireCampusDistance())));
      update("update organization.room set active=false where id=?", room.id());
      assertThatThrownBy(
              () ->
                  asActor(
                      OPS, () -> createLessonForRoom(newClass(), day, "09:00", "10:00", room.id())))
          .isInstanceOf(TeachingConflict.class)
          .hasMessage("RESOURCE_INACTIVE");
      update(
          "update organization.room set active=true,effective_from=?,effective_to=? where id=?",
          day.plusDays(10),
          day.plusDays(11),
          room.id());
      assertThatThrownBy(
              () ->
                  asActor(
                      OPS, () -> createLessonForRoom(newClass(), day, "09:00", "10:00", room.id())))
          .isInstanceOf(TeachingConflict.class)
          .hasMessage("ROOM_OUTSIDE_EFFECTIVE_PERIOD");
      var preview =
          asActor(OPS, () -> scheduling.preview(newClass(), fixedRoomRule(day, room.id())));
      assertThat(preview.available()).isZero();
      assertThat(preview.slots())
          .singleElement()
          .satisfies(
              slot -> {
                assertThat(slot.available()).isFalse();
                assertThat(slot.reason()).isEqualTo("ROOM_OUTSIDE_EFFECTIVE_PERIOD");
              });
    } finally {
      update(
          "update organization.room set active=true,effective_from=null,effective_to=null where id=?",
          room.id());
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

  @Test
  void concurrentRoomBlockRequestsWithSameRequestIdCreateOneRecord() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("并发预订校区");
    var room = roomNamed(campus, "并发预订教室", "CONC-" + UUID.randomUUID());
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(89);
    var requestId = UUID.randomUUID();
    var command =
        new ResourceBlock(
            SCHOOL,
            null,
            room.id(),
            day.toString(),
            "18:00",
            "19:00",
            "并登记",
            requestId,
            null,
            null);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try {
      Callable<UUID> task =
          () -> {
            ready.countDown();
            start.await();
            return asActor(OPS, () -> scheduling.createBlock(command).id());
          };
      var first = executor.submit(task);
      var second = executor.submit(task);
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.resource_block where request_id=?",
                            requestId)
                        .get(0, Long.class)))
        .isEqualTo(1);
  }

  @Test
  void roomBlockRegistrationRequiresPreviewWhenLessonsOverlapAndRevokesSoftly() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("临时不可用校区");
    var room = roomNamed(campus, "临时不可用教室", "BLOCK-" + UUID.randomUUID());
    var classId = classWithTwoMembers();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(85);
    var lesson = asActor(OPS, () -> createLessonForRoom(classId, day, "09:00", "10:00", room.id()));
    var requestId = UUID.randomUUID();
    var preview =
        asActor(
            OPS,
            () ->
                scheduling.previewBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        room.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "教室检修",
                        requestId,
                        null,
                        null)));
    assertThat(preview.affectedLessonCount()).isEqualTo(1);
    assertThat(preview.detailsVisible()).isTrue();
    assertThat(preview.lessons())
        .singleElement()
        .satisfies(item -> assertThat(item.lessonId()).isEqualTo(lesson.id()));
    assertThat(preview.impactToken()).isNotBlank();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                room.id(),
                                day.toString(),
                                "09:00",
                                "10:00",
                                "教室检修",
                                requestId,
                                preview.impactToken(),
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("ROOM_BLOCK_IMPACT_REQUIRED");
    var created =
        asActor(
            OPS,
            () ->
                scheduling.createBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        room.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "教室检修",
                        requestId,
                        preview.impactToken(),
                        true)));
    assertThat(created.id()).isNotNull();
    assertThat(created.revoked()).isFalse();
    assertThat(created.reason()).isEqualTo("教室检修");
    assertThat(
            asActor(
                    OPS,
                    () -> adjustments.adjustments(SCHOOL, "OPEN", room.id(), lesson.id(), 0, 20))
                .items())
        .singleElement()
        .satisfies(item -> assertThat(item.reason()).isEqualTo("ROOM_UNAVAILABLE"));

    assertThat(asActor(OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), false)))
        .extracting(ResourceBlockView::id)
        .containsExactly(created.id());
    assertThat(asActor(OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), true)))
        .singleElement()
        .satisfies(item -> assertThat(item.revoked()).isFalse());

    asActor(OPS, () -> scheduling.deleteBlock(created.id()));
    var revoked =
        asActor(OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), true))
            .getFirst();
    assertThat(revoked.revoked()).isTrue();
    assertThat(revoked.revokedAt()).isNotBlank();
    assertThat(revoked.revokedBy()).isEqualTo(OPS);
    assertThat(revoked.reason()).isEqualTo(created.reason());
    assertThat(revoked.blockDate()).isEqualTo(created.blockDate());
    assertThat(revoked.startsAt()).isEqualTo(created.startsAt());
    assertThat(revoked.endsAt()).isEqualTo(created.endsAt());
    assertThat(asActor(OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), false)))
        .isEmpty();
    assertThat(asActor(OPS, () -> scheduling.deleteBlock(created.id()))).isTrue();
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select count(*) from audit.teaching_event where resource_id=?"
                    + " and action in ('RESOURCE_BLOCK_CREATED','RESOURCE_BLOCK_REVOKED')")) {
      statement.setObject(1, created.id());
      try (var rows = statement.executeQuery()) {
        rows.next();
        assertThat(rows.getLong(1)).isEqualTo(2);
      }
    }

    var idempotentDay = day.plusDays(1);
    var idempotentRequest = UUID.randomUUID();
    var idempotent =
        new ResourceBlock(
            SCHOOL,
            null,
            room.id(),
            idempotentDay.toString(),
            "14:00",
            "15:00",
            "重复预订",
            idempotentRequest,
            null,
            null);
    var first = asActor(OPS, () -> scheduling.createBlock(idempotent));
    var second = asActor(OPS, () -> scheduling.createBlock(idempotent));
    assertThat(second.id()).isEqualTo(first.id());
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.resource_block where request_id=?",
                            idempotentRequest)
                        .get(0, Long.class)))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                room.id(),
                                idempotentDay.toString(),
                                "15:00",
                                "16:00",
                                "改时段重放",
                                idempotentRequest,
                                null,
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    var legacy =
        new ResourceBlock(
            SCHOOL, null, room.id(), idempotentDay.toString(), "16:00", "17:00", "旧入口");
    assertThat(asActor(OPS, () -> scheduling.createBlock(legacy)).id())
        .isEqualTo(asActor(OPS, () -> scheduling.createBlock(legacy)).id());
  }

  @Test
  void roomBlockImpactTokenBindsPreviewedReasonBeforeFirstWrite() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("预订原因绑定校区");
    var room = roomNamed(campus, "预订原因绑定教室", "REASON-" + UUID.randomUUID());
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(86);
    asActor(OPS, () -> createLessonForRoom(newClass(), day, "09:00", "10:00", room.id()));
    var requestId = UUID.randomUUID();
    var preview =
        asActor(
            OPS,
            () ->
                scheduling.previewBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        room.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "教室维修",
                        requestId,
                        null,
                        null)));
    assertThat(preview.affectedLessonCount()).isEqualTo(1);
    assertThat(preview.impactToken()).isNotBlank();

    // 令牌绑定预览时的原因：按时段和令牌复用但改填另一原因、另起请求号，必须视为影响已变化。
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                room.id(),
                                day.toString(),
                                "09:00",
                                "10:00",
                                "教室调整",
                                UUID.randomUUID(),
                                preview.impactToken(),
                                true))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("ROOM_BLOCK_IMPACT_CHANGED");
    assertThat(asActor(OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), true)))
        .filteredOn(block -> room.id().equals(block.roomId()))
        .isEmpty();

    // 被拒绝的尝试不能污染数据；预览时的原原因与令牌随后仍可完成登记。
    var created =
        asActor(
            OPS,
            () ->
                scheduling.createBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        room.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "教室维修",
                        requestId,
                        preview.impactToken(),
                        true)));
    assertThat(created.reason()).isEqualTo("教室维修");
    assertThat(asActor(OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), false)))
        .filteredOn(block -> room.id().equals(block.roomId()))
        .extracting(ResourceBlockView::id)
        .containsExactly(created.id());
  }

  @Test
  void softRoomUnavailableIsPersistedAcrossMainSchedulingWriteEntries() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("软冲突写入口校区");
    var room = roomNamed(campus, "软冲突写入口教室", "SOFT-" + UUID.randomUUID());
    var today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    var initial = asActor(OPS, () -> scheduling.policyOf(SCHOOL));
    try {
      asActor(
          OPS,
          () ->
              scheduling.savePolicy(
                  SCHOOL,
                  new SchedulePolicy(
                      initial.blockTeacherUnavailable(),
                      false,
                      initial.minGapMinutes(),
                      initial.version(),
                      initial.minutesPerHour(),
                      initial.requireCampusDistance())));
      var manualDay = today.plusDays(90);
      createSimpleBlock(room.id(), manualDay, "09:00", "10:00");
      var manual =
          asActor(
              OPS, () -> createLessonForRoom(newClass(), manualDay, "09:00", "10:00", room.id()));
      assertThat(manual.clashFlags()).contains("ROOM_UNAVAILABLE");

      var batchDay = today.plusDays(91);
      createSimpleBlock(room.id(), batchDay, "09:00", "10:00");
      var batchClass = newClass();
      var batch =
          asActor(
              OPS,
              () ->
                  teaching.createLessons(
                      new BatchLessons(
                          UUID.randomUUID(),
                          batchClass,
                          batchDay.toString(),
                          batchDay.toString(),
                          List.of(batchDay.getDayOfWeek().getValue()),
                          "09:00",
                          "10:00",
                          null,
                          null,
                          room.id(),
                          "批量软冲突",
                          false)));
      assertThat(batch.created()).isEqualTo(1);
      assertThat(asActor(OPS, () -> teachingQueries.lessons(batchClass)).getFirst().clashFlags())
          .contains("ROOM_UNAVAILABLE");

      var autoDay = today.plusDays(92);
      createSimpleBlock(room.id(), autoDay, "09:00", "10:00");
      var autoClass = newClass();
      var autoPreview =
          asActor(OPS, () -> scheduling.preview(autoClass, fixedRoomRule(autoDay, room.id())));
      assertThat(autoPreview.slots())
          .singleElement()
          .satisfies(
              slot -> {
                assertThat(slot.available()).isTrue();
                assertThat(slot.severity()).isEqualTo("WARN");
                assertThat(slot.reason()).isEqualTo("ROOM_UNAVAILABLE");
              });
      assertThat(
              asActor(OPS, () -> scheduling.confirm(autoClass, fixedRoomRule(autoDay, room.id())))
                  .created())
          .isEqualTo(1);
      assertThat(asActor(OPS, () -> teachingQueries.lessons(autoClass)).getFirst().clashFlags())
          .contains("ROOM_UNAVAILABLE");

      var rescheduleDay = today.plusDays(93);
      createSimpleBlock(room.id(), rescheduleDay, "09:00", "10:00");
      var rescheduleClass = newClass();
      var original =
          asActor(
              OPS,
              () ->
                  createLessonForRoom(
                      rescheduleClass, rescheduleDay.plusDays(1), "11:00", "12:00", room.id()));
      var published =
          asActor(
              OPS,
              () -> teaching.publishLesson(original.id(), new LessonVersion(original.version())));
      var rescheduled =
          asActor(
              OPS,
              () ->
                  teaching.rescheduleLesson(
                      published.id(),
                      new RescheduleLesson(
                          UUID.randomUUID(),
                          published.version(),
                          rescheduleDay.toString(),
                          "09:00",
                          "10:00",
                          "测试软冲突")));
      assertThat(rescheduled.clashFlags()).contains("ROOM_UNAVAILABLE");

      var shiftDay = today.plusDays(94);
      createSimpleBlock(room.id(), shiftDay, "09:00", "10:00");
      var shiftClass = newClass();
      asActor(OPS, () -> createLessonForRoom(shiftClass, shiftDay, "08:00", "09:00", room.id()));
      var shifted =
          asActor(
              OPS,
              () ->
                  teaching.shiftLessons(
                      shiftClass,
                      new ShiftLessons(
                          UUID.randomUUID(), shiftDay.toString(), shiftDay.toString(), 60)));
      assertThat(shifted.done()).isEqualTo(1);
      assertThat(asActor(OPS, () -> teachingQueries.lessons(shiftClass)).getFirst().clashFlags())
          .contains("ROOM_UNAVAILABLE");

      var swapBlockDay = today.plusDays(95);
      var swapOtherDay = today.plusDays(96);
      createSimpleBlock(room.id(), swapBlockDay, "09:00", "10:00");
      var swapClass = newClass();
      var swapFirst =
          asActor(
              OPS, () -> createLessonForRoom(swapClass, swapBlockDay, "09:00", "10:00", room.id()));
      var swapSecond =
          asActor(
              OPS, () -> createLessonForRoom(swapClass, swapOtherDay, "11:00", "12:00", room.id()));
      var swapFirstPublished =
          asActor(
              OPS,
              () -> teaching.publishLesson(swapFirst.id(), new LessonVersion(swapFirst.version())));
      var swapSecondPublished =
          asActor(
              OPS,
              () ->
                  teaching.publishLesson(swapSecond.id(), new LessonVersion(swapSecond.version())));
      asActor(
          OPS,
          () ->
              teaching.swapLessons(
                  swapFirstPublished.id(),
                  new SwapLessons(
                      UUID.randomUUID(),
                      swapSecondPublished.id(),
                      swapFirstPublished.version(),
                      swapSecondPublished.version(),
                      "测试换课软冲突")));
      assertThat(
              asActor(
                      OPS,
                      () ->
                          tx.execute(
                              TENANT,
                              () ->
                                  sql.fetchOne(
                                          "select clash_flags from teaching.lesson where id=?",
                                          swapSecondPublished.id())
                                      .get("clash_flags", String.class)))
                  .toString())
          .contains("ROOM_UNAVAILABLE");

      var publishDay = today.plusDays(97);
      createSimpleBlock(room.id(), publishDay, "09:00", "10:00");
      var publishClass = newClass();
      var draftId = UUID.randomUUID();
      update(
          "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,hours,status,room_id,curriculum_id)"
              + " values (?,?,?,?,?,?,1.00,'DRAFT',?,(select curriculum_id from teaching.class where id=?))",
          draftId,
          TENANT,
          publishClass,
          java.sql.Date.valueOf(publishDay),
          java.sql.Time.valueOf(java.time.LocalTime.of(9, 0)),
          java.sql.Time.valueOf(java.time.LocalTime.of(10, 0)),
          room.id(),
          publishClass);
      var publishDraft = asActor(OPS, () -> teachingQueries.lessons(publishClass)).getFirst();
      var publishedWithFlag =
          asActor(
              OPS,
              () ->
                  teaching.publishLesson(
                      publishDraft.id(), new LessonVersion(publishDraft.version())));
      assertThat(publishedWithFlag.clashFlags()).contains("ROOM_UNAVAILABLE");

      var chainDay = today.plusDays(98);
      createSimpleBlock(room.id(), chainDay, "09:00", "10:00");
      var chainClass = newClass();
      var chainLesson =
          asActor(
              OPS,
              () ->
                  createLessonForRoom(
                      chainClass, chainDay.plusDays(1), "11:00", "12:00", room.id()));
      var chainPublished =
          asActor(
              OPS,
              () ->
                  teaching.publishLesson(
                      chainLesson.id(), new LessonVersion(chainLesson.version())));
      asActor(
          OPS,
          () ->
              teaching.executeSwapScheme(
                  chainPublished.id(),
                  new ExecuteSwapScheme(
                      UUID.randomUUID(),
                      "测试链式调课软冲突",
                      List.of(
                          new SwapSchemePlan.Move(
                              chainPublished.id(),
                              "链式班",
                              null,
                              chainPublished.lessonDate(),
                              chainPublished.startsAt(),
                              chainPublished.endsAt(),
                              chainDay.toString(),
                              "09:00",
                              "10:00")))));
      assertThat(asActor(OPS, () -> teachingQueries.lessons(chainClass)).getFirst().clashFlags())
          .contains("ROOM_UNAVAILABLE");

      update("update organization.room set active=false where id=?", room.id());
      assertThatThrownBy(
              () ->
                  asActor(
                      OPS,
                      () ->
                          createLessonForRoom(
                              newClass(), today.plusDays(98), "09:00", "10:00", room.id())))
          .isInstanceOf(TeachingConflict.class)
          .hasMessage("RESOURCE_INACTIVE");
    } finally {
      update(
          "update organization.room set active=true,effective_from=null,effective_to=null where id=?",
          room.id());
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

  @Test
  void revokedTeacherAndRoomBlocksNoLongerOccupySchedulingOrCandidates() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("撤销预约校区");
    var room = roomNamed(campus, "撤销预约教室", "REVOKE-" + UUID.randomUUID());
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(87);
    var teacherId = UUID.randomUUID();
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name,qualification)"
            + " values (?,?,?,?,?)",
        teacherId,
        TENANT,
        SCHOOL,
        "撤销预约教师",
        "英语");
    var initial = asActor(OPS, () -> scheduling.policyOf(SCHOOL));
    try {
      asActor(
          OPS,
          () ->
              scheduling.savePolicy(
                  SCHOOL,
                  new SchedulePolicy(
                      true,
                      true,
                      initial.minGapMinutes(),
                      initial.version(),
                      initial.minutesPerHour(),
                      false)));
      var teacherBlock =
          asActor(
              OPS,
              () ->
                  scheduling.createBlock(
                      new ResourceBlock(
                          SCHOOL, teacherId, null, day.toString(), "09:00", "10:00", "教师值班")));
      var roomBlock =
          asActor(
              OPS,
              () ->
                  scheduling.createBlock(
                      new ResourceBlock(
                          SCHOOL, null, room.id(), day.toString(), "09:00", "10:00", "教室维修")));
      var candidateClass = newClass();
      // 未撤销前仍按既有策略占用：候选列表分别提示教师和教室不可用。
      assertThat(
              asActor(
                  OPS,
                  () ->
                      teachingQueries.teacherOptions(
                          candidateClass, day.toString(), "09:00", "10:00", null)))
          .filteredOn(option -> option.id().equals(teacherId))
          .singleElement()
          .satisfies(option -> assertThat(option.available()).isFalse());
      assertThat(
              asActor(
                  OPS,
                  () ->
                      teachingQueries.roomOptions(
                          candidateClass, day.toString(), "09:00", "10:00")))
          .filteredOn(option -> option.id().equals(room.id()))
          .singleElement()
          .satisfies(option -> assertThat(option.available()).isFalse());

      asActor(OPS, () -> scheduling.deleteBlock(teacherBlock.id()));
      asActor(OPS, () -> scheduling.deleteBlock(roomBlock.id()));

      // 软撤销后候选、自动排课、手动写入和冲突列表都不再把这些历史行当占用。
      assertThat(
              asActor(
                  OPS,
                  () ->
                      teachingQueries.teacherOptions(
                          candidateClass, day.toString(), "09:00", "10:00", null)))
          .filteredOn(option -> option.id().equals(teacherId))
          .singleElement()
          .satisfies(
              option -> {
                assertThat(option.available()).isTrue();
                assertThat(option.reason()).isEmpty();
              });
      assertThat(
              asActor(
                  OPS,
                  () ->
                      teachingQueries.roomOptions(
                          candidateClass, day.toString(), "09:00", "10:00")))
          .filteredOn(option -> option.id().equals(room.id()))
          .singleElement()
          .satisfies(
              option -> {
                assertThat(option.available()).isTrue();
                assertThat(option.reason()).isEmpty();
              });

      var autoClass = newClass();
      var autoRule =
          new ScheduleRule(
              day.toString(),
              day.toString(),
              List.of(day.getDayOfWeek().getValue()),
              "09:00",
              "10:00",
              "1.00",
              null,
              null,
              null,
              teacherId,
              room.id());
      var auto = asActor(OPS, () -> scheduling.preview(autoClass, autoRule));
      assertThat(auto.available()).isEqualTo(1);
      assertThat(auto.slots())
          .singleElement()
          .satisfies(
              slot -> {
                assertThat(slot.available()).isTrue();
                assertThat(slot.reason() == null ? "" : slot.reason())
                    .doesNotContain("TEACHER_UNAVAILABLE", "ROOM_UNAVAILABLE");
              });

      var manualClass = newClass();
      var manual =
          asActor(
              OPS,
              () ->
                  teaching.createLesson(
                      new CreateLesson(
                          UUID.randomUUID(),
                          manualClass,
                          day.toString(),
                          "09:00",
                          "10:00",
                          null,
                          null,
                          "撤销后正常排课",
                          "1.00",
                          teacherId,
                          room.id())));
      assertThat(manual.clashFlags() == null ? "" : manual.clashFlags())
          .doesNotContain("TEACHER_UNAVAILABLE", "ROOM_UNAVAILABLE");
      assertThat(asActor(OPS, () -> teachingQueries.lessonConflicts(manual.id())))
          .extracting(LessonConflict::type)
          .doesNotContain("TEACHER_UNAVAILABLE", "ROOM_UNAVAILABLE");
      assertThat(
              asActor(
                  OPS,
                  () ->
                      teachingQueries.schoolConflicts(
                          SCHOOL, day.toString(), day.toString(), null, null, null, null, null)))
          .extracting(SchoolConflict::type)
          .doesNotContain("TEACHER_UNAVAILABLE", "ROOM_UNAVAILABLE");

      // 手动课次只用于证明撤销后的时段可写；先按正常草稿删除入口移除，避免与自动确认争用同一时段。
      asActor(
          OPS,
          () -> {
            teaching.deleteLesson(manual.id(), manual.version());
            return null;
          });
      var autoConfirmed = asActor(OPS, () -> scheduling.confirm(autoClass, autoRule));
      assertThat(autoConfirmed.created()).isEqualTo(1);
      assertThat(autoConfirmed.skipped()).isZero();
      var confirmedLessons =
          asActor(
                  OPS,
                  () ->
                      teachingQueries.dailyResourceSchedule(
                          SCHOOL, day.toString(), 0, 10, autoClass))
              .lessons();
      assertThat(confirmedLessons)
          .singleElement()
          .satisfies(
              slot -> {
                assertThat(slot.lessonId()).isNotNull();
                assertThat(slot.clashFlags() == null ? "" : slot.clashFlags())
                    .doesNotContain("TEACHER_UNAVAILABLE", "ROOM_UNAVAILABLE");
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

  @Test
  void draftLessonWithOpenOrResolvedAdjustmentCannotBeDeleted() throws Exception {
    grantRoomPermissions();
    var campus = newCampus("删除保护校区");
    var room = roomNamed(campus, "删除保护教室", "DELETE-" + UUID.randomUUID());
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(78);
    var lesson =
        asActor(OPS, () -> createLessonForRoom(newClass(), day, "09:00", "10:00", room.id()));
    var preview =
        asActor(
            OPS,
            () ->
                scheduling.previewBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        room.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "删除保护",
                        UUID.randomUUID(),
                        null,
                        null)));
    assertThat(preview.impactToken()).isNotBlank();
    asActor(
        OPS,
        () ->
            scheduling.createBlock(
                new ResourceBlock(
                    SCHOOL,
                    null,
                    room.id(),
                    day.toString(),
                    "09:00",
                    "10:00",
                    "删除保护",
                    UUID.randomUUID(),
                    preview.impactToken(),
                    true)));
    var adjustment =
        asActor(OPS, () -> adjustments.adjustments(SCHOOL, "OPEN", room.id(), lesson.id(), 0, 20))
            .items()
            .getFirst();

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> {
                      teaching.deleteLesson(lesson.id(), lesson.version());
                      return null;
                    }))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("LESSON_HAS_ADJUSTMENT_HISTORY");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne("select count(*) from teaching.lesson where id=?", lesson.id())
                        .get(0, Long.class)))
        .isEqualTo(1);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.lesson_adjustment"
                                + " where lesson_id=? and status='OPEN'",
                            lesson.id())
                        .get(0, Long.class)))
        .isEqualTo(1);

    var resolved =
        asActor(
            OPS,
            () ->
                adjustments.resolve(
                    adjustment.id(),
                    new RoomAdjustmentOperations.ResolveAdjustment(adjustment.version(), "已处理")));
    assertThat(resolved.status()).isEqualTo("RESOLVED");

    // RESOLVED 同样是历史事实，仍要阻止删除，不能只保护 OPEN。
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> {
                      teaching.deleteLesson(lesson.id(), lesson.version());
                      return null;
                    }))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("LESSON_HAS_ADJUSTMENT_HISTORY");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.lesson_adjustment"
                                + " where lesson_id=? and status='RESOLVED'",
                            lesson.id())
                        .get(0, Long.class)))
        .isEqualTo(1);

    var plain =
        asActor(
            OPS,
            () -> createLessonForRoom(newClass(), day.plusDays(1), "11:00", "12:00", room.id()));
    asActor(
        OPS,
        () -> {
          teaching.deleteLesson(plain.id(), plain.version());
          return null;
        });
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne("select count(*) from teaching.lesson where id=?", plain.id())
                        .get(0, Long.class)))
        .isZero();
  }

  @Test
  void maintainOnlyPreviewRedactsLessonExistenceAndStillRequiresTokenOnEmptyAndHit()
      throws Exception {
    grantRoomPermissions();
    var campus = newCampus("脱敏预览校区");
    var emptyRoom = roomNamed(campus, "空集教室", "HIDE-EMPTY-" + UUID.randomUUID());
    var hitRoom = roomNamed(campus, "命中教室", "HIDE-HIT-" + UUID.randomUUID());
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(79);
    var hitClass = newClass();
    var lesson =
        asActor(OPS, () -> createLessonForRoom(hitClass, day, "09:00", "10:00", hitRoom.id()));

    var emptyPreview =
        asActor(
            MAINTAINER,
            () ->
                scheduling.previewBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        emptyRoom.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "空集写入",
                        UUID.randomUUID(),
                        null,
                        null)));
    var hitPreview =
        asActor(
            MAINTAINER,
            () ->
                scheduling.previewBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        hitRoom.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "命中写入",
                        UUID.randomUUID(),
                        null,
                        null)));
    assertThat(emptyPreview.affectedLessonCount()).isNull();
    assertThat(emptyPreview.truncated()).isFalse();
    assertThat(emptyPreview.lessons()).isEmpty();
    assertThat(emptyPreview.detailsVisible()).isFalse();
    assertThat(emptyPreview.impactToken()).isNotBlank();
    assertThat(hitPreview.affectedLessonCount()).isNull();
    assertThat(hitPreview.truncated()).isFalse();
    assertThat(hitPreview.lessons()).isEmpty();
    assertThat(hitPreview.detailsVisible()).isFalse();
    assertThat(hitPreview.impactToken()).isNotBlank();
    assertThat(emptyPreview.impactToken()).isNotEqualTo(hitPreview.impactToken());

    // 重算后影响变化时，旧令牌必须返回统一的过期码，而不是继续写入。
    var staleRoom = roomNamed(campus, "过期令牌教室", "HIDE-STALE-" + UUID.randomUUID());
    var stalePreview =
        asActor(
            MAINTAINER,
            () ->
                scheduling.previewBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        staleRoom.id(),
                        day.toString(),
                        "11:00",
                        "12:00",
                        "过期令牌",
                        UUID.randomUUID(),
                        null,
                        null)));
    asActor(OPS, () -> createLessonForRoom(newClass(), day, "11:00", "12:00", staleRoom.id()));
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                staleRoom.id(),
                                day.toString(),
                                "11:00",
                                "12:00",
                                "过期令牌",
                                UUID.randomUUID(),
                                stalePreview.impactToken(),
                                true))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("ROOM_BLOCK_IMPACT_CHANGED");

    // 空集和命中缺少令牌/确认时必须返回同一个通用冲突码，不能从错误码推断是否存在课程。
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                emptyRoom.id(),
                                day.toString(),
                                "09:00",
                                "10:00",
                                "空集写入",
                                UUID.randomUUID(),
                                null,
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("ROOM_BLOCK_IMPACT_REQUIRED");
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                hitRoom.id(),
                                day.toString(),
                                "09:00",
                                "10:00",
                                "命中写入",
                                UUID.randomUUID(),
                                null,
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("ROOM_BLOCK_IMPACT_REQUIRED");
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                emptyRoom.id(),
                                day.toString(),
                                "09:00",
                                "10:00",
                                "空集写入",
                                UUID.randomUUID(),
                                emptyPreview.impactToken(),
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("ROOM_BLOCK_IMPACT_REQUIRED");
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        scheduling.createBlock(
                            new ResourceBlock(
                                SCHOOL,
                                null,
                                hitRoom.id(),
                                day.toString(),
                                "09:00",
                                "10:00",
                                "命中写入",
                                UUID.randomUUID(),
                                hitPreview.impactToken(),
                                null))))
        .isInstanceOf(ScheduleConflict.class)
        .hasMessage("ROOM_BLOCK_IMPACT_REQUIRED");

    var emptyCreated =
        asActor(
            MAINTAINER,
            () ->
                scheduling.createBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        emptyRoom.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "空集写入",
                        UUID.randomUUID(),
                        emptyPreview.impactToken(),
                        true)));
    var hitCreated =
        asActor(
            MAINTAINER,
            () ->
                scheduling.createBlock(
                    new ResourceBlock(
                        SCHOOL,
                        null,
                        hitRoom.id(),
                        day.toString(),
                        "09:00",
                        "10:00",
                        "命中写入",
                        UUID.randomUUID(),
                        hitPreview.impactToken(),
                        true)));
    assertThat(emptyCreated.id()).isNotNull();
    assertThat(hitCreated.id()).isNotNull();
    assertThat(asActor(OPS, () -> scheduling.blocks(SCHOOL, day.toString(), day.toString(), false)))
        .extracting(ResourceBlockView::id)
        .contains(emptyCreated.id(), hitCreated.id());
    assertThat(
            asActor(
                    OPS,
                    () -> adjustments.adjustments(SCHOOL, "OPEN", hitRoom.id(), lesson.id(), 0, 20))
                .items())
        .singleElement();
  }

  private UUID newCampus(String name) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS',?)",
        id,
        TENANT,
        SCHOOL,
        name);
    return id;
  }

  private ResourceBlockView createSimpleBlock(
      UUID roomId, LocalDate day, String startsAt, String endsAt) {
    return asActor(
        OPS,
        () ->
            scheduling.createBlock(
                new ResourceBlock(
                    SCHOOL,
                    null,
                    roomId,
                    day.toString(),
                    startsAt,
                    endsAt,
                    "测试预订",
                    UUID.randomUUID(),
                    null,
                    null)));
  }

  private LessonView createLessonForRoom(
      UUID classId, LocalDate date, String start, String end, UUID roomId) {
    return teaching.createLesson(
        new CreateLesson(
            UUID.randomUUID(),
            classId,
            date.toString(),
            start,
            end,
            null,
            null,
            null,
            "1.00",
            null,
            roomId));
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

  /** 自动排课固定教室实体入口：只给教室 ID，名称由服务端按实体读取。 */
  private static ScheduleRule fixedRoomRule(LocalDate day, UUID roomId) {
    return new ScheduleRule(
        day.toString(),
        day.toString(),
        List.of(day.getDayOfWeek().getValue()),
        "09:00",
        "10:00",
        "1.00",
        null,
        null,
        null,
        null,
        roomId);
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

  static void grantRoomPermissions() throws Exception {
    for (var action : new String[] {"ROOM_READ", "ROOM_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW') on conflict do nothing",
          TENANT,
          OPS,
          SCHOOL,
          action);
  }

  private record LegacyRoom(UUID id, long version) {}

  /** 直接造一条旧空容量教室，模拟历史记录未经新录入校验。 */
  private LegacyRoom legacyRoom(UUID campus, String name, String code) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into organization.room(id,tenant_id,school_id,name,campus_id,code)"
            + " values (?,?,?,?,?,?)",
        id,
        TENANT,
        SCHOOL,
        name,
        campus,
        code);
    return new LegacyRoom(id, 0L);
  }

  private ResourceManagement.ResourceView roomNamed(UUID campus, String name, String code) {
    return asActor(
        OPS,
        () ->
            resources.create(
                ResourceManagement.Kind.ROOM,
                new ResourceManagement.CreateResource(
                    UUID.randomUUID(), SCHOOL, name, campus, null, null, 30, code, null, null)));
  }

  private UUID classWithTwoMembers() {
    var classId = newClass();
    var first = activeEnrollment();
    var second = activeEnrollment();
    asActor(
        OPS,
        () -> {
          teaching.addMember(classId, new AddClassMember(first));
          teaching.addMember(classId, new AddClassMember(second));
          return null;
        });
    return classId;
  }

  private void insertLessons(
      UUID classId,
      UUID roomId,
      int count,
      java.time.LocalDate firstDate,
      java.time.LocalTime startsAt,
      java.time.LocalTime endsAt,
      List<UUID> ids)
      throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,"
                    + "hours,status,room_id,curriculum_id)"
                    + " values (?,?,?,?,?,?,1.00,'DRAFT',?,"
                    + "(select curriculum_id from teaching.class where id=?))")) {
      for (int index = 0; index < count; index++) {
        var id = UUID.randomUUID();
        ids.add(id);
        statement.setObject(1, id);
        statement.setObject(2, TENANT);
        statement.setObject(3, classId);
        statement.setObject(4, java.sql.Date.valueOf(firstDate.plusDays(index)));
        statement.setObject(5, java.sql.Time.valueOf(startsAt));
        statement.setObject(6, java.sql.Time.valueOf(endsAt));
        statement.setObject(7, roomId);
        statement.setObject(8, classId);
        statement.addBatch();
      }
      statement.executeBatch();
    }
  }

  private UUID insertLesson(
      UUID classId,
      UUID roomId,
      LocalDate date,
      java.time.LocalTime startsAt,
      java.time.LocalTime endsAt)
      throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,"
            + "hours,status,room_id,curriculum_id)"
            + " values (?,?,?,?,?,?,1.00,'DRAFT',?,"
            + "(select curriculum_id from teaching.class where id=?))",
        id,
        TENANT,
        classId,
        java.sql.Date.valueOf(date),
        java.sql.Time.valueOf(startsAt),
        java.sql.Time.valueOf(endsAt),
        roomId,
        classId);
    return id;
  }

  @Test
  void roomCapacityReductionRequiresPreviewRecheckAndBlocksKnownOverCapacityEntries()
      throws Exception {
    grantRoomPermissions();
    var campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','容量预览校区')",
        campus,
        TENANT,
        SCHOOL);
    var room =
        asActor(
            OPS,
            () ->
                resources.create(
                    org.teraschool.organization.api.ResourceManagement.Kind.ROOM,
                    new org.teraschool.organization.api.ResourceManagement.CreateResource(
                        UUID.randomUUID(),
                        SCHOOL,
                        "容量预览教室",
                        campus,
                        null,
                        null,
                        2,
                        "C-01",
                        null,
                        null)));
    var classId = newClass();
    var firstEnrollment = activeEnrollment();
    var secondEnrollment = activeEnrollment();
    asActor(
        OPS,
        () -> {
          teaching.addMember(classId, new AddClassMember(firstEnrollment));
          teaching.addMember(classId, new AddClassMember(secondEnrollment));
          return null;
        });
    var day = LocalDate.now().plusDays(20);
    var first = asActor(OPS, () -> createLessonForRoom(classId, day, "09:00", "10:00", room.id()));
    var second = asActor(OPS, () -> createLessonForRoom(classId, day, "11:00", "12:00", room.id()));
    var published =
        asActor(
            OPS, () -> teaching.publishLesson(second.id(), new LessonVersion(second.version())));
    var preview =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new org.teraschool.organization.api.RoomAdministration
                        .RoomCapacityPreviewRequest(SCHOOL, List.of(room.id()), null, 1)));
    assertThat(preview.items())
        .singleElement()
        .satisfies(
            impact -> {
              assertThat(impact.currentCapacity()).isEqualTo(2);
              assertThat(impact.targetCapacity()).isEqualTo(1);
              assertThat(impact.affectedLessonCount()).isEqualTo(2);
              assertThat(impact.detailsVisible()).isTrue();
              assertThat(impact.lessons())
                  .hasSize(2)
                  .allSatisfy(lesson -> assertThat(lesson.memberCount()).isEqualTo(2));
              assertThat(impact.impactToken()).isNotBlank();
            });
    var token = preview.items().getFirst().impactToken();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        resources.update(
                            org.teraschool.organization.api.ResourceManagement.Kind.ROOM,
                            room.id(),
                            new org.teraschool.organization.api.ResourceManagement.UpdateResource(
                                room.version(),
                                room.name(),
                                campus,
                                null,
                                null,
                                1,
                                true,
                                "C-01",
                                null,
                                null,
                                null))))
        .isInstanceOf(org.teraschool.organization.api.OrganizationConflict.class)
        .hasMessage("CAPACITY_IMPACT_REQUIRED");

    var third = asActor(OPS, () -> createLessonForRoom(classId, day, "13:00", "14:00", room.id()));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        resources.update(
                            org.teraschool.organization.api.ResourceManagement.Kind.ROOM,
                            room.id(),
                            new org.teraschool.organization.api.ResourceManagement.UpdateResource(
                                room.version(),
                                room.name(),
                                campus,
                                null,
                                null,
                                1,
                                true,
                                "C-01",
                                null,
                                null,
                                token))))
        .isInstanceOf(org.teraschool.organization.api.OrganizationConflict.class)
        .hasMessage("CAPACITY_IMPACT_CHANGED");
    var rePreview =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new org.teraschool.organization.api.RoomAdministration
                        .RoomCapacityPreviewRequest(SCHOOL, List.of(room.id()), null, 1)));
    assertThat(rePreview.items())
        .singleElement()
        .satisfies(
            impact -> {
              assertThat(impact.affectedLessonCount()).isEqualTo(3);
              assertThat(impact.impactToken()).isNotEqualTo(token);
            });
    var reduced =
        asActor(
            OPS,
            () ->
                resources.update(
                    org.teraschool.organization.api.ResourceManagement.Kind.ROOM,
                    room.id(),
                    new org.teraschool.organization.api.ResourceManagement.UpdateResource(
                        room.version(),
                        room.name(),
                        campus,
                        null,
                        null,
                        1,
                        true,
                        "C-01",
                        null,
                        null,
                        rePreview.items().getFirst().impactToken())));
    assertThat(reduced.capacity()).isEqualTo(1);

    assertThatThrownBy(
            () ->
                asActor(OPS, () -> createLessonForRoom(classId, day, "15:00", "16:00", room.id())))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_SEAT_NOT_ENOUGH");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> teaching.publishLesson(first.id(), new LessonVersion(first.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_SEAT_NOT_ENOUGH");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.rescheduleLesson(
                            published.id(),
                            new RescheduleLesson(
                                UUID.randomUUID(),
                                published.version(),
                                day.plusDays(1).toString(),
                                "09:00",
                                "10:00",
                                "容量复核"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_SEAT_NOT_ENOUGH");
    var unassigned =
        asActor(OPS, () -> createLessonFor(classId, day.plusDays(1), "11:00", "12:00"));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.assignLessonResources(
                            unassigned.id(),
                            new AssignLessonResources(
                                UUID.randomUUID(),
                                unassigned.version(),
                                null,
                                room.id(),
                                CURRICULUM))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_SEAT_NOT_ENOUGH");
    assertThat(third.id()).isNotNull();
  }

  @Test
  void unmaintainedRoomFirstCapacityUsesSamePreviewPathForSingleAndBatch() throws Exception {
    grantRoomPermissions();
    var campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','旧空容量校区')",
        campus,
        TENANT,
        SCHOOL);
    var single = legacyRoom(campus, "旧空容量单项", "NULL-SINGLE");
    var batch = legacyRoom(campus, "旧空容量批量", "NULL-BATCH");
    var classId = classWithTwoMembers();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(40);
    asActor(OPS, () -> createLessonForRoom(classId, day, "09:00", "10:00", single.id()));
    asActor(OPS, () -> createLessonForRoom(classId, day.plusDays(1), "09:00", "10:00", batch.id()));

    var preview =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new RoomAdministration.RoomCapacityPreviewRequest(
                        SCHOOL, List.of(single.id()), null, 1)));
    assertThat(preview.items())
        .singleElement()
        .satisfies(
            impact -> {
              assertThat(impact.currentCapacity()).isNull();
              assertThat(impact.targetCapacity()).isEqualTo(1);
              assertThat(impact.affectedLessonCount()).isEqualTo(1);
              assertThat(impact.impactToken()).isNotBlank();
            });
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        resources.update(
                            ResourceManagement.Kind.ROOM,
                            single.id(),
                            new ResourceManagement.UpdateResource(
                                single.version(),
                                "旧空容量单项",
                                campus,
                                null,
                                null,
                                1,
                                true,
                                "NULL-SINGLE",
                                null,
                                null,
                                null))))
        .isInstanceOf(org.teraschool.organization.api.OrganizationConflict.class)
        .hasMessage("CAPACITY_IMPACT_REQUIRED");
    var updated =
        asActor(
            OPS,
            () ->
                resources.update(
                    ResourceManagement.Kind.ROOM,
                    single.id(),
                    new ResourceManagement.UpdateResource(
                        single.version(),
                        "旧空容量单项",
                        campus,
                        null,
                        null,
                        1,
                        true,
                        "NULL-SINGLE",
                        null,
                        null,
                        preview.items().getFirst().impactToken())));
    assertThat(updated.capacity()).isEqualTo(1);

    var batchPreview =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new RoomAdministration.RoomCapacityPreviewRequest(
                        SCHOOL, List.of(batch.id()), null, 1)));
    var token = batchPreview.items().getFirst().impactToken();
    assertThat(token).isNotBlank();
    var missingToken =
        asActor(
            OPS,
            () ->
                rooms.batch(
                    new RoomAdministration.RoomBatchRequest(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new RoomAdministration.RoomBatchTarget(
                                batch.id(), batch.version(), null)),
                        null,
                        1)));
    assertThat(missingToken.succeeded()).isZero();
    assertThat(missingToken.items())
        .singleElement()
        .satisfies(item -> assertThat(item.code()).isEqualTo("CAPACITY_IMPACT_REQUIRED"));
    var auditedFailures =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                        "select count(*) from audit.operation_failure"
                            + " where action='ROOM_BATCH' and code='CAPACITY_IMPACT_REQUIRED'"
                            + " and resource_id=?",
                        batch.id())
                    .get(0, Long.class));
    assertThat(auditedFailures).isEqualTo(1);
    // 预览之后、执行之前课次版本变化：旧令牌必须被拒，并进入同一失败审计。
    update("update teaching.lesson set version=version+1 where room_id=?", batch.id());
    var changed =
        asActor(
            OPS,
            () ->
                rooms.batch(
                    new RoomAdministration.RoomBatchRequest(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new RoomAdministration.RoomBatchTarget(
                                batch.id(), batch.version(), token)),
                        null,
                        1)));
    assertThat(changed.failed()).isEqualTo(1);
    assertThat(changed.items())
        .singleElement()
        .satisfies(item -> assertThat(item.code()).isEqualTo("CAPACITY_IMPACT_CHANGED"));
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from audit.operation_failure"
                                + " where action='ROOM_BATCH' and code='CAPACITY_IMPACT_CHANGED'"
                                + " and resource_id=?",
                            batch.id())
                        .get(0, Long.class)))
        .isEqualTo(1);
    var refreshed =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new RoomAdministration.RoomCapacityPreviewRequest(
                        SCHOOL, List.of(batch.id()), null, 1)));
    var retried =
        asActor(
            OPS,
            () ->
                rooms.batch(
                    new RoomAdministration.RoomBatchRequest(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new RoomAdministration.RoomBatchTarget(
                                batch.id(),
                                batch.version(),
                                refreshed.items().getFirst().impactToken())),
                        null,
                        1)));
    assertThat(retried.succeeded()).isEqualTo(1);
    assertThat(retried.items().getFirst().capacity()).isEqualTo(1);
  }

  @Test
  void roomBatchPartialFailureOnlyAuditsFailedItem() throws Exception {
    grantRoomPermissions();
    var campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','部分失败校区')",
        campus,
        TENANT,
        SCHOOL);
    var success = legacyRoom(campus, "部分成功教室", "PART-SUCCESS");
    var failed = legacyRoom(campus, "部分失败教室", "PART-FAIL");
    var classId = classWithTwoMembers();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(41);
    asActor(OPS, () -> createLessonForRoom(classId, day, "09:00", "10:00", success.id()));
    asActor(
        OPS, () -> createLessonForRoom(classId, day.plusDays(1), "09:00", "10:00", failed.id()));
    var preview =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new RoomAdministration.RoomCapacityPreviewRequest(
                        SCHOOL, List.of(success.id(), failed.id()), null, 1)));
    assertThat(preview.items()).hasSize(2);
    var tokens =
        preview.items().stream()
            .collect(
                java.util.stream.Collectors.toMap(
                    RoomCapacityImpact::roomId, RoomCapacityImpact::impactToken));
    var result =
        asActor(
            OPS,
            () ->
                rooms.batch(
                    new RoomAdministration.RoomBatchRequest(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new RoomAdministration.RoomBatchTarget(
                                success.id(), success.version(), tokens.get(success.id())),
                            new RoomAdministration.RoomBatchTarget(
                                failed.id(), 999L, tokens.get(failed.id()))),
                        null,
                        1)));
    assertThat(result.succeeded()).isEqualTo(1);
    assertThat(result.failed()).isEqualTo(1);
    assertThat(result.items())
        .filteredOn(item -> !item.ok())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.roomId()).isEqualTo(failed.id());
              assertThat(item.code()).isEqualTo("VERSION_CONFLICT");
            });
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from audit.operation_failure"
                                + " where action='ROOM_BATCH' and code='VERSION_CONFLICT'"
                                + " and resource_id=?",
                            failed.id())
                        .get(0, Long.class)))
        .isEqualTo(1);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from audit.operation_failure"
                                + " where action='ROOM_BATCH' and resource_id=?",
                            success.id())
                        .get(0, Long.class)))
        .isZero();
  }

  @Test
  void capacityImpactDigestDetectsChangesBeyondPreviewPage() throws Exception {
    grantRoomPermissions();
    var campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','摘要校区')",
        campus,
        TENANT,
        SCHOOL);
    var room =
        asActor(
            OPS,
            () ->
                resources.create(
                    ResourceManagement.Kind.ROOM,
                    new ResourceManagement.CreateResource(
                        UUID.randomUUID(),
                        SCHOOL,
                        "摘要教室",
                        campus,
                        null,
                        null,
                        2,
                        "DIGEST-1",
                        null,
                        null)));
    var classId = classWithTwoMembers();
    var lessonIds = new ArrayList<UUID>();
    insertLessons(
        classId,
        room.id(),
        201,
        LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(1),
        java.time.LocalTime.of(9, 0),
        java.time.LocalTime.of(10, 0),
        lessonIds);
    var first =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new RoomAdministration.RoomCapacityPreviewRequest(
                        SCHOOL, List.of(room.id()), null, 1)));
    assertThat(first.items())
        .singleElement()
        .satisfies(
            impact -> {
              assertThat(impact.affectedLessonCount()).isEqualTo(201);
              assertThat(impact.truncated()).isTrue();
              assertThat(impact.lessons()).hasSize(200);
              assertThat(impact.impactToken()).isNotBlank();
            });
    var firstToken = first.items().getFirst().impactToken();
    // 第 201 条在第 200 条分页之外；总数不变时也必须改变摘要和令牌。
    update("update teaching.lesson set version=version+1 where id=?", lessonIds.get(200));
    var second =
        asActor(
            OPS,
            () ->
                rooms.preview(
                    new RoomAdministration.RoomCapacityPreviewRequest(
                        SCHOOL, List.of(room.id()), null, 1)));
    assertThat(second.items())
        .singleElement()
        .satisfies(
            impact -> {
              assertThat(impact.affectedLessonCount()).isEqualTo(201);
              assertThat(impact.lessons()).hasSize(200);
              assertThat(impact.impactToken()).isNotEqualTo(firstToken);
            });
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        resources.update(
                            ResourceManagement.Kind.ROOM,
                            room.id(),
                            new ResourceManagement.UpdateResource(
                                room.version(),
                                "摘要教室",
                                campus,
                                null,
                                null,
                                1,
                                true,
                                "DIGEST-1",
                                null,
                                null,
                                firstToken))))
        .isInstanceOf(org.teraschool.organization.api.OrganizationConflict.class)
        .hasMessage("CAPACITY_IMPACT_CHANGED");
    var updated =
        asActor(
            OPS,
            () ->
                resources.update(
                    ResourceManagement.Kind.ROOM,
                    room.id(),
                    new ResourceManagement.UpdateResource(
                        room.version(),
                        "摘要教室",
                        campus,
                        null,
                        null,
                        1,
                        true,
                        "DIGEST-1",
                        null,
                        null,
                        second.items().getFirst().impactToken())));
    assertThat(updated.capacity()).isEqualTo(1);
  }

  @Test
  void roomCapacityPreviewHidesCountWhenTeachingReadIsRevoked() throws Exception {
    grantRoomPermissions();
    var campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','撤权预览校区')",
        campus,
        TENANT,
        SCHOOL);
    var room = legacyRoom(campus, "撤权预览教室", "REVOKE-1");
    var classId = classWithTwoMembers();
    asActor(
        OPS,
        () ->
            createLessonForRoom(
                classId,
                LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(42),
                "09:00",
                "10:00",
                room.id()));
    update(
        "delete from identity.account_permission"
            + " where tenant_id=? and account_id=? and school_id=? and action='TEACHING_READ'"
            + " and effect='ALLOW'",
        TENANT,
        OPS,
        SCHOOL);
    try {
      var preview =
          asActor(
              OPS,
              () ->
                  rooms.preview(
                      new RoomAdministration.RoomCapacityPreviewRequest(
                          SCHOOL, List.of(room.id()), null, 1)));
      assertThat(preview.items())
          .singleElement()
          .satisfies(
              impact -> {
                assertThat(impact.detailsVisible()).isFalse();
                assertThat(impact.affectedLessonCount()).isNull();
                assertThat(impact.truncated()).isFalse();
                assertThat(impact.lessons()).isEmpty();
                assertThat(impact.impactToken()).isNotBlank();
              });
    } finally {
      grantRoomPermissions();
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'TEACHING_READ','ALLOW') on conflict do nothing",
          TENANT,
          OPS,
          SCHOOL);
    }
  }

  @Test
  void roomBatchAccessDeniedIsAuditedWithoutObjectDetails() {
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        rooms.batch(
                            new RoomAdministration.RoomBatchRequest(
                                UUID.randomUUID(),
                                SCHOOL,
                                List.of(
                                    new RoomAdministration.RoomBatchTarget(
                                        UUID.randomUUID(), 0L, null)),
                                null,
                                1))))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from audit.operation_failure"
                                + " where actor_id=? and action='ROOM_BATCH'"
                                + " and code='ACCESS_DENIED' and resource_id is null",
                            READER)
                        .get(0, Long.class)))
        .isEqualTo(1);
  }

  @Test
  void capacityProjectionUsesBusinessClockAndEndBoundaryNotDatabaseSessionZone() throws Exception {
    grantRoomPermissions();
    var campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','业务时区校区')",
        campus,
        TENANT,
        SCHOOL);
    var room =
        asActor(
            OPS,
            () ->
                resources.create(
                    ResourceManagement.Kind.ROOM,
                    new ResourceManagement.CreateResource(
                        UUID.randomUUID(),
                        SCHOOL,
                        "业务时区教室",
                        campus,
                        null,
                        null,
                        2,
                        "TZ-1",
                        null,
                        null)));
    var classId = classWithTwoMembers();
    var day = LocalDate.of(2026, 5, 10);
    var ended =
        insertLesson(
            classId, room.id(), day, java.time.LocalTime.of(9, 0), java.time.LocalTime.of(12, 0));
    var ongoing =
        insertLesson(
            classId, room.id(), day, java.time.LocalTime.of(12, 0), java.time.LocalTime.of(13, 0));
    var tomorrow =
        insertLesson(
            classId,
            room.id(),
            day.plusDays(1),
            java.time.LocalTime.of(9, 0),
            java.time.LocalTime.of(10, 0));
    var result =
        asActor(
            OPS,
            () ->
                tx.execute(
                    TENANT,
                    () -> {
                      // 数据库会话时区与业务时区相反；投影仍只按应用业务时间判断。
                      sql.execute("set local timezone to 'America/Los_Angeles'");
                      return capacityProjection.futureOverCapacity(
                          SCHOOL, room.id(), 1, LocalDateTime.of(2026, 5, 10, 12, 0));
                    }));
    assertThat(result.total()).isEqualTo(2);
    assertThat(result.digest()).isNotBlank();
    assertThat(result.items())
        .extracting(org.teraschool.organization.api.RoomCapacityProjection.FutureLesson::lessonId)
        .containsExactlyInAnyOrder(ongoing, tomorrow)
        .doesNotContain(ended);
  }

  @Test
  void sameNamedRoomsWithDifferentIdsDoNotClashButSameIdAndLegacyNameOnlyStillBlock()
      throws Exception {
    grantRoomPermissions();
    var campusA = UUID.randomUUID();
    var campusB = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'CAMPUS','同名教室甲校区'),(?,?,?,'CAMPUS','同名教室乙校区')",
        campusA,
        TENANT,
        SCHOOL,
        campusB,
        TENANT,
        SCHOOL);
    var firstRoom = roomNamed(campusA, "同名教室", "SAME-NAME-A");
    var secondRoom = roomNamed(campusB, "同名教室", "SAME-NAME-B");
    assertThat(firstRoom.id()).isNotEqualTo(secondRoom.id());
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(70);

    // 手动先排第一间；自动固定实体入口再把同名但不同 ID 的第二间排入同一时段。
    var manualFirst =
        asActor(OPS, () -> createLessonForRoom(newClass(), day, "09:00", "10:00", firstRoom.id()));
    assertThat(manualFirst.roomId()).isEqualTo(firstRoom.id());
    assertThat(manualFirst.roomName()).isEqualTo("同名教室");
    var autoClass = newClass();
    var autoSecond =
        asActor(OPS, () -> scheduling.confirm(autoClass, fixedRoomRule(day, secondRoom.id())));
    assertThat(autoSecond.created()).isEqualTo(1);
    assertThat(asActor(OPS, () -> teachingQueries.lessons(autoClass)))
        .singleElement()
        .satisfies(
            lesson -> {
              assertThat(lesson.roomId()).isEqualTo(secondRoom.id());
              assertThat(lesson.roomName()).isEqualTo("同名教室");
            });

    // 同一实体 ID 仍须阻断：手动重复第一间、自动固定第一间、自动固定第二间、手动重复第二间。
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> createLessonForRoom(newClass(), day, "09:00", "10:00", firstRoom.id())))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_CLASH");
    var sameFirstRoom =
        asActor(OPS, () -> scheduling.preview(newClass(), fixedRoomRule(day, firstRoom.id())));
    assertThat(sameFirstRoom.available()).isZero();
    assertThat(sameFirstRoom.slots())
        .singleElement()
        .satisfies(slot -> assertThat(slot.reason()).isEqualTo("ROOM_CLASH"));
    var sameSecondRoom =
        asActor(OPS, () -> scheduling.preview(newClass(), fixedRoomRule(day, secondRoom.id())));
    assertThat(sameSecondRoom.available()).isZero();
    assertThat(sameSecondRoom.slots())
        .singleElement()
        .satisfies(slot -> assertThat(slot.reason()).isEqualTo("ROOM_CLASH"));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> createLessonForRoom(newClass(), day, "09:00", "10:00", secondRoom.id())))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_CLASH");

    // 批量预览的内存预留也按同一身份边界：同名不同 ID 可分别占位，同 ID 仍冲突。
    var batchDay = day.plusDays(2);
    var batchPreview =
        asActor(
            OPS,
            () ->
                scheduling.previewBatch(
                    new ScheduleBatchRequest(
                        List.of(
                            new ScheduleBatchItem(
                                newClass(), fixedRoomRule(batchDay, firstRoom.id())),
                            new ScheduleBatchItem(
                                newClass(), fixedRoomRule(batchDay, secondRoom.id())),
                            new ScheduleBatchItem(
                                newClass(), fixedRoomRule(batchDay, firstRoom.id()))))));
    assertThat(batchPreview.classes())
        .extracting(SchedulePreview::available)
        .containsExactly(1, 1, 0);
    assertThat(batchPreview.classes().get(2).slots())
        .singleElement()
        .satisfies(slot -> assertThat(slot.reason()).isEqualTo("ROOM_CLASH"));

    // 只有名称、没有教室 ID 的存量课次仍按旧文本口径保守识别，手动和自动都阻断。
    var legacyDay = day.plusDays(1);
    var legacyClass = newClass();
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,"
            + "hours,status,room_name,curriculum_id)"
            + " values (?,?,?,?,?,?,1.00,'DRAFT','同名教室',"
            + "(select curriculum_id from teaching.class where id=?))",
        UUID.randomUUID(),
        TENANT,
        legacyClass,
        java.sql.Date.valueOf(legacyDay),
        java.sql.Time.valueOf(java.time.LocalTime.of(9, 0)),
        java.sql.Time.valueOf(java.time.LocalTime.of(10, 0)),
        legacyClass);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        createLessonForRoom(
                            newClass(), legacyDay, "09:00", "10:00", secondRoom.id())))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_CLASH");
    var legacyAuto =
        asActor(
            OPS, () -> scheduling.preview(newClass(), fixedRoomRule(legacyDay, secondRoom.id())));
    assertThat(legacyAuto.available()).isZero();
    assertThat(legacyAuto.slots())
        .singleElement()
        .satisfies(slot -> assertThat(slot.reason()).isEqualTo("ROOM_CLASH"));
  }

  @Test
  void roomEffectivePeriodIsInclusiveAndSharedByManualFixedAutoAndPublishGates() throws Exception {
    grantRoomPermissions();
    var day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(88);
    // 迁移前已有教室两列都为空：读作长期，且不同日期仍可继续排课。
    var room = legacyRoom(null, "有效期教室", "PERIOD-ROOM");
    var legacyClass = newClass();
    assertThat(
            asActor(
                    OPS,
                    () ->
                        createLessonForRoom(
                            legacyClass, day.minusDays(20), "08:00", "09:00", room.id()))
                .roomId())
        .isEqualTo(room.id());
    assertThat(
            asActor(
                    OPS,
                    () ->
                        createLessonForRoom(
                            legacyClass, day.plusDays(20), "08:00", "09:00", room.id()))
                .roomId())
        .isEqualTo(room.id());
    assertThat(
            asActor(
                    OPS,
                    () ->
                        rooms.list(
                            SCHOOL,
                            new RoomAdministration.RoomFilter(
                                "有效期教室", null, null, null, null, null, null),
                            0,
                            10))
                .items())
        .singleElement()
        .satisfies(
            view -> {
              assertThat(view.effectiveFrom()).isNull();
              assertThat(view.effectiveTo()).isNull();
              assertThat(view.effectiveStatus()).isEqualTo("PERMANENT");
            });

    update(
        "update organization.room set effective_from=?,effective_to=? where id=?",
        day,
        day.plusDays(1),
        room.id());
    assertThat(
            asActor(
                    OPS,
                    () ->
                        rooms.list(
                            SCHOOL,
                            new RoomAdministration.RoomFilter(
                                "有效期教室", null, null, null, null, null, null),
                            0,
                            10))
                .items())
        .singleElement()
        .satisfies(
            view -> {
              assertThat(view.effectiveFrom()).isEqualTo(day);
              assertThat(view.effectiveTo()).isEqualTo(day.plusDays(1));
              assertThat(view.effectiveStatus()).isEqualTo("PERIOD");
            });

    // 首尾日都包含；期外手工新建和只读候选原因都使用同一业务码。
    var boundaryClass = newClass();
    assertThat(
            asActor(
                OPS, () -> createLessonForRoom(boundaryClass, day, "09:00", "10:00", room.id())))
        .extracting(LessonView::roomId)
        .isEqualTo(room.id());
    assertThat(
            asActor(
                OPS,
                () ->
                    createLessonForRoom(
                        boundaryClass, day.plusDays(1), "09:00", "10:00", room.id())))
        .extracting(LessonView::roomId)
        .isEqualTo(room.id());
    var outsideClass = newClass();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        createLessonForRoom(
                            outsideClass, day.plusDays(2), "09:00", "10:00", room.id())))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_OUTSIDE_EFFECTIVE_PERIOD");
    assertThat(
            asActor(
                OPS,
                () ->
                    teachingQueries.roomOptions(
                        outsideClass, day.plusDays(2).toString(), "09:00", "10:00")))
        .filteredOn(option -> option.id().equals(room.id()))
        .singleElement()
        .satisfies(
            option -> {
              assertThat(option.available()).isFalse();
              assertThat(option.reason()).isEqualTo("教室不在有效期内");
            });

    // 自动固定实体入口逐时段阻断；学校即使允许临时预订提示继续，有效期外仍为硬阻断。
    var initial = asActor(OPS, () -> scheduling.policyOf(SCHOOL));
    try {
      asActor(
          OPS,
          () ->
              scheduling.savePolicy(
                  SCHOOL,
                  new SchedulePolicy(
                      initial.blockTeacherUnavailable(),
                      false,
                      initial.minGapMinutes(),
                      initial.version(),
                      initial.minutesPerHour(),
                      initial.requireCampusDistance())));
      var fixedClass = newClass();
      var fixedPreview =
          asActor(
              OPS, () -> scheduling.preview(fixedClass, fixedRoomRule(day.plusDays(2), room.id())));
      assertThat(fixedPreview.available()).isZero();
      assertThat(fixedPreview.slots())
          .singleElement()
          .satisfies(
              slot -> {
                assertThat(slot.available()).isFalse();
                assertThat(slot.reason()).isEqualTo("ROOM_OUTSIDE_EFFECTIVE_PERIOD");
              });
      assertThat(
              asActor(
                      OPS,
                      () ->
                          scheduling.confirm(fixedClass, fixedRoomRule(day.plusDays(2), room.id())))
                  .created())
          .isZero();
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

    // 自动候选在只有一间期外教室的独立学校中仍返回明确原因，确认不落课。
    var autoSchool = UUID.randomUUID();
    var autoCurriculum = UUID.randomUUID();
    var autoTeacher = UUID.randomUUID();
    var autoRoom = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'SCHOOL','有效期自动学校')",
        autoSchool,
        TENANT,
        autoSchool);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name)" + " values (?,?,?,'有效期自动课程')",
        autoCurriculum,
        TENANT,
        autoSchool);
    for (var action : new String[] {"TEACHING_READ", "TEACHING_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          autoSchool,
          action);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'有效期自动教师')",
        autoTeacher,
        TENANT,
        autoSchool);
    update(
        "insert into organization.room(id,tenant_id,school_id,name,effective_from,effective_to)"
            + " values (?,?,?,'有效期自动教室',?,?)",
        autoRoom,
        TENANT,
        autoSchool,
        java.sql.Date.valueOf(day.minusDays(30)),
        java.sql.Date.valueOf(day.minusDays(20)));
    var autoClassView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(UUID.randomUUID(), autoSchool, autoCurriculum, "有效期自动班")));
    activateTestClass(autoClassView.id());
    var autoClass = autoClassView.id();
    var autoDay = day.plusDays(10);
    var autoRule =
        new ScheduleRule(
            autoDay.toString(),
            autoDay.toString(),
            List.of(autoDay.getDayOfWeek().getValue()),
            "09:00",
            "10:00",
            "1.00",
            null,
            null,
            null,
            null,
            null,
            true);
    var autoPreview = asActor(OPS, () -> scheduling.preview(autoClass, autoRule));
    assertThat(autoPreview.roomName()).isEqualTo("有效期自动教室");
    assertThat(autoPreview.available()).isZero();
    assertThat(autoPreview.slots())
        .singleElement()
        .satisfies(
            slot -> {
              assertThat(slot.available()).isFalse();
              assertThat(slot.reason()).isEqualTo("ROOM_OUTSIDE_EFFECTIVE_PERIOD");
            });
    assertThat(asActor(OPS, () -> scheduling.confirm(autoClass, autoRule)).created()).isZero();

    // 启停与有效期正交：仍在期间内但停用，按停用业务码阻断；期间事实不被改写。
    update("update organization.room set active=false where id=?", room.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS, () -> createLessonForRoom(newClass(), day, "11:00", "12:00", room.id())))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("RESOURCE_INACTIVE");
    update("update organization.room set active=true where id=?", room.id());

    // 已保存草稿在教室有效期改为期外后发布也必须阻断，恢复期间后可正常发布。
    var publishClass = newClass();
    var draft =
        asActor(OPS, () -> createLessonForRoom(publishClass, day, "13:00", "14:00", room.id()));
    update(
        "update organization.room set effective_from=?,effective_to=? where id=?",
        day.plusDays(30),
        day.plusDays(31),
        room.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> teaching.publishLesson(draft.id(), new LessonVersion(draft.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ROOM_OUTSIDE_EFFECTIVE_PERIOD");
    update(
        "update organization.room set effective_from=?,effective_to=? where id=?",
        day,
        day.plusDays(1),
        room.id());
    assertThat(
            asActor(
                    OPS,
                    () -> teaching.publishLesson(draft.id(), new LessonVersion(draft.version())))
                .status())
        .isEqualTo("PUBLISHED");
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
        "insert into organization.room(id,tenant_id,school_id,name) values (?,?,?,'0自动教室')",
        roomId,
        TENANT,
        SCHOOL);
    var preview = asActor(OPS, () -> scheduling.preview(classId, auto));
    assertThat(preview.available()).isEqualTo(4);
    assertThat(preview.teacherName()).isEqualTo("0自动教师");
    assertThat(preview.roomName()).isEqualTo("0自动教室");
    // 空容量只作整条方案提示，不阻断自动选中；与没有选中教室（roomName 为空）区分。
    assertThat(preview.roomCapacity()).isNull();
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
    assertThat(preview.roomCapacity()).isZero();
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
