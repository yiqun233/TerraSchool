package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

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
import org.teraschool.teaching.api.CreateLesson;
import org.teraschool.teaching.api.LessonFeedback;
import org.teraschool.teaching.api.LessonFeedback.CreateLessonFeedback;
import org.teraschool.teaching.api.LessonFeedback.FeedbackView;
import org.teraschool.teaching.api.LessonView;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;

/** 反馈：授课反馈按课次、结课反馈按课次或班级；模板内置；顾问按分班范围查阅，教师只看本人课次。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LessonFeedbackTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      TEACHER_ACCOUNT = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      ADVISOR = UUID.randomUUID();

  @Autowired TeachingCommands teaching;
  @Autowired LessonFeedback feedbacks;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'反馈机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','反馈学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'反馈课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name,active) values (?,?,?,'反馈老师',true)",
        TEACHER,
        TENANT,
        SCHOOL);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash)"
            + " values (?,?,?,'{noop}x'),(?,?,?,'{noop}x'),(?,?,?,'{noop}x')",
        OPS,
        TENANT,
        "feedback-ops",
        TEACHER_ACCOUNT,
        TENANT,
        "feedback-teacher",
        ADVISOR,
        TENANT,
        "feedback-advisor");
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,'反馈老师',?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        TEACHER_ACCOUNT);
    update(
        "update organization.teacher set employee_id=(select id from organization.employee where account_id=?)"
            + " where id=?",
        TEACHER_ACCOUNT,
        TEACHER);
    for (var action : new String[] {"TEACHING_READ", "TEACHING_MAINTAIN", "FEEDBACK_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    for (var action : new String[] {"TEACHING_SELF_READ", "FEEDBACK_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          TEACHER_ACCOUNT,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'FEEDBACK_READ','ALLOW')",
        TENANT,
        ADVISOR,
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
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "反馈班" + UUID.randomUUID())));
    activateTestClass(created.id());
    return created.id();
  }

  LessonView lesson(UUID classId, String date, UUID teacherId) {
    return asActor(
        OPS,
        () ->
            teaching.createLesson(
                new CreateLesson(
                    UUID.randomUUID(),
                    classId,
                    date,
                    "09:00",
                    "10:00",
                    null,
                    null,
                    "反馈课",
                    "1.00",
                    teacherId,
                    null)));
  }

  FeedbackView lessonFeedback(UUID classId, UUID lessonId, UUID teacherId, String content) {
    return asActor(
        OPS,
        () ->
            feedbacks.create(
                new CreateLessonFeedback(
                    UUID.randomUUID(),
                    classId,
                    lessonId,
                    teacherId,
                    "LESSON",
                    "PROGRESS",
                    content,
                    "CLASS")));
  }

  @Test
  void lessonFeedbackRequiresLessonAndDefaultsTeacher() {
    var classId = newClass();
    var lesson = lesson(classId, "2026-08-03", TEACHER);
    var recorded = lessonFeedback(classId, lesson.id(), null, "本节掌握良好");
    assertThat(recorded.kind()).isEqualTo("LESSON");
    assertThat(recorded.lessonId()).isEqualTo(lesson.id());
    assertThat(recorded.teacherId()).isEqualTo(TEACHER);
    assertThat(recorded.teacherName()).isEqualTo("反馈老师");
    assertThat(recorded.template()).isEqualTo("PROGRESS");
    assertThat(recorded.lessonDate()).isEqualTo("2026-08-03");
    assertThat(recorded.visibility()).isEqualTo("CLASS");
    assertThatThrownBy(() -> lessonFeedback(classId, null, TEACHER, "没有课次的授课反馈"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("授课反馈必须关联课次");
  }

  @Test
  void closingFeedbackSupportsClassLevelAndBuiltInTemplates() {
    var classId = newClass();
    var templates = asActor(OPS, feedbacks::templates);
    assertThat(templates).hasSize(6);
    assertThat(templates.stream().filter(item -> item.kind().equals("LESSON")))
        .extracting(LessonFeedback.FeedbackTemplate::code)
        .containsExactly("STANDARD", "PROGRESS", "ATTITUDE");
    assertThat(templates.stream().filter(item -> item.kind().equals("CLOSING")))
        .extracting(LessonFeedback.FeedbackTemplate::label)
        .containsExactly("结课总结", "阶段成果", "后续建议");
    var closing =
        asActor(
            OPS,
            () ->
                feedbacks.create(
                    new CreateLessonFeedback(
                        UUID.randomUUID(),
                        classId,
                        null,
                        null,
                        "CLOSING",
                        "SUGGESTION",
                        "建议继续巩固计算",
                        "SCHOOL")));
    assertThat(closing.kind()).isEqualTo("CLOSING");
    assertThat(closing.lessonId()).isNull();
    assertThat(closing.template()).isEqualTo("SUGGESTION");
    assertThat(closing.visibility()).isEqualTo("SCHOOL");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        feedbacks.create(
                            new CreateLessonFeedback(
                                UUID.randomUUID(),
                                classId,
                                null,
                                null,
                                "CLOSING",
                                "ATTITUDE",
                                "模板错配",
                                "CLASS"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("反馈模板不存在或不适配该类型");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        feedbacks.create(
                            new CreateLessonFeedback(
                                UUID.randomUUID(),
                                classId,
                                null,
                                null,
                                "CLOSING",
                                "STANDARD",
                                "  ",
                                "CLASS"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("反馈内容需为 1 到 4000 字");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        feedbacks.create(
                            new CreateLessonFeedback(
                                UUID.randomUUID(),
                                classId,
                                null,
                                null,
                                "MIDTERM",
                                "STANDARD",
                                "类型错",
                                "CLASS"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("反馈类型只能是授课反馈（LESSON）或结课反馈（CLOSING）");
  }

  @Test
  void eachLessonKeepsItsOwnFeedbackAndDuplicatesAreRejected() {
    var classId = newClass();
    var first = lesson(classId, "2026-08-04", TEACHER);
    var second = lesson(classId, "2026-08-05", TEACHER);
    var request = UUID.randomUUID();
    var created =
        asActor(
            OPS,
            () ->
                feedbacks.create(
                    new CreateLessonFeedback(
                        request,
                        classId,
                        first.id(),
                        TEACHER,
                        "LESSON",
                        "STANDARD",
                        "第一次",
                        "CLASS")));
    var repeated =
        asActor(
            OPS,
            () ->
                feedbacks.create(
                    new CreateLessonFeedback(
                        request,
                        classId,
                        first.id(),
                        TEACHER,
                        "LESSON",
                        "STANDARD",
                        "第一次",
                        "CLASS")));
    assertThat(repeated.id()).isEqualTo(created.id());
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        feedbacks.create(
                            new CreateLessonFeedback(
                                request,
                                classId,
                                first.id(),
                                TEACHER,
                                "LESSON",
                                "STANDARD",
                                "改了内容",
                                "CLASS"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(() -> lessonFeedback(classId, first.id(), TEACHER, "同一课次再记一条"))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("FEEDBACK_ALREADY_RECORDED");
    var anotherLesson = lessonFeedback(classId, second.id(), TEACHER, "第二次课单独记");
    assertThat(anotherLesson.lessonId()).isEqualTo(second.id());
  }

  @Test
  void advisorReadsByClassScopeAndTeacherOnlySeesOwnLessons() {
    var classId = newClass();
    var lesson = lesson(classId, "2026-08-06", TEACHER);
    var recorded = lessonFeedback(classId, lesson.id(), null, "顾问可见的课堂反馈");
    var visible = asActor(ADVISOR, () -> feedbacks.list(classId, null, null));
    assertThat(visible).extracting(FeedbackView::id).contains(recorded.id());
    assertThat(asActor(ADVISOR, () -> feedbacks.list(classId, lesson.id(), "LESSON"))).hasSize(1);
    assertThatThrownBy(
            () ->
                asActor(
                    ADVISOR,
                    () ->
                        feedbacks.create(
                            new CreateLessonFeedback(
                                UUID.randomUUID(),
                                classId,
                                lesson.id(),
                                TEACHER,
                                "LESSON",
                                "STANDARD",
                                "顾问无登记权",
                                "CLASS"))))
        .isInstanceOf(AccessDeniedException.class);
    var teacherClass = newClass();
    var teacherLesson = lesson(teacherClass, "2026-08-07", TEACHER);
    var own =
        asActor(
            TEACHER_ACCOUNT,
            () ->
                feedbacks.create(
                    new CreateLessonFeedback(
                        UUID.randomUUID(),
                        teacherClass,
                        teacherLesson.id(),
                        TEACHER,
                        "LESSON",
                        "ATTITUDE",
                        "本人课次反馈",
                        "CLASS")));
    var mine = asActor(TEACHER_ACCOUNT, () -> feedbacks.list(teacherClass, null, null));
    assertThat(mine).extracting(FeedbackView::id).contains(own.id());
    assertThat(mine).extracting(FeedbackView::id).doesNotContain(recorded.id());
    // 教师自助能看到本人授课课次的反馈，看不到与自己无关的班级。
    assertThat(asActor(TEACHER_ACCOUNT, () -> feedbacks.list(classId, null, null)))
        .extracting(FeedbackView::id)
        .contains(recorded.id());
    var untouched = newClass();
    var untouchedLesson = lesson(untouched, "2026-08-08", null);
    lessonFeedback(untouched, untouchedLesson.id(), TEACHER, "别的班反馈");
    assertThatThrownBy(() -> asActor(TEACHER_ACCOUNT, () -> feedbacks.list(untouched, null, null)))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessage("班级不存在或不可访问");
  }
}
