package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.principal;
import static org.teraschool.server.EngineeringTest.update;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.server.reports.ReportService;
import org.teraschool.server.reports.Reports;

/**
 * 统计报表：每日运营、多维汇总与下钻、教务综合、上课签到缺勤、教室每日安排、列模板与报表导出。
 *
 * <p>统一口径按“学校/校区 × 日期段”铺开七项指标，导出复用持久导出任务并写审计事件。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReportTest {
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  static final LocalDate TODAY = LocalDate.now(ZONE);
  static final LocalDate DAY_0 = TODAY.minusDays(4),
      DAY_1 = TODAY.minusDays(3),
      DAY_2 = TODAY.minusDays(2);
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CAMPUS_A = UUID.randomUUID(),
      CAMPUS_B = UUID.randomUUID(),
      CAMPUS_C = UUID.randomUUID(),
      ROOM_A = UUID.randomUUID(),
      ROOM_B = UUID.randomUUID(),
      STUDENT_A = UUID.randomUUID(),
      STUDENT_B = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CLASS_A = UUID.randomUUID(),
      CLASS_B = UUID.randomUUID(),
      CLASS_C = UUID.randomUUID(),
      LESSON_1 = UUID.randomUUID(),
      LESSON_2 = UUID.randomUUID(),
      LESSON_DRAFT = UUID.randomUUID(),
      ENROLLMENT_A = UUID.randomUUID(),
      ENROLLMENT_B = UUID.randomUUID(),
      REFUND = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      VIEWER = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String TEACHER_A = "王老师", TEACHER_B = "李老师";

  @Autowired ReportService reports;
  @Autowired StudentExportTaskService exports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "报表机构");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var entry :
        List.of(
            new Object[] {OPS, "report-ops"},
            new Object[] {VIEWER, "report-viewer"},
            new Object[] {OUTSIDER, "report-outsider"}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry[0],
          TENANT,
          entry[1] + "-" + TENANT.toString().substring(0, 8),
          encoder.encode(PASSWORD));
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','报表学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    for (var pair :
        List.of(
            new Object[] {CAMPUS_A, "报表东校区"},
            new Object[] {CAMPUS_B, "报表西校区"},
            new Object[] {CAMPUS_C, "报表南校区"}))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS',?)",
          pair[0],
          TENANT,
          SCHOOL,
          pair[1]);
    for (var pair :
        List.of(
            new Object[] {ROOM_A, CAMPUS_A, "报表教室A", 30},
            new Object[] {ROOM_B, CAMPUS_B, "报表教室B", 20}))
      update(
          "insert into organization.room(id,tenant_id,school_id,campus_id,name,capacity,active)"
              + " values (?,?,?,?,?,?,true)",
          pair[0],
          TENANT,
          SCHOOL,
          pair[1],
          pair[2],
          pair[3]);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'报表课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    for (var pair :
        List.of(
            new Object[] {STUDENT_A, "P001", "报表学员甲", CAMPUS_A},
            new Object[] {STUDENT_B, "P002", "报表学员乙", CAMPUS_B}))
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,campus_id)"
              + " values (?,?,?,?,'FEMALE',?,?)",
          pair[0],
          TENANT,
          pair[1],
          pair[2],
          SCHOOL,
          pair[3]);
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + "normalized_phone,created_at) values (?,?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        OPS,
        OPS,
        "报表咨询甲",
        "13900000001",
        "13900000001",
        at(DAY_1, 9, 30));
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + "normalized_phone,created_at) values (?,?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        OPS,
        OPS,
        "报表咨询乙",
        "13900000002",
        "13900000002",
        at(DAY_2, 9, 30));
    for (var pair :
        List.of(
            new Object[] {ENROLLMENT_A, STUDENT_A, CAMPUS_A, "报表课程A", "1000.00", "10", DAY_1},
            new Object[] {ENROLLMENT_B, STUDENT_B, CAMPUS_B, "报表课程B", "800.00", "8", DAY_2}))
      update(
          "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
              + "curriculum_name,product_name,price,hours,settlement_mode,status,campus_id,created_at,approved_at)"
              + " values (?,?,?,?,?,?,?,?,?,?,1,'ACTIVE',?,?,?)",
          pair[0],
          TENANT,
          SCHOOL,
          pair[1],
          UUID.randomUUID(),
          UUID.randomUUID(),
          pair[3],
          pair[3],
          new java.math.BigDecimal((String) pair[4]),
          new java.math.BigDecimal((String) pair[5]),
          pair[2],
          at((LocalDate) pair[6], 8, 0),
          at((LocalDate) pair[6], 8, 0));
    for (var pair :
        List.of(
            new Object[] {CLASS_A, "报表一班", "STARTED"},
            new Object[] {CLASS_B, "报表二班", "CLOSED"},
            new Object[] {CLASS_C, "报表三班", "CANCELED"}))
      update(
          "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,status,created_at)"
              + " values (?,?,?,?,?,?,?)",
          pair[0],
          TENANT,
          SCHOOL,
          CURRICULUM,
          pair[1],
          pair[2],
          at(DAY_1, 7, 0));
    insertLesson(
        LESSON_1, CLASS_A, DAY_1, 9, 0, 10, 30, TEACHER_A, "报表教室A", "会话课", "1.50", "CONFIRMED");
    insertLesson(
        LESSON_2, CLASS_B, DAY_2, 14, 0, 15, 30, TEACHER_B, "报表教室B", "语法课", "1.50", "CLOSED");
    insertLesson(
        LESSON_DRAFT, CLASS_A, DAY_1, 16, 0, 17, 0, TEACHER_A, "报表教室A", "草稿课", "1.00", "DRAFT");
    for (var pair :
        List.of(
            new Object[] {ENROLLMENT_A, CLASS_A, null, null},
            new Object[] {ENROLLMENT_B, CLASS_B, null, null},
            new Object[] {ENROLLMENT_A, CLASS_C, DAY_1, "WITHDRAWN"},
            new Object[] {ENROLLMENT_B, CLASS_C, DAY_2, "TRANSFERRED"}))
      update(
          "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active,left_on,left_kind)"
              + " values (?,?,?,?,?,?,?)",
          TENANT,
          pair[0],
          pair[1],
          DAY_0,
          pair[2] == null,
          pair[2],
          pair[3]);
    update(
        "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status) values (?,?,?,'PRESENT')",
        TENANT,
        LESSON_1,
        ENROLLMENT_A);
    update(
        "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status) values (?,?,?,'PARTIAL')",
        TENANT,
        LESSON_1,
        ENROLLMENT_B);
    update(
        "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status) values (?,?,?,'ABSENT')",
        TENANT,
        LESSON_2,
        ENROLLMENT_A);
    update(
        "insert into teaching.attendance(tenant_id,lesson_id,enrollment_id,status) values (?,?,?,'LEAVE')",
        TENANT,
        LESSON_2,
        ENROLLMENT_B);
    update(
        "insert into teaching.consumption(id,tenant_id,enrollment_id,lesson_id,hours,amount,settlement_mode,"
            + "price_snapshot,hours_snapshot) values (?,?,?,?,'1.50','150.00',1,1000.00,10.00)",
        UUID.randomUUID(),
        TENANT,
        ENROLLMENT_A,
        LESSON_1);
    for (var pair :
        List.of(
            new Object[] {STUDENT_A, ENROLLMENT_A, "300.00", DAY_1},
            new Object[] {STUDENT_B, ENROLLMENT_B, "200.00", DAY_2}))
      update(
          "insert into funds.receipt(id,tenant_id,school_id,student_id,intended_enrollment_id,amount,method,"
              + "occurred_on,status,purpose,method_label_snapshot,purpose_label_snapshot)"
              + " values (?,?,?,?,?,?,'CASH',?,'CONFIRMED','UNSPECIFIED','现金','预收或历史收款')",
          UUID.randomUUID(),
          TENANT,
          SCHOOL,
          pair[0],
          pair[1],
          new java.math.BigDecimal((String) pair[2]),
          pair[3]);
    update(
        "insert into funds.reservation(id,tenant_id,student_id,amount,status,refund_id)"
            + " values (?,?,?,'100.00','SETTLED',?)",
        UUID.randomUUID(),
        TENANT,
        STUDENT_A,
        REFUND);
    update(
        "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,reservation_id,amount,"
            + "status,paid_at) values (?,?,?,?,?,(select id from funds.reservation"
            + " where tenant_id=? and refund_id=?),'100.00','PAID',?)",
        REFUND,
        TENANT,
        SCHOOL,
        STUDENT_A,
        ENROLLMENT_A,
        TENANT,
        REFUND,
        at(DAY_1, 10, 0));
    for (var action :
        List.of("REPORT_READ", "REPORT_EXPORT", "EXPORT_DOWNLOAD", "REPORT_TEMPLATE_MAINTAIN"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'REPORT_READ','ALLOW')",
        TENANT,
        VIEWER,
        SCHOOL);
  }

  static OffsetDateTime at(LocalDate day, int hour, int minute) {
    return day.atTime(hour, minute).atZone(ZONE).toOffsetDateTime();
  }

  static void insertLesson(
      UUID id,
      UUID classId,
      LocalDate day,
      int startHour,
      int startMinute,
      int endHour,
      int endMinute,
      String teacher,
      String room,
      String topic,
      String hours,
      String status)
      throws Exception {
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,lesson_date,starts_at,ends_at,teacher_name,"
            + "room_name,topic,hours,status,curriculum_id) values (?,?,?,?,?,?,?,?,?,?,?,?)",
        id,
        TENANT,
        classId,
        day,
        java.sql.Time.valueOf(day.atTime(startHour, startMinute).toLocalTime()),
        java.sql.Time.valueOf(day.atTime(endHour, endMinute).toLocalTime()),
        teacher,
        room,
        topic,
        new java.math.BigDecimal(hours),
        status,
        CURRICULUM);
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

  static long scalar(String sql, Object... args) {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      var r = s.executeQuery();
      if (!r.next()) throw new IllegalStateException("没有结果");
      return r.getLong(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  String from() {
    return DAY_1.toString();
  }

  String to() {
    return DAY_2.toString();
  }

  Reports.DailyOperations daily(UUID campusId) {
    return asActor(OPS, () -> reports.dailyOperations(SCHOOL, from(), to(), campusId));
  }

  @Test
  @Order(1)
  void dailyOperationsBreakDownsSevenMetricsPerDay() {
    var report = daily(null);
    assertThat(report.schoolName()).isEqualTo("报表学校");
    assertThat(report.metrics()).containsExactlyElementsOf(ReportService.METRIC_KEYS);
    assertThat(report.rows()).hasSize(2);

    var first = report.rows().getFirst();
    assertThat(first.day()).isEqualTo(from());
    assertThat(first.metrics().registeredCount()).isEqualTo(1);
    assertThat(first.metrics().enrolledCount()).isEqualTo(1);
    assertThat(first.metrics().receiptCount()).isEqualTo(1);
    assertThat(first.metrics().receiptAmount()).isEqualTo("300.00");
    assertThat(first.metrics().refundCount()).isEqualTo(1);
    assertThat(first.metrics().refundAmount()).isEqualTo("100.00");
    assertThat(first.metrics().lessonCount()).isEqualTo(1);
    assertThat(first.metrics().consumptionHours()).isEqualTo("1.50");
    assertThat(first.metrics().consumptionAmount()).isEqualTo("150.00");
    assertThat(first.metrics().attendanceCount()).isEqualTo(2);
    assertThat(first.metrics().presentCount()).isEqualTo(1);
    assertThat(first.metrics().partialCount()).isEqualTo(1);
    assertThat(first.metrics().absentCount()).isZero();
    assertThat(first.metrics().activeStudentCount()).isEqualTo(1);

    var second = report.rows().get(1);
    assertThat(second.day()).isEqualTo(to());
    assertThat(second.metrics().enrolledCount()).isEqualTo(1);
    assertThat(second.metrics().receiptAmount()).isEqualTo("200.00");
    assertThat(second.metrics().refundCount()).isZero();
    assertThat(second.metrics().lessonCount()).isEqualTo(1);
    assertThat(second.metrics().attendanceCount()).isEqualTo(2);
    assertThat(second.metrics().absentCount()).isEqualTo(1);
    assertThat(second.metrics().leaveCount()).isEqualTo(1);
    assertThat(second.metrics().activeStudentCount()).isEqualTo(2);

    assertThat(report.totals().registeredCount()).isEqualTo(2);
    assertThat(report.totals().receiptAmount()).isEqualTo("500.00");
    assertThat(report.totals().refundAmount()).isEqualTo("100.00");
    assertThat(report.totals().lessonCount()).isEqualTo(2);
    assertThat(report.totals().attendanceCount()).isEqualTo(4);
    assertThat(report.totals().activeStudentCount()).isEqualTo(2);
  }

  @Test
  @Order(2)
  void dailyOperationsAlsoGroupsByCampus() {
    var report = daily(null);
    assertThat(report.campuses()).hasSize(2);
    assertThat(report.campuses())
        .anySatisfy(
            row -> {
              assertThat(row.campusId()).isEqualTo(CAMPUS_A);
              assertThat(row.campusName()).isEqualTo("报表东校区");
              assertThat(row.metrics().receiptAmount()).isEqualTo("300.00");
              assertThat(row.metrics().refundAmount()).isEqualTo("100.00");
              assertThat(row.metrics().lessonCount()).isEqualTo(1);
              assertThat(row.metrics().consumptionHours()).isEqualTo("1.50");
              assertThat(row.metrics().registeredCount()).isZero();
            });
    assertThat(report.campuses())
        .anySatisfy(
            row -> {
              assertThat(row.campusId()).isEqualTo(CAMPUS_B);
              assertThat(row.metrics().receiptAmount()).isEqualTo("200.00");
              assertThat(row.metrics().refundCount()).isZero();
              assertThat(row.metrics().absentCount()).isEqualTo(1);
            });
  }

  @Test
  @Order(3)
  void dailyOperationsHonourCampusFilter() {
    var report = daily(CAMPUS_A);
    assertThat(report.rows()).hasSize(2);
    assertThat(report.rows().get(1).metrics().receiptAmount()).isEqualTo("0.00");
    assertThat(report.rows().get(1).metrics().lessonCount()).isZero();
    assertThat(report.rows().get(1).metrics().activeStudentCount()).isEqualTo(1);
    assertThat(report.totals().receiptAmount()).isEqualTo("300.00");
    assertThat(report.totals().lessonCount()).isEqualTo(1);
  }

  @Test
  @Order(4)
  void summaryBuildsMetricMatrixAndKeepsEmptyCampus() {
    var report = asActor(OPS, () -> reports.businessSummary(SCHOOL, from(), to(), "CAMPUS", ""));
    assertThat(report.rows()).hasSize(3);
    assertThat(report.metrics()).hasSize(15);
    assertThat(report.module()).isEqualTo("ALL");
    assertThat(report.rows())
        .anySatisfy(
            row -> {
              assertThat(row.groupKey()).isEqualTo(CAMPUS_C.toString());
              assertThat(row.groupLabel()).isEqualTo("报表南校区");
              assertThat(row.metrics().receiptAmount()).isEqualTo("0.00");
              assertThat(row.metrics().receiptCount()).isZero();
            });
    assertThat(report.totals().receiptAmount()).isEqualTo("500.00");
    assertThat(report.totals().activeStudentCount()).isEqualTo(2);

    var admission =
        asActor(OPS, () -> reports.businessSummary(SCHOOL, from(), to(), "CAMPUS", "ADMISSION"));
    assertThat(admission.module()).isEqualTo("ADMISSION");
    assertThat(admission.metrics())
        .containsExactly("registeredCount", "enrolledCount", "receiptCount", "receiptAmount");

    var byDay = asActor(OPS, () -> reports.businessSummary(SCHOOL, from(), to(), "DAY", ""));
    assertThat(byDay.rows()).hasSize(2);
    assertThat(byDay.rows().getFirst().groupLabel()).isEqualTo(from());
    var byMonth = asActor(OPS, () -> reports.businessSummary(SCHOOL, from(), to(), "MONTH", ""));
    assertThat(byMonth.rows()).isNotEmpty();
    var bySchool = asActor(OPS, () -> reports.businessSummary(SCHOOL, from(), to(), "", ""));
    assertThat(bySchool.rows()).hasSize(1);
    assertThat(bySchool.rows().getFirst().groupLabel()).isEqualTo("报表学校");

    assertThatThrownBy(
            () -> asActor(OPS, () -> reports.businessSummary(SCHOOL, from(), to(), "WEEK", "")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("不支持的分组维度");
    assertThatThrownBy(
            () ->
                asActor(OPS, () -> reports.businessSummary(SCHOOL, from(), to(), "DAY", "GROWTH")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("不支持的报表模块");
  }

  @Test
  @Order(5)
  void summaryDrillDownListsDetailRows() {
    var details =
        asActor(
            OPS,
            () ->
                reports.metricDetails(SCHOOL, from(), to(), "DAY", from(), "enrolledCount", 1, 10));
    assertThat(details.total()).isEqualTo(1);
    assertThat(details.rows()).hasSize(1);
    var row = details.rows().getFirst();
    assertThat(row.studentNo()).isEqualTo("P001");
    assertThat(row.studentName()).isEqualTo("报表学员甲");
    assertThat(row.description()).isEqualTo("报名");
    assertThat(row.amount()).isEqualTo("1000.00");
    assertThat(row.quantity()).isEqualTo(1);

    var receipts =
        asActor(
            OPS,
            () -> reports.metricDetails(SCHOOL, from(), to(), "SCHOOL", "", "receiptCount", 1, 1));
    assertThat(receipts.total()).isEqualTo(2);
    assertThat(receipts.rows()).hasSize(1);
    assertThat(receipts.page()).isEqualTo(1);
    assertThat(receipts.size()).isEqualTo(1);
    var secondPage =
        asActor(
            OPS,
            () -> reports.metricDetails(SCHOOL, from(), to(), "SCHOOL", "", "receiptCount", 2, 1));
    assertThat(secondPage.rows()).hasSize(1);
    assertThat(secondPage.rows().getFirst().studentNo())
        .isNotEqualTo(receipts.rows().getFirst().studentNo());

    var refunds =
        asActor(
            OPS,
            () ->
                reports.metricDetails(
                    SCHOOL, from(), to(), "CAMPUS", CAMPUS_A.toString(), "refundCount", 1, 10));
    assertThat(refunds.total()).isEqualTo(1);
    assertThat(refunds.rows().getFirst().amount()).isEqualTo("100.00");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.metricDetails(
                            SCHOOL, from(), to(), "DAY", from(), "unknownMetric", 1, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("不支持的指标");
  }

  @Test
  @Order(6)
  void academicOverviewCoversStatusLessonsMoneyAndChurn() {
    var report = asActor(OPS, () -> reports.academicOverview(SCHOOL, from(), to(), null));
    assertThat(report.classCount()).isEqualTo(3);
    assertThat(report.classStatusCounts()).hasSize(3);
    assertThat(report.classStatusCounts())
        .anySatisfy(
            row -> {
              assertThat(row.status()).isEqualTo("STARTED");
              assertThat(row.label()).isEqualTo("开课中");
              assertThat(row.count()).isEqualTo(1);
            });
    assertThat(report.lessonCount()).isEqualTo(2);
    assertThat(report.closedLessonCount()).isEqualTo(1);
    assertThat(report.attendanceCount()).isEqualTo(4);
    assertThat(report.presentCount()).isEqualTo(1);
    assertThat(report.partialCount()).isEqualTo(1);
    assertThat(report.absentCount()).isEqualTo(1);
    assertThat(report.leaveCount()).isEqualTo(1);
    assertThat(report.attendanceRate()).isEqualTo("50.00%");
    assertThat(report.activeStudentCount()).isEqualTo(2);
    assertThat(report.activeEnrollmentCount()).isEqualTo(2);
    assertThat(report.totalAmount()).isEqualTo("1800.00");
    assertThat(report.consumedAmount()).isEqualTo("150.00");
    assertThat(report.amountBalance()).isEqualTo("1650.00");
    assertThat(report.totalHours()).isEqualTo("18.00");
    assertThat(report.consumedHours()).isEqualTo("1.50");
    assertThat(report.hoursBalance()).isEqualTo("16.50");
    assertThat(report.withdrawnCount()).isEqualTo(1);
    assertThat(report.transferredCount()).isEqualTo(1);

    var first =
        report.classes().stream()
            .filter(row -> row.className().equals("报表一班"))
            .findFirst()
            .orElseThrow();
    assertThat(first.statusLabel()).isEqualTo("开课中");
    assertThat(first.teacherName()).isEqualTo(TEACHER_A);
    assertThat(first.lessonCount()).isEqualTo(1);
    assertThat(first.attendanceRate()).isEqualTo("100.00%");
    assertThat(first.studentCount()).isEqualTo(1);
    assertThat(first.totalHours()).isEqualTo("10.00");
    assertThat(first.consumedHours()).isEqualTo("1.50");
    assertThat(first.hoursBalance()).isEqualTo("8.50");
    assertThat(first.totalAmount()).isEqualTo("1000.00");
    assertThat(first.consumedAmount()).isEqualTo("150.00");
    assertThat(first.amountBalance()).isEqualTo("850.00");
  }

  @Test
  @Order(7)
  void academicOverviewFiltersByCampus() {
    var report = asActor(OPS, () -> reports.academicOverview(SCHOOL, from(), to(), CAMPUS_B));
    assertThat(report.classCount()).isEqualTo(1);
    assertThat(report.classStatusCounts()).hasSize(1);
    assertThat(report.classStatusCounts().getFirst().status()).isEqualTo("CLOSED");
    assertThat(report.lessonCount()).isEqualTo(1);
    assertThat(report.totalAmount()).isEqualTo("800.00");
    assertThat(report.classes().getFirst().className()).isEqualTo("报表二班");
  }

  @Test
  @Order(8)
  void attendanceReportCoversPeriodTeacherAndCutoff() {
    var report =
        asActor(OPS, () -> reports.attendance(SCHOOL, from(), to(), null, null, null, null));
    assertThat(report.asOf()).isEqualTo(to());
    assertThat(report.rows()).hasSize(2);
    var first = report.rows().getFirst();
    assertThat(first.period()).isEqualTo(from() + " 上午");
    assertThat(first.className()).isEqualTo("报表一班");
    assertThat(first.teacherName()).isEqualTo(TEACHER_A);
    assertThat(first.campusName()).isEqualTo("报表东校区");
    assertThat(first.lessonCount()).isEqualTo(1);
    assertThat(first.enrollmentCount()).isEqualTo(2);
    assertThat(first.presentCount()).isEqualTo(1);
    assertThat(first.partialCount()).isEqualTo(1);
    assertThat(first.attendanceRate()).isEqualTo("100.00%");

    var second = report.rows().get(1);
    assertThat(second.period()).isEqualTo(to() + " 下午");
    assertThat(second.absentCount()).isEqualTo(1);
    assertThat(second.leaveCount()).isEqualTo(1);
    assertThat(second.attendanceRate()).isEqualTo("0.00%");

    assertThat(report.lessonCount()).isEqualTo(2);
    assertThat(report.presentCount()).isEqualTo(1);
    assertThat(report.absentCount()).isEqualTo(1);
    assertThat(report.attendanceRate()).isEqualTo("50.00%");

    var cutoff =
        asActor(OPS, () -> reports.attendance(SCHOOL, from(), to(), from(), null, null, null));
    assertThat(cutoff.asOf()).isEqualTo(from());
    assertThat(cutoff.rows()).hasSize(1);
    assertThat(cutoff.lessonCount()).isEqualTo(1);

    var byTeacher =
        asActor(OPS, () -> reports.attendance(SCHOOL, from(), to(), null, null, null, "王"));
    assertThat(byTeacher.rows()).hasSize(1);
    assertThat(byTeacher.rows().getFirst().className()).isEqualTo("报表一班");

    var byClass =
        asActor(OPS, () -> reports.attendance(SCHOOL, from(), to(), null, null, CLASS_B, null));
    assertThat(byClass.rows()).hasSize(1);
    assertThat(byClass.rows().getFirst().className()).isEqualTo("报表二班");

    var byCampus =
        asActor(OPS, () -> reports.attendance(SCHOOL, from(), to(), null, CAMPUS_A, null, null));
    assertThat(byCampus.rows()).hasSize(1);
    assertThat(byCampus.rows().getFirst().campusName()).isEqualTo("报表东校区");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () -> reports.attendance(SCHOOL, from(), to(), "2026/01/01", null, null, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("统计截止日格式必须为 YYYY-MM-DD");
  }

  @Test
  @Order(9)
  void roomScheduleKeepsEmptyDaysForPrinting() {
    var report =
        asActor(
            OPS,
            () -> reports.roomSchedule(SCHOOL, DAY_1.minusDays(1).toString(), to(), List.of()));
    assertThat(report.days()).hasSize(3);
    var empty = report.days().getFirst();
    assertThat(empty.day()).isEqualTo(DAY_1.minusDays(1).toString());
    assertThat(empty.rooms()).isEmpty();
    assertThat(empty.campusName()).isEmpty();

    var firstDay = report.days().get(1);
    assertThat(firstDay.campusName()).isEqualTo("报表东校区");
    assertThat(firstDay.rooms()).hasSize(1);
    var room = firstDay.rooms().getFirst();
    assertThat(room.roomId()).isEqualTo(ROOM_A);
    assertThat(room.roomName()).isEqualTo("报表教室A");
    assertThat(room.capacity()).isEqualTo(30);
    assertThat(room.lessonCount()).isEqualTo(1);
    assertThat(room.busyHours()).isEqualTo("1.50");
    assertThat(room.slots().getFirst().startsAt()).isEqualTo("09:00");
    assertThat(room.slots().getFirst().endsAt()).isEqualTo("10:30");
    assertThat(room.slots().getFirst().className()).isEqualTo("报表一班");
    assertThat(room.slots().getFirst().teacherName()).isEqualTo(TEACHER_A);
    assertThat(room.slots().getFirst().status()).isEqualTo("已确认");

    assertThat(report.days().get(2).campusName()).isEqualTo("报表西校区");
    assertThat(report.days().get(2).rooms().getFirst().slots().getFirst().status())
        .isEqualTo("已结课");
    assertThat(report.campusNames()).containsExactly("报表东校区", "报表西校区");

    var filtered =
        asActor(OPS, () -> reports.roomSchedule(SCHOOL, from(), to(), List.of(CAMPUS_B)));
    assertThat(filtered.days()).hasSize(2);
    assertThat(filtered.days().getFirst().rooms()).isEmpty();
    assertThat(filtered.days().get(1).rooms().getFirst().roomName()).isEqualTo("报表教室B");

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.roomSchedule(
                            SCHOOL, DAY_1.minusDays(31).toString(), to(), List.of())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("日期范围不能超过31天");
  }

  @Test
  @Order(10)
  void columnTemplateStoresAliasesAndVisibility() {
    var defaults = asActor(OPS, () -> reports.columnTemplate(SCHOOL, "DAILY"));
    assertThat(defaults.reportName()).isEqualTo("每日运营概况");
    assertThat(defaults.options()).hasSize(17);
    assertThat(defaults.columns()).hasSize(17);
    assertThat(defaults.columns()).allSatisfy(column -> assertThat(column.visible()).isTrue());
    assertThat(defaults.updatedAt()).isNull();

    var saved =
        asActor(
            OPS,
            () ->
                reports.saveColumnTemplate(
                    SCHOOL,
                    "DAILY",
                    new Reports.TemplateInput(
                        List.of(
                            new Reports.TemplateColumn("date", "营业日", true, 0),
                            new Reports.TemplateColumn("campusName", "校区", true, 1),
                            new Reports.TemplateColumn("enrolledCount", "报名人数", true, 2),
                            new Reports.TemplateColumn("refundAmount", "退费金额", false, 3)))));
    assertThat(saved.columns()).hasSize(4);
    assertThat(saved.updatedAt()).isNotNull();
    var template = asActor(OPS, () -> reports.templateColumns(SCHOOL, "DAILY"));
    assertThat(template).hasSize(4);
    assertThat(template.get(2).label()).isEqualTo("报名人数");
    assertThat(template.get(3).visible()).isFalse();
    assertThat(
            asActor(
                OPS, () -> reports.applyAliases(SCHOOL, "DAILY", List.of("date", "enrolledCount"))))
        .containsExactly("营业日", "报名人数");
    assertThat(
            scalar(
                "select count(*) from audit.business_event where action='REPORT_TEMPLATE_SAVED'"))
        .isGreaterThanOrEqualTo(1);

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.saveColumnTemplate(
                            SCHOOL,
                            "DAILY",
                            new Reports.TemplateInput(
                                List.of(new Reports.TemplateColumn("nope", "未知", true, 0))))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.saveColumnTemplate(
                            SCHOOL, "DAILY", new Reports.TemplateInput(List.of()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("至少保留一列");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.saveColumnTemplate(
                            SCHOOL,
                            "DAILY",
                            new Reports.TemplateInput(
                                List.of(
                                    new Reports.TemplateColumn("date", "营业日", true, 0),
                                    new Reports.TemplateColumn("date", "日期", true, 1))))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("报表列不能重复");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.saveColumnTemplate(
                            SCHOOL,
                            "DAILY",
                            new Reports.TemplateInput(
                                List.of(
                                    new Reports.TemplateColumn("date", "一".repeat(25), true, 0))))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("列别名不能超过24个字符");
  }

  @Test
  @Order(11)
  void exportCsvUsesStoredAliasesAndWritesAudit() {
    var csv =
        asActor(
            OPS,
            () ->
                reports.exportCsv(
                    "REPORT_DAILY",
                    SCHOOL,
                    from(),
                    to(),
                    "",
                    List.of("date", "campusName", "enrolledCount")));
    var parsed = ExportWorkbook.parseRows(csv);
    assertThat(parsed.getFirst()).containsExactly("营业日", "校区", "报名人数");
    assertThat(parsed).hasSize(4);
    assertThat(parsed.get(1).getFirst()).isEqualTo(from());
    assertThat(parsed.get(1).get(1)).isEqualTo("报表东校区");
    assertThat(parsed.get(1).get(2)).isEqualTo("1");
    assertThat(
            scalar(
                "select count(*) from audit.query_event where action='REPORT_EXPORTED' and domain='DAILY'"))
        .isGreaterThanOrEqualTo(1);
    assertThat(asActor(OPS, () -> reports.columnTemplate(SCHOOL, "DAILY")).columns()).hasSize(4);

    var removed = asActor(OPS, () -> reports.deleteColumnTemplate(SCHOOL, "DAILY"));
    assertThat(removed).isTrue();
    assertThat(asActor(OPS, () -> reports.templateColumns(SCHOOL, "DAILY"))).hasSize(17);
    assertThatThrownBy(() -> asActor(OPS, () -> reports.deleteColumnTemplate(SCHOOL, "DAILY")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("该报表还没有自定义列模板");
  }

  @Test
  @Order(12)
  void reportExportRunsThroughPersistentTaskAndReusesRequestId() {
    var requestId = UUID.randomUUID();
    var command =
        new CreateExport(
            "REPORT_DAILY",
            SCHOOL,
            requestId,
            from(),
            to(),
            "CSV",
            List.of("date", "campusName", "enrolledCount"),
            null,
            null,
            null,
            "");
    var created = asActor(OPS, () -> exports.create(command));
    assertThat(created.exportType()).isEqualTo("REPORT_DAILY");
    assertThat(created.status()).isEqualTo("PENDING");

    var again = asActor(OPS, () -> exports.create(command));
    assertThat(again.id()).isEqualTo(created.id());

    exports.dispatchPending();
    var done = asActor(OPS, () -> exports.get(created.id()));
    assertThat(done.status()).isEqualTo("COMPLETED");
    assertThat(done.rowCount()).isEqualTo(3);
    var content =
        new String(asActor(OPS, () -> exports.download(created.id())), StandardCharsets.UTF_8);
    assertThat(ExportWorkbook.parseRows(content).getFirst()).containsExactly("日期", "校区", "报名数");
    assertThat(ExportWorkbook.parseRows(content)).hasSize(4);

    var conflicting =
        new CreateExport(
            "REPORT_DAILY",
            SCHOOL,
            requestId,
            from(),
            to(),
            "CSV",
            List.of("date"),
            null,
            null,
            null,
            "");
    assertThatThrownBy(() -> asActor(OPS, () -> exports.create(conflicting)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("请求标识已用于不同导出参数");

    var preview =
        asActor(
            OPS,
            () ->
                exports.preview(
                    new CreateExportPreview(
                        "REPORT_DAILY",
                        SCHOOL,
                        from(),
                        to(),
                        null,
                        null,
                        null,
                        List.of("date", "campusName", "enrolledCount"),
                        "")));
    assertThat(preview.rowCount()).isEqualTo(3);
    assertThat(preview.columnCount()).isEqualTo(3);
    assertThat(preview.overLimit()).isFalse();
  }

  @Test
  @Order(13)
  void capabilitiesListReadableSchoolsAndCampuses() {
    var scope = asActor(OPS, () -> reports.capabilities());
    assertThat(scope.schools()).hasSize(1);
    var school = scope.schools().getFirst();
    assertThat(school.id()).isEqualTo(SCHOOL);
    assertThat(school.name()).isEqualTo("报表学校");
    assertThat(school.campuses()).hasSize(3);
    assertThat(school.campuses()).extracting(Reports.CampusOption::name).contains("报表南校区");
  }

  @Test
  @Order(14)
  void reportReadRequiresPermission() {
    assertThatThrownBy(
            () -> asActor(OUTSIDER, () -> reports.dailyOperations(SCHOOL, from(), to(), null)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(asActor(VIEWER, () -> reports.dailyOperations(SCHOOL, from(), to(), null)).rows())
        .hasSize(2);
    assertThatThrownBy(
            () ->
                asActor(
                    VIEWER,
                    () ->
                        exports.create(
                            new CreateExport(
                                "REPORT_DAILY",
                                SCHOOL,
                                UUID.randomUUID(),
                                from(),
                                to(),
                                "CSV",
                                List.of("date"),
                                null,
                                null,
                                null,
                                ""))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(ReportService.reportName("REPORT_ROOM")).isEqualTo("教室每日安排");
    assertThat(ReportService.exportTypeOf("daily")).isEqualTo("REPORT_DAILY");
    assertThat(ReportService.isReportExportType("REPORT_WEEKLY")).isFalse();
    assertThat(ReportService.reportKeyOf("REPORT_ATTENDANCE")).isEqualTo("ATTENDANCE");
  }

  @Test
  @Order(15)
  void dateRangeValidationsAreExplicit() {
    assertThatThrownBy(() -> asActor(OPS, () -> reports.dailyOperations(SCHOOL, "", to(), null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("开始日期与结束日期必填");
    assertThatThrownBy(
            () -> asActor(OPS, () -> reports.dailyOperations(SCHOOL, "2026-13-01", to(), null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("日期格式必须为 YYYY-MM-DD");
    assertThatThrownBy(
            () -> asActor(OPS, () -> reports.dailyOperations(SCHOOL, to(), from(), null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("结束日期不能早于开始日期");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        reports.dailyOperations(
                            SCHOOL, DAY_1.minusDays(400).toString(), to(), null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("日期范围不能超过367天");
  }
}
