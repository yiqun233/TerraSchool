package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.time.LocalTime;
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
import org.teraschool.archive.api.StudentConflict;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * I01-01 学习顾问工作台与直属主管看板的真实 PostgreSQL 集成：个人分区、团队统计、学员/班级分派幂等与权限拒绝。
 *
 * <p>每个用例独立租户；顾问 A 带一名直属下属 B 与一名间接下属 C，统计口径逐项对齐 WorkbenchService 的 SQL（近 30
 * 天跟进、最近一次有下次跟进日的待办、续费意愿、超期）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdvisorWorkbenchTest {
  static final String PASSWORD = "workbench-" + UUID.randomUUID();
  static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

  @Autowired WorkbenchService workbench;

  UUID tenant;
  UUID school;
  UUID advisor;
  UUID memberOne;
  UUID memberTwo;
  UUID outsider;
  UUID empA;
  UUID empB;
  UUID empC;
  UUID teacher;
  UUID curriculum;
  UUID studentOne;
  UUID studentTwo;
  UUID studentInactive;
  UUID studentMerged;

  LocalDate today;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    today = LocalDate.now(BUSINESS_ZONE);
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    advisor = UUID.randomUUID();
    memberOne = UUID.randomUUID();
    memberTwo = UUID.randomUUID();
    outsider = UUID.randomUUID();
    empA = UUID.randomUUID();
    empB = UUID.randomUUID();
    empC = UUID.randomUUID();
    teacher = UUID.randomUUID();
    curriculum = UUID.randomUUID();
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update("insert into identity.tenant(id,name) values (?, '学习顾问工作台测试机构')", tenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'SCHOOL','工作台测试学校')",
        school,
        tenant,
        school);
    for (var id : List.of(advisor, memberOne, memberTwo, outsider))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          id,
          tenant,
          "workbench-" + id,
          encoder.encode(PASSWORD));
    for (var action :
        List.of(
            "ADVISOR_WORKBENCH_READ",
            "ADVISOR_TEAM_READ",
            "ADVISOR_ASSIGN",
            "STUDENT_READ",
            "STUDENT_MAINTAIN",
            "STUDENT_ASSIGN"))
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          advisor,
          tenant,
          school,
          action);
    insertEmployee(empA, "A-ADVISOR", advisor, null);
    insertEmployee(empB, "B-MEMBER", memberOne, empA);
    insertEmployee(empC, "C-MEMBER", memberTwo, empB);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,employee_id,name) values (?,?,?,?,?)",
        teacher,
        tenant,
        school,
        empA,
        "A-ADVISOR");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        curriculum,
        tenant,
        school,
        "工作台测试课程");

    studentOne = UUID.randomUUID();
    studentTwo = UUID.randomUUID();
    studentInactive = UUID.randomUUID();
    studentMerged = UUID.randomUUID();
    insertStudent(studentOne, "WB-A1", "ACTIVE", advisor, null);
    insertStudent(studentTwo, "WB-A2", "ACTIVE", advisor, null);
    insertStudent(studentInactive, "WB-A3", "INACTIVE", advisor, null);
    insertStudent(studentMerged, "WB-A4", "ACTIVE", advisor, studentOne);
    insertFollowup(studentOne, "RENEWAL", today.minusDays(20), today.minusDays(1), advisor);
    insertFollowup(studentTwo, "VISIT", today.minusDays(10), today, advisor);
    insertFollowup(studentInactive, "PHONE", today.minusDays(5), null, advisor);

    UUID studentFive = UUID.randomUUID();
    UUID studentSix = UUID.randomUUID();
    insertStudent(studentFive, "WB-B1", "ACTIVE", memberOne, null);
    insertStudent(studentSix, "WB-B2", "ACTIVE", memberOne, null);
    insertFollowup(studentFive, "PHONE", today.minusDays(5), today.minusDays(3), memberOne);

    var ownedClass = UUID.randomUUID();
    var taughtClass = UUID.randomUUID();
    var otherClass = UUID.randomUUID();
    var canceledClass = UUID.randomUUID();
    insertClass(ownedClass, "WB-C1", "ACTIVE", advisor);
    insertClass(taughtClass, "WB-C2", "ACTIVE", memberTwo);
    insertClass(otherClass, "WB-C3", "ACTIVE", memberTwo);
    insertClass(canceledClass, "WB-C4", "CANCELED", advisor);
    update(
        "insert into teaching.lesson"
            + "(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,hours,teacher_id)"
            + " values (?,?,?,?,?,?,?,1.00,?)",
        UUID.randomUUID(),
        tenant,
        taughtClass,
        curriculum,
        today,
        java.sql.Time.valueOf(LocalTime.of(9, 0)),
        java.sql.Time.valueOf(LocalTime.of(10, 0)),
        teacher);

    insertNotification("未读提醒一新", advisor, 1, false);
    insertNotification("未读提醒二", advisor, 2, false);
    insertNotification("已读提醒", advisor, 3, true);
    insertNotification("他人提醒", memberTwo, 4, false);

    authenticate(advisor);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  void insertEmployee(UUID id, String name, UUID accountId, UUID managerId) throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id,manager_id)"
            + " values (?,?,?,?,?,?)",
        id,
        tenant,
        school,
        name,
        accountId,
        managerId);
  }

  void insertStudent(UUID id, String name, String status, UUID owner, UUID mergedInto)
      throws Exception {
    update(
        "insert into archive.student"
            + "(id,tenant_id,student_no,name,sex,school_id,status,owner_id,merged_into_id,merged_at)"
            + " values (?,?,?,?,'UNKNOWN',?,?,?,?,?)",
        id,
        tenant,
        "NO-" + id.toString().substring(0, 12),
        name,
        school,
        status,
        owner,
        mergedInto,
        mergedInto == null ? null : new java.sql.Timestamp(System.currentTimeMillis()));
  }

  void insertFollowup(UUID studentId, String kind, LocalDate followedOn, LocalDate nextOn, UUID by)
      throws Exception {
    var requestId = UUID.randomUUID();
    update(
        "insert into archive.student_followup"
            + "(id,tenant_id,student_id,school_id,kind,summary,followed_on,next_follow_up_on,"
            + " created_by,request_id,fingerprint) values (?,?,?,?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        tenant,
        studentId,
        school,
        kind,
        "工作台测试跟进",
        followedOn,
        nextOn,
        by,
        requestId,
        requestId.toString());
  }

  void insertClass(UUID id, String name, String status, UUID owner) throws Exception {
    update(
        "insert into teaching.class"
            + "(id,tenant_id,school_id,curriculum_id,name,status,owner_account_id)"
            + " values (?,?,?,?,?,?,?)",
        id,
        tenant,
        school,
        curriculum,
        name,
        status,
        owner);
  }

  void insertNotification(String title, UUID recipient, int hoursAgo, boolean read)
      throws Exception {
    update(
        "insert into teaching.notification"
            + "(id,tenant_id,school_id,kind,title,body,recipient_account_id,created_at,read_at)"
            + " values (?,?,?,'ADVISOR_TODO',?,'工作台提醒',?,now() - interval '1 hour' * ?,"
            + " case when ? then now() else null end)",
        UUID.randomUUID(),
        tenant,
        school,
        title,
        recipient,
        hoursAgo,
        read);
  }

  static void authenticate(UUID account) {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(account), null, List.of()));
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

  UUID studentOwner(UUID id) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select owner_id,version from archive.student where id=?")) {
      statement.setObject(1, id);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getObject(1, UUID.class);
      }
    }
  }

  UUID classOwner(UUID id) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select owner_account_id,version from teaching.class where id=?")) {
      statement.setObject(1, id);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getObject(1, UUID.class);
      }
    }
  }

  @Test
  void showsOwnClassesStudentsDueTodosAndUnreadReminders() {
    var view = workbench.advisor(school);
    assertThat(view.schoolId()).isEqualTo(school);
    assertThat(view.businessDate()).isEqualTo(today.toString());
    assertThat(view.classes())
        .extracting(
            WorkbenchService.AdvisorClassRow::className, WorkbenchService.AdvisorClassRow::role)
        .containsExactly(tuple("WB-C1", "OWNER"), tuple("WB-C2", "TEACHER"));
    assertThat(view.students())
        .extracting(WorkbenchService.AdvisorStudentRow::name)
        .containsExactly("WB-A1", "WB-A2");
    assertThat(view.students().getFirst().nextFollowUpOn()).isEqualTo(today.minusDays(1));
    assertThat(view.students().getFirst().lastKind()).isEqualTo("RENEWAL");
    assertThat(view.students().get(1).lastKind()).isEqualTo("VISIT");
    assertThat(view.followupDue())
        .extracting(WorkbenchService.AdvisorTodoRow::kind)
        .containsExactly("RENEWAL", "VISIT");
    assertThat(view.renewalDue()).hasSize(1);
    assertThat(view.renewalDue().getFirst().studentId()).isEqualTo(studentOne);
    assertThat(view.interviewDue()).isEmpty();
    assertThat(view.unreadReminderCount()).isEqualTo(2);
    assertThat(view.unreadReminders())
        .extracting(WorkbenchService.AdvisorReminderRow::title)
        .containsExactly("未读提醒一新", "未读提醒二");
  }

  @Test
  void countsTeamMembersThroughIndirectSubordinates() {
    var board = workbench.team(school);
    assertThat(board.memberCount()).isEqualTo(3);
    assertThat(board.members())
        .extracting(WorkbenchService.TeamMemberStats::name)
        .containsExactly("A-ADVISOR", "B-MEMBER", "C-MEMBER");
    var a = board.members().get(0);
    assertThat(a.students()).isEqualTo(2);
    assertThat(a.pendingFollowUps()).isEqualTo(2);
    assertThat(a.followUps30d()).isEqualTo(3);
    assertThat(a.completionRate()).isEqualTo("60.00");
    assertThat(a.renewalIntentions()).isEqualTo(1);
    assertThat(a.overdueFollowUps()).isEqualTo(1);
    var b = board.members().get(1);
    assertThat(b.students()).isEqualTo(2);
    assertThat(b.pendingFollowUps()).isEqualTo(1);
    assertThat(b.followUps30d()).isEqualTo(1);
    assertThat(b.completionRate()).isEqualTo("50.00");
    assertThat(b.renewalIntentions()).isZero();
    assertThat(b.overdueFollowUps()).isEqualTo(1);
    var c = board.members().get(2);
    assertThat(c.students()).isZero();
    assertThat(c.pendingFollowUps()).isZero();
    assertThat(c.followUps30d()).isZero();
    assertThat(c.completionRate()).isNull();
    assertThat(c.renewalIntentions()).isZero();
    assertThat(c.overdueFollowUps()).isZero();
  }

  @Test
  void dispatchesStudentsAndClassesIdempotently() throws Exception {
    var student = UUID.randomUUID();
    insertStudent(student, "WB-D1", "ACTIVE", null, null);
    var requestId = UUID.randomUUID();
    var command =
        new WorkbenchService.DispatchRequest(requestId, "student", student, memberOne, 0L, "转给 B");
    var first = workbench.dispatch(command);
    assertThat(first.resourceKind()).isEqualTo("STUDENT");
    assertThat(first.assigneeAccountId()).isEqualTo(memberOne);
    assertThat(first.version()).isEqualTo(1);
    assertThat(studentOwner(student)).isEqualTo(memberOne);
    var replay = workbench.dispatch(command);
    assertThat(replay.version()).isEqualTo(1);
    assertThat(studentOwner(student)).isEqualTo(memberOne);
    assertThatThrownBy(
            () ->
                workbench.dispatch(
                    new WorkbenchService.DispatchRequest(
                        requestId, "STUDENT", student, memberTwo, 0L, "转给 C")))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    var cls = UUID.randomUUID();
    insertClass(cls, "WB-D2", "ACTIVE", null);
    var classRequest = UUID.randomUUID();
    var classCommand =
        new WorkbenchService.DispatchRequest(classRequest, "CLASS", cls, memberTwo, 0L, "转给 C");
    var assigned = workbench.dispatch(classCommand);
    assertThat(assigned.resourceKind()).isEqualTo("CLASS");
    assertThat(assigned.version()).isEqualTo(1);
    assertThat(classOwner(cls)).isEqualTo(memberTwo);
    assertThat(workbench.dispatch(classCommand).version()).isEqualTo(1);
    assertThatThrownBy(
            () ->
                workbench.dispatch(
                    new WorkbenchService.DispatchRequest(
                        UUID.randomUUID(), "CLASS", cls, memberOne, 0L, "旧版本")))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    outsider,
                    () ->
                        workbench.dispatch(
                            new WorkbenchService.DispatchRequest(
                                UUID.randomUUID(), "STUDENT", student, memberOne, 1L, "无权限"))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                workbench.dispatch(
                    new WorkbenchService.DispatchRequest(
                        UUID.randomUUID(), "TEACHER", student, memberOne, 1L, "非法类型")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("资源类型只能是 STUDENT 或 CLASS");
  }
}
