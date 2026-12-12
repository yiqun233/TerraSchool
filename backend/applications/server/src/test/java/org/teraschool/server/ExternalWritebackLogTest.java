package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.admin;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * 课次外部回写日志（M04-02）：DEC-038 不接外部系统，只记录“外部同步未配置”的事实。
 *
 * <p>写入点跟真实课次命令走同一事务：发布、调课、换教室各追加一条 NOT_CONFIGURED；查询走 AUDIT_READ
 * 并按学校范围过滤；日志写入失败必须被保存点隔离，不能连累课次主流程。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ExternalWritebackLogTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      OTHER_CAMPUS = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      ROOM = UUID.randomUUID(),
      ROOM2 = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      NO_AUDIT = UUID.randomUUID();

  static final String OPS_PASSWORD = UUID.randomUUID().toString();
  static final String VIEWER_PASSWORD = UUID.randomUUID().toString();
  static final String NO_AUDIT_PASSWORD = UUID.randomUUID().toString();

  /** 已发布的课次，供后续查询与导出用例复用；测试按 @Order 顺序执行。 */
  static UUID publishedLesson;

  static final LocalDate BASE = LocalDate.now().plusDays(30);

  @LocalServerPort int port;

  @Autowired TeachingCommands teaching;
  @Autowired ExternalWritebackQueries writebacks;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "回写日志机构");
    for (var entry : Map.of(SCHOOL, "回写日志学校", OTHER_SCHOOL, "回写外校").entrySet())
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          entry.getKey(),
          TENANT,
          entry.getKey(),
          entry.getValue());
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','回写校区'),(?,?,?,'CAMPUS','回写外校校区')",
        CAMPUS,
        TENANT,
        SCHOOL,
        OTHER_CAMPUS,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'回写课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name,active) values (?,?,?,'回写老师',true)",
        TEACHER,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,capacity)"
            + " values (?,?,?,?,'A101',30),(?,?,?,?,'A102',30)",
        ROOM,
        TENANT,
        SCHOOL,
        CAMPUS,
        ROOM2,
        TENANT,
        SCHOOL,
        CAMPUS);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS, OPS_PASSWORD,
                VIEWER, VIEWER_PASSWORD,
                NO_AUDIT, NO_AUDIT_PASSWORD)
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          loginName(entry.getKey()),
          encoder.encode(entry.getValue()));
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
            + " values (?,?,?,'AUDIT_READ','ALLOW'), (?,?,?,'ORGANIZATION_READ','ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL,
        TENANT,
        NO_AUDIT,
        SCHOOL);
  }

  static String loginName(UUID account) {
    return "writeback-" + account.toString().substring(0, 8);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  <T> T asActor(UUID account, java.util.function.Supplier<T> work) {
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }

  static List<Map<String, Object>> rows(String text, Object... args) {
    try (var c = admin();
        var s = c.prepareStatement(text)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var rs = s.executeQuery()) {
        var out = new ArrayList<Map<String, Object>>();
        var meta = rs.getMetaData();
        while (rs.next()) {
          var row = new LinkedHashMap<String, Object>();
          for (int i = 1; i <= meta.getColumnCount(); i++)
            row.put(meta.getColumnLabel(i), rs.getObject(i));
          out.add(row);
        }
        return out;
      }
    } catch (Exception error) {
      throw new IllegalStateException("测试查询失败", error);
    }
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  HttpResponse<String> postForm(HttpClient client, String path, String data) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(data))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> login(HttpClient client, String login, String password) throws Exception {
    var mapper = JsonMapper.builder().build();
    var csrf = mapper.readTree(get(client, "/api/session/csrf").body());
    var body =
        "username="
            + URLEncoder.encode(login, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(password, StandardCharsets.UTF_8)
            + "&"
            + csrf.get("parameterName").asText()
            + "="
            + URLEncoder.encode(csrf.get("token").asText(), StandardCharsets.UTF_8);
    return postForm(client, "/api/session/login", body);
  }

  HttpClient loggedIn(String login, String password) throws Exception {
    var client = client();
    assertThat(login(client, login, password).statusCode()).isEqualTo(204);
    return client;
  }

  UUID newClass(UUID campus) {
    var created =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(),
                        SCHOOL,
                        CURRICULUM,
                        "回写班" + UUID.randomUUID(),
                        "NORMAL",
                        false,
                        null,
                        campus,
                        BASE.minusDays(7).toString(),
                        BASE.plusDays(30).toString())));
    activateTestClass(created.id());
    return created.id();
  }

  UUID newLesson(UUID classId, LocalDate date, String startsAt, String endsAt, UUID roomId) {
    return asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classId,
                        date.toString(),
                        startsAt,
                        endsAt,
                        null,
                        null,
                        "回写课",
                        "1.00",
                        TEACHER,
                        roomId)))
        .id();
  }

  void publish(UUID lessonId) {
    asActor(
        OPS,
        () -> teaching.publishLessons(new BatchLessonIds(UUID.randomUUID(), List.of(lessonId))));
  }

  long lessonVersion(UUID lessonId) {
    return ((Number)
            rows("select version from teaching.lesson where id=?", lessonId).get(0).get("version"))
        .longValue();
  }

  @Test
  @Order(1)
  void publishingLessonRecordsNotConfiguredWriteback() {
    var classId = newClass(CAMPUS);
    var lessonId = newLesson(classId, BASE, "09:00", "10:00", ROOM);
    publishedLesson = lessonId;
    publish(lessonId);

    var recorded =
        rows(
            "select * from teaching.external_writeback_log where lesson_id=? order by occurred_at",
            lessonId);
    assertThat(recorded).hasSize(1);
    var row = recorded.getFirst();
    assertThat(row.get("tenant_id")).isEqualTo(TENANT);
    assertThat(row.get("school_id")).isEqualTo(SCHOOL);
    assertThat(row.get("class_id")).isEqualTo(classId);
    assertThat(row.get("target_system")).isEqualTo("GENERIC");
    assertThat(row.get("operation")).isEqualTo("PUBLISH");
    assertThat(row.get("status")).isEqualTo("NOT_CONFIGURED");
    assertThat(row.get("actor_id")).isEqualTo(OPS);
    assertThat((String) row.get("request_summary")).contains("外部同步");
    assertThat((String) row.get("response_summary")).contains("DEC-038");
  }

  @Test
  @Order(2)
  void rescheduleAndRoomChangeAppendTheirOwnWritebacks() {
    var classId = newClass(CAMPUS);
    var lessonId = newLesson(classId, BASE.plusDays(2), "09:00", "10:00", ROOM);
    publish(lessonId);

    var newDate = BASE.plusDays(3);
    asActor(
        OPS,
        () ->
            teaching.rescheduleLesson(
                lessonId,
                new RescheduleLesson(
                    UUID.randomUUID(),
                    lessonVersion(lessonId),
                    newDate.toString(),
                    "10:00",
                    "11:00",
                    "调课")));
    assertThat(
            rows("select lesson_date from teaching.lesson where id=?", lessonId)
                .get(0)
                .get("lesson_date")
                .toString())
        .isEqualTo(newDate.toString());

    asActor(
        OPS,
        () ->
            teaching.assignLessonResources(
                lessonId,
                new AssignLessonResources(
                    UUID.randomUUID(), lessonVersion(lessonId), TEACHER, ROOM2, CURRICULUM)));

    var operations =
        rows(
                "select operation,status from teaching.external_writeback_log"
                    + " where lesson_id=? order by occurred_at,id",
                lessonId)
            .stream()
            .map(row -> row.get("operation") + "/" + row.get("status"))
            .toList();
    assertThat(operations)
        .containsExactly(
            "PUBLISH/NOT_CONFIGURED", "RESCHEDULE/NOT_CONFIGURED", "ROOM_CHANGE/NOT_CONFIGURED");
  }

  @Test
  @Order(3)
  void queriesFilterBySchoolAndLessonWithCsvExport() throws Exception {
    var viewer = loggedIn(loginName(VIEWER), VIEWER_PASSWORD);
    var list =
        get(
            viewer,
            "/api/teaching/external-writebacks?schoolId="
                + SCHOOL
                + "&lessonId="
                + publishedLesson
                + "&size=5");
    assertThat(list.statusCode()).isEqualTo(200);
    assertThat(list.body()).contains(publishedLesson.toString()).contains("NOT_CONFIGURED");

    var export =
        get(
            viewer,
            "/api/teaching/external-writebacks/export?schoolId="
                + SCHOOL
                + "&lessonId="
                + publishedLesson);
    assertThat(export.statusCode()).isEqualTo(200);
    assertThat(export.headers().firstValue("Content-Type").orElse("")).contains("text/csv");
    assertThat(export.headers().firstValue("Content-Disposition").orElse(""))
        .contains("external-writebacks.csv");
    assertThat(export.body()).startsWith("\ufeff");
    assertThat(export.body().lines().findFirst().orElseThrow()).contains("课次编号", "操作", "状态");
    assertThat(export.body()).contains("未配置").contains("发布");

    // 未登录 401；无 AUDIT_READ 403；学校范围之外 403。
    assertThat(get(client(), "/api/teaching/external-writebacks").statusCode()).isEqualTo(401);
    var noAudit = loggedIn(loginName(NO_AUDIT), NO_AUDIT_PASSWORD);
    assertThat(get(noAudit, "/api/teaching/external-writebacks").statusCode()).isEqualTo(403);
    assertThat(
            get(viewer, "/api/teaching/external-writebacks?schoolId=" + OTHER_SCHOOL).statusCode())
        .isEqualTo(403);

    var byLesson =
        asActor(
            VIEWER,
            () ->
                writebacks.list(
                    new ExternalWritebackQueries.ExternalWritebackFilter(
                        publishedLesson, null, null, "NOT_CONFIGURED", null, null, 0, 20)));
    assertThat(byLesson.total()).isEqualTo(1);
    assertThat(byLesson.items().getFirst().operation()).isEqualTo("PUBLISH");
    assertThat(byLesson.items().getFirst().status()).isEqualTo("NOT_CONFIGURED");
    assertThat(byLesson.items().getFirst().classId()).isNotNull();
    assertThat(byLesson.items().getFirst().actorLogin()).isEqualTo(loginName(OPS));

    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        writebacks.list(
                            new ExternalWritebackQueries.ExternalWritebackFilter(
                                null, null, null, "UNKNOWN", null, null, 0, 20))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("状态");
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        writebacks.list(
                            new ExternalWritebackQueries.ExternalWritebackFilter(
                                null, null, OTHER_SCHOOL, null, null, null, 0, 20))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @Order(4)
  void writebackFailureIsIsolatedFromPublishTransaction() throws Exception {
    update(
        "create or replace function test_reject_external_writeback() returns trigger language plpgsql as $$"
            + " begin raise exception '测试用拒绝回写写入'; end $$");
    update(
        "create trigger test_reject_external_writeback before insert on teaching.external_writeback_log"
            + " for each row execute function test_reject_external_writeback()");
    try {
      var classId = newClass(CAMPUS);
      var lessonId = newLesson(classId, BASE.plusDays(5), "09:00", "10:00", ROOM);
      publish(lessonId);

      // 主流程照常完成：发布成功，日志写入失败被保存点回滚并吞掉。
      assertThat(
              rows("select status from teaching.lesson where id=?", lessonId).get(0).get("status"))
          .isEqualTo("PUBLISHED");
      assertThat(rows("select * from teaching.external_writeback_log where lesson_id=?", lessonId))
          .isEmpty();
    } finally {
      update(
          "drop trigger if exists test_reject_external_writeback on teaching.external_writeback_log");
      update("drop function if exists test_reject_external_writeback()");
    }
  }
}
