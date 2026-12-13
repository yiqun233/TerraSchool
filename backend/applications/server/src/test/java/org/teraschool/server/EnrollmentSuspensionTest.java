package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.approval.api.ApprovalCommands;
import org.teraschool.approval.api.CreateApprovalRequest;
import org.teraschool.approval.api.DecideApproval;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.EnrollmentQueries;
import org.teraschool.enrollment.api.EnrollmentVersion;
import org.teraschool.enrollment.api.SuspensionRequests;
import org.teraschool.enrollment.api.SuspensionRequests.ApplySuspension;
import org.teraschool.enrollment.api.SuspensionRequests.RequestSuspension;
import org.teraschool.enrollment.api.SuspensionRequests.ResumeSuspension;
import org.teraschool.enrollment.api.SuspensionRequests.SuspensionView;
import org.teraschool.teaching.api.AddClassMember;
import org.teraschool.teaching.api.AttendanceInput;
import org.teraschool.teaching.api.ConfirmAttendance;
import org.teraschool.teaching.api.CreateClass;
import org.teraschool.teaching.api.CreateLesson;
import org.teraschool.teaching.api.LessonVersion;
import org.teraschool.teaching.api.LessonView;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;

/** EX09-01 学员阶段停课：申请审批后顺延有效期、冻结出勤与课消、提前复课收缩顺延。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EnrollmentSuspensionTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      READER = UUID.randomUUID();

  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries queries;
  @Autowired SuspensionRequests suspensions;
  @Autowired ApprovalCommands approvals;
  @Autowired TeachingCommands teaching;
  @Autowired org.teraschool.teaching.api.TeachingQueries teachingQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "停课机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "停课学校");
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below,active)"
            + " values (?,?,'ENROLLMENT_SUSPEND',999999999999.99,true)",
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'停课课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'停课产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS, "suspend-ops-" + UUID.randomUUID().toString().substring(0, 8),
                APPROVER, "suspend-approver-" + UUID.randomUUID().toString().substring(0, 8),
                READER, "suspend-reader-" + UUID.randomUUID().toString().substring(0, 8))
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode("p" + UUID.randomUUID()));
    for (var action :
        new String[] {
          "ENROLLMENT_READ", "ENROLLMENT_MAINTAIN", "ENROLLMENT_APPROVE", "ENROLLMENT_SUSPEND",
          "TEACHING_READ", "TEACHING_MAINTAIN", "ATTENDANCE_RECORD", "LESSON_CLOSE"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'APPROVAL_DECIDE','ALLOW')",
        TENANT,
        APPROVER,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'ENROLLMENT_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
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

  UUID freshStudent() throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "S" + id.toString().replace("-", "").substring(0, 8),
        "停课学员" + id.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    return id;
  }

  org.teraschool.enrollment.api.EnrollmentView activeEnrollment() throws Exception {
    var student = freshStudent();
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    var approved =
        asActor(
            OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
    update(
        "update enrollment.enrollment set valid_until='2026-06-30'::date where id=?",
        approved.id());
    return asActor(OPS, () -> queries.detail(approved.id()));
  }

  LessonView publishedLesson(UUID enrollmentId, String day) {
    var klass =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(UUID.randomUUID(), SCHOOL, CURRICULUM, "停课班" + day)));
    EngineeringTest.activateTestClass(klass.id());
    asActor(OPS, () -> teaching.addMember(klass.id(), new AddClassMember(enrollmentId)));
    var draft =
        asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        klass.id(),
                        day,
                        "09:00",
                        "10:00",
                        null,
                        null,
                        "停课课次",
                        "1.00")));
    return asActor(
        OPS, () -> teaching.publishLesson(draft.id(), new LessonVersion(draft.version())));
  }

  SuspensionView pendingSuspension(UUID enrollmentId, String from, String to) {
    return asActor(
        OPS,
        () ->
            suspensions.request(
                enrollmentId,
                new RequestSuspension(UUID.randomUUID(), from, to, "ILLNESS", "住院治疗")));
  }

  UUID approveSuspension(UUID enrollmentId, String from, String to) {
    var approval =
        asActor(
            OPS,
            () ->
                approvals.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(),
                        enrollmentId,
                        "ENROLLMENT_SUSPEND",
                        "0.00",
                        "停课审批",
                        LocalDate.parse(to),
                        null,
                        null,
                        null,
                        LocalDate.parse(from))));
    asActor(
        APPROVER,
        () ->
            approvals.decide(
                approval.id(), new DecideApproval(approval.version(), "APPROVED", "同意停课")));
    return approval.id();
  }

  @Test
  void requestKeepsPendingAndReplaysWithoutSideEffect() throws Exception {
    var enrollment = activeEnrollment();
    var requestId = UUID.randomUUID();
    var command = new RequestSuspension(requestId, "2026-03-01", "2026-03-11", "ILLNESS", "住院");
    var request = asActor(OPS, () -> suspensions.request(enrollment.id(), command));
    assertThat(request.status()).isEqualTo("PENDING");
    assertThat(request.extensionDays()).isEqualTo(10);
    assertThat(request.validUntilBefore()).isEqualTo("2026-06-30");
    assertThat(request.validUntilAfter()).isNull();
    assertThat(request.requestedBy()).isEqualTo(OPS);
    // 未审批通过前报名有效期不变，重放返回同一条登记。
    assertThat(asActor(OPS, () -> queries.detail(enrollment.id())).validUntil())
        .isEqualTo("2026-06-30");
    assertThat(asActor(OPS, () -> suspensions.request(enrollment.id(), command)).id())
        .isEqualTo(request.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        suspensions.request(
                            enrollment.id(),
                            new RequestSuspension(
                                UUID.randomUUID(), "2026-04-01", "2026-04-05", "OTHER", "家事"))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SUSPENSION_ALREADY_OPEN");
  }

  @Test
  void applyWithoutApprovalIsRejectedAndReplays() throws Exception {
    var enrollment = activeEnrollment();
    var request =
        asActor(
            OPS,
            () ->
                suspensions.request(
                    enrollment.id(),
                    new RequestSuspension(
                        UUID.randomUUID(), "2026-03-01", "2026-03-11", "ABROAD", "随家长出国")));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        suspensions.apply(
                            request.id(), new ApplySuspension(UUID.randomUUID(), null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SUSPENSION_APPROVAL_REQUIRED");
    var approvalId = approveSuspension(enrollment.id(), "2026-03-01", "2026-03-11");
    var applyCommand = new ApplySuspension(UUID.randomUUID(), approvalId);
    var applied = asActor(OPS, () -> suspensions.apply(request.id(), applyCommand));
    assertThat(applied.status()).isEqualTo("ACTIVE");
    assertThat(applied.extensionDays()).isEqualTo(10);
    assertThat(applied.validUntilAfter()).isEqualTo("2026-07-10");
    assertThat(applied.appliedBy()).isEqualTo(OPS);
    assertThat(asActor(OPS, () -> queries.detail(enrollment.id())).validUntil())
        .isEqualTo("2026-07-10");
    var replay = asActor(OPS, () -> suspensions.apply(request.id(), applyCommand));
    assertThat(replay.id()).isEqualTo(applied.id());
    assertThat(replay.status()).isEqualTo("ACTIVE");
  }

  @Test
  void suspendedWindowFreezesAttendanceAndConsumption() throws Exception {
    var enrollment = activeEnrollment();
    var lesson = publishedLesson(enrollment.id(), "2026-03-02");
    // 停课生效前已登记考勤的课次，停课期间不允许课消。
    var confirmed =
        asActor(
            OPS,
            () ->
                teaching.confirmAttendance(
                    lesson.id(),
                    new ConfirmAttendance(
                        lesson.version(),
                        List.of(new AttendanceInput(enrollment.id(), "PRESENT")))));
    var request = pendingSuspension(enrollment.id(), "2026-03-01", "2026-03-11");
    var approvalId = approveSuspension(enrollment.id(), "2026-03-01", "2026-03-11");
    asActor(
        OPS,
        () -> suspensions.apply(request.id(), new ApplySuspension(UUID.randomUUID(), approvalId)));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.closeLesson(
                            confirmed.id(), new LessonVersion(confirmed.version()))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ENROLLMENT_SUSPENDED");
    // 课消被拒后课时未扣减。
    assertThat(asActor(OPS, () -> teachingQueries.reconciliation(enrollment.id())).consumedHours())
        .isEqualTo("0.00");
  }

  @Test
  void earlyResumeShrinksExtensionAndRestoresAttendance() throws Exception {
    var enrollment = activeEnrollment();
    var lesson = publishedLesson(enrollment.id(), "2026-03-10");
    var request = pendingSuspension(enrollment.id(), "2026-03-01", "2026-03-11");
    var approvalId = approveSuspension(enrollment.id(), "2026-03-01", "2026-03-11");
    var applied =
        asActor(
            OPS,
            () ->
                suspensions.apply(
                    request.id(), new ApplySuspension(UUID.randomUUID(), approvalId)));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.confirmAttendance(
                            lesson.id(),
                            new ConfirmAttendance(
                                lesson.version(),
                                List.of(new AttendanceInput(enrollment.id(), "PRESENT"))))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ENROLLMENT_SUSPENDED");
    var resumed =
        asActor(
            OPS,
            () ->
                suspensions.resume(
                    applied.id(), new ResumeSuspension(UUID.randomUUID(), "2026-03-06")));
    assertThat(resumed.status()).isEqualTo("RESUMED");
    assertThat(resumed.resumedOn()).isEqualTo("2026-03-06");
    assertThat(resumed.extensionDays()).isEqualTo(5);
    assertThat(resumed.validUntilAfter()).isEqualTo("2026-07-05");
    assertThat(asActor(OPS, () -> queries.detail(enrollment.id())).validUntil())
        .isEqualTo("2026-07-05");
    asActor(
        OPS,
        () ->
            teaching.confirmAttendance(
                lesson.id(),
                new ConfirmAttendance(
                    lesson.version(), List.of(new AttendanceInput(enrollment.id(), "PRESENT")))));
  }

  @Test
  void readerWithoutSuspendActionIsRejected() throws Exception {
    var enrollment = activeEnrollment();
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        suspensions.request(
                            enrollment.id(),
                            new RequestSuspension(
                                UUID.randomUUID(), "2026-03-01", "2026-03-11", "ILLNESS", "住院"))))
        .isInstanceOf(AccessDeniedException.class);
  }
}
