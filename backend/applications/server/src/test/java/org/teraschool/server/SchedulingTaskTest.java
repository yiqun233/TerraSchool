package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;
import static org.teraschool.teaching.api.ScheduleRule.COMPACT;
import static org.teraschool.teaching.api.ScheduleRule.MAXIMIZE_DAYS;
import static org.teraschool.teaching.api.SchedulingTaskOperations.KIND_BATCH;
import static org.teraschool.teaching.api.SchedulingTaskOperations.KIND_SINGLE;
import static org.teraschool.teaching.api.SchedulingTaskOperations.STATUS_CONFIRMED;
import static org.teraschool.teaching.api.SchedulingTaskOperations.STATUS_FAILED;
import static org.teraschool.teaching.api.SchedulingTaskOperations.STATUS_PREVIEW;
import static org.teraschool.teaching.api.SchedulingTaskOperations.STATUS_STALE;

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
import org.teraschool.teaching.api.CreateSchoolClosure;
import org.teraschool.teaching.api.ScheduleBatchItem;
import org.teraschool.teaching.api.ScheduleConflict;
import org.teraschool.teaching.api.SchedulePreview;
import org.teraschool.teaching.api.ScheduleRule;
import org.teraschool.teaching.api.SchedulingOperations;
import org.teraschool.teaching.api.SchedulingTaskOperations;
import org.teraschool.teaching.api.SchedulingTaskOperations.TaskCommand;
import org.teraschool.teaching.api.SchedulingTaskOperations.TaskView;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;
import tools.jackson.databind.JsonNode;

/**
 * 排课任务：保存预览快照、失败解释聚合、重跑与确认的幂等与冲突分支，以及 COMPACT 优化目标。
 *
 * <p>每个用例占用互不重叠的日期周次，避免同一教师/教室的历史课次影响其他用例。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SchedulingTaskTest {
  static final tools.jackson.databind.json.JsonMapper MAPPER =
      tools.jackson.databind.json.JsonMapper.builder().build();
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      WIDE = UUID.randomUUID(),
      TIGHT = UUID.randomUUID(),
      ROOM = UUID.randomUUID(),
      ALT_ROOM = UUID.randomUUID(),
      LOOSE_ROOM = UUID.randomUUID(),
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
    update("insert into identity.tenant(id,name) values (?,'排课任务机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','排课任务学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','排课任务校区')",
        CAMPUS,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'排课任务课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'任务宽教师')",
        WIDE,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'任务窄教师')",
        TIGHT,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,capacity,priority)"
            + " values (?,?,?,?,'任务主教室',30,100)",
        ROOM,
        TENANT,
        SCHOOL,
        CAMPUS);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,capacity,priority)"
            + " values (?,?,?,?,'任务备用教室',20,100)",
        ALT_ROOM,
        TENANT,
        SCHOOL,
        CAMPUS);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,capacity,priority)"
            + " values (?,?,?,?,'任务未知容量教室',null,1)",
        LOOSE_ROOM,
        TENANT,
        SCHOOL,
        CAMPUS);
    // COMPACT 用例：窄教师只在第一周可用，默认可选周次最多的宽教师。
    for (var offset : List.of(7, 14))
      update(
          "insert into teaching.resource_block(id,tenant_id,school_id,teacher_id,room_id,block_date,starts_at,ends_at,reason,revoked_at)"
              + " values (?,?,?,?,null,?,'09:00','10:00','临时不可用',null)",
          UUID.randomUUID(),
          TENANT,
          SCHOOL,
          TIGHT,
          monday(14).plusDays(offset));
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var account : List.of(OPS, READER, NOBODY))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          loginOf(account),
          encoder.encode(password(account)));
    for (var action : List.of("TEACHING_READ", "TEACHING_MAINTAIN")) grant(OPS, action);
    grant(READER, "TEACHING_READ");
  }

  @Test
  void saveStoresPreviewSnapshotAndFailureExplanation() throws Exception {
    var from = monday(6);
    as(
        OPS,
        () ->
            scheduling.createSchoolClosure(
                new CreateSchoolClosure(SCHOOL, from.plusDays(7).toString(), "任务停课")));
    var classId = newClass();
    var view = save(UUID.randomUUID(), classId, rule(from, WIDE, ROOM, MAXIMIZE_DAYS));

    assertThat(view.status()).isEqualTo(STATUS_PREVIEW);
    assertThat(view.kind()).isEqualTo(KIND_SINGLE);
    assertThat(view.schoolId()).isEqualTo(SCHOOL);
    assertThat(view.version()).isZero();
    assertThat(view.confirmedAt()).isNull();
    assertThat(view.rerunOf()).isNull();

    var preview = preview(view);
    assertThat(preview.total()).isEqualTo(3);
    assertThat(preview.available()).isEqualTo(2);
    assertThat(preview.skipped()).isEqualTo(1);
    assertThat(preview.teacherName()).isEqualTo("任务宽教师");
    assertThat(preview.roomName()).isEqualTo("任务主教室");
    assertThat(preview.roomCapacity()).isEqualTo(30);

    var summary = summary(view);
    assertThat(summary.get("kind").asText()).isEqualTo(KIND_SINGLE);
    assertThat(summary.get("classCount").asInt()).isEqualTo(1);
    assertThat(summary.get("total").asInt()).isEqualTo(3);
    assertThat(summary.get("available").asInt()).isEqualTo(2);
    assertThat(summary.get("unavailable").asInt()).isEqualTo(1);
    assertThat(summary.get("error").isNull()).isTrue();
    var reasons = summary.get("reasons");
    assertThat(reasons).hasSize(1);
    assertThat(reasons.get(0).get("reason").asText()).isEqualTo("SCHOOL_CLOSED");
    assertThat(reasons.get(0).get("severity").asText()).isEqualTo("HARD");
    assertThat(reasons.get(0).get("count").asInt()).isEqualTo(1);
    assertThat(reasons.get(0).get("advice").asText()).contains("停课");

    var page = as(OPS, () -> tasks.tasks(SCHOOL, STATUS_PREVIEW, 1, 20));
    assertThat(page.items()).extracting(TaskView::id).contains(view.id());
    assertThat(page.page()).isEqualTo(1);
    assertThat(page.size()).isEqualTo(20);
    assertThat(as(OPS, () -> tasks.task(view.id())).summaryJson()).isEqualTo(view.summaryJson());
    assertThat(as(OPS, () -> tasks.tasks(SCHOOL, STATUS_CONFIRMED, 1, 20)).items())
        .extracting(TaskView::id)
        .doesNotContain(view.id());

    var ops = login(loginOf(OPS), OPS_PASSWORD);
    var list =
        get(ops, "/api/teaching/scheduling-tasks?schoolId=" + SCHOOL + "&status=PREVIEW&size=50");
    assertThat(list.statusCode()).isEqualTo(200);
    var listed = MAPPER.readTree(list.body()).get("items");
    assertThat(listed.findValues("id"))
        .extracting(node -> node.asText())
        .contains(view.id().toString());
    var detail = get(ops, "/api/teaching/scheduling-tasks/" + view.id());
    assertThat(detail.statusCode()).isEqualTo(200);
    var body = MAPPER.readTree(detail.body());
    assertThat(body.get("preview").get("total").asInt()).isEqualTo(3);
    assertThat(body.get("summary").get("reasons").get(0).get("reason").asText())
        .isEqualTo("SCHOOL_CLOSED");
  }

  @Test
  void saveIsIdempotentForSameRequestAndRejectsMismatchedFacts() throws Exception {
    var from = monday(9);
    var classId = newClass();
    var requestId = UUID.randomUUID();
    var rule = rule(from, WIDE, ROOM, MAXIMIZE_DAYS);

    var first = save(requestId, classId, rule);
    var replay = save(requestId, classId, rule);
    assertThat(replay.id()).isEqualTo(first.id());
    assertThat(replay.previewJson()).isEqualTo(first.previewJson());
    assertThat(
            count(
                "select count(*) from teaching.scheduling_task where tenant_id=? and request_id=?",
                TENANT,
                requestId))
        .isEqualTo(1);

    // 同一请求号换一个事实（多排一周）必须拒绝，而不是悄悄返回旧快照。
    assertThatThrownBy(
            () -> save(requestId, classId, rule(from.plusDays(7), WIDE, ROOM, MAXIMIZE_DAYS)))
        .isInstanceOf(TeachingConflict.class)
        .satisfies(
            error ->
                assertThat(((TeachingConflict) error).code()).isEqualTo("IDEMPOTENCY_MISMATCH"));
  }

  @Test
  void rerunRebuildsPreviewAndStalesOriginalTask() throws Exception {
    var from = monday(10);
    var classId = newClass();
    var original = save(UUID.randomUUID(), classId, rule(from, WIDE, ROOM, MAXIMIZE_DAYS));
    var rerunId = UUID.randomUUID();

    var rerun = as(OPS, () -> tasks.rerun(original.id(), rerunId));
    assertThat(rerun.id()).isNotEqualTo(original.id());
    assertThat(rerun.rerunOf()).isEqualTo(original.id());
    assertThat(rerun.status()).isEqualTo(STATUS_PREVIEW);
    assertThat(rerun.kind()).isEqualTo(KIND_SINGLE);
    assertThat(preview(rerun).available()).isEqualTo(3);
    assertThat(as(OPS, () -> tasks.task(original.id())).status()).isEqualTo(STATUS_STALE);

    // 同请求号重跑走幂等：返回同一条新任务，不会无限派生。
    assertThat(as(OPS, () -> tasks.rerun(original.id(), rerunId)).id()).isEqualTo(rerun.id());
    assertThat(
            count(
                "select count(*) from teaching.scheduling_task where tenant_id=? and rerun_of=?",
                TENANT,
                original.id()))
        .isEqualTo(1);

    // 过期任务不能再确认，必须先重跑或重新保存。
    assertThatThrownBy(() -> as(OPS, () -> tasks.confirm(original.id(), UUID.randomUUID())))
        .isInstanceOf(TeachingConflict.class)
        .satisfies(
            error ->
                assertThat(((TeachingConflict) error).code()).isEqualTo("SCHEDULING_TASK_STALE"));
  }

  @Test
  void confirmWritesLessonsAndReplaysSameRequestIdempotently() throws Exception {
    var from = monday(11);
    var classId = newClass();
    var task = save(UUID.randomUUID(), classId, rule(from, WIDE, ROOM, MAXIMIZE_DAYS));
    var confirmId = UUID.randomUUID();

    var outcome = as(OPS, () -> tasks.confirm(task.id(), confirmId));
    assertThat(outcome.created()).isEqualTo(3);
    assertThat(outcome.skipped()).isZero();
    assertThat(outcome.skippedEntries()).isEmpty();
    assertThat(outcome.task().status()).isEqualTo(STATUS_CONFIRMED);
    assertThat(outcome.task().confirmedAt()).isNotNull();
    assertThat(outcome.task().version()).isEqualTo(1);
    assertThat(lessons(classId)).isEqualTo(3);
    assertThat(
            count(
                "select count(*) from audit.teaching_event where tenant_id=? and action='SCHEDULING_TASK_CONFIRMED' and resource_id=?",
                TENANT,
                task.id()))
        .isEqualTo(1);

    var replay = as(OPS, () -> tasks.confirm(task.id(), confirmId));
    assertThat(replay.created()).isEqualTo(3);
    assertThat(replay.task().status()).isEqualTo(STATUS_CONFIRMED);
    assertThat(lessons(classId)).isEqualTo(3);
    assertThat(
            count(
                "select count(*) from audit.teaching_event where tenant_id=? and action='SCHEDULING_TASK_CONFIRMED' and resource_id=?",
                TENANT,
                task.id()))
        .isEqualTo(1);

    assertThatThrownBy(() -> as(OPS, () -> tasks.confirm(task.id(), UUID.randomUUID())))
        .isInstanceOf(TeachingConflict.class)
        .satisfies(
            error ->
                assertThat(((TeachingConflict) error).code())
                    .isEqualTo("SCHEDULING_TASK_ALREADY_CONFIRMED"));
  }

  @Test
  void confirmKeepsPreviewWhenFreshConflictAppears() throws Exception {
    var from = monday(12);
    var classId = newClass();
    var task = save(UUID.randomUUID(), classId, rule(from, WIDE, ROOM, MAXIMIZE_DAYS));
    // 保存后班级退回待定：确认必须按当前数据重算并拦下。
    update("update teaching.class set status='DRAFT' where id=?", classId);

    assertThatThrownBy(() -> as(OPS, () -> tasks.confirm(task.id(), UUID.randomUUID())))
        .isInstanceOf(ScheduleConflict.class)
        .satisfies(
            error -> assertThat(((ScheduleConflict) error).code()).isEqualTo("CLASS_NOT_ACTIVE"));
    assertThat(as(OPS, () -> tasks.task(task.id())).status()).isEqualTo(STATUS_PREVIEW);
    assertThat(lessons(classId)).isZero();
  }

  @Test
  void saveRecordsFailedTaskWhenClassIsNotSchedulable() throws Exception {
    var from = monday(13);
    // 待定班不能排课，保存任务要落成 FAILED 并给出失败解释，而不是抛给调用方。
    var classId =
        as(
                OPS,
                () ->
                    teaching.createClass(
                        new CreateClass(
                            UUID.randomUUID(), SCHOOL, CURRICULUM, "任务待定班" + UUID.randomUUID())))
            .id();

    var task = save(UUID.randomUUID(), classId, rule(from, WIDE, ROOM, MAXIMIZE_DAYS));
    assertThat(task.status()).isEqualTo(STATUS_FAILED);
    assertThat(MAPPER.readTree(task.previewJson()).get("error").asText())
        .isEqualTo("CLASS_NOT_ACTIVE");
    var summary = summary(task);
    assertThat(summary.get("error").asText()).isEqualTo("CLASS_NOT_ACTIVE");
    assertThat(summary.get("reasons").get(0).get("reason").asText()).isEqualTo("CLASS_NOT_ACTIVE");
    assertThat(summary.get("reasons").get(0).get("severity").asText()).isEqualTo("ERROR");

    assertThatThrownBy(() -> as(OPS, () -> tasks.confirm(task.id(), UUID.randomUUID())))
        .isInstanceOf(TeachingConflict.class)
        .satisfies(
            error ->
                assertThat(((TeachingConflict) error).code())
                    .isEqualTo("SCHEDULING_TASK_NOT_PREVIEW"));
  }

  @Test
  void compactObjectivePrefersNarrowSpanWhileDefaultMaximizesAvailableDays() throws Exception {
    var from = monday(14);
    var wideClass = newClass();
    var tightClass = newClass();

    var maximized = save(UUID.randomUUID(), wideClass, rule(from, null, ROOM, MAXIMIZE_DAYS));
    var compact = save(UUID.randomUUID(), tightClass, rule(from, null, ROOM, COMPACT));

    var maximizedPreview = preview(maximized);
    assertThat(maximizedPreview.teacherName()).isEqualTo("任务宽教师");
    assertThat(maximizedPreview.available()).isEqualTo(3);

    // COMPACT 选覆盖跨度最小的组合：窄教师只排第一周，跨度 0 天，可用数只有 1。
    var compactPreview = preview(compact);
    assertThat(compactPreview.teacherName()).isEqualTo("任务窄教师");
    assertThat(compactPreview.available()).isEqualTo(1);
    assertThat(compactPreview.skipped()).isEqualTo(2);
  }

  @Test
  void unknownRoomCapacityIsWarnedAndExplained() throws Exception {
    var from = monday(15);
    var classId = newClass();
    addMember(classId);

    var task = save(UUID.randomUUID(), classId, rule(from, WIDE, LOOSE_ROOM, MAXIMIZE_DAYS));
    var preview = preview(task);
    assertThat(preview.roomName()).isEqualTo("任务未知容量教室");
    assertThat(preview.roomCapacity()).isNull();
    assertThat(preview.available()).isEqualTo(3);
    assertThat(preview.slots())
        .allSatisfy(
            slot -> {
              assertThat(slot.available()).isTrue();
              assertThat(slot.reason()).isEqualTo("ROOM_CAPACITY_UNKNOWN");
              assertThat(slot.severity()).isEqualTo("WARN");
            });

    var summary = summary(task);
    assertThat(summary.get("reasons")).hasSize(1);
    var group = summary.get("reasons").get(0);
    assertThat(group.get("reason").asText()).isEqualTo("ROOM_CAPACITY_UNKNOWN");
    assertThat(group.get("severity").asText()).isEqualTo("WARN");
    assertThat(group.get("count").asInt()).isEqualTo(3);
    assertThat(group.get("advice").asText()).isEqualTo("教室容量未维护，请人工核对");
  }

  @Test
  void batchTaskSavesAndConfirmsAllClasses() throws Exception {
    // 第 18 周起：绕开窄教师在第 15、16 周的资源块。
    var from = monday(18);
    var firstClass = newClass();
    var secondClass = newClass();
    var items =
        List.of(
            new ScheduleBatchItem(firstClass, rule(from, WIDE, ROOM, MAXIMIZE_DAYS)),
            new ScheduleBatchItem(secondClass, rule(from, TIGHT, ALT_ROOM, MAXIMIZE_DAYS)));
    var task =
        as(
            OPS,
            () ->
                tasks.save(
                    new TaskCommand(UUID.randomUUID(), KIND_BATCH, SCHOOL, null, null, items)));

    assertThat(task.kind()).isEqualTo(KIND_BATCH);
    assertThat(task.status()).isEqualTo(STATUS_PREVIEW);
    var summary = summary(task);
    assertThat(summary.get("classCount").asInt()).isEqualTo(2);
    assertThat(summary.get("total").asInt()).isEqualTo(6);
    assertThat(summary.get("available").asInt()).isEqualTo(6);

    var outcome = as(OPS, () -> tasks.confirm(task.id(), UUID.randomUUID()));
    assertThat(outcome.created()).isEqualTo(6);
    assertThat(outcome.skipped()).isZero();
    assertThat(outcome.task().status()).isEqualTo(STATUS_CONFIRMED);
    assertThat(lessons(firstClass)).isEqualTo(3);
    assertThat(lessons(secondClass)).isEqualTo(3);
  }

  @Test
  void taskAccessRequiresMaintainAndSchoolScope() throws Exception {
    var from = monday(17);
    var classId = newClass();
    var denied =
        new TaskCommand(
            UUID.randomUUID(),
            KIND_SINGLE,
            SCHOOL,
            classId,
            rule(from, WIDE, ROOM, MAXIMIZE_DAYS),
            null);
    assertThatThrownBy(() -> as(READER, () -> tasks.save(denied)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> as(NOBODY, () -> tasks.tasks(SCHOOL, null, 1, 20)))
        .isInstanceOf(AccessDeniedException.class);

    var saved = save(UUID.randomUUID(), classId, rule(from, WIDE, ROOM, MAXIMIZE_DAYS));
    assertThat(as(READER, () -> tasks.tasks(SCHOOL, null, 1, 20)).items())
        .extracting(TaskView::id)
        .contains(saved.id());
    assertThat(as(READER, () -> tasks.task(saved.id())).id()).isEqualTo(saved.id());
    assertThatThrownBy(() -> as(READER, () -> tasks.tasks(SCHOOL, "BAD", 1, 20)))
        .isInstanceOf(IllegalArgumentException.class);

    var reader = login(loginOf(READER), READER_PASSWORD);
    assertThat(get(reader, "/api/teaching/scheduling-tasks?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(200);
    assertThat(
            get(reader, "/api/teaching/scheduling-tasks?schoolId=" + SCHOOL + "&status=BAD")
                .statusCode())
        .isEqualTo(400);
    assertThat(
            get(
                    login(loginOf(NOBODY), NOBODY_PASSWORD),
                    "/api/teaching/scheduling-tasks?schoolId=" + SCHOOL)
                .statusCode())
        .isEqualTo(403);
    assertThat(
            post(
                    reader,
                    "/api/teaching/scheduling-tasks",
                    MAPPER.writeValueAsString(
                        new TaskCommand(
                            UUID.randomUUID(),
                            KIND_SINGLE,
                            SCHOOL,
                            classId,
                            rule(from, WIDE, ROOM, MAXIMIZE_DAYS),
                            null)))
                .statusCode())
        .isEqualTo(403);
  }

  // ---------------------------------------------------------------- 夹具

  private ScheduleRule rule(LocalDate from, UUID teacherId, UUID roomId, String objective) {
    return new ScheduleRule(
        from.toString(),
        from.plusDays(14).toString(),
        List.of(from.getDayOfWeek().getValue()),
        "09:00",
        "10:00",
        "1.00",
        null,
        null,
        "任务排课",
        teacherId,
        roomId,
        true,
        objective);
  }

  private TaskView save(UUID requestId, UUID classId, ScheduleRule rule) {
    return as(
        OPS,
        () -> tasks.save(new TaskCommand(requestId, KIND_SINGLE, SCHOOL, classId, rule, null)));
  }

  private UUID newClass() {
    var id =
        as(
                OPS,
                () ->
                    teaching.createClass(
                        new CreateClass(
                            UUID.randomUUID(), SCHOOL, CURRICULUM, "任务班级" + UUID.randomUUID())))
            .id();
    EngineeringTest.activateTestClass(id);
    return id;
  }

  private static SchedulePreview preview(TaskView view) {
    return MAPPER.readValue(view.previewJson(), SchedulePreview.class);
  }

  private static JsonNode summary(TaskView view) {
    return MAPPER.readTree(view.summaryJson());
  }

  private static void addMember(UUID classId) throws Exception {
    var enrollmentId = UUID.randomUUID();
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + "curriculum_name,product_name,price,hours,service_fee,settlement_mode,status)"
            + " values (?,?,?,?,?,?,'任务课程','任务产品',1000.00,10.00,0,1,'ACTIVE')",
        enrollmentId,
        TENANT,
        SCHOOL,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID());
    update(
        "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active)"
            + " values (?,?,?,current_date,true)",
        TENANT,
        enrollmentId,
        classId);
  }

  private static int lessons(UUID classId) throws Exception {
    return count("select count(*) from teaching.lesson where class_id=?", classId);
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

  private static LocalDate monday(int weeks) {
    return LocalDate.now().plusWeeks(weeks).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
  }

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base() + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
    var csrf = get(client, "/api/session/csrf");
    assertThat(csrf.statusCode()).isEqualTo(200);
    var token = MAPPER.readTree(csrf.body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create(base() + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private String base() {
    return "http://127.0.0.1:" + port;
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
            HttpRequest.newBuilder(URI.create(base() + "/api/session/login"))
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

  private static void grant(UUID account, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        SCHOOL,
        action);
  }

  /** 账号名带随机后缀，重复跑测试时不会撞 identity.account 的登录名唯一约束。 */
  static String loginOf(UUID account) {
    return "clssched-" + account;
  }

  private static String password(UUID account) {
    if (account.equals(OPS)) return OPS_PASSWORD;
    if (account.equals(READER)) return READER_PASSWORD;
    return NOBODY_PASSWORD;
  }
}
