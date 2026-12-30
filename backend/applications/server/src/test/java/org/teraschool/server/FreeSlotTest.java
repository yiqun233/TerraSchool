package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.teraschool.server.EngineeringTest.update;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.CreateClass;
import org.teraschool.teaching.api.CreateLesson;
import org.teraschool.teaching.api.CreateSchoolClosure;
import org.teraschool.teaching.api.SchedulingOperations;
import org.teraschool.teaching.api.SchedulingSettingsOperations;
import org.teraschool.teaching.api.SchedulingSettingsOperations.FreeSlot;
import org.teraschool.teaching.api.SchedulingSettingsOperations.FreeSlotQuery;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;

/** 空闲搜索：教师/教室两种口径、排除已占课次与资源不可用、停课、区间合并与时长过滤。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FreeSlotTest {
  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      OTHER_CAMPUS = UUID.randomUUID(),
      F1 = UUID.randomUUID(),
      F2 = UUID.randomUUID(),
      R_OK = UUID.randomUUID(),
      R_OFF = UUID.randomUUID(),
      R_FUTURE = UUID.randomUUID(),
      R_PAST = UUID.randomUUID(),
      R_OTHER = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID();
  static final String OPS_PASSWORD = UUID.randomUUID().toString(),
      READER_PASSWORD = UUID.randomUUID().toString(),
      NOBODY_PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired SchedulingSettingsOperations settings;
  @Autowired TeachingCommands teaching;
  @Autowired SchedulingOperations scheduling;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'空闲搜索机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','空闲搜索学校')",
          school,
          TENANT,
          school);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','空闲校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','他校校区')",
        OTHER_CAMPUS,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'空闲搜索课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    for (var teacher : List.of(F1, F2))
      update(
          "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,?)",
          teacher,
          TENANT,
          SCHOOL,
          "空闲教师-" + teacher);
    var future = LocalDate.now().plusDays(30);
    var past = LocalDate.now().minusDays(1);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name) values (?,?,?,?,'可用教室')",
        R_OK,
        TENANT,
        SCHOOL,
        CAMPUS);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,active) values (?,?,?,?,'停用教室',false)",
        R_OFF,
        TENANT,
        SCHOOL,
        CAMPUS);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,effective_from,effective_to)"
            + " values (?,?,?,?,'未生效教室',?,?)",
        R_FUTURE,
        TENANT,
        SCHOOL,
        CAMPUS,
        future,
        future.plusDays(30));
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,effective_from,effective_to)"
            + " values (?,?,?,?,'已过期教室',?,?)",
        R_PAST,
        TENANT,
        SCHOOL,
        CAMPUS,
        past.minusDays(30),
        past);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name) values (?,?,?,?,'他校教室')",
        R_OTHER,
        TENANT,
        OTHER_SCHOOL,
        OTHER_CAMPUS);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(OPS, loginOf(OPS), READER, loginOf(READER), NOBODY, loginOf(NOBODY)).entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(password(entry.getKey())));
    for (var action : List.of("TEACHING_READ", "TEACHING_MAINTAIN")) grant(OPS, SCHOOL, action);
    grant(READER, SCHOOL, "TEACHING_READ");
  }

  @Test
  void teacherFreeSlotsExcludeLessonsBlocksAndClosures() throws Exception {
    var day = LocalDate.now().plusDays(12);
    var closedDay = LocalDate.now().plusDays(50);
    var weekday = day.getDayOfWeek().getValue();
    var from = LocalDate.now().minusDays(20).toString();
    as(
        OPS,
        () ->
            settings.addTeacherAvailability(
                new SchedulingSettingsOperations.CreateTeacherAvailability(
                    SCHOOL, F1, weekday, "09:00", "13:00", from, null, "上午可授", UUID.randomUUID())));
    var classId = newClass();
    lesson(classId, day, F1, null, "10:00", "11:00");
    block(F1, null, day, "13:00", "14:00", null);
    // 已撤销的资源块不再占位。
    block(F1, null, day, "14:00", "15:00", java.sql.Timestamp.valueOf(day.atTime(8, 0)));

    var query =
        new FreeSlotQuery(
            CAMPUS, day.toString(), day.toString(), weekday, "08:00", "17:00", 30, F1);
    var days = as(OPS, () -> settings.freeSlots("TEACHER", query));
    assertThat(days).singleElement();
    assertThat(days.get(0).date()).isEqualTo(day.toString());
    var slots = days.get(0).slots();
    assertThat(slots)
        .extracting(FreeSlot::start, FreeSlot::end)
        .containsExactly(tuple("08:00", "10:00"), tuple("11:00", "13:00"), tuple("14:00", "17:00"));
    assertThat(slots).extracting(FreeSlot::templateCovered).containsExactly(false, true, false);
    assertThat(slots)
        .extracting(FreeSlot::resourceId, FreeSlot::resourceName, FreeSlot::campusName)
        .containsOnly(tuple(F1, "空闲教师-" + F1, "空闲校区"));

    // 停课日整天不返回。
    as(
        OPS,
        () ->
            scheduling.createSchoolClosure(
                new CreateSchoolClosure(SCHOOL, closedDay.toString(), "临时停课")));
    var closedQuery =
        new FreeSlotQuery(
            CAMPUS, closedDay.toString(), closedDay.toString(), null, "08:00", "17:00", 30, F1);
    assertThat(as(OPS, () -> settings.freeSlots("TEACHER", closedQuery))).isEmpty();
  }

  @Test
  void roomFreeSlotsRespectLifecycleAndMergeBusyIntervals() throws Exception {
    var day = LocalDate.now().plusDays(13);
    var classId = newClass();
    lesson(classId, day, null, R_OK, "08:00", "09:00");
    // 与上一节首尾相接，占用区间必须合并成一段。
    lesson(classId, day, null, R_OK, "09:00", "10:00");
    block(null, R_OK, day, "11:00", "12:00", null);

    var query =
        new FreeSlotQuery(CAMPUS, day.toString(), day.toString(), null, "08:00", "14:00", 60, null);
    var days = as(OPS, () -> settings.freeSlots("ROOM", query));
    assertThat(days).singleElement();
    var slots = days.get(0).slots();
    assertThat(slots)
        .extracting(FreeSlot::start, FreeSlot::end)
        .containsExactly(tuple("10:00", "11:00"), tuple("12:00", "14:00"));
    assertThat(slots)
        .extracting(FreeSlot::resourceId, FreeSlot::resourceName)
        .containsOnly(tuple(R_OK, "可用教室"));
    assertThat(slots).extracting(FreeSlot::templateCovered).containsOnly(false);

    // 时长过滤：120 分钟只剩 12:00-14:00，150 分钟一段都不剩。
    var longer =
        new FreeSlotQuery(
            CAMPUS, day.toString(), day.toString(), null, "08:00", "14:00", 120, null);
    assertThat(as(OPS, () -> settings.freeSlots("ROOM", longer)).get(0).slots())
        .extracting(FreeSlot::start, FreeSlot::end)
        .containsExactly(tuple("12:00", "14:00"));
    var tooLong =
        new FreeSlotQuery(
            CAMPUS, day.toString(), day.toString(), null, "08:00", "14:00", 150, null);
    assertThat(as(OPS, () -> settings.freeSlots("ROOM", tooLong))).isEmpty();

    var booking = UUID.randomUUID();
    update(
        "insert into teaching.room_booking(id,tenant_id,school_id,room_id,book_date,starts_at,ends_at,purpose,reserved_by,created_by,request_id,fingerprint)"
            + " values (?,?,?,?,?,'12:00','13:00','会议','教务',?,?,?)",
        booking,
        TENANT,
        SCHOOL,
        R_OK,
        day,
        OPS,
        UUID.randomUUID(),
        "a".repeat(64));
    assertThat(as(OPS, () -> settings.freeSlots("ROOM", query)).get(0).slots())
        .extracting(FreeSlot::start, FreeSlot::end)
        .containsExactly(tuple("10:00", "11:00"), tuple("13:00", "14:00"));
    update(
        "update teaching.room_booking set status='CANCELED', canceled_by=?, canceled_at=current_timestamp where id=?",
        OPS,
        booking);
    assertThat(as(OPS, () -> settings.freeSlots("ROOM", query)).get(0).slots()).isEqualTo(slots);
  }

  @Test
  void validatesQueryAndEnforcesSchoolScope() throws Exception {
    var day = LocalDate.now().plusDays(14);
    var valid =
        new FreeSlotQuery(CAMPUS, day.toString(), day.toString(), null, "08:00", "10:00", 30, null);
    assertThatThrownBy(() -> as(OPS, () -> settings.freeSlots("STUDENT", valid)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "TEACHER",
                            new FreeSlotQuery(
                                null, day.toString(), day.toString(), null, null, null, 30, null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("校区或教师");
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "TEACHER",
                            new FreeSlotQuery(
                                CAMPUS,
                                day.toString(),
                                day.minusDays(1).toString(),
                                null,
                                "08:00",
                                "10:00",
                                30,
                                null))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("FREE_SLOT_DATE_RANGE_INVALID"));
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "TEACHER",
                            new FreeSlotQuery(
                                CAMPUS,
                                day.toString(),
                                day.plusDays(63).toString(),
                                null,
                                "08:00",
                                "10:00",
                                30,
                                null))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("FREE_SLOT_DATE_RANGE_TOO_LONG"));
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "TEACHER",
                            new FreeSlotQuery(
                                CAMPUS,
                                day.toString(),
                                day.toString(),
                                null,
                                "10:00",
                                "08:00",
                                30,
                                null))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "TEACHER",
                            new FreeSlotQuery(
                                CAMPUS,
                                day.toString(),
                                day.toString(),
                                8,
                                "08:00",
                                "10:00",
                                30,
                                null))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "TEACHER",
                            new FreeSlotQuery(
                                CAMPUS,
                                day.toString(),
                                day.toString(),
                                null,
                                "08:00",
                                "10:00",
                                4,
                                null))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "TEACHER",
                            new FreeSlotQuery(
                                UUID.randomUUID(),
                                day.toString(),
                                day.toString(),
                                null,
                                "08:00",
                                "10:00",
                                30,
                                null))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("CAMPUS_NOT_FOUND"));
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "TEACHER",
                            new FreeSlotQuery(
                                null,
                                day.toString(),
                                day.toString(),
                                null,
                                "08:00",
                                "10:00",
                                30,
                                UUID.randomUUID()))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("TEACHER_NOT_FOUND"));

    // 他校校区与无权限账号都按不可访问处理。
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.freeSlots(
                            "ROOM",
                            new FreeSlotQuery(
                                OTHER_CAMPUS,
                                day.toString(),
                                day.toString(),
                                null,
                                "08:00",
                                "10:00",
                                30,
                                null))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> as(NOBODY, () -> settings.freeSlots("ROOM", valid)))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(as(READER, () -> settings.freeSlots("ROOM", valid))).isNotNull();

    var reader = login(loginOf(READER), READER_PASSWORD);
    var path =
        "/api/teaching/free-slots?kind=ROOM&campusId="
            + CAMPUS
            + "&from="
            + day
            + "&to="
            + day
            + "&durationMinutes=30";
    assertThat(get(reader, path).statusCode()).isEqualTo(200);
    assertThat(get(login(loginOf(NOBODY), NOBODY_PASSWORD), path).statusCode()).isEqualTo(403);
    assertThat(get(reader, path.replace("kind=ROOM", "kind=STUDENT")).statusCode()).isEqualTo(400);
  }

  private UUID newClass() throws Exception {
    var id =
        as(
                OPS,
                () ->
                    teaching.createClass(
                        new CreateClass(
                            UUID.randomUUID(), SCHOOL, CURRICULUM, "空闲班级" + UUID.randomUUID())))
            .id();
    // 班级创建后是待定班；排课与空闲反查按新班（已审核）语义验证。
    update("update teaching.class set status='ACTIVE' where id=?", id);
    return id;
  }

  private void lesson(
      UUID classId, LocalDate day, UUID teacherId, UUID roomId, String startsAt, String endsAt) {
    as(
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
                    null,
                    "1.00",
                    teacherId,
                    roomId)));
  }

  private static void block(
      UUID teacherId,
      UUID roomId,
      LocalDate day,
      String startsAt,
      String endsAt,
      java.sql.Timestamp revokedAt)
      throws Exception {
    update(
        "insert into teaching.resource_block(id,tenant_id,school_id,teacher_id,room_id,block_date,starts_at,ends_at,reason,revoked_at)"
            + " values (?,?,?,?,?,?,?,?,'临时不可用',?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        teacherId,
        roomId,
        day,
        java.sql.Time.valueOf(startsAt + ":00"),
        java.sql.Time.valueOf(endsAt + ":00"),
        revokedAt);
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpClient login(String username, String password) throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var csrf = get(client, "/api/session/csrf");
    assertThat(csrf.statusCode()).isEqualTo(200);
    var token = MAPPER.readTree(csrf.body()).get("token").asText();
    var response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", token)
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + URLEncoder.encode(username, StandardCharsets.UTF_8)
                            + "&password="
                            + URLEncoder.encode(password, StandardCharsets.UTF_8)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(204);
    return client;
  }

  private <T> T as(UUID user, Supplier<T> work) {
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

  private static void grant(UUID account, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        school,
        action);
  }

  // 账号名带随机后缀，重复跑测试时不会撞 identity.account 的登录名唯一约束。
  static String loginOf(UUID account) {
    return "clssched-" + account;
  }

  private static String password(UUID account) {
    if (account.equals(OPS)) return OPS_PASSWORD;
    if (account.equals(READER)) return READER_PASSWORD;
    return NOBODY_PASSWORD;
  }
}
