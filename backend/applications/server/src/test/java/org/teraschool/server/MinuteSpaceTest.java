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
import org.teraschool.teaching.api.MinuteSpace;
import org.teraschool.teaching.api.ScheduleRule;
import org.teraschool.teaching.api.ScheduleSlot;
import org.teraschool.teaching.api.SchedulingOperations;
import org.teraschool.teaching.api.SchedulingSettingsOperations;
import org.teraschool.teaching.api.SchedulingSettingsOperations.MinuteSpaceSettingsView;
import org.teraschool.teaching.api.SchedulingSettingsOperations.UpdateMinuteSpaces;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 学校上课时段模板：整表替换、排序与版本、幂等重放、范围与权限，以及模板对建课与自动排课的阻断。
 *
 * <p>模板为空时必须保持旧行为：任意时段都能建课、自动排课不标记模板外冲突。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MinuteSpaceTest {
  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      F1 = UUID.randomUUID(),
      R_OK = UUID.randomUUID(),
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
    update("insert into identity.tenant(id,name) values (?,'时段模板机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          school,
          TENANT,
          school,
          "时段模板学校-" + school);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','时段模板校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'时段模板课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'时段模板教师')",
        F1,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name) values (?,?,?,?,'时段模板教室')",
        R_OK,
        TENANT,
        SCHOOL,
        CAMPUS);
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
  void emptyTemplateDoesNotRestrictLessons() throws Exception {
    replace(List.of(), null);
    var view = as(OPS, () -> settings.minuteSpaces(SCHOOL));
    assertThat(view.items()).isEmpty();
    var classId = newClass();
    var day = LocalDate.now().plusDays(7);
    // 模板为空表示不限制：早上七点的课照旧可以建。
    lesson(classId, day, "07:00", "07:45");
    assertThat(lessons(classId)).singleElement().extracting("starts_at").isNotNull();
  }

  @Test
  void replacesWholeTemplateInAscendingOrderWithVersion() throws Exception {
    var before = replace(List.of(), null).version();
    var view = replace(List.of(new MinuteSpace(780, 1020), new MinuteSpace(480, 660)), "上午时段");
    // 乱序输入整表替换后按开始分钟升序返回，版本号随之加一。
    assertThat(view.items())
        .extracting(MinuteSpace::beginMinute, MinuteSpace::endMinute)
        .containsExactly(tuple(480, 660), tuple(780, 1020));
    assertThat(view.note()).isEqualTo("上午时段");
    assertThat(view.version()).isEqualTo(before + 1);
    var fetched = as(OPS, () -> settings.minuteSpaces(SCHOOL));
    assertThat(fetched.items()).isEqualTo(view.items());
    assertThat(fetched.note()).isEqualTo("上午时段");

    // 再次整表替换：旧段不得残留。
    var next = replace(List.of(new MinuteSpace(540, 600)), "下午时段");
    assertThat(next.version()).isEqualTo(before + 2);
    assertThat(next.items()).extracting(MinuteSpace::beginMinute).containsExactly(540);
    assertThat(
            sqlRows(
                "select count(*) as total from teaching.school_minute_space where school_id=?",
                SCHOOL))
        .isEqualTo(1L);

    // 空数组清空模板但保留说明与版本，供前端展示「不限制」。
    var cleared = replace(List.of(), "清空");
    assertThat(cleared.items()).isEmpty();
    assertThat(cleared.note()).isEqualTo("清空");
    assertThat(cleared.version()).isEqualTo(before + 3);
  }

  @Test
  void rejectsInvalidAndOverlappingRanges() {
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.updateMinuteSpaces(
                            SCHOOL,
                            new UpdateMinuteSpaces(
                                UUID.randomUUID(),
                                List.of(new MinuteSpace(480, 600), new MinuteSpace(540, 660)),
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("重叠");
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.updateMinuteSpaces(
                            SCHOOL,
                            new UpdateMinuteSpaces(
                                UUID.randomUUID(), List.of(new MinuteSpace(600, 600)), null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结束分钟");
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.updateMinuteSpaces(
                            SCHOOL,
                            new UpdateMinuteSpaces(
                                UUID.randomUUID(), List.of(new MinuteSpace(-1, 60)), null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("开始分钟");
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.updateMinuteSpaces(
                            SCHOOL,
                            new UpdateMinuteSpaces(
                                UUID.randomUUID(), List.of(new MinuteSpace(0, 1441)), null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结束分钟");
    var tooMany = new java.util.ArrayList<MinuteSpace>();
    for (var index = 0; index < 51; index++) tooMany.add(new MinuteSpace(index * 2, index * 2 + 1));
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.updateMinuteSpaces(
                            SCHOOL, new UpdateMinuteSpaces(UUID.randomUUID(), tooMany, null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("最多");
    // 相邻段不算重叠：首尾相接合法。
    var adjacent = replace(List.of(new MinuteSpace(480, 600), new MinuteSpace(600, 720)), null);
    assertThat(adjacent.items()).hasSize(2);
  }

  @Test
  void enforcesSchoolScopeAndWritePermission() throws Exception {
    assertThatThrownBy(() -> as(NOBODY, () -> settings.minuteSpaces(SCHOOL)))
        .isInstanceOf(AccessDeniedException.class);
    // 同一机构内他校没有授权，按不可访问处理。
    assertThatThrownBy(() -> as(OPS, () -> settings.minuteSpaces(OTHER_SCHOOL)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                as(
                    READER,
                    () ->
                        settings.updateMinuteSpaces(
                            SCHOOL,
                            new UpdateMinuteSpaces(UUID.randomUUID(), List.of(), null))))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(as(READER, () -> settings.minuteSpaces(SCHOOL))).isNotNull();

    var reader = login(loginOf(READER), READER_PASSWORD);
    var path = "/api/teaching/schools/" + SCHOOL + "/minute-spaces";
    assertThat(get(reader, path).statusCode()).isEqualTo(200);
    assertThat(put(reader, path, body(UUID.randomUUID(), List.of(), null)).statusCode())
        .isEqualTo(403);
    assertThat(get(login(loginOf(NOBODY), NOBODY_PASSWORD), path).statusCode()).isEqualTo(403);

    // 维护账号通过 HTTP 整表替换，响应带回 items/note/version。
    var ops = login(loginOf(OPS), OPS_PASSWORD);
    var saved = put(ops, path, body(UUID.randomUUID(), List.of(new MinuteSpace(480, 660)), "上课"));
    assertThat(saved.statusCode()).isEqualTo(200);
    var json = MAPPER.readTree(saved.body());
    assertThat(json.get("items").get(0).get("beginMinute").asInt()).isEqualTo(480);
    assertThat(json.get("note").asText()).isEqualTo("上课");
    assertThat(json.get("version").asLong()).isPositive();
  }

  @Test
  void lessonOutsideTemplateIsRejected() throws Exception {
    replace(List.of(new MinuteSpace(480, 600), new MinuteSpace(630, 720)), null);
    var classId = newClass();
    var day = LocalDate.now().plusDays(8);
    // 模板内时段可以建课。
    lesson(classId, day, "08:00", "08:45");
    // 模板之前、模板之后、以及跨两段模板的时间都必须拒绝。
    assertOutsideRejected(classId, day, "07:00", "07:45");
    assertOutsideRejected(classId, day, "12:30", "13:00");
    assertOutsideRejected(classId, day, "09:30", "10:45");
    // 清空模板后恢复不限制。
    replace(List.of(), null);
    lesson(classId, day, "07:00", "07:45");
  }

  @Test
  void planMarksOutsideTemplateAsHardConflict() throws Exception {
    replace(List.of(new MinuteSpace(480, 660)), null);
    var classId = newClass();
    var day = LocalDate.now().plusDays(9);
    var outside = preview(classId, day, "07:00", "08:00");
    assertThat(outside.slots())
        .extracting(ScheduleSlot::available, ScheduleSlot::reason, ScheduleSlot::severity)
        .containsExactly(tuple(false, "TIME_OUTSIDE_MINUTE_SPACE", "HARD"));
    var inside = preview(classId, day, "09:00", "10:00");
    assertThat(inside.slots()).singleElement().extracting(ScheduleSlot::available).isEqualTo(true);
    // 模板为空时不再标记模板外冲突，保持旧行为。
    replace(List.of(), null);
    var unrestricted = preview(classId, day, "07:00", "08:00");
    assertThat(unrestricted.slots())
        .extracting(ScheduleSlot::available, ScheduleSlot::reason)
        .containsExactly(tuple(true, null));
  }

  @Test
  void replaysSameRequestAndRejectsDifferentFacts() throws Exception {
    replace(List.of(), null);
    var requestId = UUID.randomUUID();
    var command =
        new UpdateMinuteSpaces(
            requestId, List.of(new MinuteSpace(480, 600), new MinuteSpace(660, 720)), "重放");
    var first = as(OPS, () -> settings.updateMinuteSpaces(SCHOOL, command));
    var rows =
        sqlRows(
            "select count(*) as total from teaching.school_minute_space where school_id=?", SCHOOL);
    var requests =
        sqlRows(
            "select count(*) as total from teaching.minute_space_request where school_id=?", SCHOOL);
    var replay = as(OPS, () -> settings.updateMinuteSpaces(SCHOOL, command));
    // 同请求号原样重试：返回首次版本，且不再产生新的模板行与请求记录。
    assertThat(replay.version()).isEqualTo(first.version());
    assertThat(replay.items()).isEqualTo(first.items());
    assertThat(
            sqlRows(
                "select count(*) as total from teaching.school_minute_space where school_id=?",
                SCHOOL))
        .isEqualTo(rows);
    assertThat(
            sqlRows(
                "select count(*) as total from teaching.minute_space_request where school_id=?",
                SCHOOL))
        .isEqualTo(requests);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.updateMinuteSpaces(
                            SCHOOL,
                            new UpdateMinuteSpaces(
                                requestId, List.of(new MinuteSpace(480, 660)), "重放"))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));
  }

  @Test
  void writesAuditRecordForTemplateUpdate() throws Exception {
    var before =
        sqlRows(
            "select count(*) as total from audit.teaching_event"
                + " where school_id=? and action='MINUTE_SPACES_UPDATED'",
            SCHOOL);
    replace(List.of(new MinuteSpace(480, 600)), "审计");
    assertThat(
            sqlRows(
                "select count(*) as total from audit.teaching_event"
                    + " where school_id=? and action='MINUTE_SPACES_UPDATED'",
                SCHOOL))
        .isEqualTo(before + 1);
  }

  private MinuteSpaceSettingsView replace(List<MinuteSpace> items, String note) {
    return as(
        OPS,
        () ->
            settings.updateMinuteSpaces(
                SCHOOL, new UpdateMinuteSpaces(UUID.randomUUID(), items, note)));
  }

  private void assertOutsideRejected(UUID classId, LocalDate day, String startsAt, String endsAt) {
    assertThatThrownBy(
            () ->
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
                                null,
                                null))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("LESSON_OUTSIDE_MINUTE_SPACE"));
  }

  private org.teraschool.teaching.api.SchedulePreview preview(
      UUID classId, LocalDate day, String startsAt, String endsAt) {
    return as(
        OPS,
        () ->
            scheduling.preview(
                classId,
                new ScheduleRule(
                    day.toString(),
                    day.toString(),
                    List.of(day.getDayOfWeek().getValue()),
                    startsAt,
                    endsAt,
                    "1.00",
                    null,
                    null,
                    "时段模板排课",
                    F1,
                    R_OK)));
  }

  private UUID newClass() throws Exception {
    var id =
        as(
                OPS,
                () ->
                    teaching.createClass(
                        new CreateClass(
                            UUID.randomUUID(), SCHOOL, CURRICULUM, "时段模板班" + UUID.randomUUID())))
            .id();
    update("update teaching.class set status='ACTIVE' where id=?", id);
    return id;
  }

  private void lesson(UUID classId, LocalDate day, String startsAt, String endsAt) {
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
                    null,
                    null)));
  }

  private java.util.List<java.util.Map<String, Object>> lessons(UUID classId) throws Exception {
    return rows(
        "select id,starts_at,ends_at from teaching.lesson where class_id=? order by starts_at",
        classId);
  }

  private long sqlRows(String query, Object... arguments) throws Exception {
    var rows = rows(query, arguments);
    return ((Number) rows.get(0).values().iterator().next()).longValue();
  }

  private java.util.List<java.util.Map<String, Object>> rows(String query, Object... arguments)
      throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(query)) {
      for (var index = 0; index < arguments.length; index++)
        statement.setObject(index + 1, arguments[index]);
      try (var result = statement.executeQuery()) {
        var columns = result.getMetaData().getColumnCount();
        var out = new java.util.ArrayList<java.util.Map<String, Object>>();
        while (result.next()) {
          var row = new java.util.LinkedHashMap<String, Object>();
          for (var column = 1; column <= columns; column++)
            row.put(result.getMetaData().getColumnLabel(column), result.getObject(column));
          out.add(row);
        }
        return out;
      }
    }
  }

  private String body(UUID requestId, List<MinuteSpace> items, String note) {
    var builder = new StringBuilder("{\"requestId\":\"").append(requestId).append("\",\"items\":[");
    for (var index = 0; index < items.size(); index++) {
      if (index > 0) builder.append(',');
      builder
          .append("{\"beginMinute\":")
          .append(items.get(index).beginMinute())
          .append(",\"endMinute\":")
          .append(items.get(index).endMinute())
          .append('}');
    }
    builder.append(']');
    if (note != null) builder.append(",\"note\":\"").append(note).append('"');
    return builder.append('}').toString();
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> put(HttpClient client, String path, String json) throws Exception {
    var csrf = get(client, "/api/session/csrf");
    var token = MAPPER.readTree(csrf.body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .PUT(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
            .build(),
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

  static String loginOf(UUID account) {
    return "minutespace-" + account;
  }

  private static String password(UUID account) {
    if (account.equals(OPS)) return OPS_PASSWORD;
    if (account.equals(READER)) return READER_PASSWORD;
    return NOBODY_PASSWORD;
  }
}
