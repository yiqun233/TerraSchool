package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import org.teraschool.teaching.api.ScheduleRule;
import org.teraschool.teaching.api.SchedulingOperations;
import org.teraschool.teaching.api.SchedulingSettingsOperations;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;
import org.teraschool.teaching.api.TeachingQueries;

/** 班级休息日：增删与审计、幂等重放、排课写入拒绝、与学校整日停课叠加及权限分支。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClassRestDayTest {
  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID();
  static final String OPS_PASSWORD = UUID.randomUUID().toString(),
      READER_PASSWORD = UUID.randomUUID().toString(),
      NOBODY_PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries teachingQueries;
  @Autowired SchedulingOperations scheduling;
  @Autowired SchedulingSettingsOperations settings;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'休息日机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','休息日学校')",
          school,
          TENANT,
          school);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'休息日课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS,
                loginOf(OPS),
                READER,
                loginOf(READER),
                NOBODY,
                loginOf(NOBODY),
                OUTSIDER,
                loginOf(OUTSIDER))
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(password(entry.getKey())));
    for (var action : List.of("TEACHING_READ", "TEACHING_MAINTAIN")) grant(OPS, SCHOOL, action);
    grant(READER, SCHOOL, "TEACHING_READ");
    grant(OUTSIDER, OTHER_SCHOOL, "TEACHING_READ");
  }

  @Test
  void addListReplayDuplicateAndAudit() throws Exception {
    var classId = newClass();
    var day = LocalDate.now().plusDays(9);
    var requestId = UUID.randomUUID();
    var created =
        as(
            OPS,
            () ->
                settings.addClassRestDay(
                    classId,
                    new SchedulingSettingsOperations.CreateClassRestDay(
                        day.toString(), "国庆调休", requestId)));
    assertThat(created.classId()).isEqualTo(classId);
    assertThat(created.restDate()).isEqualTo(day.toString());
    assertThat(created.note()).isEqualTo("国庆调休");
    var replay =
        as(
            OPS,
            () ->
                settings.addClassRestDay(
                    classId,
                    new SchedulingSettingsOperations.CreateClassRestDay(
                        day.toString(), "国庆调休", requestId)));
    assertThat(replay.id()).isEqualTo(created.id());
    assertThat(restDayCount(classId, day)).isEqualTo(1);
    assertThat(auditCount("CLASS_REST_DAY_ADDED", created.id())).isEqualTo(1);
    assertThat(as(OPS, () -> settings.classRestDays(classId)))
        .extracting(SchedulingSettingsOperations.ClassRestDayView::id)
        .containsExactly(created.id());

    // 同一请求号换了休息日期，必须拒绝而不是把旧记录当新请求结果。
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addClassRestDay(
                            classId,
                            new SchedulingSettingsOperations.CreateClassRestDay(
                                day.plusDays(1).toString(), "国庆调休", requestId))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));

    // 自然键重复：新请求号但班级同一天，返回已存在。
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addClassRestDay(
                            classId,
                            new SchedulingSettingsOperations.CreateClassRestDay(
                                day.toString(), "另一份说明", UUID.randomUUID()))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("CLASS_REST_DAY_EXISTS"));

    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addClassRestDay(
                            classId,
                            new SchedulingSettingsOperations.CreateClassRestDay(
                                "2026-02-30", null, UUID.randomUUID()))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addClassRestDay(
                            classId,
                            new SchedulingSettingsOperations.CreateClassRestDay(
                                day.toString(), null, null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("请求号");
  }

  @Test
  void removeRestDayWritesAuditAndRejectsUnknown() throws Exception {
    var classId = newClass();
    var day = LocalDate.now().plusDays(12);
    var created =
        as(
            OPS,
            () ->
                settings.addClassRestDay(
                    classId,
                    new SchedulingSettingsOperations.CreateClassRestDay(
                        day.toString(), null, UUID.randomUUID())));
    as(
        OPS,
        () -> {
          settings.removeClassRestDay(classId, created.id());
          return null;
        });
    assertThat(as(OPS, () -> settings.classRestDays(classId))).isEmpty();
    assertThat(auditCount("CLASS_REST_DAY_REMOVED", created.id())).isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () -> {
                      settings.removeClassRestDay(classId, created.id());
                      return null;
                    }))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("CLASS_REST_DAY_NOT_FOUND"));
    var inactiveClass = newClass();
    update("update teaching.class set status='CLOSED' where id=?", inactiveClass);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addClassRestDay(
                            inactiveClass,
                            new SchedulingSettingsOperations.CreateClassRestDay(
                                day.toString(), null, UUID.randomUUID()))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("CLASS_NOT_ACTIVE"));
  }

  @Test
  void draftClassCanMaintainRestDaysButLockedClassCannot() throws Exception {
    var draft = newClass();
    update("update teaching.class set status='DRAFT' where id=?", draft);
    var day = LocalDate.now().plusDays(21);
    var created =
        as(
            OPS,
            () ->
                settings.addClassRestDay(
                    draft,
                    new SchedulingSettingsOperations.CreateClassRestDay(
                        day.toString(), "待定班休息", UUID.randomUUID())));
    assertThat(created.restDate()).isEqualTo(day.toString());

    var locked = newClass();
    update("update teaching.class set status='STARTED',schedule_locked=true where id=?", locked);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addClassRestDay(
                            locked,
                            new SchedulingSettingsOperations.CreateClassRestDay(
                                day.toString(), null, UUID.randomUUID()))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("CLASS_SCHEDULE_LOCKED"));
  }

  @Test
  void schedulingWritesRejectRestDaysAndSchoolClosureStacks() throws Exception {
    var classId = newClass();
    var restDay = LocalDate.now().plusDays(16);
    var closedDay = LocalDate.now().plusDays(17);
    var bothDay = LocalDate.now().plusDays(18);
    as(
        OPS,
        () -> {
          settings.addClassRestDay(
              classId,
              new SchedulingSettingsOperations.CreateClassRestDay(
                  restDay.toString(), "班级休息", UUID.randomUUID()));
          settings.addClassRestDay(
              classId,
              new SchedulingSettingsOperations.CreateClassRestDay(
                  bothDay.toString(), "班级休息", UUID.randomUUID()));
          return null;
        });
    as(
        OPS,
        () ->
            scheduling.createSchoolClosure(
                new CreateSchoolClosure(SCHOOL, closedDay.toString(), "全校停电")));
    as(
        OPS,
        () ->
            scheduling.createSchoolClosure(
                new CreateSchoolClosure(SCHOOL, bothDay.toString(), "全校停电")));

    assertThatThrownBy(() -> as(OPS, () -> lessonOn(classId, restDay, null)))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("CLASS_REST_DAY_CONFLICT"));
    var restPreview = as(OPS, () -> scheduling.preview(classId, rule(restDay)));
    var restSlot =
        restPreview.slots().stream()
            .filter(slot -> slot.lessonDate().equals(restDay.toString()))
            .findFirst()
            .orElseThrow();
    assertThat(restSlot.available()).isFalse();
    assertThat(restSlot.reason()).isEqualTo("CLASS_REST_DAY_CONFLICT");
    assertThat(restSlot.severity()).isEqualTo("HARD");

    // 学校整日停课优先级更高，两者同一天时仍返回 SCHOOL_CLOSED，各自规则都生效。
    assertThatThrownBy(() -> as(OPS, () -> lessonOn(classId, bothDay, null)))
        .isInstanceOfSatisfying(
            TeachingConflict.class, error -> assertThat(error.code()).isEqualTo("SCHOOL_CLOSED"));
    assertThatThrownBy(() -> as(OPS, () -> lessonOn(classId, closedDay, null)))
        .isInstanceOfSatisfying(
            TeachingConflict.class, error -> assertThat(error.code()).isEqualTo("SCHOOL_CLOSED"));

    // 批量建课把休息日逐日跳过，并回报中文原因。
    var batch =
        as(
            OPS,
            () ->
                teaching.createLessons(
                    new org.teraschool.teaching.api.BatchLessons(
                        UUID.randomUUID(),
                        classId,
                        restDay.toString(),
                        restDay.toString(),
                        List.of(restDay.getDayOfWeek().getValue()),
                        "09:00",
                        "10:00",
                        null,
                        null,
                        null,
                        null,
                        false)));
    assertThat(batch.created()).isZero();
    assertThat(batch.skipped()).anyMatch(reason -> reason.contains("班级休息日"));

    // 已排课次不自动删除，只在冲突提示里标注休息日。
    var lessonDay = LocalDate.now().plusDays(19);
    var lesson = as(OPS, () -> lessonOn(classId, lessonDay, null));
    as(
        OPS,
        () -> {
          settings.addClassRestDay(
              classId,
              new SchedulingSettingsOperations.CreateClassRestDay(
                  lessonDay.toString(), "事后休息", UUID.randomUUID()));
          return null;
        });
    assertThat(as(OPS, () -> teachingQueries.lessonConflicts(lesson.id())))
        .filteredOn(conflict -> conflict.type().equals("CLASS_REST_DAY_CONFLICT"))
        .singleElement()
        .satisfies(
            conflict -> {
              assertThat(conflict.warning()).isTrue();
              assertThat(conflict.message()).contains("休息");
            });
    assertThat(
            as(
                OPS,
                () ->
                    teachingQueries.schoolConflicts(
                        SCHOOL,
                        lessonDay.toString(),
                        lessonDay.toString(),
                        "CLASS_REST_DAY_CONFLICT",
                        classId,
                        null,
                        null,
                        null)))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.lessonId()).isEqualTo(lesson.id());
              assertThat(item.severity()).isEqualTo("WARN");
            });
    assertThat(lessonExists(lesson.id())).isTrue();
  }

  @Test
  void permissionsAndHttpBranches() throws Exception {
    var classId = newClass();
    var day = LocalDate.now().plusDays(23);
    assertThatThrownBy(
            () ->
                as(
                    READER,
                    () ->
                        settings.addClassRestDay(
                            classId,
                            new SchedulingSettingsOperations.CreateClassRestDay(
                                day.toString(), null, UUID.randomUUID()))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> as(NOBODY, () -> settings.classRestDays(classId)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> as(OUTSIDER, () -> settings.classRestDays(classId)))
        .isInstanceOf(AccessDeniedException.class);

    var reader = login(loginOf(READER), READER_PASSWORD);
    assertThat(get(reader, "/api/teaching/classes/" + classId + "/rest-days").statusCode())
        .isEqualTo(200);
    var rejectedBody =
        MAPPER.writeValueAsString(
            Map.of(
                "restDate", day.toString(),
                "note", "读者写入",
                "requestId", UUID.randomUUID().toString()));
    assertThat(
            post(reader, "/api/teaching/classes/" + classId + "/rest-days", rejectedBody)
                .statusCode())
        .isEqualTo(403);

    var nobody = login(loginOf(NOBODY), NOBODY_PASSWORD);
    assertThat(get(nobody, "/api/teaching/classes/" + classId + "/rest-days").statusCode())
        .isEqualTo(403);

    var ops = login(loginOf(OPS), OPS_PASSWORD);
    var created = post(ops, "/api/teaching/classes/" + classId + "/rest-days", rejectedBody);
    assertThat(created.statusCode()).isEqualTo(201);
    var id = MAPPER.readTree(created.body()).get("id").asText();
    assertThat(get(ops, "/api/teaching/classes/" + classId + "/rest-days").body()).contains(id);
    assertThat(delete(ops, "/api/teaching/classes/" + classId + "/rest-days/" + id).statusCode())
        .isEqualTo(204);
  }

  private UUID newClass() throws Exception {
    var id =
        as(
                OPS,
                () ->
                    teaching.createClass(
                        new CreateClass(
                            UUID.randomUUID(), SCHOOL, CURRICULUM, "休息日班" + UUID.randomUUID())))
            .id();
    // 休息日与新班排课一起验证，班级置为新班（已审核）状态。
    update("update teaching.class set status='ACTIVE' where id=?", id);
    return id;
  }

  private org.teraschool.teaching.api.LessonView lessonOn(
      UUID classId, LocalDate day, UUID teacherId) {
    return teaching.createLesson(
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
            teacherId,
            null));
  }

  private static ScheduleRule rule(LocalDate day) {
    return new ScheduleRule(
        day.toString(),
        day.toString(),
        List.of(day.getDayOfWeek().getValue()),
        "09:00",
        "10:00",
        "1.00",
        null,
        null,
        null);
  }

  private static long restDayCount(UUID classId, LocalDate day) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from teaching.class_rest_day where class_id=? and rest_date=?")) {
      s.setObject(1, classId);
      s.setObject(2, day);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  private static long auditCount(String action, UUID resourceId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.teaching_event where tenant_id=? and action=? and resource_id=?")) {
      s.setObject(1, TENANT);
      s.setString(2, action);
      s.setObject(3, resourceId);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  private static boolean lessonExists(UUID lessonId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select count(*) from teaching.lesson where id=?")) {
      s.setObject(1, lessonId);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1) == 1;
      }
    }
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
    var token = MAPPER.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> delete(HttpClient client, String path) throws Exception {
    var token = MAPPER.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("X-CSRF-TOKEN", token)
            .DELETE()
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

  // 账号名带随机后缀，重复跑测试时不会撞 identity.account 的登录名唯一约束。
  static String loginOf(UUID account) {
    return "clsrest-" + account;
  }

  private static String password(UUID account) {
    if (account.equals(OPS)) return OPS_PASSWORD;
    if (account.equals(READER)) return READER_PASSWORD;
    return NOBODY_PASSWORD;
  }
}
