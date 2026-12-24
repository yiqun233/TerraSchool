package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.approval.api.*;
import org.teraschool.enrollment.api.*;
import org.teraschool.finance.api.*;
import org.teraschool.funds.api.*;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.*;

/** 财务期间：锁月拦截该月资金与消费写入、解锁需版本、权限与审计。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FinancePeriodTest {
  static final UUID TENANT = UUID.randomUUID(),
      OTHER_TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      LOCKER = UUID.randomUUID(),
      READER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired PeriodCommands periodCommands;
  @Autowired PeriodQueries periodQueries;
  @Autowired PeriodLockPreviewQueries periodPreviews;
  @Autowired FinancialReportQueries financialReports;
  @Autowired EnrollmentCommands enrollments;
  @Autowired EnrollmentQueries enrollmentQueries;
  @Autowired FundsCommands funds;
  @Autowired TeachingCommands teaching;
  @Autowired TeachingQueries teachingQueries;
  @Autowired ApprovalCommands approvalCommands;
  @Autowired org.jooq.DSLContext sql;
  @Autowired TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update(
        "insert into identity.tenant(id,name) values (?,?),(?,?)",
        TENANT,
        "期间机构甲",
        OTHER_TENANT,
        "期间机构乙");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','期间学校甲')",
        SCHOOL,
        TENANT,
        SCHOOL);
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'期间课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'期间产品',1)",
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
        Map.of(OPS, "period-ops", LOCKER, "period-locker", READER, "period-reader").entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD",
          "LESSON_CLOSE",
          "REFUND_READ",
          "REFUND_APPLY",
          "REFUND_PAY",
          "PERIOD_READ",
          "PERIOD_UNLOCK",
          "APPROVAL_READ",
          // 学员消费报表在资金读取之上还要求财务报表查看动作（H12-01）。
          "FINANCE_REPORT_READ"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    for (var action : new String[] {"PERIOD_READ", "PERIOD_LOCK", "APPROVAL_DECIDE"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          LOCKER,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'PERIOD_READ','ALLOW')",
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

  UUID freshStudent() {
    var id = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          id,
          TENANT,
          "S5" + id.toString().replace("-", "").substring(0, 6),
          "期间学员" + id.toString().substring(0, 4),
          "FEMALE",
          SCHOOL);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  EnrollmentView activeEnrollment(UUID student) {
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    return asActor(
        OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  Receipt receipt(UUID student, String date) {
    return asActor(
        OPS,
        () ->
            funds.createReceipt(
                new CreateReceipt(UUID.randomUUID(), SCHOOL, student, "1000", "CASH", date)));
  }

  PeriodView lock(String period) {
    return asActor(
        LOCKER, () -> periodCommands.lock(SCHOOL, new LockPeriod(SCHOOL, period, "月末结账", null)));
  }

  PeriodView unlock(String period, Long version) {
    return asActor(
        OPS, () -> periodCommands.unlock(SCHOOL, new LockPeriod(SCHOOL, period, "更正", version)));
  }

  @Test
  void fundsReconciliationBalancesOpeningReceiptsRefundsAllocationsAndAccount() throws Exception {
    var reportSchool = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','对账隔离学校')",
        reportSchool,
        TENANT,
        reportSchool);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'FUNDS_READ','ALLOW'),(?,?,?,'FUNDS_RECEIPT','ALLOW')",
        TENANT,
        OPS,
        reportSchool,
        TENANT,
        OPS,
        reportSchool);
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "R" + student.toString().replace("-", "").substring(0, 8),
        "对账隔离学员",
        "FEMALE",
        reportSchool);
    var receipt =
        asActor(
            OPS,
            () ->
                funds.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(), reportSchool, student, "1000", "CASH", "2026-04-12")));
    var allocation = UUID.randomUUID();
    update(
        "insert into funds.allocation(id,tenant_id,receipt_id,enrollment_id,amount) values (?,?,?,?,?)",
        allocation,
        TENANT,
        receipt.id(),
        UUID.randomUUID(),
        new java.math.BigDecimal("300.00"));
    update(
        "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id) values "
            + "(?,?,'OPENING',100.00,?),(?,?,'ALLOCATION',-300.00,?),(?,?,'CASH_REFUND',-50.00,?)",
        TENANT,
        student,
        UUID.randomUUID(),
        TENANT,
        student,
        allocation,
        TENANT,
        student,
        UUID.randomUUID());

    var report = asActor(OPS, () -> financialReports.fundsReconciliation(reportSchool));
    assertThat(report.openingAmount()).isEqualTo("100.00");
    assertThat(report.netReceiptAmount()).isEqualTo("1000.00");
    assertThat(report.cashRefundAmount()).isEqualTo("50.00");
    assertThat(report.activeAllocatedAmount()).isEqualTo("300.00");
    assertThat(report.accountBalanceAmount()).isEqualTo("750.00");
    assertThat(report.differenceAmount()).isEqualTo("0.00");
    update(
        "update funds.account_entry set amount=-299.99 where student_id=? and kind='ALLOCATION'",
        student);
    assertThat(
            asActor(
                OPS, () -> financialReports.fundsReconciliation(reportSchool).differenceAmount()))
        .isEqualTo("-0.01");
    assertThatThrownBy(
            () -> asActor(READER, () -> financialReports.fundsReconciliation(reportSchool)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void receiptDailyReportGroupsGrossAmountsByDateMethodAndStatusWithinSchoolScope()
      throws Exception {
    var reportSchool = UUID.randomUUID();
    var student = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','收款统计学校')",
        reportSchool,
        TENANT,
        reportSchool);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'FUNDS_READ','ALLOW')",
        TENANT,
        OPS,
        reportSchool);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "S" + student.toString().replace("-", "").substring(0, 8),
        "收款统计学员",
        "FEMALE",
        reportSchool);
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot)"
            + " values (?,?,?,?,100.00,'CASH','2026-04-12','CONFIRMED','DEPOSIT','现金','定金'),"
            + "(?,?,?,?,50.00,'CASH','2026-04-12','CONFIRMED','TUITION','现金','学费'),"
            + "(?,?,?,?,40.00,'BANK','2026-04-13','VOIDED','UNSPECIFIED','银行转账','预收或历史收款')",
        UUID.randomUUID(),
        TENANT,
        reportSchool,
        student,
        UUID.randomUUID(),
        TENANT,
        reportSchool,
        student,
        UUID.randomUUID(),
        TENANT,
        reportSchool,
        student);

    var totals =
        asActor(
            OPS,
            () -> financialReports.receiptDailyTotals(reportSchool, "2026-04-12", "2026-04-13"));
    assertThat(totals)
        .containsExactly(
            new ReceiptDailyTotal("2026-04-12", "CASH", "DEPOSIT", "CONFIRMED", 1, "100.00"),
            new ReceiptDailyTotal("2026-04-12", "CASH", "TUITION", "CONFIRMED", 1, "50.00"),
            new ReceiptDailyTotal("2026-04-13", "BANK", "UNSPECIFIED", "VOIDED", 1, "40.00"));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        financialReports.receiptDailyTotals(
                            reportSchool, "2026-04-14", "2026-04-12")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("结束日期不能早于起始日期");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        financialReports.receiptDailyTotals(
                            reportSchool, "2026-04-12", "2026-04-13")))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void dailyOverviewSeparatesReceiptStatusesAndCountsSchoolOperations() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var day = "2001-02-03";
    update(
        "update enrollment.enrollment set created_at='2001-02-03 12:00:00+00' where id=?",
        enrollment.id());
    asActor(
        OPS,
        () -> {
          funds.createReceipt(
              new CreateReceipt(UUID.randomUUID(), SCHOOL, student, "500", "CASH", day));
          return null;
        });
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot)"
            + " values (?,?,?,?,'80.00','BANK',?,'VOIDED','UNSPECIFIED','银行转账','预收或历史收款')",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        student,
        java.time.LocalDate.parse(day));
    var classId = UUID.randomUUID();
    var lessonId = UUID.randomUUID();
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        classId,
        TENANT,
        SCHOOL,
        CURRICULUM,
        "概况班级-" + classId.toString().substring(0, 8));
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,hours,status)"
            + " values (?,?,?,?,?,'09:00','10:00',1.00,'CLOSED')",
        lessonId,
        TENANT,
        classId,
        CURRICULUM,
        java.time.LocalDate.parse(day));
    update(
        "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status) values (?,?,?,'PRESENT')",
        TENANT,
        lessonId,
        enrollment.id());

    var overview = asActor(OPS, () -> financialReports.dailyOverview(SCHOOL, day));
    assertThat(overview.enrollmentCount()).isEqualTo(1);
    assertThat(overview.confirmedReceiptCount()).isEqualTo(1);
    assertThat(overview.confirmedReceiptAmount()).isEqualTo("500.00");
    assertThat(overview.voidedReceiptCount()).isEqualTo(1);
    assertThat(overview.voidedReceiptAmount()).isEqualTo("80.00");
    assertThat(overview.lessonCount()).isEqualTo(1);
    assertThat(overview.closedLessonCount()).isEqualTo(1);
    assertThat(overview.attendanceRecordCount()).isEqualTo(1);
    assertThatThrownBy(() -> asActor(READER, () -> financialReports.dailyOverview(SCHOOL, day)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void classConsumptionReportBalancesHoursAndPostedAmountsByLessonDate() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var classId = UUID.randomUUID();
    var firstLesson = UUID.randomUUID();
    var secondLesson = UUID.randomUUID();
    var day = "2001-02-04";
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        classId,
        TENANT,
        SCHOOL,
        CURRICULUM,
        "消费汇总班级-" + classId.toString().substring(0, 8));
    for (var lesson : List.of(firstLesson, secondLesson))
      update(
          "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,hours,status)"
              + " values (?,?,?,?,?,'09:00','10:00',1.00,'CLOSED')",
          lesson,
          TENANT,
          classId,
          CURRICULUM,
          java.time.LocalDate.parse(day));
    update(
        "insert into teaching.consumption(tenant_id,enrollment_id,lesson_id,hours,amount,settlement_mode,price_snapshot,hours_snapshot)"
            + " values (?,?,?,1.00,80.00,1,1000.00,10.00),(?,?,?,2.00,180.00,1,1000.00,10.00)",
        TENANT,
        enrollment.id(),
        firstLesson,
        TENANT,
        enrollment.id(),
        secondLesson);

    var report = asActor(OPS, () -> teachingQueries.classConsumptionReport(SCHOOL, day, day));
    assertThat(report.from()).isEqualTo(day);
    assertThat(report.classes())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.classId()).isEqualTo(classId);
              assertThat(item.lessonCount()).isEqualTo(2);
              assertThat(item.consumedHours()).isEqualTo("3.00");
              assertThat(item.consumedAmount()).isEqualTo("260.00");
            });
    assertThatThrownBy(
            () -> asActor(READER, () -> teachingQueries.classConsumptionReport(SCHOOL, day, day)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void studentConsumptionReportReconcilesPurchasedConsumedCancelledAndRemaining() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,lesson_id,hours,amount,"
            + "settlement_mode,price_snapshot,hours_snapshot) values (?,?,?,null,2.00,200.00,1,1000.00,10.00)",
        UUID.randomUUID(),
        TENANT,
        enrollment.id());
    update(
        "insert into enrollment.hours_cancellation(tenant_id,enrollment_id,hours,amount,reason)"
            + " values (?,?,1.00,100.00,'验算退课')",
        TENANT,
        enrollment.id());

    var report = asActor(OPS, () -> teachingQueries.studentConsumption(SCHOOL, 0, 50));
    assertThat(report.total()).isGreaterThanOrEqualTo(1);
    assertThat(report.items())
        .anySatisfy(
            item ->
                assertThat(item)
                    .isEqualTo(
                        new TeachingQueries.StudentConsumptionRow(
                            enrollment.id(),
                            student,
                            "期间学员" + student.toString().substring(0, 4),
                            "ACTIVE",
                            1,
                            "1000.00",
                            "10.00",
                            "2.00",
                            "200.00",
                            "1.00",
                            "7.00",
                            "0.00",
                            "0.00",
                            "0.00",
                            "0.00",
                            "200.00",
                            "800.00")));
    assertThatThrownBy(
            () -> asActor(READER, () -> teachingQueries.studentConsumption(SCHOOL, 0, 50)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void attendanceReportAggregatesRecordedStatusesByLessonWithinSchool() throws Exception {
    var presentEnrollment = activeEnrollment(freshStudent());
    var absentEnrollment = activeEnrollment(freshStudent());
    var partialEnrollment = activeEnrollment(freshStudent());
    var classView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "考勤报表班" + UUID.randomUUID())));
    activateTestClass(classView.id());
    var lesson =
        asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classView.id(),
                        "2026-06-12",
                        "09:00",
                        "10:00",
                        null,
                        null,
                        "考勤报表课",
                        "1.00")));
    update(
        "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status,attended_minutes)"
            + " values (?,?,?,'PRESENT',null),(?,?,?,'ABSENT',null)",
        TENANT,
        lesson.id(),
        presentEnrollment.id(),
        TENANT,
        lesson.id(),
        absentEnrollment.id());
    update(
        "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status,attended_minutes)"
            + " values (?,?,?,'PARTIAL',30)",
        TENANT,
        lesson.id(),
        partialEnrollment.id());

    var report =
        asActor(OPS, () -> teachingQueries.attendanceReport(SCHOOL, "2026-06-01", "2026-06-30"));
    assertThat(report.lessons())
        .containsExactly(
            new TeachingQueries.LessonAttendanceSummary(
                lesson.id(),
                classView.name(),
                "2026-06-12",
                "09:00:00",
                "10:00:00",
                "DRAFT",
                1,
                0,
                1,
                1,
                0,
                3));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> teachingQueries.attendanceReport(SCHOOL, "2026-06-01", "2026-07-02")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () -> teachingQueries.attendanceReport(SCHOOL, "2026-06-01", "2026-06-30")))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void approvedClassTransferMovesMembershipWithoutRewritingEnrollmentFunds() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var source =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "转班源" + UUID.randomUUID())));
    activateTestClass(source.id());
    var target =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "转班目标" + UUID.randomUUID())));
    activateTestClass(target.id());
    asActor(OPS, () -> teaching.addMember(source.id(), new AddClassMember(enrollment.id())));
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below)"
            + " values (?,?,'ENROLLMENT_TRANSFER',0)"
            + " on conflict (tenant_id,school_id,action) do update set free_below=excluded.free_below",
        TENANT,
        SCHOOL);
    var approval =
        asActor(
            OPS,
            () ->
                approvalCommands.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(), enrollment.id(), "ENROLLMENT_TRANSFER", "0", "申请转班")));
    assertThat(approval.amount()).isEqualTo("0.00");
    var pendingTransfer =
        new TransferClassMember(
            UUID.randomUUID(), source.id(), target.id(), null, approval.id(), "同课程换班");
    assertThatThrownBy(
            () -> asActor(OPS, () -> teaching.transferMember(enrollment.id(), pendingTransfer)))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_NOT_APPROVED");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.class_transfer where enrollment_id=?",
                            enrollment.id())
                        .get(0, Long.class)))
        .isZero();
    assertThat(asActor(OPS, () -> teachingQueries.members(source.id()).getFirst().status()))
        .isEqualTo("ACTIVE");
    var approved =
        asActor(
            LOCKER,
            () ->
                approvalCommands.decide(
                    approval.id(), new DecideApproval(approval.version(), "APPROVED", "同意")));
    var approvedTransfer =
        new TransferClassMember(
            pendingTransfer.requestId(), source.id(), target.id(), null, approved.id(), "同课程换班");

    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    ClassView firstResult;
    ClassView secondResult;
    try {
      Callable<ClassView> submit =
          () -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
            return asActor(OPS, () -> teaching.transferMember(enrollment.id(), approvedTransfer));
          };
      var first = pool.submit(submit);
      var second = pool.submit(submit);
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      firstResult = first.get(10, TimeUnit.SECONDS);
      secondResult = second.get(10, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(firstResult.id()).isEqualTo(target.id());
    assertThat(secondResult.id()).isEqualTo(target.id());
    var memberships =
        asActor(
            OPS,
            () ->
                List.of(
                    teachingQueries.members(source.id()).getFirst().status(),
                    teachingQueries.members(target.id()).getFirst().status()));
    assertThat(memberships).containsExactly("LEFT", "ACTIVE");
    assertThat(asActor(OPS, () -> teaching.transferMember(enrollment.id(), approvedTransfer)).id())
        .isEqualTo(target.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.transferMember(
                            enrollment.id(),
                            new TransferClassMember(
                                approvedTransfer.requestId(),
                                source.id(),
                                target.id(),
                                null,
                                null,
                                "改参重放"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.class_transfer where enrollment_id=?",
                            enrollment.id())
                        .get(0, Long.class)))
        .isEqualTo(1);
    var afterTransfer = asActor(OPS, () -> enrollmentQueries.detail(enrollment.id()));
    assertThat(afterTransfer.price()).isEqualTo("1000.00");
    assertThat(afterTransfer.hours()).isEqualTo("10.00");
  }

  @Test
  void transferCannotExceedTargetClassCapacityOrConsumeApproval() throws Exception {
    var enrollment = activeEnrollment(freshStudent());
    var source =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "容量转班源" + UUID.randomUUID())));
    activateTestClass(source.id());
    var target =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(),
                        SCHOOL,
                        CURRICULUM,
                        "容量转班目标" + UUID.randomUUID(),
                        "NORMAL",
                        false,
                        0)));
    activateTestClass(target.id());
    asActor(OPS, () -> teaching.addMember(source.id(), new AddClassMember(enrollment.id())));
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below)"
            + " values (?,?,'ENROLLMENT_TRANSFER',0) on conflict do nothing",
        TENANT,
        SCHOOL);
    var pending =
        asActor(
            OPS,
            () ->
                approvalCommands.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(), enrollment.id(), "ENROLLMENT_TRANSFER", "0", "申请转班")));
    var approved =
        asActor(
            LOCKER,
            () ->
                approvalCommands.decide(
                    pending.id(), new DecideApproval(pending.version(), "APPROVED", "同意")));
    var command =
        new TransferClassMember(
            UUID.randomUUID(), source.id(), target.id(), null, approved.id(), "目标班已满");
    assertThatThrownBy(() -> asActor(OPS, () -> teaching.transferMember(enrollment.id(), command)))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("CLASS_CAPACITY_REACHED");
    assertThat(asActor(OPS, () -> teachingQueries.members(source.id()).getFirst().status()))
        .isEqualTo("ACTIVE");
    assertThat(asActor(OPS, () -> teachingQueries.members(target.id()))).isEmpty();
    var approvalState =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select status,used_at from approval.request where id=?", approved.id()));
    assertThat(approvalState.get("status", String.class)).isEqualTo("APPROVED");
    assertThat(approvalState.get("used_at")).isNull();
  }

  @Test
  void approvedClassWithdrawalEndsMembershipWithoutRewritingEnrollmentFunds() throws Exception {
    update(
        "insert into organization.dictionary_item(tenant_id,school_id,dictionary_code,item_code,label)"
            + " values (?,?,'ENROLLMENT_REASON','FAMILY_REASON','家庭原因')",
        TENANT,
        SCHOOL);
    var enrollment = activeEnrollment(freshStudent());
    var classView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "退班" + UUID.randomUUID())));
    activateTestClass(classView.id());
    asActor(OPS, () -> teaching.addMember(classView.id(), new AddClassMember(enrollment.id())));
    update(
        "insert into approval.policy(tenant_id,school_id,action,free_below)"
            + " values (?,?,'ENROLLMENT_WITHDRAWAL',0)",
        TENANT,
        SCHOOL);
    var approval =
        asActor(
            OPS,
            () ->
                approvalCommands.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(), enrollment.id(), "ENROLLMENT_WITHDRAWAL", "0", "申请退班")));
    var pendingCommand =
        new WithdrawClassMember(
            UUID.randomUUID(), classView.id(), approval.id(), null, "FAMILY_REASON");
    assertThatThrownBy(
            () -> asActor(OPS, () -> teaching.withdrawMember(enrollment.id(), pendingCommand)))
        .isInstanceOf(ApprovalConflict.class)
        .hasMessage("APPROVAL_NOT_APPROVED");
    assertThat(asActor(OPS, () -> teachingQueries.members(classView.id()).getFirst().status()))
        .isEqualTo("ACTIVE");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.class_withdrawal where enrollment_id=?",
                            enrollment.id())
                        .get(0, Long.class)))
        .isZero();

    var approved =
        asActor(
            LOCKER,
            () ->
                approvalCommands.decide(
                    approval.id(), new DecideApproval(approval.version(), "APPROVED", "同意退班")));
    var approvedCommand =
        new WithdrawClassMember(
            pendingCommand.requestId(), classView.id(), approved.id(), null, "FAMILY_REASON");
    var result = asActor(OPS, () -> teaching.withdrawMember(enrollment.id(), approvedCommand));
    assertThat(result.id()).isEqualTo(classView.id());
    assertThat(asActor(OPS, () -> teachingQueries.members(classView.id()).getFirst().status()))
        .isEqualTo("LEFT");
    assertThat(asActor(OPS, () -> teaching.withdrawMember(enrollment.id(), approvedCommand)).id())
        .isEqualTo(classView.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.withdrawMember(
                            enrollment.id(),
                            new WithdrawClassMember(
                                approvedCommand.requestId(),
                                classView.id(),
                                approved.id(),
                                "更改原因重放"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from teaching.class_withdrawal where enrollment_id=?",
                            enrollment.id())
                        .get(0, Long.class)))
        .isEqualTo(1);
    var withdrawal =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select reason,reason_code from teaching.class_withdrawal where enrollment_id=?",
                    enrollment.id()));
    assertThat(withdrawal.get("reason", String.class)).isEqualTo("家庭原因");
    assertThat(withdrawal.get("reason_code", String.class)).isEqualTo("FAMILY_REASON");
    update(
        "update organization.dictionary_item set label='搬家安排',active=false "
            + "where tenant_id=? and school_id=? and dictionary_code='ENROLLMENT_REASON' "
            + "and item_code='FAMILY_REASON'",
        TENANT,
        SCHOOL);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select reason from teaching.class_withdrawal where enrollment_id=?",
                            enrollment.id())
                        .get("reason", String.class)))
        .isEqualTo("家庭原因");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.withdrawMember(
                            enrollment.id(),
                            new WithdrawClassMember(
                                UUID.randomUUID(),
                                classView.id(),
                                approved.id(),
                                null,
                                "FAMILY_REASON"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("退班原因已停用或不存在，请重新选择");
    var afterWithdrawal = asActor(OPS, () -> enrollmentQueries.detail(enrollment.id()));
    assertThat(afterWithdrawal.price()).isEqualTo("1000.00");
    assertThat(afterWithdrawal.hours()).isEqualTo("10.00");
  }

  @Test
  void lockedReceiptMonthBlocksAllocationAndReleaseUsingTheReceiptDate() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var allocationReceipt = receipt(student, "2026-09-10");
    var september = lock("2026-09");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.allocate(
                            new AllocateReceipt(allocationReceipt.id(), enrollment.id(), "100"))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");

    var releaseReceipt = receipt(student, "2026-10-10");
    var allocation =
        asActor(
            OPS,
            () -> funds.allocate(new AllocateReceipt(releaseReceipt.id(), enrollment.id(), "100")));
    var october = lock("2026-10");
    assertThatThrownBy(() -> asActor(OPS, () -> funds.releaseAllocation(allocation.id())))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");

    unlock("2026-09", september.version());
    unlock("2026-10", october.version());
  }

  @Test
  void lockedMonthBlocksReceiptButKeepsOtherMonthsOpen() {
    receipt(freshStudent(), "2026-03-10");
    var receiptReportBefore =
        asActor(OPS, () -> financialReports.receiptDailyTotals(SCHOOL, "2026-03-01", "2026-03-31"));
    var reconciliationBefore = asActor(OPS, () -> financialReports.fundsReconciliation(SCHOOL));
    lock("2026-03");
    assertThat(
            asActor(
                OPS, () -> financialReports.receiptDailyTotals(SCHOOL, "2026-03-01", "2026-03-31")))
        .isEqualTo(receiptReportBefore);
    assertThat(asActor(OPS, () -> financialReports.fundsReconciliation(SCHOOL)))
        .isEqualTo(reconciliationBefore);
    assertThatThrownBy(() -> receipt(freshStudent(), "2026-03-10"))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");
    assertThat(receipt(freshStudent(), "2026-04-10").amount()).isEqualTo("1000.00");
  }

  @Test
  void lockedMonthBlocksLessonCloseByLessonDate() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var classView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "期间班" + UUID.randomUUID())));
    activateTestClass(classView.id());
    asActor(OPS, () -> teaching.addMember(classView.id(), new AddClassMember(enrollment.id())));
    var draft =
        asActor(
            OPS,
            () ->
                teaching.createLesson(
                    new CreateLesson(
                        UUID.randomUUID(),
                        classView.id(),
                        "2026-05-06",
                        "09:00",
                        "10:00",
                        null,
                        null,
                        "课",
                        "1.00")));
    var published =
        asActor(OPS, () -> teaching.publishLesson(draft.id(), new LessonVersion(draft.version())));
    var confirmed =
        asActor(
            OPS,
            () ->
                teaching.confirmAttendance(
                    published.id(),
                    new ConfirmAttendance(
                        published.version(),
                        List.of(new AttendanceInput(enrollment.id(), "PRESENT")))));
    lock("2026-05");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        teaching.closeLesson(
                            confirmed.id(), new LessonVersion(confirmed.version()))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");
  }

  @Test
  void lockedRefundBusinessMonthBlocksUntilUnlocked() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "2026-02-10");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    // 正常退课按本次业务月，原收款月不变。
    var period = java.time.YearMonth.now().toString();
    var locked = lock(period);
    assertThat(locked.status()).isEqualTo("LOCKED");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        funds.cancelHoursAndReturnToAccount(
                            enrollment.id(),
                            new CancelHoursAndReturnCommand(
                                UUID.randomUUID(), "2.00", "退课时", null))))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_LOCKED");
    unlock(period, locked.version());
    assertThat(
            asActor(
                    OPS,
                    () ->
                        funds.cancelHoursAndReturnToAccount(
                            enrollment.id(),
                            new CancelHoursAndReturnCommand(
                                UUID.randomUUID(), "2.00", "退课时", null)))
                .amount())
        .isEqualTo("200.00");
  }

  @Test
  void unlockRequiresVersionAndLockedState() {
    var locked = lock("2026-06");
    assertThatThrownBy(() -> unlock("2026-06", null))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(() -> unlock("2026-06", locked.version() + 9))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThat(unlock("2026-06", locked.version()).status()).isEqualTo("OPEN");
    assertThatThrownBy(() -> unlock("2026-06", locked.version() + 1))
        .isInstanceOf(PeriodConflict.class)
        .hasMessage("PERIOD_NOT_LOCKED");
  }

  @Test
  void lockingTwiceIsIdempotentAndAudited() throws Exception {
    var period = "2026-07";
    var before = lockAuditCount(period);
    var locked = lock(period);
    assertThat(locked.status()).isEqualTo("LOCKED");
    assertThat(lockAuditCount(period)).isEqualTo(before + 1);

    assertThat(lock(period)).isEqualTo(locked);
    assertThat(lockAuditCount(period)).isEqualTo(before + 1);
  }

  private long lockAuditCount(String period) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.period_event"
                    + " where tenant_id=? and school_id=? and period=? and action='PERIOD_LOCKED'")) {
      s.setObject(1, TENANT);
      s.setObject(2, SCHOOL);
      s.setString(3, period);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  @Test
  void periodListCoversTwelveMonths() {
    lock("2026-08");
    var periods = asActor(READER, () -> periodQueries.periods(SCHOOL, "2026"));
    assertThat(periods).hasSize(12);
    assertThat(periods)
        .filteredOn(item -> item.period().equals("2026-08"))
        .extracting(PeriodView::status)
        .containsExactly("LOCKED");
    assertThat(periods)
        .filteredOn(item -> item.period().equals("2026-09"))
        .extracting(PeriodView::status)
        .containsExactly("OPEN");
  }

  @Test
  void lockPreviewShowsPendingReceiptAllocationAndOpenLessonByBusinessMonth() {
    var student = freshStudent();
    receipt(student, "2031-04-08");
    var classView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "待办班" + UUID.randomUUID())));
    activateTestClass(classView.id());
    asActor(
        OPS,
        () ->
            teaching.createLesson(
                new CreateLesson(
                    UUID.randomUUID(),
                    classView.id(),
                    "2031-04-08",
                    "09:00",
                    "10:00",
                    null,
                    null,
                    "待关课",
                    "1.00")));

    var preview = asActor(OPS, () -> periodPreviews.preview(SCHOOL, "2031-04"));

    assertThat(preview.period().status()).isEqualTo("OPEN");
    assertThat(preview.pendingWork())
        .filteredOn(item -> item.code().equals("UNALLOCATED_RECEIPTS"))
        .extracting(PeriodWorkItem::count)
        .containsExactly(1L);
    assertThat(preview.pendingWork())
        .filteredOn(item -> item.code().equals("UNSETTLED_LESSONS"))
        .extracting(PeriodWorkItem::count)
        .containsExactly(1L);
    var batchPreview =
        asActor(
            OPS,
            () ->
                periodPreviews.preview(
                    new PeriodBatchPreviewRequest(List.of(SCHOOL), List.of("2031-04", "2031-05"))));
    assertThat(batchPreview).hasSize(2);
    assertThat(batchPreview.getFirst().pendingWork())
        .filteredOn(item -> item.code().equals("UNSETTLED_LESSONS"))
        .extracting(PeriodWorkItem::count)
        .containsExactly(1L);
    assertThat(asActor(READER, () -> periodPreviews.preview(SCHOOL, "2031-04")).pendingWork())
        .isEmpty();
  }

  @Test
  void batchPeriodChangesReturnOneResultPerSchoolAndMonth() {
    var outsideSchool = UUID.randomUUID();
    var locked =
        asActor(
            LOCKER,
            () ->
                periodCommands.batchLock(
                    new PeriodBatchRequest(
                        "批量结账",
                        List.of(
                            new PeriodTarget(SCHOOL, "2031-10", null),
                            new PeriodTarget(outsideSchool, "2031-10", null)))));

    assertThat(locked.succeeded()).isEqualTo(1);
    assertThat(locked.failed()).isEqualTo(1);
    assertThat(locked.items())
        .filteredOn(PeriodBatchItem::success)
        .singleElement()
        .satisfies(item -> assertThat(item.result().status()).isEqualTo("LOCKED"));
    assertThat(locked.items())
        .filteredOn(item -> !item.success())
        .singleElement()
        .satisfies(item -> assertThat(item.code()).isEqualTo("FORBIDDEN"));

    var current = locked.items().getFirst().result();
    var unlocked =
        asActor(
            OPS,
            () ->
                periodCommands.batchUnlock(
                    new PeriodBatchRequest(
                        "批量核对完成",
                        List.of(new PeriodTarget(SCHOOL, "2031-10", current.version())))));
    assertThat(unlocked.succeeded()).isEqualTo(1);
    assertThat(unlocked.items().getFirst().result().status()).isEqualTo("OPEN");
  }

  @Test
  void lockNeedsPermission() {
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        periodCommands.lock(SCHOOL, new LockPeriod(SCHOOL, "2026-10", "无权", null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void crossTenantWriteRejectedByRls() {
    assertThatThrownBy(
            () ->
                tx.execute(
                    OTHER_TENANT,
                    () ->
                        sql.execute(
                            "insert into finance.period(tenant_id,school_id,period) values (?,?,'2026-11')",
                            TENANT,
                            SCHOOL)))
        .satisfies(
            error -> {
              Throwable cause = error;
              while (cause.getCause() != null) cause = cause.getCause();
              assertThat(cause).isInstanceOf(java.sql.SQLException.class);
              assertThat(((java.sql.SQLException) cause).getSQLState()).isEqualTo("42501");
            });
  }
}
