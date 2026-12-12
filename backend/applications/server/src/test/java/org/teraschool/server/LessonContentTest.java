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
import org.teraschool.teaching.api.LessonContent;
import org.teraschool.teaching.api.LessonContent.LessonContentView;
import org.teraschool.teaching.api.LessonContent.PublishLessonContent;
import org.teraschool.teaching.api.LessonContent.SaveLessonContent;
import org.teraschool.teaching.api.LessonView;
import org.teraschool.teaching.api.TeachingCommands;
import org.teraschool.teaching.api.TeachingConflict;

/** 课堂内容：草稿只在维护方可见，每次发布生成一条版本记录，历史版本按版本号可查。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LessonContentTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      TEACHER = UUID.randomUUID(),
      TEACHER_ACCOUNT = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID();

  @Autowired TeachingCommands teaching;
  @Autowired LessonContent contents;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'内容机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','内容学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'内容课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.teacher(id,tenant_id,school_id,name,active) values (?,?,?,'内容老师',true)",
        TEACHER,
        TENANT,
        SCHOOL);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,'{noop}x'),(?,?,?,'{noop}x'),(?,?,?,'{noop}x')",
        OPS,
        TENANT,
        "content-ops",
        READER,
        TENANT,
        "content-reader",
        TEACHER_ACCOUNT,
        TENANT,
        "content-teacher");
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,'内容老师',?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        TEACHER_ACCOUNT);
    update(
        "update organization.teacher set employee_id=(select id from organization.employee where account_id=?) where id=?",
        TEACHER_ACCOUNT,
        TEACHER);
    for (var action :
        new String[] {"TEACHING_READ", "TEACHING_MAINTAIN", "TEACHING_CONTENT_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'TEACHING_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    for (var action : new String[] {"TEACHING_SELF_READ", "TEACHING_CONTENT_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          TEACHER_ACCOUNT,
          SCHOOL,
          action);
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
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "内容班" + UUID.randomUUID())));
    activateTestClass(created.id());
    return created.id();
  }

  LessonView lesson(UUID classId, String date, UUID teacherId) {
    var created =
        asActor(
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
                        "内容课",
                        "1.00",
                        teacherId,
                        null)));
    return created;
  }

  @Test
  void draftStaysHiddenUntilPublished() {
    var classId = newClass();
    var lesson = lesson(classId, "2026-07-06", null);
    var draft =
        asActor(
            OPS,
            () ->
                contents.saveDraft(
                    lesson.id(), new SaveLessonContent(UUID.randomUUID(), null, "一元二次方程", "配方法")));
    assertThat(draft.status()).isEqualTo("DRAFT");
    assertThat(draft.versionNo()).isZero();
    assertThat(asActor(READER, () -> contents.current(lesson.id()))).isNull();
    assertThatThrownBy(() -> asActor(READER, () -> contents.version(draft.id())))
        .isInstanceOf(AccessDeniedException.class);
    var published =
        asActor(
            OPS,
            () -> contents.publish(draft.id(), new PublishLessonContent(UUID.randomUUID(), 0L)));
    assertThat(published.status()).isEqualTo("PUBLISHED");
    assertThat(published.versionNo()).isEqualTo(1);
    assertThat(published.publishedBy()).isEqualTo(OPS);
    assertThat(published.publishedAt()).isNotBlank();
    var visible = asActor(READER, () -> contents.current(lesson.id()));
    assertThat(visible.body()).isEqualTo("配方法");
    assertThat(visible.status()).isEqualTo("PUBLISHED");
  }

  @Test
  void everyPublishKeepsAVersionRecord() {
    var classId = newClass();
    var lesson = lesson(classId, "2026-07-07", null);
    var first =
        asActor(
            OPS,
            () ->
                contents.saveDraft(
                    lesson.id(), new SaveLessonContent(UUID.randomUUID(), null, "第一节", "第一次内容")));
    asActor(
        OPS, () -> contents.publish(first.id(), new PublishLessonContent(UUID.randomUUID(), 0L)));
    var second =
        asActor(
            OPS,
            () ->
                contents.saveDraft(
                    lesson.id(),
                    new SaveLessonContent(UUID.randomUUID(), null, "第一节（修订）", "补充练习")));
    // 学员只看到已发布版本，修订草稿不顶替线上内容。
    var readerView = asActor(READER, () -> contents.current(lesson.id()));
    assertThat(readerView.status()).isEqualTo("PUBLISHED");
    assertThat(readerView.versionNo()).isEqualTo(1);
    var draftView = asActor(OPS, () -> contents.current(lesson.id()));
    assertThat(draftView.status()).isEqualTo("DRAFT");
    assertThat(draftView.body()).isEqualTo("补充练习");
    var published =
        asActor(
            OPS,
            () -> contents.publish(second.id(), new PublishLessonContent(UUID.randomUUID(), 0L)));
    assertThat(published.versionNo()).isEqualTo(2);
    var history = asActor(READER, () -> contents.history(lesson.id()));
    assertThat(history).hasSize(2);
    assertThat(history).extracting(LessonContentView::versionNo).containsExactly(2, 1);
    assertThat(asActor(READER, () -> contents.version(first.id())).body()).isEqualTo("第一次内容");
    assertThat(asActor(READER, () -> contents.current(lesson.id())).versionNo()).isEqualTo(2);
  }

  @Test
  void readonlyAccountsCannotWriteContent() {
    var classId = newClass();
    var lesson = lesson(classId, "2026-07-08", null);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        contents.saveDraft(
                            lesson.id(),
                            new SaveLessonContent(UUID.randomUUID(), null, "越权", "正文"))))
        .isInstanceOf(AccessDeniedException.class);
    var draft =
        asActor(
            OPS,
            () ->
                contents.saveDraft(
                    lesson.id(), new SaveLessonContent(UUID.randomUUID(), null, "越权", "正文")));
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        contents.publish(
                            draft.id(), new PublishLessonContent(UUID.randomUUID(), 0L))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void draftSaveEnforcesVersionAndIdempotency() {
    var classId = newClass();
    var lesson = lesson(classId, "2026-07-09", null);
    var request = UUID.randomUUID();
    var draft =
        asActor(
            OPS,
            () ->
                contents.saveDraft(lesson.id(), new SaveLessonContent(request, null, "标题", "正文")));
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        contents.saveDraft(
                            lesson.id(),
                            new SaveLessonContent(UUID.randomUUID(), 9L, "新标题", "正文"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        contents.saveDraft(
                            lesson.id(), new SaveLessonContent(request, null, "改了", "正文"))))
        .isInstanceOf(TeachingConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    var updated =
        asActor(
            OPS,
            () ->
                contents.saveDraft(
                    lesson.id(),
                    new SaveLessonContent(UUID.randomUUID(), draft.version(), "新标题", "正文")));
    assertThat(updated.id()).isEqualTo(draft.id());
    assertThat(updated.title()).isEqualTo("新标题");
    assertThat(updated.version()).isEqualTo(draft.version() + 1);
  }

  @Test
  void teacherOnlySeesOwnLessonContent() {
    var mineClass = newClass();
    var mine = lesson(mineClass, "2026-07-10", TEACHER);
    var draft =
        asActor(
            TEACHER_ACCOUNT,
            () ->
                contents.saveDraft(
                    mine.id(), new SaveLessonContent(UUID.randomUUID(), null, "我的课", "课堂内容")));
    asActor(
        TEACHER_ACCOUNT,
        () -> contents.publish(draft.id(), new PublishLessonContent(UUID.randomUUID(), 0L)));
    assertThat(asActor(TEACHER_ACCOUNT, () -> contents.current(mine.id())).title())
        .isEqualTo("我的课");
    var otherClass = newClass();
    var other = lesson(otherClass, "2026-07-11", null);
    assertThatThrownBy(() -> asActor(TEACHER_ACCOUNT, () -> contents.current(other.id())))
        .isInstanceOf(AccessDeniedException.class);
  }
}
