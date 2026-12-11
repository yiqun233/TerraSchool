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
import org.teraschool.teaching.api.ScheduleRule;
import org.teraschool.teaching.api.SchedulingOperations;
import org.teraschool.teaching.api.SchedulingSettingsOperations;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;
import org.teraschool.teaching.api.TeachingQueries;

/** 教师可授时段：单条/批量/复制/撤销、幂等重放、校验与权限，以及候选与冲突里的提示。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TeacherAvailabilityTest {
  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      T1 = UUID.randomUUID(),
      T_SINGLE = UUID.randomUUID(),
      T2 = UUID.randomUUID(),
      T3 = UUID.randomUUID(),
      T_COPY_SRC = UUID.randomUUID(),
      T_COPY_DST = UUID.randomUUID(),
      T_EMPTY = UUID.randomUUID(),
      T_INACTIVE = UUID.randomUUID(),
      T_OUT = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID();
  static final String OPS_PASSWORD = UUID.randomUUID().toString(),
      READER_PASSWORD = UUID.randomUUID().toString(),
      NOBODY_PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired SchedulingSettingsOperations settings;
  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries queries;
  @Autowired SchedulingOperations scheduling;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'可授时段机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','可授时段学校')",
          school,
          TENANT,
          school);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'可授时段课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    for (var teacher : List.of(T1, T_SINGLE, T2, T3, T_COPY_SRC, T_COPY_DST, T_EMPTY, T_INACTIVE))
      update(
          "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,?)",
          teacher,
          TENANT,
          SCHOOL,
          "可授教师-" + teacher);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'他校教师')",
        T_OUT,
        TENANT,
        OTHER_SCHOOL);
    update("update organization.teacher set active=false where id=?", T_INACTIVE);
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
  void singleTemplateRecordsAuditAndReplays() throws Exception {
    var day = LocalDate.now().plusDays(12);
    var weekday = day.getDayOfWeek().getValue();
    var from = LocalDate.now().minusDays(1).toString();
    var requestId = UUID.randomUUID();
    var created =
        as(
            OPS,
            () ->
                settings.addTeacherAvailability(
                    new SchedulingSettingsOperations.CreateTeacherAvailability(
                        SCHOOL, T_SINGLE, weekday, "09:00", "12:00", from, null, "上午可授",
                        requestId)));
    assertThat(created.teacherId()).isEqualTo(T_SINGLE);
    assertThat(created.teacherName()).isNotBlank();
    assertThat(created.weekday()).isEqualTo(weekday);
    assertThat(created.startsAt()).isEqualTo("09:00");
    assertThat(created.endsAt()).isEqualTo("12:00");
    assertThat(created.effectiveFrom()).isEqualTo(from);
    assertThat(created.effectiveTo()).isNull();
    assertThat(created.note()).isEqualTo("上午可授");
    assertThat(availabilityCount(T_SINGLE)).isEqualTo(1);
    assertThat(auditCount("TEACHER_AVAILABILITY_ADDED", created.id())).isEqualTo(1);
    assertThat(as(OPS, () -> settings.teacherAvailabilities(T_SINGLE, weekday)))
        .extracting(SchedulingSettingsOperations.TeacherAvailabilityView::id)
        .containsExactly(created.id());
    assertThat(as(OPS, () -> settings.teacherAvailabilities(T_SINGLE, null))).hasSize(1);
    assertThat(as(OPS, () -> settings.teacherAvailabilities(T_SINGLE, weekday % 7 + 1))).isEmpty();

    // 同一请求号原样重试返回同一条记录，不重复写入。
    var replay =
        as(
            OPS,
            () ->
                settings.addTeacherAvailability(
                    new SchedulingSettingsOperations.CreateTeacherAvailability(
                        SCHOOL, T_SINGLE, weekday, "09:00", "12:00", from, null, "上午可授",
                        requestId)));
    assertThat(replay.id()).isEqualTo(created.id());
    assertThat(availabilityCount(T_SINGLE)).isEqualTo(1);

    // 同一请求号换了时段，必须拒绝而不是把旧记录当新请求结果。
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addTeacherAvailability(
                            new SchedulingSettingsOperations.CreateTeacherAvailability(
                                SCHOOL, T_SINGLE, weekday, "10:00", "12:00", from, null, "上午可授",
                                requestId))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));

    // 自然键重复用新请求号也拒绝。
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addTeacherAvailability(
                            new SchedulingSettingsOperations.CreateTeacherAvailability(
                                SCHOOL,
                                T_SINGLE,
                                weekday,
                                "09:00",
                                "12:00",
                                from,
                                null,
                                "重复",
                                UUID.randomUUID()))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("TEACHER_AVAILABILITY_EXISTS"));

    // 校验分支：周内序号、时段先后、生效区间、请求号。
    assertThatThrownBy(
            () ->
                as(OPS, () -> addTemplate(T2, 0, "09:00", "10:00", from, null, UUID.randomUUID())))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        addTemplate(T2, weekday, "10:00", "10:00", from, null, UUID.randomUUID())))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        addTemplate(
                            T2,
                            weekday,
                            "09:00",
                            "10:00",
                            LocalDate.now().toString(),
                            LocalDate.now().minusDays(3).toString(),
                            UUID.randomUUID())))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> as(OPS, () -> addTemplate(T2, weekday, "09:00", "10:00", from, null, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("请求号");
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        addTemplate(
                            T_OUT, weekday, "09:00", "10:00", from, null, UUID.randomUUID())))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("TEACHER_NOT_FOUND"));
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        addTemplate(
                            T_INACTIVE, weekday, "09:00", "10:00", from, null, UUID.randomUUID())))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("TEACHER_INACTIVE"));
  }

  @Test
  void batchCreatesTemplatesForTeachersAndRangesWithReplay() throws Exception {
    var from = LocalDate.now().minusDays(2).toString();
    var to = LocalDate.now().plusDays(60).toString();
    var ranges =
        List.of(
            new SchedulingSettingsOperations.AvailabilityRange(1, "08:00", "10:00"),
            new SchedulingSettingsOperations.AvailabilityRange(3, "13:00", "15:00"));
    var requestId = UUID.randomUUID();
    var created =
        as(
            OPS,
            () ->
                settings.addTeacherAvailabilities(
                    new SchedulingSettingsOperations.BatchTeacherAvailability(
                        SCHOOL, List.of(T1, T2, T2), ranges, from, to, "批量", requestId)));
    assertThat(created).hasSize(4);
    assertThat(created)
        .extracting(SchedulingSettingsOperations.TeacherAvailabilityView::teacherId)
        .containsOnly(T1, T2);
    assertThat(created)
        .extracting(SchedulingSettingsOperations.TeacherAvailabilityView::weekday)
        .containsOnly(1, 3);
    assertThat(requestCount(requestId)).isEqualTo(4);

    var replay =
        as(
            OPS,
            () ->
                settings.addTeacherAvailabilities(
                    new SchedulingSettingsOperations.BatchTeacherAvailability(
                        SCHOOL, List.of(T1, T2), ranges, from, to, "批量", requestId)));
    assertThat(replay)
        .extracting(SchedulingSettingsOperations.TeacherAvailabilityView::id)
        .containsExactlyInAnyOrderElementsOf(
            created.stream()
                .map(SchedulingSettingsOperations.TeacherAvailabilityView::id)
                .toList());

    // 同一请求号换了内容必须拒绝。
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addTeacherAvailabilities(
                            new SchedulingSettingsOperations.BatchTeacherAvailability(
                                SCHOOL,
                                List.of(T1, T2),
                                List.of(
                                    new SchedulingSettingsOperations.AvailabilityRange(
                                        2, "08:00", "10:00")),
                                from,
                                to,
                                "批量",
                                requestId))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));

    // 同一批模板换新请求号不重复落库，返回空列表。
    var skipped =
        as(
            OPS,
            () ->
                settings.addTeacherAvailabilities(
                    new SchedulingSettingsOperations.BatchTeacherAvailability(
                        SCHOOL, List.of(T1, T2), ranges, from, to, "批量", UUID.randomUUID())));
    assertThat(skipped).isEmpty();
    assertThat(availabilityCount(T1)).isEqualTo(2);
    assertThat(availabilityCount(T2)).isEqualTo(2);

    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addTeacherAvailabilities(
                            new SchedulingSettingsOperations.BatchTeacherAvailability(
                                SCHOOL, List.of(T1), ranges, from, to, null, null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("请求号");
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addTeacherAvailabilities(
                            new SchedulingSettingsOperations.BatchTeacherAvailability(
                                SCHOOL, List.of(), ranges, from, to, null, UUID.randomUUID()))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.addTeacherAvailabilities(
                            new SchedulingSettingsOperations.BatchTeacherAvailability(
                                SCHOOL,
                                List.of(T1),
                                List.of(
                                    new SchedulingSettingsOperations.AvailabilityRange(
                                        8, "08:00", "10:00")),
                                from,
                                to,
                                null,
                                UUID.randomUUID()))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void copyTemplatesToOtherTeachersAndRevoke() throws Exception {
    var from = LocalDate.now().minusDays(1).toString();
    var requestId = UUID.randomUUID();
    as(
        OPS,
        () ->
            settings.addTeacherAvailabilities(
                new SchedulingSettingsOperations.BatchTeacherAvailability(
                    SCHOOL,
                    List.of(T_COPY_SRC),
                    List.of(
                        new SchedulingSettingsOperations.AvailabilityRange(2, "09:00", "11:00"),
                        new SchedulingSettingsOperations.AvailabilityRange(4, "14:00", "16:00")),
                    from,
                    null,
                    "来源模板",
                    requestId)));
    var copyRequest = UUID.randomUUID();
    var copied =
        as(
            OPS,
            () ->
                settings.copyTeacherAvailabilities(
                    new SchedulingSettingsOperations.CopyTeacherAvailability(
                        T_COPY_SRC, List.of(T_COPY_DST), copyRequest)));
    assertThat(copied).hasSize(2);
    assertThat(copied)
        .extracting(SchedulingSettingsOperations.TeacherAvailabilityView::teacherId)
        .containsOnly(T_COPY_DST);
    assertThat(availabilityCount(T_COPY_DST)).isEqualTo(2);
    assertThat(auditCount("TEACHER_AVAILABILITY_COPIED", copied.get(0).id())).isEqualTo(1);

    var replay =
        as(
            OPS,
            () ->
                settings.copyTeacherAvailabilities(
                    new SchedulingSettingsOperations.CopyTeacherAvailability(
                        T_COPY_SRC, List.of(T_COPY_DST), copyRequest)));
    assertThat(replay)
        .extracting(SchedulingSettingsOperations.TeacherAvailabilityView::id)
        .containsExactlyInAnyOrderElementsOf(
            copied.stream().map(SchedulingSettingsOperations.TeacherAvailabilityView::id).toList());

    // 再复制一次（新请求号）不会重复写入。
    var again =
        as(
            OPS,
            () ->
                settings.copyTeacherAvailabilities(
                    new SchedulingSettingsOperations.CopyTeacherAvailability(
                        T_COPY_SRC, List.of(T_COPY_DST), UUID.randomUUID())));
    assertThat(again).isEmpty();
    assertThat(availabilityCount(T_COPY_DST)).isEqualTo(2);

    // 撤销后不再出现在有效模板里，重复撤销与未知记录分别处理。
    var revokedId = copied.get(0).id();
    assertThat(as(OPS, () -> settings.revokeTeacherAvailability(revokedId))).isTrue();
    assertThat(auditCount("TEACHER_AVAILABILITY_REVOKED", revokedId)).isEqualTo(1);
    assertThat(as(OPS, () -> settings.teacherAvailabilities(T_COPY_DST, null)))
        .extracting(SchedulingSettingsOperations.TeacherAvailabilityView::id)
        .doesNotContain(revokedId);
    assertThat(as(OPS, () -> settings.revokeTeacherAvailability(revokedId))).isTrue();
    assertThatThrownBy(() -> as(OPS, () -> settings.revokeTeacherAvailability(UUID.randomUUID())))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("TEACHER_AVAILABILITY_NOT_FOUND"));

    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.copyTeacherAvailabilities(
                            new SchedulingSettingsOperations.CopyTeacherAvailability(
                                T_EMPTY, List.of(T_COPY_DST), UUID.randomUUID()))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("TEACHER_AVAILABILITY_SOURCE_EMPTY"));
    assertThatThrownBy(
            () ->
                as(
                    OPS,
                    () ->
                        settings.copyTeacherAvailabilities(
                            new SchedulingSettingsOperations.CopyTeacherAvailability(
                                T_COPY_SRC, List.of(T_OUT), UUID.randomUUID()))))
        .isInstanceOfSatisfying(
            TeachingConflict.class,
            error -> assertThat(error.code()).isEqualTo("TEACHER_NOT_FOUND"));
  }

  @Test
  void candidateHintsWarnOutsideAvailabilityWithoutBlocking() throws Exception {
    var classId = newClass();
    var day = LocalDate.now().plusDays(14);
    var weekday = day.getDayOfWeek().getValue();
    var from = LocalDate.now().minusDays(1).toString();
    as(
        OPS,
        () ->
            settings.addTeacherAvailability(
                new SchedulingSettingsOperations.CreateTeacherAvailability(
                    SCHOOL, T3, weekday, "13:00", "18:00", from, null, null, UUID.randomUUID())));
    var lesson =
        as(
            OPS,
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
                        T3,
                        null)));
    assertThat(as(OPS, () -> queries.lessonConflicts(lesson.id())))
        .filteredOn(conflict -> conflict.type().equals("TEACHER_AVAILABILITY"))
        .singleElement()
        .satisfies(
            conflict -> {
              assertThat(conflict.warning()).isTrue();
              assertThat(conflict.message()).contains("可授");
            });

    var options =
        as(OPS, () -> queries.teacherOptions(classId, day.toString(), "08:00", "09:00", null));
    var option = options.stream().filter(item -> item.id().equals(T3)).findFirst().orElseThrow();
    assertThat(option.available()).isTrue();
    assertThat(option.reason()).isEqualTo("不在教师可授时段");

    // 自动排课同一天的另一周：不在可授时段只记 WARN，不阻断。
    var otherWeek = day.plusWeeks(1);
    var preview =
        as(
            OPS,
            () ->
                scheduling.preview(
                    classId,
                    new ScheduleRule(
                        otherWeek.toString(),
                        otherWeek.toString(),
                        List.of(otherWeek.getDayOfWeek().getValue()),
                        "09:00",
                        "10:00",
                        "1.00",
                        null,
                        null,
                        "可授提示",
                        T3,
                        null,
                        false)));
    assertThat(preview.slots())
        .singleElement()
        .satisfies(
            slot -> {
              assertThat(slot.available()).isTrue();
              assertThat(slot.severity()).isEqualTo("WARN");
              assertThat(slot.reason()).contains("TEACHER_AVAILABILITY");
            });

    // 补一条覆盖课时段的模板后，提示消失。
    as(
        OPS,
        () ->
            settings.addTeacherAvailability(
                new SchedulingSettingsOperations.CreateTeacherAvailability(
                    SCHOOL, T3, weekday, "08:00", "12:00", from, null, null, UUID.randomUUID())));
    assertThat(as(OPS, () -> queries.lessonConflicts(lesson.id())))
        .noneMatch(conflict -> conflict.type().equals("TEACHER_AVAILABILITY"));
    as(
        OPS,
        () ->
            settings.addTeacherAvailability(
                new SchedulingSettingsOperations.CreateTeacherAvailability(
                    SCHOOL, T3, weekday, "14:00", "15:00", from, null, null, UUID.randomUUID())));
    var covered =
        as(OPS, () -> queries.teacherOptions(classId, day.toString(), "08:00", "09:00", null));
    assertThat(
            covered.stream()
                .filter(item -> item.id().equals(T3))
                .findFirst()
                .orElseThrow()
                .reason())
        .isEmpty();

    // 无教务维护权限与无读取权限分别拒绝。
    assertThatThrownBy(
            () ->
                as(
                    READER,
                    () ->
                        addTemplate(
                            T_EMPTY, weekday, "09:00", "10:00", from, null, UUID.randomUUID())))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> as(NOBODY, () -> settings.teacherAvailabilities(T1, null)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void httpEndpointsEnforcePermissions() throws Exception {
    var reader = login(loginOf(READER), READER_PASSWORD);
    assertThat(get(reader, "/api/teaching/teacher-availability?teacherId=" + T1).statusCode())
        .isEqualTo(200);
    var rejected =
        post(
            reader,
            "/api/teaching/teacher-availability",
            availabilityBody(T_EMPTY, "09:00", "10:00"));
    assertThat(rejected.statusCode()).isEqualTo(403);
    assertThat(
            get(
                    login(loginOf(NOBODY), NOBODY_PASSWORD),
                    "/api/teaching/teacher-availability?teacherId=" + T1)
                .statusCode())
        .isEqualTo(403);

    var ops = login(loginOf(OPS), OPS_PASSWORD);
    var created =
        post(
            ops, "/api/teaching/teacher-availability", availabilityBody(T_EMPTY, "09:00", "10:00"));
    assertThat(created.statusCode()).isEqualTo(201);
    var id = MAPPER.readTree(created.body()).get("id").asText();
    assertThat(get(ops, "/api/teaching/teacher-availability?teacherId=" + T_EMPTY).body())
        .contains(id);
    assertThat(delete(ops, "/api/teaching/teacher-availability/" + id).statusCode()).isEqualTo(204);
    assertThat(
            post(
                    ops,
                    "/api/teaching/teacher-availability",
                    availabilityBody(T_EMPTY, "10:00", "09:00"))
                .statusCode())
        .isEqualTo(400);
  }

  private static String availabilityBody(UUID teacherId, String startsAt, String endsAt) {
    return "{\"schoolId\":\""
        + SCHOOL
        + "\",\"teacherId\":\""
        + teacherId
        + "\",\"weekday\":1,\"startsAt\":\""
        + startsAt
        + "\",\"endsAt\":\""
        + endsAt
        + "\",\"effectiveFrom\":\""
        + LocalDate.now().minusDays(1)
        + "\",\"requestId\":\""
        + UUID.randomUUID()
        + "\"}";
  }

  private UUID newClass() throws Exception {
    var id =
        as(
                OPS,
                () ->
                    teaching.createClass(
                        new CreateClass(
                            UUID.randomUUID(), SCHOOL, CURRICULUM, "可授时段班" + UUID.randomUUID())))
            .id();
    // 班级创建后是待定班；排课与空闲反查按新班（已审核）语义验证。
    update("update teaching.class set status='ACTIVE' where id=?", id);
    return id;
  }

  private SchedulingSettingsOperations.TeacherAvailabilityView addTemplate(
      UUID teacherId,
      int weekday,
      String startsAt,
      String endsAt,
      String effectiveFrom,
      String effectiveTo,
      UUID requestId) {
    return settings.addTeacherAvailability(
        new SchedulingSettingsOperations.CreateTeacherAvailability(
            SCHOOL,
            teacherId,
            weekday,
            startsAt,
            endsAt,
            effectiveFrom,
            effectiveTo,
            null,
            requestId));
  }

  private static long availabilityCount(UUID teacherId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from teaching.teacher_availability where teacher_id=? and revoked_at is null")) {
      s.setObject(1, teacherId);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  private static long requestCount(UUID requestId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from teaching.teacher_availability where request_id=?")) {
      s.setObject(1, requestId);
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
    return "clssched-" + account;
  }

  private static String password(UUID account) {
    if (account.equals(OPS)) return OPS_PASSWORD;
    if (account.equals(READER)) return READER_PASSWORD;
    return NOBODY_PASSWORD;
  }
}
