package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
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
import org.teraschool.teaching.api.CreateClass;
import org.teraschool.teaching.api.Homework;
import org.teraschool.teaching.api.Homework.CreateHomework;
import org.teraschool.teaching.api.Homework.GradeSubmission;
import org.teraschool.teaching.api.Homework.HomeworkView;
import org.teraschool.teaching.api.Homework.SubmitHomework;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;

/** 作业：布置 → 提交 → 批改/退回；逾期只打标记，同一作业每名学员一条提交，跨学员不可互相操作。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HomeworkTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      STUDENT_A_ACCOUNT = UUID.randomUUID(),
      STUDENT_B_ACCOUNT = UUID.randomUUID();

  @Autowired TeachingCommands teaching;
  @Autowired Homework homeworks;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'作业机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','作业学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'作业课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'作业产品',1)",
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
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,'{noop}x'),(?,?,?,'{noop}x'),(?,?,?,'{noop}x')",
        OPS,
        TENANT,
        "homework-ops",
        STUDENT_A_ACCOUNT,
        TENANT,
        "homework-student-a",
        STUDENT_B_ACCOUNT,
        TENANT,
        "homework-student-b");
    for (var action : new String[] {"TEACHING_READ", "TEACHING_MAINTAIN", "HOMEWORK_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    for (var account : List.of(STUDENT_A_ACCOUNT, STUDENT_B_ACCOUNT))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'HOMEWORK_SUBMIT','ALLOW')",
          TENANT,
          account,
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

  UUID newClass() {
    var created =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "作业班" + UUID.randomUUID())));
    activateTestClass(created.id());
    return created.id();
  }

  /** 独立学员 + 生效报名，并加入班级；返回报名编号。 */
  UUID member(UUID classId) throws Exception {
    var student = UUID.randomUUID();
    var enrollment = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,'FEMALE',?)",
        student,
        TENANT,
        "HW" + enrollment.toString().replace("-", "").substring(0, 8),
        "作业学员" + enrollment.toString().substring(0, 4),
        SCHOOL);
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,service_fee,settlement_mode,status)"
            + " values (?,?,?,?,?,?,'作业课程','作业产品',1000.00,10.00,0,1,'ACTIVE')",
        enrollment,
        TENANT,
        SCHOOL,
        student,
        PRODUCT,
        PRICE);
    update(
        "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount) values (?,?,'ORIGINAL',1000.00)",
        TENANT,
        enrollment);
    update(
        "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active)"
            + " values (?,?,?,CURRENT_DATE,true)",
        TENANT,
        enrollment,
        classId);
    return enrollment;
  }

  HomeworkView newHomework(UUID classId, String title, String dueAt) {
    return asActor(
        OPS,
        () ->
            homeworks.create(
                new CreateHomework(UUID.randomUUID(), classId, null, title, "完成练习册", dueAt)));
  }

  @Test
  void publishSubmitAndGrade() throws Exception {
    var classId = newClass();
    var enrollment = member(classId);
    var homework = newHomework(classId, "第一次作业", "2099-01-01 10:00");
    assertThat(homework.status()).isEqualTo("PUBLISHED");
    assertThat(homework.submissions()).isZero();
    var submitted =
        asActor(
            STUDENT_A_ACCOUNT,
            () ->
                homeworks.submit(
                    homework.id(), new SubmitHomework(UUID.randomUUID(), enrollment, "第一题答案")));
    assertThat(submitted.status()).isEqualTo("SUBMITTED");
    assertThat(submitted.late()).isFalse();
    assertThat(submitted.studentName()).isNotBlank();
    var graded =
        asActor(
            OPS,
            () ->
                homeworks.grade(
                    submitted.id(),
                    new GradeSubmission(
                        UUID.randomUUID(), submitted.version(), new BigDecimal("88.50"), "思路清楚")));
    assertThat(graded.status()).isEqualTo("GRADED");
    assertThat(graded.score()).isEqualByComparingTo("88.50");
    assertThat(graded.comment()).isEqualTo("思路清楚");
    assertThat(graded.gradedBy()).isEqualTo(OPS);
    assertThat(graded.gradedAt()).isNotBlank();
    assertThat(asActor(OPS, () -> homeworks.submissions(homework.id()))).hasSize(1);
    assertThat(asActor(OPS, () -> homeworks.list(classId)).get(0).submissions()).isEqualTo(1);
  }

  @Test
  void lateSubmissionIsMarkedButNotBlocked() throws Exception {
    var classId = newClass();
    var enrollment = member(classId);
    var homework = newHomework(classId, "过期作业", "2026-01-01 09:00");
    var submitted =
        asActor(
            STUDENT_B_ACCOUNT,
            () ->
                homeworks.submit(
                    homework.id(), new SubmitHomework(UUID.randomUUID(), enrollment, "补交内容")));
    assertThat(submitted.late()).isTrue();
    assertThat(submitted.status()).isEqualTo("SUBMITTED");
  }

  @Test
  void returnAllowsResubmissionOnTheSameRow() throws Exception {
    var classId = newClass();
    var enrollment = member(classId);
    var homework = newHomework(classId, "可退回作业", "2099-02-01 10:00");
    var submitted =
        asActor(
            STUDENT_A_ACCOUNT,
            () ->
                homeworks.submit(
                    homework.id(), new SubmitHomework(UUID.randomUUID(), enrollment, "初稿")));
    var graded =
        asActor(
            OPS,
            () ->
                homeworks.grade(
                    submitted.id(),
                    new GradeSubmission(
                        UUID.randomUUID(), submitted.version(), new BigDecimal("70"), "勉强")));
    var returned =
        asActor(
            OPS,
            () ->
                homeworks.returnSubmission(
                    graded.id(),
                    new GradeSubmission(UUID.randomUUID(), graded.version(), null, "请重写第二题")));
    assertThat(returned.status()).isEqualTo("RETURNED");
    assertThat(returned.comment()).isEqualTo("请重写第二题");
    var resubmitted =
        asActor(
            STUDENT_A_ACCOUNT,
            () ->
                homeworks.submit(
                    homework.id(), new SubmitHomework(UUID.randomUUID(), enrollment, "第二版")));
    assertThat(resubmitted.id()).isEqualTo(submitted.id());
    assertThat(resubmitted.status()).isEqualTo("SUBMITTED");
    assertThat(resubmitted.content()).isEqualTo("第二版");
    assertThat(resubmitted.score()).isNull();
    assertThat(resubmitted.gradedAt()).isNull();
    assertThat(resubmitted.version()).isEqualTo(returned.version() + 1);
  }

  @Test
  void studentsCannotSubmitForOthersOrGrade() throws Exception {
    var classId = newClass();
    var enrollmentA = member(classId);
    var homework = newHomework(classId, "隔离作业", "2099-03-01 10:00");
    var submitted =
        asActor(
            STUDENT_A_ACCOUNT,
            () ->
                homeworks.submit(
                    homework.id(), new SubmitHomework(UUID.randomUUID(), enrollmentA, "A 的答案")));
    // 学员账号与学员档案的绑定由学员门户统一承接，这里只保证不能给其他班级的报名交作业。
    var otherEnrollment = member(newClass());
    assertThatThrownBy(
            () ->
                asActor(
                    STUDENT_B_ACCOUNT,
                    () ->
                        homeworks.submit(
                            homework.id(),
                            new SubmitHomework(UUID.randomUUID(), otherEnrollment, "跨班提交"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("ENROLLMENT_NOT_IN_CLASS");
    assertThatThrownBy(
            () ->
                asActor(
                    STUDENT_B_ACCOUNT,
                    () ->
                        homeworks.grade(
                            submitted.id(),
                            new GradeSubmission(
                                UUID.randomUUID(),
                                submitted.version(),
                                new BigDecimal("100"),
                                "自评"))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(STUDENT_B_ACCOUNT, () -> homeworks.submissions(homework.id())))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(STUDENT_B_ACCOUNT, () -> homeworks.list(classId)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void homeworkCreationIsIdempotentAndScopedToClass() throws Exception {
    var classId = newClass();
    var request = UUID.randomUUID();
    var first =
        asActor(
            OPS,
            () ->
                homeworks.create(
                    new CreateHomework(request, classId, null, "幂等作业", "要求", "2099-04-01 10:00")));
    var repeated =
        asActor(
            OPS,
            () ->
                homeworks.create(
                    new CreateHomework(request, classId, null, "幂等作业", "要求", "2099-04-01 10:00")));
    assertThat(repeated.id()).isEqualTo(first.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        homeworks.create(
                            new CreateHomework(
                                request, classId, null, "改了标题", "要求", "2099-04-01 10:00"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    var otherClass = newClass();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        homeworks.create(
                            new CreateHomework(
                                UUID.randomUUID(),
                                classId,
                                UUID.randomUUID(),
                                "错班课次",
                                "要求",
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("课次不属于该班级");
    assertThat(asActor(OPS, () -> homeworks.get(first.id())).title()).isEqualTo("幂等作业");
  }
}
