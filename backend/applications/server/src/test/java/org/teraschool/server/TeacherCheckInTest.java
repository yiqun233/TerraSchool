package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.teaching.api.TeacherAttendanceOperations;
import org.teraschool.teaching.api.TeacherAttendanceOperations.*;
import org.teraschool.teaching.api.TeacherSelfUnavailableException;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 教师签到与员工考勤台账（G02-01）：签到幂等、迟到判定、台账自动结算、更正留痕、申诉通过改写台账与未授权拒绝。
 *
 * <p>口径按旧系统 kq_processor（#5403）与 kq_record（#3404）：签到只记时间与来源，不做定位校验；课次开始后 按签到时间与课次开始时间结算「准时 / 迟到 /
 * 未签到」，未签到不阻断上课；更正与申诉通过都保留处理人与原因。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TeacherCheckInTest {
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  static final LocalDate TODAY = LocalDate.now(ZONE);
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CLASS = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      TEACHER2 = UUID.randomUUID(),
      SELF = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID();

  @Autowired TeacherAttendanceOperations attendance;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
    // 定时推送在本类关闭：签到用例不应被日课表任务的抽查写库干扰。
    r.add("teraschool.teaching.daily-digest.enabled", () -> "false");
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "考勤机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','考勤学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'考勤课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,'考勤班')",
        CLASS,
        TENANT,
        SCHOOL,
        CURRICULUM);
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    // 登录名在租户之间也要求唯一，带随机租户前缀才能在同一库上反复跑。
    var suffix = TENANT.toString().substring(0, 8);
    for (var pair :
        List.of(
            new Object[] {SELF, "attend-self-" + suffix},
            new Object[] {OPS, "attend-ops-" + suffix},
            new Object[] {OUTSIDER, "attend-outsider-" + suffix},
            new Object[] {NOBODY, "attend-nobody-" + suffix}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair[0],
          TENANT,
          pair[1],
          encoder.encode(UUID.randomUUID().toString()));
    // SELF 绑定教师档案；OUTSIDER 有签到权限但没有教师档案，NOBODY 没有任何教务权限。
    var selfEmployee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        selfEmployee,
        TENANT,
        SCHOOL,
        "签到老师",
        SELF);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,employee_id,name) values (?,?,?,?,?)",
        TEACHER,
        TENANT,
        SCHOOL,
        selfEmployee,
        "签到老师");
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name) values (?,?,?,'同校另一位老师')",
        TEACHER2,
        TENANT,
        SCHOOL);
    for (var permission :
        List.of(
            new Object[] {SELF, "TEACHING_CHECK_IN"},
            new Object[] {SELF, "TEACHING_SELF_READ"},
            new Object[] {OPS, "TEACHING_ATTENDANCE_READ"},
            new Object[] {OPS, "TEACHING_ATTENDANCE_MAINTAIN"},
            new Object[] {OUTSIDER, "TEACHING_CHECK_IN"},
            new Object[] {OUTSIDER, "TEACHING_SELF_READ"}))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          permission[0],
          SCHOOL,
          permission[1]);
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

  /** 直接落一条已发布课次：签到与台账只认 lesson.teacher_id，故显式写入。 */
  UUID newLesson(UUID teacher, String start, String end) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,"
            + "teacher_name,teacher_id,topic,hours,status)"
            + " values (?,?,?,?,?::date,?::time,?::time,?,?,'考勤课',1.00,'PUBLISHED')",
        id,
        TENANT,
        CLASS,
        CURRICULUM,
        TODAY.toString(),
        start,
        end,
        "签到老师",
        teacher);
    return id;
  }

  TeacherAttendanceRow rowOf(UUID teacher, UUID lessonId) {
    return asActor(
            OPS,
            () -> attendance.teacherAttendance(SCHOOL, TODAY.toString(), TODAY.toString(), teacher))
        .rows()
        .stream()
        .filter(row -> row.lessonId().equals(lessonId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("台账缺少课次 " + lessonId));
  }

  @Test
  void lateCheckInIsRecordedOnceAndMarksLate() throws Exception {
    var lesson = newLesson(TEACHER, "09:00", "10:00");
    var requestId = UUID.randomUUID();
    var first =
        asActor(
            SELF, () -> attendance.checkIn(lesson, new LessonCheckIn(TODAY + " 09:05", requestId)));
    assertThat(first.status()).isEqualTo("LATE");
    assertThat(first.lateMinutes()).isEqualTo(5);
    assertThat(first.source()).isEqualTo("TEACHER");
    assertThat(first.teacherName()).isEqualTo("签到老师");
    assertThat(first.className()).isEqualTo("考勤班");

    // 同一请求号重放返回首次结果；换一个请求号重复签到也返回同一条签到。
    var replay =
        asActor(
            SELF, () -> attendance.checkIn(lesson, new LessonCheckIn(TODAY + " 09:05", requestId)));
    assertThat(replay.id()).isEqualTo(first.id());
    var again =
        asActor(
            SELF,
            () ->
                attendance.checkIn(lesson, new LessonCheckIn(TODAY + " 09:40", UUID.randomUUID())));
    assertThat(again.id()).isEqualTo(first.id());
    assertThat(again.lateMinutes()).isEqualTo(5);

    var row = rowOf(TEACHER, lesson);
    assertThat(row.result()).isEqualTo("LATE");
    assertThat(row.lateMinutes()).isEqualTo(5);
    assertThat(row.source()).isEqualTo("AUTO");
  }

  @Test
  void checkInBeforeStartCountsOnTime() throws Exception {
    var lesson = newLesson(TEACHER, "14:00", "15:00");
    var view =
        asActor(
            SELF,
            () ->
                attendance.checkIn(lesson, new LessonCheckIn(TODAY + " 13:50", UUID.randomUUID())));
    assertThat(view.status()).isEqualTo("ON_TIME");
    assertThat(view.lateMinutes()).isZero();
    assertThat(rowOf(TEACHER, lesson).result()).isEqualTo("ON_TIME");
  }

  @Test
  void ledgerListsAbsentLessonsAndSummarisesResults() throws Exception {
    // 台账只为「已开始」的课次自动补未签到行，课次时段不能写死在将来时间，否则凌晨跑测试会查不到。
    var lesson = newLesson(TEACHER2, "00:00", "01:00");
    var ledger =
        asActor(
            OPS,
            () ->
                attendance.teacherAttendance(SCHOOL, TODAY.toString(), TODAY.toString(), TEACHER2));
    assertThat(ledger.rows()).hasSize(1);
    assertThat(ledger.rows().get(0).lessonId()).isEqualTo(lesson);
    assertThat(ledger.rows().get(0).result()).isEqualTo("ABSENT");
    assertThat(ledger.absent()).isEqualTo(1);
    assertThat(ledger.onTime()).isZero();
    assertThat(ledger.late()).isZero();

    var mine =
        asActor(SELF, () -> attendance.myCheckIns(SCHOOL, TODAY.toString(), TODAY.toString()));
    assertThat(mine).anySatisfy(row -> assertThat(row.status()).isNotBlank());
  }

  @Test
  void correctionKeepsTrailAndRejectsStaleVersion() throws Exception {
    var lesson = newLesson(TEACHER, "10:00", "11:00");
    asActor(
        SELF,
        () -> attendance.checkIn(lesson, new LessonCheckIn(TODAY + " 10:20", UUID.randomUUID())));
    var before = rowOf(TEACHER, lesson);
    assertThat(before.result()).isEqualTo("LATE");

    var corrected =
        asActor(
            OPS,
            () ->
                attendance.correct(
                    before.id(),
                    new CorrectTeacherAttendance(
                        "ON_TIME", "教师举证网络中断", before.version(), UUID.randomUUID())));
    assertThat(corrected.result()).isEqualTo("ON_TIME");
    assertThat(corrected.source()).isEqualTo("MANUAL");
    assertThat(corrected.correctionReason()).isEqualTo("教师举证网络中断");
    assertThat(corrected.correctedBy()).isEqualTo(OPS.toString());
    assertThat(corrected.correctedAt()).isNotBlank();
    assertThat(corrected.version()).isEqualTo(before.version() + 1);

    var stale =
        assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        attendance.correct(
                            before.id(),
                            new CorrectTeacherAttendance(
                                "ABSENT", "过期版本", before.version(), UUID.randomUUID()))));
    stale.isInstanceOf(TeachingConflict.class);
    assertThat(((TeachingConflict) stale.actual()).getMessage())
        .contains("TEACHER_ATTENDANCE_VERSION_CONFLICT");
  }

  @Test
  void approvedAppealRewritesLedgerAndKeepsPendingValueUntilDecided() throws Exception {
    var lesson = newLesson(TEACHER, "11:00", "12:00");
    asActor(
        SELF,
        () -> attendance.checkIn(lesson, new LessonCheckIn(TODAY + " 11:10", UUID.randomUUID())));
    var before = rowOf(TEACHER, lesson);
    assertThat(before.result()).isEqualTo("LATE");

    var appeal =
        asActor(
            SELF,
            () ->
                attendance.appeal(
                    new CreateAttendanceAppeal(
                        SCHOOL,
                        lesson,
                        "实际 11:00 已到校，系统时间异常",
                        "签到截图",
                        "ON_TIME",
                        UUID.randomUUID())));
    assertThat(appeal.status()).isEqualTo("PENDING");
    assertThat(appeal.currentResult()).isEqualTo("LATE");
    assertThat(appeal.requestedResult()).isEqualTo("ON_TIME");
    // 申诉待处理期间台账保留原值，只标出待处理。
    assertThat(rowOf(TEACHER, lesson).result()).isEqualTo("LATE");
    assertThat(rowOf(TEACHER, lesson).appealPending()).isTrue();

    var duplicate =
        assertThatThrownBy(
            () ->
                asActor(
                    SELF,
                    () ->
                        attendance.appeal(
                            new CreateAttendanceAppeal(
                                SCHOOL, lesson, "重复申诉", null, "ON_TIME", UUID.randomUUID()))));
    duplicate.isInstanceOf(TeachingConflict.class);

    var decided =
        asActor(
            OPS,
            () ->
                attendance.decideAppeal(
                    appeal.id(),
                    new DecideAttendanceAppeal("APPROVED", "核实签到时间以到校为准", UUID.randomUUID())));
    assertThat(decided.status()).isEqualTo("APPROVED");
    assertThat(decided.decidedBy()).isEqualTo(OPS.toString());
    assertThat(decided.decisionNote()).isEqualTo("核实签到时间以到校为准");

    var rewritten = rowOf(TEACHER, lesson);
    assertThat(rewritten.result()).isEqualTo("ON_TIME");
    assertThat(rewritten.source()).isEqualTo("APPEAL");
    assertThat(rewritten.correctionReason()).contains("申诉通过");
    assertThat(rewritten.lateMinutes()).isZero();

    var again =
        assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        attendance.decideAppeal(
                            appeal.id(),
                            new DecideAttendanceAppeal("REJECTED", null, UUID.randomUUID()))));
    again.isInstanceOf(TeachingConflict.class);
  }

  @Test
  void checkInIsLimitedToOwnLessonAndNeedsPermission() throws Exception {
    var other = newLesson(TEACHER2, "15:00", "16:00");
    var notOwn =
        assertThatThrownBy(
            () ->
                asActor(
                    SELF,
                    () -> attendance.checkIn(other, new LessonCheckIn(null, UUID.randomUUID()))));
    notOwn.isInstanceOf(TeacherSelfUnavailableException.class);
    assertThat(((TeacherSelfUnavailableException) notOwn.actual()).code())
        .isEqualTo("CHECK_IN_NOT_OWN_LESSON");

    var own = newLesson(TEACHER2, "16:00", "17:00");
    var unlinked =
        assertThatThrownBy(
            () ->
                asActor(
                    OUTSIDER,
                    () -> attendance.checkIn(own, new LessonCheckIn(null, UUID.randomUUID()))));
    unlinked.isInstanceOf(TeacherSelfUnavailableException.class);
    assertThat(((TeacherSelfUnavailableException) unlinked.actual()).code())
        .isEqualTo("TEACHER_SELF_NOT_LINKED");

    assertThatThrownBy(
            () ->
                asActor(
                    NOBODY,
                    () -> attendance.checkIn(own, new LessonCheckIn(null, UUID.randomUUID()))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    NOBODY,
                    () ->
                        attendance.teacherAttendance(
                            SCHOOL, TODAY.toString(), TODAY.toString(), null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    NOBODY,
                    () ->
                        attendance.appeals(SCHOOL, null, TODAY.toString(), TODAY.toString(), null)))
        .isInstanceOf(AccessDeniedException.class);
  }
}
