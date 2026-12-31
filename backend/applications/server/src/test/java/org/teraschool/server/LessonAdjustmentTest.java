package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.admin;
import static org.teraschool.server.EngineeringTest.update;

import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.*;

/**
 * 课次调整闭环：拖拽可行性候选、冲突中心筛选与跨校通勤提示、改派警告、链式调课方案排序、课次处理轨迹与调课通知。
 *
 * <p>每个用例使用互不重叠的日期，避免同一个临时库里相互干扰；班级与课次都走真实服务命令创建， 只有校区、休息日这类没有专用命令的夹具才直接写库。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LessonAdjustmentTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      OTHER_CURRICULUM = UUID.randomUUID(),
      CAMPUS_A = UUID.randomUUID(),
      CAMPUS_B = UUID.randomUUID(),
      CAMPUS_C = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      TEACHER2 = UUID.randomUUID(),
      ROOM = UUID.randomUUID(),
      ROOM2 = UUID.randomUUID(),
      ROOM_C = UUID.randomUUID(),
      ROOM_B = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      STAFF = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      READER_ROLE = UUID.randomUUID();

  /** 基准日期：必须在“今天”之后，拖拽候选才不会被判成历史日期。 */
  static final LocalDate BASE = LocalDate.now().plusDays(21);

  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries teachingQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "调课机构");
    for (var entry : Map.of(SCHOOL, "调课学校", OTHER_SCHOOL, "外校").entrySet())
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          entry.getKey(),
          TENANT,
          entry.getKey(),
          entry.getValue());
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS',?),(?,?,?,'CAMPUS',?),(?,?,?,'CAMPUS',?)",
        CAMPUS_A,
        TENANT,
        SCHOOL,
        "东校区",
        CAMPUS_B,
        TENANT,
        SCHOOL,
        "西校区",
        CAMPUS_C,
        TENANT,
        OTHER_SCHOOL,
        "南校区");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'调课课程'),(?,?,?,'外校课程')",
        CURRICULUM,
        TENANT,
        SCHOOL,
        OTHER_CURRICULUM,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name,active) values (?,?,?,'张老师',true),(?,?,?,'李老师',true)",
        TEACHER,
        TENANT,
        SCHOOL,
        TEACHER2,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name,capacity)"
            + " values (?,?,?,?,'A101',30),(?,?,?,?,'A102',30),(?,?,?,?,'B201',30),(?,?,?,?,'C101',30)",
        ROOM,
        TENANT,
        SCHOOL,
        CAMPUS_A,
        ROOM2,
        TENANT,
        SCHOOL,
        CAMPUS_A,
        ROOM_C,
        TENANT,
        SCHOOL,
        CAMPUS_B,
        ROOM_B,
        TENANT,
        OTHER_SCHOOL,
        CAMPUS_C);
    // 同校两校区与跨校校区都要有通勤分钟，改派与冲突中心才判得出“通勤不足”。
    update(
        "insert into organization.campus_distance(tenant_id,from_campus_id,to_campus_id,minutes)"
            + " values (?,?,?,60),(?,?,?,60),(?,?,?,60),(?,?,?,60)",
        TENANT,
        CAMPUS_A,
        CAMPUS_B,
        TENANT,
        CAMPUS_B,
        CAMPUS_A,
        TENANT,
        CAMPUS_A,
        CAMPUS_C,
        TENANT,
        CAMPUS_C,
        CAMPUS_A);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var account :
        Map.of(OPS, "adjust-ops", STAFF, "adjust-staff", OUTSIDER, "adjust-out").entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account.getKey(),
          TENANT,
          account.getValue(),
          encoder.encode(UUID.randomUUID().toString()));
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      for (var action : new String[] {"TEACHING_READ", "TEACHING_MAINTAIN"})
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            TENANT,
            OPS,
            school,
            action);
    // 学校教务：通过角色持有 TEACHING_READ，用于验证学校范围内群发通知的收件人范围。
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,'教务主任')",
        READER_ROLE,
        TENANT,
        "ADJUST_READER");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,'TEACHING_READ','ALLOW')",
        TENANT,
        READER_ROLE);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id,school_kind)"
            + " values (?,?,?,?,'SCHOOL')",
        TENANT,
        STAFF,
        READER_ROLE,
        SCHOOL);
  }

  <T> T asActor(UUID account, Supplier<T> work) {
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

  UUID newClass(UUID school, UUID curriculum, UUID campus, LocalDate begins, LocalDate ends) {
    var created =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(),
                        school,
                        curriculum,
                        "调整班" + UUID.randomUUID(),
                        "NORMAL",
                        false,
                        null,
                        campus,
                        begins.toString(),
                        ends.toString())));
    activateTestClass(created.id());
    return created.id();
  }

  UUID newLesson(
      UUID classId, LocalDate date, String startsAt, String endsAt, UUID teacherId, UUID roomId) {
    var lesson =
        asActor(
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
                        "课",
                        "1.00",
                        teacherId,
                        roomId)));
    return lesson.id();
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
  void moveOptionsMarkAvailableAndTeacherClash() {
    var day = BASE;
    var classId = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE.minusDays(7), BASE.plusDays(30));
    var lessonId = newLesson(classId, day, "09:00", "10:00", TEACHER, ROOM);
    var other = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE.minusDays(7), BASE.plusDays(30));
    newLesson(other, day, "14:00", "15:00", TEACHER, ROOM2);
    newLesson(classId, day, "16:00", "17:00", TEACHER, ROOM);
    var options =
        asActor(
            OPS,
            () -> teachingQueries.lessonMoveOptions(lessonId, day.toString(), day.toString(), 30));
    var occupied =
        options.stream()
            .filter(option -> "16:00".equals(option.startsAt()))
            .findFirst()
            .orElseThrow();
    assertThat(occupied.available()).isFalse();
    assertThat(occupied.reason()).isEqualTo("CLASS_OCCUPIED");
    var clash =
        options.stream()
            .filter(option -> "14:00".equals(option.startsAt()))
            .findFirst()
            .orElseThrow();
    assertThat(clash.available()).isFalse();
    assertThat(clash.reason()).isEqualTo("TEACHER_CLASH");
    assertThat(clash.severity()).isEqualTo("ERROR");
    assertThat(clash.message()).contains("已有课");
    assertThat(clash.endsAt()).isEqualTo("15:00");
    assertThat(clash.date()).isEqualTo(day.toString());
    var free =
        options.stream()
            .filter(option -> "08:00".equals(option.startsAt()))
            .findFirst()
            .orElseThrow();
    assertThat(free.available()).isTrue();
    assertThat(free.severity()).isEqualTo("OK");
    assertThat(free.reason()).isNull();
  }

  @Test
  void moveOptionsMarkRestDayAndOutsidePlan() throws Exception {
    var classId = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE.minusDays(7), BASE.plusDays(10));
    var lessonId = newLesson(classId, BASE, "10:00", "11:00", TEACHER2, ROOM2);
    var restDay = BASE.plusDays(1);
    update(
        "insert into teaching.class_rest_day(tenant_id,class_id,rest_date,note,created_by,request_id,fingerprint)"
            + " values (?,?,?,'休息',?,?,?)",
        TENANT,
        classId,
        restDay,
        OPS,
        UUID.randomUUID(),
        "f".repeat(64));
    var rest =
        asActor(
            OPS,
            () ->
                teachingQueries.lessonMoveOptions(
                    lessonId, restDay.toString(), restDay.toString(), 30));
    assertThat(rest).isNotEmpty();
    assertThat(rest)
        .allSatisfy(
            option -> {
              assertThat(option.available()).isFalse();
              assertThat(option.reason()).isEqualTo("CLASS_REST_DAY_CONFLICT");
              assertThat(option.severity()).isEqualTo("ERROR");
            });
    var outsideDay = BASE.plusDays(20);
    var outside =
        asActor(
            OPS,
            () ->
                teachingQueries.lessonMoveOptions(
                    lessonId, outsideDay.toString(), outsideDay.toString(), 30));
    assertThat(outside).isNotEmpty();
    assertThat(outside)
        .allSatisfy(option -> assertThat(option.reason()).isEqualTo("LESSON_OUTSIDE_CLASS_PLAN"));
  }

  @Test
  void conflictsSupportFiltersAndCrossSchoolTravelWarn() throws Exception {
    var day = BASE.plusDays(2);
    var classA = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var lessonA = newLesson(classA, day, "09:00", "10:00", TEACHER, ROOM);
    var classB = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var lessonB = newLesson(classB, day, "09:30", "10:30", TEACHER2, ROOM2);
    // 建课命令会拦同教室冲突，冲突中心要看的“历史脏数据”只能直接改库造出来。
    update("update teaching.lesson set room_id=?,room_name='A101' where id=?", ROOM, lessonB);
    var otherClass = newClass(OTHER_SCHOOL, OTHER_CURRICULUM, CAMPUS_C, BASE, BASE.plusDays(30));
    var travelLesson = newLesson(otherClass, day, "10:10", "11:10", null, ROOM_B);
    // 跨校课次的教师列是维护后才有的快照，夹具直接补齐，避免依赖改派链路。
    update(
        "update teaching.lesson set teacher_id=?,teacher_name='张老师' where id=?",
        TEACHER,
        travelLesson);
    var travel =
        asActor(
            OPS,
            () ->
                teachingQueries.schoolConflicts(
                    SCHOOL,
                    day.toString(),
                    day.toString(),
                    "TRAVEL_TOO_SHORT",
                    null,
                    null,
                    null,
                    null));
    assertThat(travel).hasSize(1);
    var warn = travel.get(0);
    assertThat(warn.type()).isEqualTo("TRAVEL_TOO_SHORT");
    assertThat(warn.severity()).isEqualTo("WARN");
    assertThat(warn.message()).contains("需要 60 分钟").contains("可用 10 分钟");
    assertThat(warn.lessonId()).isEqualTo(lessonA);
    var room =
        asActor(
            OPS,
            () ->
                teachingQueries.schoolConflicts(
                    SCHOOL, day.toString(), day.toString(), "ROOM_CLASH", null, null, null, null));
    assertThat(room).isNotEmpty();
    assertThat(room)
        .allSatisfy(
            conflict -> {
              assertThat(conflict.severity()).isEqualTo("ERROR");
              assertThat(conflict.lessonId()).isIn(lessonA, lessonB);
            });
    var byClass =
        asActor(
            OPS,
            () ->
                teachingQueries.schoolConflicts(
                    SCHOOL, day.toString(), day.toString(), null, classB, null, null, null));
    assertThat(byClass).isNotEmpty();
    assertThat(byClass)
        .allSatisfy(conflict -> assertThat(conflict.type()).isNotEqualTo("TRAVEL_TOO_SHORT"));
    assertThat(byClass).allSatisfy(conflict -> assertThat(conflict.className()).isNotBlank());
    var byTeacherAndType =
        asActor(
            OPS,
            () ->
                teachingQueries.schoolConflicts(
                    SCHOOL,
                    day.toString(),
                    day.toString(),
                    "TRAVEL_TOO_SHORT",
                    null,
                    TEACHER2,
                    null,
                    null));
    assertThat(byTeacherAndType).isEmpty();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teachingQueries.schoolConflicts(
                            SCHOOL,
                            day.minusDays(30).toString(),
                            day.plusDays(32).toString(),
                            null,
                            null,
                            null,
                            null,
                            null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("62");
  }

  @Test
  void publishingKeepsTravelWarningForDetachedTeacher() throws Exception {
    var day = BASE.plusDays(12);
    var away = newClass(SCHOOL, CURRICULUM, CAMPUS_B, BASE, BASE.plusDays(30));
    publish(newLesson(away, day, "08:00", "09:00", TEACHER, ROOM_C));
    var mine = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var lesson = newLesson(mine, day, "09:00", "10:00", TEACHER, ROOM);
    publish(lesson);
    var stored =
        rows("select teacher_id,clash_flags from teaching.lesson where id=?", lesson).get(0);
    assertThat(stored.get("teacher_id")).isNull();
    assertThat((String) stored.get("clash_flags")).contains("TEACHER_DISTANCE_CLASH");
  }

  @Test
  void reassignTeacherReportsTravelWarning() throws Exception {
    var day = BASE.plusDays(3);
    var mine = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var lessonId = newLesson(mine, day, "09:00", "10:00", TEACHER, ROOM);
    publish(lessonId);
    var away = newClass(SCHOOL, CURRICULUM, CAMPUS_B, BASE, BASE.plusDays(30));
    var awayLesson = newLesson(away, day, "08:00", "09:00", TEACHER2, ROOM_C);
    publish(awayLesson);
    var outcome =
        asActor(
            OPS,
            () ->
                teaching.reassignTeacher(
                    TEACHER,
                    new ReassignTeacher(
                        UUID.randomUUID(), day.toString(), day.toString(), TEACHER2)));
    assertThat(outcome.done()).isEqualTo(1);
    assertThat(outcome.skipped()).isEmpty();
    assertThat(outcome.warningCount()).isEqualTo(1);
    assertThat(outcome.warnings()).hasSize(1);
    var warning = outcome.warnings().get(0);
    assertThat(warning.lessonId()).isEqualTo(lessonId);
    assertThat(warning.code()).isEqualTo("TRAVEL_TOO_SHORT_NO_TEACHER");
    var stored =
        rows("select teacher_id,clash_flags from teaching.lesson where id=?", lessonId).get(0);
    assertThat(stored.get("teacher_id")).isNull();
    assertThat((String) stored.get("clash_flags")).contains("TEACHER_DISTANCE_CLASH");
    var notice =
        rows(
                "select body from teaching.notification where ref_id=? and kind='TEACHER_REASSIGNED' and event_key like 'teaching:school:%'",
                lessonId)
            .get(0)
            .get("body");
    assertThat((String) notice).contains("警告 1 节").contains("跳过 0 节");
  }

  @Test
  void swapSchemesRankAndScore() throws Exception {
    var day = BASE.plusDays(4);
    var classA = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var first = newLesson(classA, day, "09:00", "10:00", TEACHER, ROOM);
    var classB = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var second = newLesson(classB, day, "11:00", "11:45", TEACHER2, ROOM);
    publish(first);
    publish(second);
    var plans =
        asActor(
            OPS,
            () ->
                teachingQueries.swapSchemes(
                    first, new SwapSchemeQuery(day.toString(), day.plusDays(1).toString())));
    assertThat(plans).isNotEmpty();
    assertThat(plans.size()).isLessThanOrEqualTo(20);
    for (int i = 0; i < plans.size(); i++) {
      var plan = plans.get(i);
      assertThat(plan.moves().getLast().lessonId()).isEqualTo(first);
      assertThat(plan.rank()).isEqualTo(i + 1);
      assertThat(plan.stepCount()).isEqualTo(plan.moves().size());
      assertThat(plan.failures()).isNotNull();
      if (i > 0) assertThat(plan.score()).isGreaterThanOrEqualTo(plans.get(i - 1).score());
    }
    assertThat(plans).anyMatch(plan -> plan.stepCount() >= 2);
    var chained = plans.stream().filter(plan -> plan.stepCount() >= 2).findFirst().orElseThrow();
    assertThat(chained.failures()).isNotEmpty();
    var steps = chained.moves();
    var before = lessonVersion(second);
    var other = steps.getFirst();
    assertThat(other.lessonId()).isEqualTo(second);
    assertThat(
            java.time.Duration.between(
                    java.time.LocalTime.parse(other.newStartsAt()),
                    java.time.LocalTime.parse(other.newEndsAt()))
                .toMinutes())
        .isEqualTo(45);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.executeSwapScheme(
                            first,
                            new ExecuteSwapScheme(UUID.randomUUID(), "缺少源课", List.of(other)))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("SWAP_SCHEME_INVALID");
    var root = steps.getLast();
    var stale =
        new SwapSchemePlan.Move(
            first,
            root.className(),
            null,
            day.minusDays(1).toString(),
            root.startsAt(),
            root.endsAt(),
            root.newLessonDate(),
            root.newStartsAt(),
            root.newEndsAt());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.executeSwapScheme(
                            first,
                            new ExecuteSwapScheme(
                                UUID.randomUUID(), "末步过期", List.of(other, stale)))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThat(lessonVersion(second)).isEqualTo(before);
    assertThat(rows("select id from teaching.lesson_reschedule where lesson_id=?", second))
        .isEmpty();
    var command = new ExecuteSwapScheme(UUID.randomUUID(), "链式调课", steps);
    assertThat(asActor(OPS, () -> teaching.executeSwapScheme(first, command)))
        .containsExactly(second, first);
    asActor(OPS, () -> teaching.executeSwapScheme(first, command));
    assertThat(lessonVersion(second)).isEqualTo(before + 1);
  }

  @Test
  void timelineOrdersAndRequiresPermission() {
    var day = BASE.plusDays(5);
    var classId = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var lessonId = newLesson(classId, day, "09:00", "10:00", TEACHER, ROOM);
    publish(lessonId);
    asActor(
        OPS,
        () ->
            teaching.rescheduleLesson(
                lessonId,
                new RescheduleLesson(
                    UUID.randomUUID(),
                    lessonVersion(lessonId),
                    day.toString(),
                    "11:00",
                    "12:00",
                    "调课")));
    var timeline = asActor(OPS, () -> teachingQueries.lessonTimeline(lessonId, 50));
    assertThat(timeline).isNotEmpty();
    assertThat(timeline).allSatisfy(entry -> assertThat(entry.at()).isNotBlank());
    assertThat(timeline.get(0).action()).isEqualTo("调整课次时间");
    assertThat(timeline.get(0).detail()).contains("11:00").contains("调课");
    assertThat(timeline.get(0).actor()).isNotBlank();
    // 业务表与审计表记录同一次调课，5 秒内去重后只保留一条。
    assertThat(timeline.stream().filter(entry -> "调整课次时间".equals(entry.action())).count())
        .isEqualTo(1);
    for (int i = 1; i < timeline.size(); i++)
      assertThat(timeline.get(i - 1).at()).isGreaterThanOrEqualTo(timeline.get(i).at());
    assertThatThrownBy(() -> asActor(OUTSIDER, () -> teachingQueries.lessonTimeline(lessonId, 50)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void rescheduleNotifiesSchoolStaffAndReplaysIdempotently() {
    var day = BASE.plusDays(6);
    var classId = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var lessonId = newLesson(classId, day, "09:00", "10:00", TEACHER, ROOM);
    publish(lessonId);
    var requestId = UUID.randomUUID();
    var version = lessonVersion(lessonId);
    asActor(
        OPS,
        () ->
            teaching.rescheduleLesson(
                lessonId,
                new RescheduleLesson(requestId, version, day.toString(), "11:00", "12:00", "调课")));
    var notices =
        rows(
            "select recipient_account_id,event_key from teaching.notification where ref_id=? and kind='LESSON_RESCHEDULED'",
            lessonId);
    // 一次调课只投递一条事件键：操作人与校内教务各一条，不再重复生成旧键消息。
    assertThat(notices).hasSize(2);
    assertThat(notices)
        .anySatisfy(
            row -> {
              assertThat(row.get("recipient_account_id")).isEqualTo(OPS);
              assertThat((String) row.get("event_key"))
                  .contains("teaching:school:LESSON_RESCHEDULED:");
            });
    assertThat(notices)
        .anySatisfy(
            row -> {
              assertThat(row.get("recipient_account_id")).isEqualTo(STAFF);
              assertThat((String) row.get("event_key"))
                  .contains("teaching:school:LESSON_RESCHEDULED:");
            });
    // 同请求、同事实重放：直接返回，不再新增通知行。
    asActor(
        OPS,
        () ->
            teaching.rescheduleLesson(
                lessonId,
                new RescheduleLesson(requestId, version, day.toString(), "11:00", "12:00", "调课")));
    var afterReplay =
        rows(
            "select count(*) as total from teaching.notification where ref_id=? and kind='LESSON_RESCHEDULED'",
            lessonId);
    assertThat(((Number) afterReplay.get(0).get("total")).intValue()).isEqualTo(2);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.rescheduleLesson(
                            lessonId,
                            new RescheduleLesson(
                                requestId, version, day.toString(), "13:00", "14:00", "调课"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessageContaining("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void moveOptionsRejectsOversizedRange() {
    var day = BASE.plusDays(7);
    var classId = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(60));
    var lessonId = newLesson(classId, day, "09:00", "10:00", TEACHER, ROOM);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teachingQueries.lessonMoveOptions(
                            lessonId, day.toString(), day.plusDays(40).toString(), 30)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("一次最多查看 31 天");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teachingQueries.lessonMoveOptions(
                            lessonId, day.toString(), day.toString(), 1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("候选间隔需在 5 到 120 分钟之间");
  }

  @Test
  void timelineIncludesPublishAndReassignAuditActions() {
    var day = BASE.plusDays(8);
    var classId = newClass(SCHOOL, CURRICULUM, CAMPUS_A, BASE, BASE.plusDays(30));
    var lessonId = newLesson(classId, day, "09:00", "10:00", TEACHER, ROOM);
    publish(lessonId);
    asActor(
        OPS,
        () ->
            teaching.reassignTeacher(
                TEACHER,
                new ReassignTeacher(UUID.randomUUID(), day.toString(), day.toString(), TEACHER2)));
    var timeline = asActor(OPS, () -> teachingQueries.lessonTimeline(lessonId, 100));
    var actions = timeline.stream().map(entry -> entry.action()).toList();
    // 创建、发布、改派都只在审计表留痕，轨迹要把它们翻成中文动作返回。
    assertThat(actions).contains("创建课次", "发布课次", "改派教师");
    assertThat(actions.indexOf("改派教师")).isLessThan(actions.indexOf("发布课次"));
    assertThat(actions.indexOf("发布课次")).isLessThan(actions.indexOf("创建课次"));
    for (int i = 1; i < timeline.size(); i++)
      assertThat(timeline.get(i - 1).at()).isGreaterThanOrEqualTo(timeline.get(i).at());
    var reassigned =
        timeline.stream().filter(entry -> "改派教师".equals(entry.action())).findFirst().orElseThrow();
    assertThat(reassigned.detail()).contains("李老师");
    assertThat(reassigned.actor()).isNotBlank();
  }
}
