package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.teraschool.server.EngineeringTest.update;
import static org.teraschool.teaching.api.ScheduleRule.MAXIMIZE_DAYS;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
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
import org.teraschool.teaching.api.ScheduleRule;
import org.teraschool.teaching.api.SchedulingOperations;
import org.teraschool.teaching.api.SchedulingTaskOperations;
import org.teraschool.teaching.api.SchedulingTaskOperations.RoomPriorityCommand;
import org.teraschool.teaching.api.SchedulingTaskOperations.RoomPriorityItem;
import org.teraschool.teaching.api.SchedulingTaskOperations.RoomPriorityView;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;

/** 教室优先序：默认值、批量维护、候选排序对自动排课的影响、幂等与权限范围。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RoomPriorityTest {
  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CAMPUS2 = UUID.randomUUID(),
      OTHER_CAMPUS = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      ROOM_A = UUID.randomUUID(),
      ROOM_B = UUID.randomUUID(),
      ROOM_C = UUID.randomUUID(),
      ROOM_OTHER = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID();
  static final String OPS_PASSWORD = UUID.randomUUID().toString(),
      READER_PASSWORD = UUID.randomUUID().toString(),
      NOBODY_PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired SchedulingTaskOperations tasks;
  @Autowired SchedulingOperations scheduling;
  @Autowired TeachingCommands teaching;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'教室优先序机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          school,
          TENANT,
          school,
          "教室优先序学校-" + school);
    for (var campus :
        List.of(
            new UUID[] {CAMPUS, SCHOOL},
            new UUID[] {CAMPUS2, SCHOOL},
            new UUID[] {OTHER_CAMPUS, OTHER_SCHOOL}))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS',?)",
          campus[0],
          TENANT,
          campus[1],
          "教室优先序校区-" + campus[0]);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'教室优先序课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'优先序教师')",
        TEACHER,
        TENANT,
        SCHOOL);
    for (var room :
        List.of(
            new Object[] {ROOM_A, CAMPUS, "甲教室", 30},
            new Object[] {ROOM_B, CAMPUS, "乙教室", 30},
            new Object[] {ROOM_C, CAMPUS2, "丙教室", 10}))
      update(
          "insert into organization.room(id,tenant_id,school_id,campus_id,name,capacity)"
              + " values (?,?,?,?,?,?)",
          room[0],
          TENANT,
          SCHOOL,
          room[1],
          room[2],
          room[3]);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,capacity)"
            + " values (?,?,?,?,'他校教室',30)",
        ROOM_OTHER,
        TENANT,
        OTHER_SCHOOL,
        OTHER_CAMPUS);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var account : List.of(OPS, READER, NOBODY))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          loginOf(account),
          encoder.encode(password(account)));
    for (var action : List.of("TEACHING_READ", "TEACHING_MAINTAIN")) grant(OPS, SCHOOL, action);
    grant(READER, SCHOOL, "TEACHING_READ");
  }

  @Test
  void roomsExposeCapacityCampusAndDefaultPriority() throws Exception {
    var all = as(OPS, () -> tasks.rooms(SCHOOL, null));
    assertThat(all).extracting(RoomPriorityView::id).contains(ROOM_A, ROOM_B, ROOM_C);
    assertThat(all)
        .extracting(
            RoomPriorityView::name, RoomPriorityView::campusName, RoomPriorityView::priority)
        .contains(
            tuple("甲教室", "教室优先序校区-" + CAMPUS, 100),
            tuple("乙教室", "教室优先序校区-" + CAMPUS, 100),
            tuple("丙教室", "教室优先序校区-" + CAMPUS2, 100));
    assertThat(all)
        .filteredOn(room -> room.id().equals(ROOM_C))
        .singleElement()
        .satisfies(room -> assertThat(room.capacity()).isEqualTo(10));

    // 按校区过滤时只返回该校区教室；同优先级下顺序由名称决定（中文排序依库排序规则），这里只校验集合。
    assertThat(as(OPS, () -> tasks.rooms(SCHOOL, CAMPUS)))
        .extracting(RoomPriorityView::id)
        .containsExactlyInAnyOrder(ROOM_A, ROOM_B);

    var reader = login(loginOf(READER), READER_PASSWORD);
    var http = get(reader, "/api/teaching/rooms?schoolId=" + SCHOOL + "&campusId=" + CAMPUS);
    assertThat(http.statusCode()).isEqualTo(200);
    var body = MAPPER.readTree(http.body());
    assertThat(body).hasSize(2);
    assertThat(body.get(0).get("priority").asInt()).isEqualTo(100);
    assertThat(body.get(0).has("capacity")).isTrue();
  }

  @Test
  void priorityUpdateReordersCandidatesAndDrivesAutoAssignment() throws Exception {
    var updated =
        as(
            OPS,
            () ->
                tasks.saveRoomPriority(
                    new RoomPriorityCommand(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new RoomPriorityItem(ROOM_B, 1),
                            new RoomPriorityItem(ROOM_A, 2),
                            new RoomPriorityItem(ROOM_C, 3)))));
    assertThat(updated.updated()).isEqualTo(3);
    assertThat(as(OPS, () -> tasks.rooms(SCHOOL, CAMPUS)))
        .extracting(RoomPriorityView::id)
        .containsExactly(ROOM_B, ROOM_A);

    var classId = newClass();
    var day = LocalDate.now().plusWeeks(20).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
    var first = as(OPS, () -> scheduling.preview(classId, autoRule(day)));
    assertThat(first.roomName()).isEqualTo("乙教室");

    // 谁排第一就自动选谁：把甲教室提到最前，同一个班级的预览改选甲教室。
    as(
        OPS,
        () ->
            tasks.saveRoomPriority(
                new RoomPriorityCommand(
                    UUID.randomUUID(),
                    SCHOOL,
                    List.of(new RoomPriorityItem(ROOM_A, 1), new RoomPriorityItem(ROOM_B, 2)))));
    var second = as(OPS, () -> scheduling.preview(classId, autoRule(day)));
    assertThat(second.roomName()).isEqualTo("甲教室");
  }

  @Test
  void prioritySaveIsIdempotentAndValidatesInput() throws Exception {
    var auditBefore =
        count(
            "select count(*) from audit.teaching_event where tenant_id=? and action='ROOM_PRIORITY_UPDATED'",
            TENANT);
    var versionA = version(ROOM_A);
    var versionC = version(ROOM_C);
    var requestId = UUID.randomUUID();
    var command =
        new RoomPriorityCommand(
            requestId,
            SCHOOL,
            List.of(new RoomPriorityItem(ROOM_A, 5), new RoomPriorityItem(ROOM_C, 6)));

    var first = as(OPS, () -> tasks.saveRoomPriority(command));
    assertThat(first.updated()).isEqualTo(2);
    assertThat(version(ROOM_A)).isEqualTo(versionA + 1);
    assertThat(version(ROOM_C)).isEqualTo(versionC + 1);
    assertThat(as(OPS, () -> tasks.rooms(SCHOOL, null)))
        .filteredOn(room -> room.id().equals(ROOM_C))
        .singleElement()
        .satisfies(room -> assertThat(room.priority()).isEqualTo(6));

    // 原样重放：不重复写、不重复审计。
    var replay = as(OPS, () -> tasks.saveRoomPriority(command));
    assertThat(replay.updated()).isEqualTo(2);
    assertThat(version(ROOM_A)).isEqualTo(versionA + 1);
    assertThat(
            count(
                "select count(*) from audit.teaching_event where tenant_id=? and action='ROOM_PRIORITY_UPDATED'",
                TENANT))
        .isEqualTo(auditBefore + 1);

    var mismatched =
        new RoomPriorityCommand(requestId, SCHOOL, List.of(new RoomPriorityItem(ROOM_A, 7)));
    assertThatThrownBy(() -> as(OPS, () -> tasks.saveRoomPriority(mismatched)))
        .isInstanceOf(TeachingConflict.class)
        .satisfies(
            error ->
                assertThat(((TeachingConflict) error).code()).isEqualTo("IDEMPOTENCY_MISMATCH"));

    var zeroPriority =
        new RoomPriorityCommand(
            UUID.randomUUID(), SCHOOL, List.of(new RoomPriorityItem(ROOM_A, 0)));
    assertThatThrownBy(() -> as(OPS, () -> tasks.saveRoomPriority(zeroPriority)))
        .isInstanceOf(IllegalArgumentException.class);
    var duplicated =
        new RoomPriorityCommand(
            UUID.randomUUID(),
            SCHOOL,
            List.of(new RoomPriorityItem(ROOM_A, 1), new RoomPriorityItem(ROOM_A, 2)));
    assertThatThrownBy(() -> as(OPS, () -> tasks.saveRoomPriority(duplicated)))
        .isInstanceOf(IllegalArgumentException.class);
    var empty = new RoomPriorityCommand(UUID.randomUUID(), SCHOOL, List.of());
    assertThatThrownBy(() -> as(OPS, () -> tasks.saveRoomPriority(empty)))
        .isInstanceOf(IllegalArgumentException.class);
    var tooMany = new ArrayList<RoomPriorityItem>();
    for (int index = 0; index < 201; index++)
      tooMany.add(new RoomPriorityItem(UUID.randomUUID(), 1));
    var oversized = new RoomPriorityCommand(UUID.randomUUID(), SCHOOL, tooMany);
    assertThatThrownBy(() -> as(OPS, () -> tasks.saveRoomPriority(oversized)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void priorityMaintenanceRequiresMaintainAndAccessibleRooms() throws Exception {
    var command =
        new RoomPriorityCommand(
            UUID.randomUUID(), SCHOOL, List.of(new RoomPriorityItem(ROOM_B, 9)));
    assertThatThrownBy(() -> as(READER, () -> tasks.saveRoomPriority(command)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> as(NOBODY, () -> tasks.saveRoomPriority(command)))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(as(READER, () -> tasks.rooms(SCHOOL, null))).isNotEmpty();

    // 别的学校的教室不能借本次请求改序。
    var foreignRoom =
        new RoomPriorityCommand(
            UUID.randomUUID(), SCHOOL, List.of(new RoomPriorityItem(ROOM_OTHER, 1)));
    assertThatThrownBy(() -> as(OPS, () -> tasks.saveRoomPriority(foreignRoom)))
        .isInstanceOf(AccessDeniedException.class);
    var foreignSchool =
        new RoomPriorityCommand(
            UUID.randomUUID(), OTHER_SCHOOL, List.of(new RoomPriorityItem(ROOM_A, 1)));
    assertThatThrownBy(() -> as(OPS, () -> tasks.saveRoomPriority(foreignSchool)))
        .isInstanceOf(AccessDeniedException.class);

    var reader = login(loginOf(READER), READER_PASSWORD);
    assertThat(get(reader, "/api/teaching/rooms?schoolId=" + SCHOOL).statusCode()).isEqualTo(200);
    assertThat(
            get(login(loginOf(NOBODY), NOBODY_PASSWORD), "/api/teaching/rooms?schoolId=" + SCHOOL)
                .statusCode())
        .isEqualTo(403);
    var body =
        MAPPER.writeValueAsString(
            new RoomPriorityCommand(
                UUID.randomUUID(), SCHOOL, List.of(new RoomPriorityItem(ROOM_B, 1))));
    assertThat(post(reader, "/api/teaching/rooms/priority", body).statusCode()).isEqualTo(403);
  }

  // ---------------------------------------------------------------- 夹具

  private static ScheduleRule autoRule(LocalDate day) {
    return new ScheduleRule(
        day.toString(),
        day.toString(),
        List.of(day.getDayOfWeek().getValue()),
        "09:00",
        "10:00",
        "1.00",
        null,
        null,
        "优先序排课",
        TEACHER,
        null,
        true,
        MAXIMIZE_DAYS);
  }

  private UUID newClass() {
    var id =
        as(
                OPS,
                () ->
                    teaching.createClass(
                        new CreateClass(
                            UUID.randomUUID(), SCHOOL, CURRICULUM, "优先序班级" + UUID.randomUUID())))
            .id();
    EngineeringTest.activateTestClass(id);
    return id;
  }

  private static int version(UUID roomId) throws Exception {
    return count("select version from organization.room where id=?", roomId);
  }

  private static int count(String text, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(text)) {
      for (int index = 0; index < args.length; index++) statement.setObject(index + 1, args[index]);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
    var csrf = get(client, "/api/session/csrf");
    assertThat(csrf.statusCode()).isEqualTo(200);
    var token = MAPPER.readTree(csrf.body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpClient login(String username, String password) throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var csrf = get(client, "/api/session/csrf");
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
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(user), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(previous);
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

  static String loginOf(UUID account) {
    return "clssched-" + account;
  }

  private static String password(UUID account) {
    if (account.equals(OPS)) return OPS_PASSWORD;
    if (account.equals(READER)) return READER_PASSWORD;
    return NOBODY_PASSWORD;
  }
}
