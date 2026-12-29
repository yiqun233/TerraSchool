package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.util.List;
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
import org.teraschool.teaching.api.*;

/** 预进班、整班合并与未进班监控：预览数字、容量门禁、迁移、幂等与汇总筛选。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClassMergeAndPreassignmentTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPERATOR = UUID.randomUUID(),
      READER = UUID.randomUUID();

  @Autowired TeachingCommands commands;
  @Autowired TeachingQueries queries;
  @Autowired EnrollmentInsights insights;
  @Autowired org.jooq.DSLContext sql;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "合并与预进班机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','合并与预进班学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'合并课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'合并产品',1)",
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
    for (var account : List.of(OPERATOR, READER))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "merge-" + account.toString().substring(0, 8),
          "{noop}not-used");
    for (var action :
        new String[] {
          "TEACHING_READ", "TEACHING_MAINTAIN", "CLASS_PREASSIGN", "CLASS_MERGE", "ENROLLMENT_READ"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPERATOR,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'TEACHING_READ','ALLOW')",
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

  ClassView newClass(String name, Integer capacity) throws Exception {
    var created =
        asActor(
            OPERATOR,
            () ->
                commands.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, name, "NORMAL", false, capacity)));
    // 班级创建后是待定班；合并、入班与预进班都按新班（已审核）语义验证，
    // 审核与开班流程本身由 ClassLifecycleTest 单独覆盖。
    update("update teaching.class set status='ACTIVE' where id=?", created.id());
    return created;
  }

  UUID activeEnrollment() throws Exception {
    var id = UUID.randomUUID();
    var student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        student,
        TENANT,
        "CM" + id.toString().replace("-", "").substring(0, 6),
        "合并学员" + id.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,service_fee,settlement_mode,status)"
            + " values (?,?,?,?,?,?,'合并课程','合并产品',1000.00,10.00,0,1,'ACTIVE')",
        id,
        TENANT,
        SCHOOL,
        student,
        PRODUCT,
        PRICE);
    update(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount) values (?,?,'ORIGINAL',1000.00)",
        TENANT,
        id);
    update(
        "insert into enrollment.enrollment_course(tenant_id,enrollment_id,curriculum_id,hours,amount)"
            + " values (?,?,?,10.00,1000.00)",
        TENANT,
        id,
        CURRICULUM);
    return id;
  }

  static Object adminValue(String text, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(text)) {
      for (var i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var rs = s.executeQuery()) {
        rs.next();
        return rs.getObject(1);
      }
    }
  }

  static UUID studentOf(UUID enrollment) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select student_id from enrollment.enrollment where id=?")) {
      s.setObject(1, enrollment);
      try (var rs = s.executeQuery()) {
        rs.next();
        return (UUID) rs.getObject(1);
      }
    }
  }

  void markPaid(UUID enrollment, String amount) throws Exception {
    var receipt = UUID.randomUUID();
    var student = studentOf(enrollment);
    update(
        "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,status,"
            + "purpose,method_label_snapshot,purpose_label_snapshot)"
            + " values (?,?,?,?,?,'CASH',CURRENT_DATE,'CONFIRMED','TUITION','现金','学费')",
        receipt,
        TENANT,
        SCHOOL,
        student,
        new java.math.BigDecimal(amount));
    update(
        "insert into funds.allocation(tenant_id,receipt_id,enrollment_id,amount,status)"
            + " values (?,?,?,?,'ACTIVE')",
        TENANT,
        receipt,
        enrollment,
        new java.math.BigDecimal(amount));
  }

  UUID addMember(UUID classId, UUID enrollment) {
    asActor(OPERATOR, () -> commands.addMember(classId, new AddClassMember(enrollment)));
    return enrollment;
  }

  @Test
  void mergePreviewReportsCountsAndRejectsInsufficientCapacity() throws Exception {
    var target = newClass("容量目标班" + UUID.randomUUID().toString().substring(0, 4), 1);
    var source = newClass("容量源班" + UUID.randomUUID().toString().substring(0, 4), null);
    addMember(source.id(), activeEnrollment());
    addMember(source.id(), activeEnrollment());

    var preview = asActor(OPERATOR, () -> queries.mergePreview(source.id(), target.id()));
    assertThat(preview.sourceMemberCount()).isEqualTo(2);
    assertThat(preview.migratableMemberCount()).isEqualTo(2);
    assertThat(preview.targetRemainingCapacity()).isEqualTo(1);
    assertThat(preview.blockers()).contains("CLASS_MERGE_CAPACITY");
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        commands.mergeClass(
                            source.id(), new MergeClass(UUID.randomUUID(), target.id()))))
        .isInstanceOf(ClassOperationConflict.class)
        .hasMessage("CLASS_MERGE_CAPACITY");
  }

  @Test
  void mergeMovesMembersAndFutureLessonsThenClosesSourceIdempotently() throws Exception {
    var suffix = UUID.randomUUID().toString().substring(0, 4);
    var target = newClass("合并目标班" + suffix, 10);
    var source = newClass("合并源班" + suffix, 10);
    var enrollment = activeEnrollment();
    addMember(source.id(), enrollment);
    var futureLesson = UUID.randomUUID();
    var historyLesson = UUID.randomUUID();
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,"
            + "teacher_name,room_name,topic,hours,status) values (?,?,?,?,?, '09:00','10:00',"
            + " '合并教师','合并教室','未来课',1.00,'DRAFT')",
        futureLesson,
        TENANT,
        source.id(),
        CURRICULUM,
        LocalDate.now().plusDays(7));
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,"
            + "teacher_name,room_name,topic,hours,status) values (?,?,?,?,?, '09:00','10:00',"
            + " '合并教师','合并教室','历史课',1.00,'CLOSED')",
        historyLesson,
        TENANT,
        source.id(),
        CURRICULUM,
        LocalDate.now().minusDays(7));

    var requestId = UUID.randomUUID();
    var result =
        asActor(
            OPERATOR,
            () -> commands.mergeClass(source.id(), new MergeClass(requestId, target.id())));
    assertThat(result.migratedMembers()).isEqualTo(1);
    assertThat(result.migratedLessons()).isEqualTo(1);
    assertThat(result.sourceStatus()).isEqualTo("CLOSED");
    assertThat(result.targetStatus()).isEqualTo("ACTIVE");
    assertThat(
            adminValue(
                "select active from teaching.enrollment_class where enrollment_id=? and class_id=?",
                enrollment,
                source.id()))
        .isEqualTo(false);
    assertThat(
            adminValue(
                "select active from teaching.enrollment_class where enrollment_id=? and class_id=?",
                enrollment,
                target.id()))
        .isEqualTo(true);
    assertThat(adminValue("select class_id from teaching.lesson where id=?", futureLesson))
        .isEqualTo(target.id());
    assertThat(adminValue("select class_id from teaching.lesson where id=?", historyLesson))
        .isEqualTo(source.id());
    assertThat(adminValue("select status from teaching.class where id=?", source.id()))
        .isEqualTo("CLOSED");

    var replay =
        asActor(
            OPERATOR,
            () -> commands.mergeClass(source.id(), new MergeClass(requestId, target.id())));
    assertThat(replay.migratedMembers()).isEqualTo(1);
    assertThat(replay.migratedLessons()).isEqualTo(1);
    assertThat(
            adminValue(
                "select count(*) from teaching.enrollment_class where enrollment_id=? and class_id=? and active",
                enrollment,
                target.id()))
        .isEqualTo(1L);
  }

  @Test
  void preassignmentRegistersCancelsAndConfirmsIntoClass() throws Exception {
    var classView = newClass("预进班班" + UUID.randomUUID().toString().substring(0, 4), 10);
    var enrollment = activeEnrollment();
    var created =
        asActor(
            OPERATOR,
            () ->
                commands.createPreassignment(
                    new CreatePreassignment(
                        UUID.randomUUID(), enrollment, classView.id(), "等待付款")));
    assertThat(created.status()).isEqualTo("PENDING");
    assertThat(created.version()).isZero();
    var list = asActor(OPERATOR, () -> queries.preassignments(null, enrollment, null, 0, 20));
    assertThat(list.total()).isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        commands.createPreassignment(
                            new CreatePreassignment(
                                UUID.randomUUID(), enrollment, classView.id(), null))))
        .isInstanceOf(ClassOperationConflict.class)
        .hasMessage("PREASSIGNMENT_ALREADY_PENDING");

    var canceled =
        asActor(
            OPERATOR,
            () ->
                commands.cancelPreassignment(
                    created.id(), new CancelPreassignment(UUID.randomUUID(), created.version())));
    assertThat(canceled.status()).isEqualTo("CANCELED");

    var again =
        asActor(
            OPERATOR,
            () ->
                commands.createPreassignment(
                    new CreatePreassignment(
                        UUID.randomUUID(), enrollment, classView.id(), "重新登记")));
    assertThat(again.status()).isEqualTo("PENDING");
    assertThat(again.id()).isNotEqualTo(created.id());
    var confirmed =
        asActor(
            OPERATOR,
            () ->
                commands.confirmPreassignment(
                    again.id(), new ConfirmPreassignment(UUID.randomUUID(), again.version())));
    assertThat(confirmed.status()).isEqualTo("CONFIRMED");
    assertThat(asActor(OPERATOR, () -> insights.trace(enrollment, "", "")).events())
        .extracting("action")
        .contains("PREASSIGNED", "PREASSIGNMENT_CANCELED", "PREASSIGNMENT_CONFIRMED");
    assertThat(
            adminValue(
                "select active from teaching.enrollment_class where enrollment_id=? and class_id=?",
                enrollment,
                classView.id()))
        .isEqualTo(true);
    assertThatThrownBy(
            () ->
                asActor(
                    OPERATOR,
                    () ->
                        commands.cancelPreassignment(
                            again.id(),
                            new CancelPreassignment(UUID.randomUUID(), confirmed.version()))))
        .isInstanceOf(ClassOperationConflict.class)
        .hasMessage("PREASSIGNMENT_NOT_PENDING");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.createPreassignment(
                            new CreatePreassignment(
                                UUID.randomUUID(), enrollment, classView.id(), null))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void unassignedEnrollmentsReportSummaryAmountsAndFilters() throws Exception {
    var hint = "未进班候选班" + UUID.randomUUID().toString().substring(0, 4);
    var candidate = newClass(hint, 5);
    var unpaid = activeEnrollment();
    var paid = activeEnrollment();
    markPaid(paid, "1000.00");
    var assigned = activeEnrollment();
    addMember(candidate.id(), assigned);

    var page =
        asActor(OPERATOR, () -> queries.unassignedEnrollments(SCHOOL, "", "", null, hint, 0, 20));
    assertThat(page.summary().total()).isEqualTo(2);
    assertThat(page.summary().paidNotEntered()).isEqualTo(1);
    assertThat(page.summary().unpaidNotEntered()).isEqualTo(1);
    assertThat(page.items()).hasSize(2);
    var unpaidRow =
        page.items().stream()
            .filter(row -> row.enrollmentId().equals(unpaid))
            .findFirst()
            .orElseThrow();
    assertThat(unpaidRow.dueAmount()).isEqualByComparingTo("1000.00");
    assertThat(unpaidRow.receivedAmount()).isEqualByComparingTo("0.00");
    assertThat(unpaidRow.outstandingAmount()).isEqualByComparingTo("1000.00");
    assertThat(unpaidRow.studentType()).isEqualTo("REGULAR");
    assertThat(unpaidRow.suggestedClasses())
        .extracting(SuggestedClassView::classId)
        .contains(candidate.id());
    var paidRow =
        page.items().stream()
            .filter(row -> row.enrollmentId().equals(paid))
            .findFirst()
            .orElseThrow();
    assertThat(paidRow.receivedAmount()).isEqualByComparingTo("1000.00");
    assertThat(paidRow.outstandingAmount()).isEqualByComparingTo("0.00");

    var onlyUnpaid =
        asActor(
            OPERATOR, () -> queries.unassignedEnrollments(SCHOOL, "", "", "UNPAID", hint, 0, 20));
    assertThat(onlyUnpaid.items()).hasSize(1);
    assertThat(onlyUnpaid.items().getFirst().enrollmentId()).isEqualTo(unpaid);
    var onlyPaid =
        asActor(OPERATOR, () -> queries.unassignedEnrollments(SCHOOL, "", "", "PAID", hint, 0, 20));
    assertThat(onlyPaid.items()).hasSize(1);
    assertThat(onlyPaid.items().getFirst().enrollmentId()).isEqualTo(paid);

    update("update enrollment.enrollment set enrolled_on=date '2020-01-06' where id=?", unpaid);
    var corrected =
        asActor(
            OPERATOR,
            () ->
                queries.unassignedEnrollments(
                    SCHOOL, "2020-01-06", "2020-01-06", null, hint, 0, 20));
    assertThat(corrected.items()).extracting(row -> row.enrollmentId()).containsExactly(unpaid);
    update("update teaching.class set status='DRAFT' where id=?", candidate.id());
    var draft =
        asActor(
            OPERATOR,
            () ->
                queries.unassignedEnrollments(
                    SCHOOL, "2020-01-06", "2020-01-06", null, null, 0, 20));
    assertThat(draft.items().getFirst().suggestedClasses())
        .noneMatch(item -> item.classId().equals(candidate.id()));
  }
}
