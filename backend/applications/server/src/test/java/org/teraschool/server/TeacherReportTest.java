package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.principal;
import static org.teraschool.server.EngineeringTest.update;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.TeachingQueries;

/**
 * 教师报表（J06-01 教师业绩 / J09-01 教师工作量 / J10-01 教师每日安排）：口径、权限、导出与审计。
 *
 * <p>业绩只看非草稿课次，出勤率分母是已登记的有效考勤（PRESENT/LATE/PARTIAL/ABSENT），请假与未登记不计入；
 * 课消金额按课次归属教师。工作量里的活动时长按分钟、请假按小时：整日假每天 8 小时（区间相交的天数）， 半天假按起止时间差；只计已批准。每日安排的学员数是班级当前在班人数。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TeacherReportTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      TEACHER_A = UUID.randomUUID(),
      TEACHER_B = UUID.randomUUID(),
      TEACHER_IDLE = UUID.randomUUID(),
      TEACHER_OTHER_SCHOOL = UUID.randomUUID(),
      ROOM_A = UUID.randomUUID(),
      ROOM_B = UUID.randomUUID(),
      CLASS_A = UUID.randomUUID(),
      CLASS_B = UUID.randomUUID(),
      STUDENT_1 = UUID.randomUUID(),
      STUDENT_2 = UUID.randomUUID(),
      STUDENT_3 = UUID.randomUUID(),
      ENROLLMENT_1 = UUID.randomUUID(),
      ENROLLMENT_2 = UUID.randomUUID(),
      ENROLLMENT_3 = UUID.randomUUID(),
      ENROLLMENT_OUT = UUID.randomUUID(),
      LESSON_1 = UUID.randomUUID(),
      LESSON_2 = UUID.randomUUID(),
      LESSON_3 = UUID.randomUUID(),
      LESSON_4 = UUID.randomUUID(),
      LESSON_5 = UUID.randomUUID(),
      LESSON_DRAFT = UUID.randomUUID(),
      LESSON_OUTSIDE = UUID.randomUUID(),
      LESSON_DAY_A = UUID.randomUUID(),
      LESSON_DAY_B = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String FROM = "2026-03-01", TO = "2026-03-31", DAILY = "2026-04-06";
  static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;
  @Autowired TeachingQueries reports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "教师报表机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','报表学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','报表别校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'报表课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    for (var pair :
        List.of(
            new Object[] {TEACHER_A, SCHOOL, "张老师"},
            new Object[] {TEACHER_B, SCHOOL, "李老师"},
            new Object[] {TEACHER_IDLE, SCHOOL, "旁观老师"},
            new Object[] {TEACHER_OTHER_SCHOOL, OTHER_SCHOOL, "别校老师"}))
      update(
          "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,?)",
          pair[0],
          TENANT,
          pair[1],
          pair[2]);
    for (var pair : List.of(new Object[] {ROOM_A, "301教室", 30}, new Object[] {ROOM_B, "302教室", 20}))
      update(
          "insert into organization.room(id,tenant_id,school_id,name,capacity,active)"
              + " values (?,?,?,?,?,true)",
          pair[0],
          TENANT,
          SCHOOL,
          pair[1],
          pair[2]);
    for (var pair : List.of(new Object[] {CLASS_A, "报表班甲"}, new Object[] {CLASS_B, "报表班乙"}))
      update(
          "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,status)"
              + " values (?,?,?,?,?,'STARTED')",
          pair[0],
          TENANT,
          SCHOOL,
          CURRICULUM,
          pair[1]);
    for (var pair :
        List.of(
            new Object[] {STUDENT_1, "TR001", "报表学员甲"},
            new Object[] {STUDENT_2, "TR002", "报表学员乙"},
            new Object[] {STUDENT_3, "TR003", "报表学员丙"}))
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id)"
              + " values (?,?,?,?,'FEMALE',?)",
          pair[0],
          TENANT,
          pair[1],
          pair[2],
          SCHOOL);
    for (var pair :
        List.of(
            new Object[] {ENROLLMENT_1, STUDENT_1},
            new Object[] {ENROLLMENT_2, STUDENT_2},
            new Object[] {ENROLLMENT_3, STUDENT_3},
            new Object[] {ENROLLMENT_OUT, STUDENT_2}))
      update(
          "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
              + "price_version_id,curriculum_name,product_name,price,hours,settlement_mode,status)"
              + " values (?,?,?,?,?,?,'报表课程','报表产品','1000.00','10',1,'ACTIVE')",
          pair[0],
          TENANT,
          SCHOOL,
          pair[1],
          UUID.randomUUID(),
          UUID.randomUUID());
    // 甲班两名在班学员、乙班一名；第四行是已离班的历史关系，不计入在班人数。
    for (var pair :
        List.of(
            new Object[] {ENROLLMENT_1, CLASS_A, true},
            new Object[] {ENROLLMENT_2, CLASS_A, true},
            new Object[] {ENROLLMENT_3, CLASS_B, true},
            new Object[] {ENROLLMENT_OUT, CLASS_A, false}))
      update(
          "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active)"
              + " values (?,?,?,'2026-02-01',?)",
          TENANT,
          pair[0],
          pair[1],
          pair[2]);

    lesson(
        LESSON_1,
        CLASS_A,
        LocalDate.of(2026, 3, 2),
        "09:00",
        "10:00",
        TEACHER_A,
        ROOM_A,
        "1.00",
        "CLOSED");
    lesson(
        LESSON_2,
        CLASS_A,
        LocalDate.of(2026, 3, 3),
        "09:00",
        "10:30",
        TEACHER_A,
        ROOM_A,
        "1.50",
        "CLOSED");
    lesson(
        LESSON_3,
        CLASS_B,
        LocalDate.of(2026, 3, 4),
        "14:00",
        "15:00",
        TEACHER_B,
        ROOM_B,
        "1.00",
        "CONFIRMED");
    lesson(
        LESSON_4,
        CLASS_A,
        LocalDate.of(2026, 3, 6),
        "10:00",
        "11:00",
        TEACHER_B,
        ROOM_A,
        "1.00",
        "CLOSED");
    lesson(
        LESSON_5,
        CLASS_A,
        LocalDate.of(2026, 3, 7),
        "09:00",
        "10:00",
        TEACHER_A,
        ROOM_A,
        "1.00",
        "PUBLISHED");
    lesson(
        LESSON_DRAFT,
        CLASS_A,
        LocalDate.of(2026, 3, 5),
        "09:00",
        "10:00",
        TEACHER_A,
        ROOM_A,
        "9.00",
        "DRAFT");
    lesson(
        LESSON_OUTSIDE,
        CLASS_A,
        LocalDate.of(2026, 1, 10),
        "09:00",
        "10:00",
        TEACHER_A,
        ROOM_A,
        "5.00",
        "CLOSED");
    lesson(
        LESSON_DAY_A,
        CLASS_A,
        LocalDate.of(2026, 4, 6),
        "09:00",
        "10:00",
        TEACHER_A,
        ROOM_A,
        "1.00",
        "CLOSED");
    lesson(
        LESSON_DAY_B,
        CLASS_B,
        LocalDate.of(2026, 4, 6),
        "14:00",
        "15:00",
        TEACHER_B,
        ROOM_B,
        "1.00",
        "CLOSED");
    for (var row :
        List.of(
            new Object[] {LESSON_1, ENROLLMENT_1, "PRESENT"},
            new Object[] {LESSON_1, ENROLLMENT_2, "ABSENT"},
            new Object[] {LESSON_2, ENROLLMENT_1, "LATE"},
            new Object[] {LESSON_2, ENROLLMENT_2, "LEAVE"},
            new Object[] {LESSON_2, ENROLLMENT_OUT, "PARTIAL"},
            new Object[] {LESSON_3, ENROLLMENT_3, "PRESENT"}))
      update(
          "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status)"
              + " values (?,?,?,?)",
          TENANT,
          row[0],
          row[1],
          row[2]);
    consumption(UUID.randomUUID(), ENROLLMENT_1, LESSON_1, "1.00", "100.00");
    consumption(UUID.randomUUID(), ENROLLMENT_2, LESSON_2, "1.00", "50.00");
    consumption(UUID.randomUUID(), ENROLLMENT_3, LESSON_3, "1.00", "30.00");
    // 草稿课次上的消费不计入教师业绩。
    consumption(UUID.randomUUID(), ENROLLMENT_1, LESSON_DRAFT, "9.00", "999.00");
    activity(
        "TRAINING", LocalDate.of(2026, 3, 10), "09:00", "10:30", TEACHER_A, "200.00", "RECORDED");
    activity(
        "MEETING", LocalDate.of(2026, 3, 11), "14:00", "15:00", TEACHER_A, "100.00", "RECORDED");
    activity("DUTY", LocalDate.of(2026, 3, 12), "08:00", "09:00", TEACHER_B, "50.00", "RECORDED");
    // 已撤销与区间外的活动都不计。
    activity(
        "OTHER", LocalDate.of(2026, 3, 13), "09:00", "10:00", TEACHER_A, "999.00", "CANCELLED");
    activity("OTHER", LocalDate.of(2026, 1, 20), "09:00", "10:00", TEACHER_A, "999.00", "RECORDED");
    leave(TEACHER_A, LocalDate.of(2026, 3, 16), LocalDate.of(2026, 3, 18), null, null, "APPROVED");
    leave(
        TEACHER_A,
        LocalDate.of(2026, 3, 20),
        LocalDate.of(2026, 3, 20),
        "13:00",
        "17:00",
        "APPROVED");
    // 与区间相交的休假只算相交天数：2 月 27 日到 3 月 2 日 → 3 月 1、2 日共 2 天。
    leave(TEACHER_A, LocalDate.of(2026, 2, 27), LocalDate.of(2026, 3, 2), null, null, "APPROVED");
    leave(TEACHER_B, LocalDate.of(2026, 3, 16), LocalDate.of(2026, 3, 16), null, null, "PENDING");
    leave(TEACHER_B, LocalDate.of(2026, 3, 23), LocalDate.of(2026, 3, 24), null, null, "APPROVED");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var pair :
        Map.of(OPS, loginName("teacher-report-ops"), VIEWER, loginName("teacher-report-viewer"))
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair.getKey(),
          TENANT,
          pair.getValue(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {"TEACHING_READ", "TEACHER_REPORT_READ", "TEACHER_REPORT_EXPORT"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL,
        "TEACHING_READ");
  }

  static void lesson(
      UUID id,
      UUID classId,
      LocalDate day,
      String starts,
      String ends,
      UUID teacher,
      UUID room,
      String hours,
      String status)
      throws Exception {
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,"
            + "ends_at,teacher_name,room_name,topic,hours,status,teacher_id,room_id)"
            + " values (?,?,?,?,?,?,?,?,?,'报表课',?,?,?,?)",
        id,
        TENANT,
        classId,
        CURRICULUM,
        day,
        java.sql.Time.valueOf(starts + ":00"),
        java.sql.Time.valueOf(ends + ":00"),
        teacher.equals(TEACHER_A) ? "张老师" : "李老师",
        room.equals(ROOM_A) ? "301教室" : "302教室",
        new BigDecimal(hours),
        status,
        teacher,
        room);
  }

  static void consumption(UUID id, UUID enrollment, UUID lessonId, String hours, String amount)
      throws Exception {
    update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,lesson_id,hours,amount,"
            + "settlement_mode,price_snapshot,hours_snapshot,source)"
            + " values (?,?,?,?,?,?,2,1000.00,10.00,'LESSON')",
        id,
        TENANT,
        enrollment,
        lessonId,
        new BigDecimal(hours),
        new BigDecimal(amount));
  }

  static void activity(
      String type,
      LocalDate day,
      String starts,
      String ends,
      UUID teacher,
      String pay,
      String status)
      throws Exception {
    update(
        "insert into teaching.teacher_activity(id,tenant_id,school_id,teacher_id,activity_type,"
            + "title,activity_date,starts_at,ends_at,counts_as_teaching,pay_mode,flat_amount,"
            + "pay_amount,status,created_by,request_id,fingerprint)"
            + " values (?,?,?,?,?,'报表活动',?,?,?,false,'FLAT',?,?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        teacher,
        type,
        day,
        java.sql.Time.valueOf(starts + ":00"),
        java.sql.Time.valueOf(ends + ":00"),
        new BigDecimal(pay),
        new BigDecimal(pay),
        status,
        OPS,
        UUID.randomUUID(),
        "0".repeat(64));
  }

  static void leave(
      UUID teacher, LocalDate from, LocalDate to, String starts, String ends, String status)
      throws Exception {
    var approved = status.equals("APPROVED");
    update(
        "insert into teaching.teacher_leave_request(tenant_id,school_id,teacher_id,leave_type,"
            + "starts_on,ends_on,starts_at,ends_at,reason,status,decided_by,decided_at,created_by,"
            + "request_id,fingerprint) values (?,?,?,'PERSONAL',?,?,?,?,'报表休假',?,?,?,?,?,?)",
        TENANT,
        SCHOOL,
        teacher,
        from,
        to,
        starts == null ? null : java.sql.Time.valueOf(starts + ":00"),
        ends == null ? null : java.sql.Time.valueOf(ends + ":00"),
        status,
        approved ? OPS : null,
        approved ? java.time.OffsetDateTime.now() : null,
        OPS,
        UUID.randomUUID(),
        "1".repeat(64));
  }

  static String loginName(String base) {
    return base + "-" + TENANT.toString().substring(0, 8);
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  static long scalar(String sql, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      var result = statement.executeQuery();
      if (!result.next()) throw new IllegalStateException("没有结果");
      return result.getLong(1);
    }
  }

  TeachingQueries.TeacherAchievementReport achievement(UUID teacherId) {
    return asActor(OPS, () -> reports.teacherAchievementReport(SCHOOL, FROM, TO, teacherId));
  }

  TeachingQueries.TeacherAchievementRow achievementOf(UUID teacherId) {
    return achievement(null).teachers().stream()
        .filter(row -> teacherId.equals(row.teacherId()))
        .findFirst()
        .orElseThrow();
  }

  TeachingQueries.TeacherWorkloadRow workloadOf(UUID teacherId) {
    return asActor(OPS, () -> reports.teacherWorkloadReport(SCHOOL, FROM, TO, null))
        .teachers()
        .stream()
        .filter(row -> teacherId.equals(row.teacherId()))
        .findFirst()
        .orElseThrow();
  }

  HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> postForm(HttpClient client, String path, String data, String token)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(data)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpClient loggedIn(String login) throws Exception {
    var client = client();
    var token = JSON.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body = "username=" + loginName(login) + "&password=" + PASSWORD;
    assertThat(postForm(client, "/api/session/login", body, token).statusCode()).isEqualTo(204);
    return client;
  }

  @Test
  @Order(18)
  void dailyIncludesOnlyRecordedActivitiesAndApprovedLeaveOnRequest() {
    var activity =
        asActor(
            OPS, () -> reports.teacherDailySchedule(SCHOOL, "2026-03-10", TEACHER_A, true, false));
    assertThat(activity.lessons())
        .extracting(TeachingQueries.TeacherDailyLesson::status)
        .contains("ACTIVITY");
    assertThat(
            asActor(
                OPS,
                () -> reports.exportTeacherDailyCsv(SCHOOL, "2026-03-17", TEACHER_A, false, true)))
        .contains("全天", "教师休假");
    assertThat(
            asActor(
                OPS,
                () -> reports.exportTeacherDailyCsv(SCHOOL, "2026-03-13", TEACHER_A, true, true)))
        .doesNotContain("教师活动");
    assertThat(asActor(OPS, () -> reports.exportTeacherDailyCsv(SCHOOL, "2026-03-10", TEACHER_A)))
        .doesNotContain("教师活动");
  }

  @Test
  @Order(19)
  void unlinkedLessonsStaySeparateWithoutInflatingTeacherCount() throws Exception {
    update("update teaching.lesson set teacher_id=null where id=?", LESSON_1);
    try {
      var day = "2026-03-02";
      var schedule = asActor(OPS, () -> reports.teacherDailySchedule(SCHOOL, day, null));
      assertThat(schedule.teacherCount())
          .isEqualTo(
              (int)
                  schedule.lessons().stream()
                      .map(TeachingQueries.TeacherDailyLesson::teacherId)
                      .filter(java.util.Objects::nonNull)
                      .distinct()
                      .count());
      assertThat(achievement(null).teachers())
          .filteredOn(t -> t.teacherId() == null)
          .singleElement()
          .satisfies(t -> assertThat(t.teacherName()).isEqualTo("未关联教师"));
    } finally {
      update("update teaching.lesson set teacher_id=? where id=?", TEACHER_A, LESSON_1);
    }
  }

  @Test
  @Order(20)
  void actualTeacherOwnsReportsAndDailySchedule() throws Exception {
    update(
        "update teaching.lesson set actual_teacher_id=?,actual_teacher_name='李老师' where id=?",
        TEACHER_B,
        LESSON_1);
    try {
      var day = "2026-03-02";
      assertThat(asActor(OPS, () -> reports.teacherDailySchedule(SCHOOL, day, TEACHER_B)).lessons())
          .extracting(TeachingQueries.TeacherDailyLesson::lessonId)
          .contains(LESSON_1);
      assertThat(
              asActor(OPS, () -> reports.teacherWorkloadReport(SCHOOL, day, day, TEACHER_B))
                  .teachers())
          .isNotEmpty();
      assertThat(
              asActor(OPS, () -> reports.teacherAchievementReport(SCHOOL, day, day, TEACHER_A))
                  .teachers())
          .allMatch(t -> t.lessons() == 0);
      assertThat(asActor(OPS, () -> reports.myAchievements(FROM, TO))).isEmpty();
    } finally {
      update(
          "update teaching.lesson set actual_teacher_id=null,actual_teacher_name=null where id=?",
          LESSON_1);
    }
  }

  @Test
  @Order(1)
  void achievementAggregatesLessonsHoursStudentsAndAmounts() {
    var report = achievement(null);
    assertThat(report.from()).isEqualTo(FROM);
    assertThat(report.to()).isEqualTo(TO);
    assertThat(report.teachers())
        .extracting(TeachingQueries.TeacherAchievementRow::teacherName)
        .containsExactly("张老师", "李老师");
    var a = achievementOf(TEACHER_A);
    assertThat(a.lessons()).isEqualTo(3);
    assertThat(a.hours()).isEqualTo("3.50");
    assertThat(a.students()).isEqualTo(2);
    assertThat(a.consumptionAmount()).isEqualTo("150.00");
    assertThat(a.activityPay()).isEqualTo("300.00");
    var b = achievementOf(TEACHER_B);
    assertThat(b.lessons()).isEqualTo(2);
    assertThat(b.hours()).isEqualTo("2.00");
    assertThat(b.students()).isEqualTo(3);
    assertThat(b.consumptionAmount()).isEqualTo("30.00");
    assertThat(b.activityPay()).isEqualTo("50.00");
    // 无任何数据的教师不出现在报表里。
    assertThat(report.teachers())
        .extracting(TeachingQueries.TeacherAchievementRow::teacherId)
        .doesNotContain(TEACHER_IDLE);
  }

  @Test
  @Order(2)
  void attendanceRateCountsPresentAndLateOverRecorded() {
    var a = achievementOf(TEACHER_A);
    // 甲：L1 PRESENT+ABSENT、L2 LATE+PARTIAL，请假不计入分母 → 2/4。
    assertThat(a.attendancePresent()).isEqualTo(2);
    assertThat(a.attendanceRecorded()).isEqualTo(4);
    assertThat(a.attendanceRate()).isEqualTo("50.00");
    var b = achievementOf(TEACHER_B);
    assertThat(b.attendancePresent()).isEqualTo(1);
    assertThat(b.attendanceRecorded()).isEqualTo(1);
    assertThat(b.attendanceRate()).isEqualTo("100.00");
    var idle = asActor(OPS, () -> reports.teacherAchievementReport(SCHOOL, FROM, TO, TEACHER_IDLE));
    assertThat(idle.teachers()).isEmpty();
  }

  @Test
  @Order(3)
  void consumptionFollowsLessonTeacherAndIgnoresDraft() {
    assertThat(achievementOf(TEACHER_A).consumptionAmount()).isEqualTo("150.00");
    assertThat(achievementOf(TEACHER_B).consumptionAmount()).isEqualTo("30.00");
    var total =
        achievement(null).teachers().stream()
            .map(TeachingQueries.TeacherAchievementRow::consumptionAmount)
            .map(BigDecimal::new)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    assertThat(total).isEqualByComparingTo("180.00");
  }

  @Test
  @Order(4)
  void workloadAddsActivityMinutesAndApprovedLeaveHours() {
    var a = workloadOf(TEACHER_A);
    assertThat(a.lessons()).isEqualTo(3);
    assertThat(a.hours()).isEqualTo("3.50");
    assertThat(a.activityMinutes()).isEqualTo(150);
    assertThat(a.activityPay()).isEqualTo("300.00");
    // 整日 3 天 24 小时 + 半天 4 小时 + 跨月相交 2 天 16 小时。
    assertThat(a.leaveHours()).isEqualTo("44.00");
    var b = workloadOf(TEACHER_B);
    assertThat(b.activityMinutes()).isEqualTo(60);
    assertThat(b.activityPay()).isEqualTo("50.00");
    // 待审批的 1 天假不计，已批准的 2 天计 16 小时。
    assertThat(b.leaveHours()).isEqualTo("16.00");
  }

  @Test
  @Order(5)
  void teacherFilterNarrowsBothReports() {
    var only = asActor(OPS, () -> reports.teacherAchievementReport(SCHOOL, FROM, TO, TEACHER_A));
    assertThat(only.teachers()).hasSize(1);
    assertThat(only.teachers().get(0).teacherId()).isEqualTo(TEACHER_A);
    var workload = asActor(OPS, () -> reports.teacherWorkloadReport(SCHOOL, FROM, TO, TEACHER_B));
    assertThat(workload.teachers()).hasSize(1);
    assertThat(workload.teachers().get(0).teacherName()).isEqualTo("李老师");
  }

  @Test
  @Order(6)
  void dailyScheduleListsBothTeachersWithRosterCounts() {
    var day = asActor(OPS, () -> reports.teacherDailySchedule(SCHOOL, DAILY, null));
    assertThat(day.day()).isEqualTo(DAILY);
    assertThat(day.total()).isEqualTo(2);
    assertThat(day.teacherCount()).isEqualTo(2);
    assertThat(day.lessons())
        .extracting(TeachingQueries.TeacherDailyLesson::teacherName)
        .containsExactly("张老师", "李老师");
    var first = day.lessons().get(0);
    assertThat(first.className()).isEqualTo("报表班甲");
    assertThat(first.roomName()).isEqualTo("301教室");
    assertThat(first.startsAt()).isEqualTo("09:00");
    assertThat(first.endsAt()).isEqualTo("10:00");
    assertThat(first.status()).isEqualTo("CLOSED");
    assertThat(first.students()).isEqualTo(2);
    var second = day.lessons().get(1);
    assertThat(second.className()).isEqualTo("报表班乙");
    assertThat(second.roomName()).isEqualTo("302教室");
    assertThat(second.students()).isEqualTo(1);
    var only = asActor(OPS, () -> reports.teacherDailySchedule(SCHOOL, DAILY, TEACHER_B));
    assertThat(only.total()).isEqualTo(1);
    assertThat(only.lessons().get(0).teacherName()).isEqualTo("李老师");
  }

  @Test
  @Order(7)
  void dailyExportCarriesBomHeaderAndRecordsAudit() throws Exception {
    var csv = asActor(OPS, () -> reports.exportTeacherDailyCsv(SCHOOL, DAILY, null));
    assertThat(csv).startsWith("\ufeff");
    assertThat(csv).contains("日期,开始时间,结束时间,教师,班级,教室,状态,学员数");
    assertThat(csv).contains("2026-04-06,09:00,10:00,张老师,报表班甲,301教室,CLOSED,2");
    assertThat(csv).contains("2026-04-06,14:00,15:00,李老师,报表班乙,302教室,CLOSED,1");
    assertThat(
            scalar(
                "select count(*) from audit.query_event where tenant_id=? and"
                    + " action='TEACHER_REPORT_EXPORTED' and domain='TEACHER_DAILY'",
                TENANT))
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  @Order(8)
  void emptyRangesReturnEmptyCollections() {
    var report =
        asActor(
            OPS, () -> reports.teacherAchievementReport(SCHOOL, "2025-01-01", "2025-01-31", null));
    assertThat(report.teachers()).isEmpty();
    var workload =
        asActor(OPS, () -> reports.teacherWorkloadReport(SCHOOL, "2025-01-01", "2025-01-31", null));
    assertThat(workload.teachers()).isEmpty();
    var day = asActor(OPS, () -> reports.teacherDailySchedule(SCHOOL, "2025-01-15", null));
    assertThat(day.lessons()).isEmpty();
    assertThat(day.teacherCount()).isZero();
    assertThat(day.total()).isZero();
  }

  @Test
  @Order(9)
  void rangeAndDateValidationRejectsOversizedOrMalformedInput() {
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.teacherAchievementReport(SCHOOL, "2026-01-01", "2027-01-02", null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("1 至 366 天");
    assertThatThrownBy(
            () -> asActor(OPS, () -> reports.teacherWorkloadReport(SCHOOL, "2026-3-1", TO, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("日期格式无效");
    assertThatThrownBy(
            () -> asActor(OPS, () -> reports.teacherDailySchedule(SCHOOL, "2026-13-01", null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("日期格式无效");
  }

  @Test
  @Order(10)
  void foreignTeacherIsRejected() {
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> reports.teacherAchievementReport(SCHOOL, FROM, TO, TEACHER_OTHER_SCHOOL)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("教师不存在或不属于该学校");
  }

  @Test
  @Order(11)
  void permissionGateBlocksMissingActionAndAnonymous() throws Exception {
    assertThatThrownBy(
            () -> asActor(VIEWER, () -> reports.teacherAchievementReport(SCHOOL, FROM, TO, null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(VIEWER, () -> reports.exportTeacherDailyCsv(SCHOOL, DAILY, null)))
        .isInstanceOf(AccessDeniedException.class);
    var path =
        "/api/teaching/reports/teacher-achievement?schoolId="
            + SCHOOL
            + "&from="
            + FROM
            + "&to="
            + TO;
    assertThat(get(client(), path).statusCode()).isEqualTo(401);
    var ops = loggedIn("teacher-report-ops");
    var ok = get(ops, path);
    assertThat(ok.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(ok.body()).get("teachers").size()).isEqualTo(2);
    assertThat(
            get(
                    ops,
                    "/api/teaching/reports/teacher-daily/export?schoolId="
                        + SCHOOL
                        + "&date="
                        + DAILY)
                .body())
        .startsWith("\ufeff");
    var viewer = loggedIn("teacher-report-viewer");
    assertThat(get(viewer, path).statusCode()).isEqualTo(403);
    assertThat(
            get(
                    viewer,
                    "/api/teaching/reports/teacher-daily/export?schoolId="
                        + SCHOOL
                        + "&date="
                        + DAILY)
                .statusCode())
        .isEqualTo(403);
  }

  @Test
  @Order(12)
  void queriesAreRecordedInAuditQueryEvent() throws Exception {
    achievement(null);
    assertThat(
            scalar(
                "select count(*) from audit.query_event where tenant_id=? and"
                    + " action='TEACHER_REPORT_QUERIED' and domain='TEACHER_ACHIEVEMENT'",
                TENANT))
        .isGreaterThanOrEqualTo(1);
    asActor(OPS, () -> reports.teacherWorkloadReport(SCHOOL, FROM, TO, null));
    assertThat(
            scalar(
                "select count(*) from audit.query_event where tenant_id=? and"
                    + " action='TEACHER_REPORT_QUERIED' and domain='TEACHER_WORKLOAD'",
                TENANT))
        .isGreaterThanOrEqualTo(1);
    asActor(OPS, () -> reports.teacherDailySchedule(SCHOOL, DAILY, null));
    assertThat(
            scalar(
                "select count(*) from audit.query_event where tenant_id=? and"
                    + " action='TEACHER_REPORT_QUERIED' and domain='TEACHER_DAILY'",
                TENANT))
        .isGreaterThanOrEqualTo(1);
  }
}
