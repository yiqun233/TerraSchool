package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.sql.Connection;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.SchoolSupport;
import org.teraschool.teaching.api.TeachingDigestOperations;
import org.teraschool.teaching.api.TeachingDigestOperations.*;

/**
 * 日课表定时推送（F18-01）：当日有课教师收到课表、重复触发幂等、关闭开关不再推送、配置读写与默认口径。
 *
 * <p>旧系统 F18-01 的 daily_cs_send（#7104 DailyCSSendManager）把当日课表发给顾问；新口径默认发给
 * 当日有课的教师，顾问按校配置纳入，事件键带学校与业务日期保证同一账号同一天只收到一次。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class DailyDigestTest {
  // 定时扫描覆盖整个租户，在手动推送和默认配置用例后执行。
  @Test
  @org.junit.jupiter.api.Order(Integer.MAX_VALUE)
  void scheduledSweepSkipsTeachersInAdvisorOnlyMode() throws Exception {
    asActor(
        OPS,
        () ->
            digest.save(
                new SaveDailyDigestSetting(
                    DISABLED_SCHOOL, true, "00:00", "ADVISOR", UUID.randomUUID())));
    digest.dispatchDue(TENANT, TODAY.toString());
    assertThat(asActor(OPS, () -> digest.setting(DISABLED_SCHOOL)).lastDigestDay().toString())
        .isEqualTo(TODAY.toString());
    assertThat(notificationsOf(ACCOUNT_C, DISABLED_SCHOOL)).isEmpty();
    assertThat(digest.dispatchDue(TENANT, TODAY.toString()).notifications()).isZero();
  }

  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  static final LocalDate TODAY = LocalDate.now(ZONE);
  static final UUID TENANT = UUID.randomUUID(),
      ACTIVE_SCHOOL = UUID.randomUUID(),
      IDEMPOTENT_SCHOOL = UUID.randomUUID(),
      DISABLED_SCHOOL = UUID.randomUUID(),
      DEFAULT_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      TEACHER_A = UUID.randomUUID(),
      TEACHER_B = UUID.randomUUID(),
      TEACHER_C = UUID.randomUUID(),
      ACCOUNT_A = UUID.randomUUID(),
      ACCOUNT_B = UUID.randomUUID(),
      ACCOUNT_C = UUID.randomUUID();

  @Autowired TeachingDigestOperations digest;
  @Autowired SchoolSupport support;

  @Test
  void schoolSupportChecksSchoolAndAssignee() {
    var id = UUID.randomUUID();
    asActor(
        ACCOUNT_A,
        () -> {
          support.change(new SchoolSupport.Change(ACTIVE_SCHOOL, id, null, "CREATE", null, "课表疑问"));
          return true;
        });
    var board = asActor(ACCOUNT_A, () -> support.board(ACTIVE_SCHOOL));
    assertThat(board.tickets()).hasSize(1);
    assertThat(board.tickets().getFirst().author()).isEqualTo("日课表A班老师");
    assertThat(board.tickets().getFirst().events().getFirst().actor()).isEqualTo("日课表A班老师");
    assertThat(board.handlers()).isEmpty();
    assertThat(asActor(OPS, () -> support.board(ACTIVE_SCHOOL)).handlers())
        .containsExactly(new SchoolSupport.Person(OPS, "本校教务"));
    assertThatThrownBy(() -> asActor(ACCOUNT_B, () -> support.board(ACTIVE_SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    ACCOUNT_A,
                    () -> {
                      support.change(
                          new SchoolSupport.Change(
                              ACTIVE_SCHOOL, id, 0L, "ASSIGN", ACCOUNT_A, "指派"));
                      return true;
                    }))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void smsChecksAccess() throws Exception {
    assertThat(asActor(OPS, () -> support.sms(ACTIVE_SCHOOL, null))).isEmpty();
    update(
        "insert into teaching.lesson_reschedule(tenant_id,lesson_id,actor_id,request_id,"
            + "old_lesson_date,old_starts_at,old_ends_at,new_lesson_date,new_starts_at,new_ends_at,reason)"
            + " select tenant_id,id,?,uuidv7(),lesson_date-1,starts_at,ends_at,lesson_date,starts_at,ends_at,'校验教师名'"
            + " from teaching.lesson where teacher_id=?",
        OPS,
        TEACHER_A);
    assertThat(asActor(OPS, () -> support.sms(ACTIVE_SCHOOL, null)))
        .extracting(SchoolSupport.SmsItem::teacher)
        .containsExactly("日课表A班老师", "日课表A班老师");
    assertThatThrownBy(() -> asActor(ACCOUNT_A, () -> support.sms(ACTIVE_SCHOOL, null)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
    // 用例手工触发推送，关掉定时扫描避免与断言的计数竞争。
    r.add("teraschool.teaching.daily-digest.enabled", () -> "false");
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "日课表机构");
    for (var school : List.of(ACTIVE_SCHOOL, IDEMPOTENT_SCHOOL, DISABLED_SCHOOL, DEFAULT_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          school,
          TENANT,
          school,
          "日课表学校" + school.toString().substring(0, 4));
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'日课表课程')",
        CURRICULUM,
        TENANT,
        ACTIVE_SCHOOL);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    // 登录名在租户之间也要求唯一，带随机租户前缀才能在同一库上反复跑。
    var suffix = TENANT.toString().substring(0, 8);
    for (var pair :
        List.of(
            new Object[] {OPS, "digest-ops-" + suffix},
            new Object[] {ACCOUNT_A, "digest-a-" + suffix},
            new Object[] {ACCOUNT_B, "digest-b-" + suffix},
            new Object[] {ACCOUNT_C, "digest-c-" + suffix}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair[0],
          TENANT,
          pair[1],
          encoder.encode(UUID.randomUUID().toString()));
    for (var permission :
        List.of(
            new Object[] {OPS, ACTIVE_SCHOOL, "TEACHING_MAINTAIN"},
            new Object[] {OPS, ACTIVE_SCHOOL, "TEACHING_READ"},
            new Object[] {OPS, IDEMPOTENT_SCHOOL, "TEACHING_MAINTAIN"},
            new Object[] {OPS, DISABLED_SCHOOL, "TEACHING_MAINTAIN"},
            new Object[] {OPS, DEFAULT_SCHOOL, "TEACHING_MAINTAIN"},
            new Object[] {ACCOUNT_A, ACTIVE_SCHOOL, "TEACHING_SELF_READ"},
            new Object[] {ACCOUNT_B, IDEMPOTENT_SCHOOL, "TEACHING_SELF_READ"},
            new Object[] {ACCOUNT_C, DISABLED_SCHOOL, "TEACHING_SELF_READ"}))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          permission[0],
          permission[1],
          permission[2]);
    seedTeacherWithLessons(UUID.randomUUID(), null, ACTIVE_SCHOOL, "其他班", 1);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        ACTIVE_SCHOOL,
        "本校教务",
        OPS);
    seedTeacherWithLessons(TEACHER_A, ACCOUNT_A, ACTIVE_SCHOOL, "日课表A班", 2);
    seedTeacherWithLessons(TEACHER_B, ACCOUNT_B, IDEMPOTENT_SCHOOL, "日课表B班", 1);
    seedTeacherWithLessons(TEACHER_C, ACCOUNT_C, DISABLED_SCHOOL, "日课表C班", 1);
  }

  /** 造一位绑定登录账号的教师，并在本校放若干节当日已发布课次。 */
  static void seedTeacherWithLessons(
      UUID teacher, UUID account, UUID school, String className, int lessons) throws Exception {
    var employee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        employee,
        TENANT,
        school,
        className + "老师",
        account);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,employee_id,name) values (?,?,?,?,?)",
        teacher,
        TENANT,
        school,
        employee,
        className + "老师");
    var classId = UUID.randomUUID();
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        classId,
        TENANT,
        school,
        CURRICULUM,
        className);
    for (var index = 0; index < lessons; index++)
      update(
          "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,"
              + "ends_at,teacher_name,teacher_id,topic,hours,status)"
              + " values (?,?,?,?,?::date,?::time,?::time,?,?,?,1.00,'PUBLISHED')",
          UUID.randomUUID(),
          TENANT,
          classId,
          CURRICULUM,
          TODAY.toString(),
          String.format("%02d:00", 9 + index),
          String.format("%02d:00", 10 + index),
          className + "老师",
          teacher,
          className + "第" + (index + 1) + "课");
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

  static String eventKey(UUID school) {
    return "TEACHER_DAILY_DIGEST:" + school + ":" + TODAY;
  }

  static List<String> notificationsOf(UUID account, UUID school) throws Exception {
    var titles = new ArrayList<String>();
    try (Connection c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select title,body,business_url from teaching.notification where tenant_id=? and event_key=?"
                    + " and recipient_account_id=?")) {
      s.setObject(1, TENANT);
      s.setString(2, eventKey(school));
      s.setObject(3, account);
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next())
          titles.add(
              rs.getString("title")
                  + "|"
                  + rs.getString("body")
                  + "|"
                  + rs.getString("business_url"));
      }
    }
    return titles;
  }

  static long countNotifications(String eventKey) throws Exception {
    try (Connection c = EngineeringTest.admin();
        var s =
            c.prepareStatement("select count(*) from teaching.notification where event_key=?")) {
      s.setString(1, eventKey);
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  @Test
  void teacherWithLessonsTodayReceivesDigestOnce() throws Exception {
    var first = asActor(OPS, () -> digest.run(ACTIVE_SCHOOL, UUID.randomUUID()));
    assertThat(first.disabled()).isFalse();
    assertThat(first.schools()).isEqualTo(1);
    assertThat(first.lessons()).isEqualTo(3);
    assertThat(first.notifications()).isEqualTo(1);

    var received = notificationsOf(ACCOUNT_A, ACTIVE_SCHOOL);
    assertThat(received).hasSize(1);
    assertThat(received.get(0))
        .contains("今日课表（" + TODAY + "）")
        .contains("日课表A班第1课")
        .doesNotContain("其他班")
        .contains("/timetable?schoolId=" + ACTIVE_SCHOOL);

    // 同一天重复触发：不再投递，库里仍只有一条。
    var second = asActor(OPS, () -> digest.run(ACTIVE_SCHOOL, UUID.randomUUID()));
    assertThat(second.disabled()).isTrue();
    assertThat(second.notifications()).isZero();
    assertThat(notificationsOf(ACCOUNT_A, ACTIVE_SCHOOL)).hasSize(1);
  }

  @Test
  void repeatedRunIsIdempotentForSameDay() throws Exception {
    var first = asActor(OPS, () -> digest.run(IDEMPOTENT_SCHOOL, UUID.randomUUID()));
    assertThat(first.notifications()).isEqualTo(1);
    var second = asActor(OPS, () -> digest.run(IDEMPOTENT_SCHOOL, UUID.randomUUID()));
    assertThat(second.disabled()).isTrue();
    assertThat(countNotifications(eventKey(IDEMPOTENT_SCHOOL))).isEqualTo(1);
  }

  @Test
  void disabledSettingSkipsDelivery() throws Exception {
    var saved =
        asActor(
            OPS,
            () ->
                digest.save(
                    new SaveDailyDigestSetting(
                        DISABLED_SCHOOL, false, "20:00", "TEACHER", UUID.randomUUID())));
    assertThat(saved.enabled()).isFalse();
    var run = asActor(OPS, () -> digest.run(DISABLED_SCHOOL, UUID.randomUUID()));
    assertThat(run.disabled()).isTrue();
    assertThat(run.notifications()).isZero();
    assertThat(countNotifications(eventKey(DISABLED_SCHOOL))).isZero();
  }

  @Test
  void settingReadsDefaultsAndSavesConfiguration() {
    var defaults = asActor(OPS, () -> digest.setting(DEFAULT_SCHOOL));
    assertThat(defaults.enabled()).isTrue();
    assertThat(defaults.digestTime()).isEqualTo("20:00");
    assertThat(defaults.recipients()).isEqualTo("TEACHER");
    assertThat(defaults.lastDigestDay()).isNull();

    var saved =
        asActor(
            OPS,
            () ->
                digest.save(
                    new SaveDailyDigestSetting(
                        DEFAULT_SCHOOL, true, "19:30", "BOTH", UUID.randomUUID())));
    assertThat(saved.digestTime()).isEqualTo("19:30");
    assertThat(saved.recipients()).isEqualTo("BOTH");
    assertThat(saved.version()).isPositive();
    assertThat(asActor(OPS, () -> digest.setting(DEFAULT_SCHOOL)).digestTime()).isEqualTo("19:30");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        digest.save(
                            new SaveDailyDigestSetting(
                                DEFAULT_SCHOOL, true, "25:99", "TEACHER", UUID.randomUUID()))))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
