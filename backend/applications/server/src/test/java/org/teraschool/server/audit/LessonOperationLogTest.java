package org.teraschool.server.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;

/** 课次操作日志：按课次与班级过滤、课次动作白名单、动作中文与 CSV 留痕。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LessonOperationLogTest extends AuditFixture {

  static final UUID TENANT = UUID.randomUUID();
  static final UUID SCHOOL = UUID.randomUUID();
  static final UUID FOREIGN = UUID.randomUUID();
  static final UUID ACCOUNT = UUID.randomUUID();
  static final UUID OUTSIDER = UUID.randomUUID();
  static final UUID CURRICULUM = UUID.randomUUID();
  static final UUID CLAS = UUID.randomUUID();
  static final UUID LESSON = UUID.randomUUID();
  static final Instant HAPPENED = Instant.parse("2026-12-09T02:00:00Z");

  @Autowired AuditCenterQueries audit;

  @BeforeAll
  static void seed() throws Exception {
    seedTenant(TENANT, SCHOOL, ACCOUNT, OUTSIDER, "课次");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        CURRICULUM,
        TENANT,
        SCHOOL,
        "数学");
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        CLAS,
        TENANT,
        SCHOOL,
        CURRICULUM,
        "课次一班");
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,hours,topic)"
            + " values (?,?,?,?,'2026-12-09','18:00','19:30',1.5,'二次函数')",
        LESSON,
        TENANT,
        CLAS,
        CURRICULUM);
    update(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id,happened_at)"
            + " values (?,?,'LESSON_PUBLISHED',?,?,'status',?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        LESSON,
        SCHOOL,
        UUID.randomUUID(),
        HAPPENED.toString());
    update(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id,happened_at)"
            + " values (?,?,'LESSON_CLOSED',?,?,'status',?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        LESSON,
        SCHOOL,
        UUID.randomUUID(),
        HAPPENED.plusSeconds(3600).toString());
    update(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id,happened_at)"
            + " values (?,?,'CLASS_CLOSED',?,?,'status',?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        CLAS,
        SCHOOL,
        UUID.randomUUID(),
        HAPPENED.plusSeconds(7200).toString());
  }

  @Test
  void lessonOperationsReturnLabelsTopicAndClass() {
    var page =
        as(
            ACCOUNT,
            () ->
                audit.lessonOperations(
                    LESSON, null, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
    assertThat(page.items()).hasSize(2);
    assertThat(page.items())
        .extracting(AuditCenterQueries.LessonOperation::actionLabel)
        .containsExactlyInAnyOrder("发布课次", "关闭课次");
    var published =
        page.items().stream()
            .filter(row -> "LESSON_PUBLISHED".equals(row.action()))
            .findFirst()
            .orElseThrow();
    assertThat(published.lessonTopic()).isEqualTo("二次函数");
    assertThat(published.lessonDate()).isEqualTo("2026-12-09");
    assertThat(published.className()).isEqualTo("课次一班");
    assertThat(published.actorName()).isEqualTo("课次审计员");
    assertThat(published.schoolName()).isEqualTo("课次学校");
  }

  @Test
  void classFilterAndActionFilterNarrowTheResult() {
    var byClass =
        as(
            ACCOUNT,
            () ->
                audit.lessonOperations(
                    null, CLAS, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
    assertThat(byClass.items()).hasSize(2);
    var onlyClosed =
        as(
            ACCOUNT,
            () ->
                audit.lessonOperations(
                    null, CLAS, "lesson_closed", SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
    assertThat(onlyClosed.items()).hasSize(1);
    assertThat(onlyClosed.items().getFirst().action()).isEqualTo("LESSON_CLOSED");
    var classClosed =
        as(
            ACCOUNT,
            () ->
                audit.lessonOperations(
                    null, CLAS, "CLASS_CLOSED", SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
    assertThat(classClosed.items()).hasSize(1);
    assertThat(classClosed.items().getFirst().className()).isEqualTo("课次一班");
  }

  @Test
  void exportKeepsBomRecordsAuditRowAndDeniesForeignSchool() throws Exception {
    var export =
        as(
            ACCOUNT,
            () ->
                audit.exportLessonOperations(null, CLAS, null, SCHOOL, "2026-12-01", "2026-12-12"));
    assertThat(export.csv()).startsWith(String.valueOf((char) 0xFEFF)).contains("课次日期", "课次主题");
    try (var c = admin();
        var s =
            c.prepareStatement(
                "select count(*) as total from audit.query_event where tenant_id=? and action='AUDIT_EXPORTED' and domain='LESSON'")) {
      s.setObject(1, TENANT);
      try (var r = s.executeQuery()) {
        r.next();
        assertThat(r.getInt("total")).isGreaterThanOrEqualTo(1);
      }
    }
    assertThatThrownBy(
            () ->
                as(
                    ACCOUNT,
                    () ->
                        audit.lessonOperations(
                            null, CLAS, null, FOREIGN, "2026-12-01", "2026-12-12", 0, 20)))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该校审计查询权限");
    assertThatThrownBy(
            () ->
                as(
                    OUTSIDER,
                    () ->
                        audit.lessonOperations(
                            null, null, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 20)))
        .isInstanceOf(AccessDeniedException.class);
  }
}
