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
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 统一审计查询：跨域合并、学校隔离、跨度与分页上限、敏感值脱敏与明文补审计，以及路由注册。
 *
 * <p>夹具直接写审计表：生产写入点各自有测试覆盖，这里只验证查询侧的口径与越权防护。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AuditQueryTest extends AuditFixture {

  static final UUID TENANT = UUID.randomUUID();
  static final UUID SCHOOL = UUID.randomUUID();
  static final UUID OTHER_SCHOOL = UUID.randomUUID();
  static final UUID ACCOUNT = UUID.randomUUID();
  static final UUID OUTSIDER = UUID.randomUUID();
  static final UUID CUSTOMER = UUID.randomUUID();
  static final UUID OTHER_CUSTOMER = UUID.randomUUID();
  static final UUID STUDENT = UUID.randomUUID();
  static final UUID CURRICULUM = UUID.randomUUID();
  static final UUID CLAS = UUID.randomUUID();
  static final UUID LESSON = UUID.randomUUID();
  static final Instant HAPPENED = Instant.parse("2026-12-10T02:00:00Z");

  @Autowired AuditCenterQueries audit;
  @Autowired RequestMappingHandlerMapping mappings;

  @BeforeAll
  static void seed() throws Exception {
    seedTenant(TENANT, SCHOOL, ACCOUNT, OUTSIDER, "统一查询");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','另一所学校')",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL);
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,name,phone,normalized_phone,owner_id) values (?,?,?,?,?,?,?,?)",
        CUSTOMER,
        TENANT,
        SCHOOL,
        ACCOUNT,
        "客户甲",
        "13912345678",
        "13912345678",
        ACCOUNT);
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,name,phone,normalized_phone,owner_id) values (?,?,?,?,?,?,?,?)",
        OTHER_CUSTOMER,
        TENANT,
        OTHER_SCHOOL,
        ACCOUNT,
        "客户乙",
        "13900000000",
        "13900000000",
        ACCOUNT);
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,'MALE',?)",
        STUDENT,
        TENANT,
        "AUDIT-0001",
        "学员甲",
        SCHOOL);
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
        "数学一班");
    update(
        "insert into teaching.lesson(id,tenant_id,class_id,curriculum_id,lesson_date,starts_at,ends_at,hours,topic) values (?,?,?,?,'2026-12-09','18:00','19:30',1.5,'一次函数')",
        LESSON,
        TENANT,
        CLAS,
        CURRICULUM);
    update(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,action,detail,trace_id,happened_at) values (?,?,?,?,'FOLLOWUP_ADDED','电话 13912345678 确认到访',?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        SCHOOL,
        CUSTOMER,
        UUID.randomUUID(),
        HAPPENED.toString());
    update(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,action,detail,trace_id,happened_at) values (?,?,?,?,'FOLLOWUP_ADDED','另一学校客户',?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        OTHER_SCHOOL,
        OTHER_CUSTOMER,
        UUID.randomUUID(),
        HAPPENED.toString());
    update(
        "insert into audit.student_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id,happened_at) values (?,?,'STUDENT_UPDATED',?,?,'name',?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        STUDENT,
        SCHOOL,
        UUID.randomUUID(),
        HAPPENED.toString());
    update(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id,happened_at) values (?,?,'LESSON_PUBLISHED',?,?,'status',?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        LESSON,
        SCHOOL,
        UUID.randomUUID(),
        HAPPENED.toString());
    update(
        "insert into audit.period_event(tenant_id,actor_id,action,resource_id,school_id,period,reason,trace_id,happened_at) values (?,?,'PERIOD_LOCKED',?,?,'2026-11','月度结账',?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        CLAS,
        SCHOOL,
        UUID.randomUUID(),
        HAPPENED.toString());
  }

  @Test
  void crossDomainQueryMergesDomainsWithNames() {
    var page =
        as(
            ACCOUNT,
            () -> audit.events(null, null, null, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 50));
    assertThat(page.items())
        .extracting(AuditCenterQueries.Event::domain)
        .contains("CUSTOMER", "STUDENT", "TEACHING", "PERIOD");
    var customer =
        page.items().stream()
            .filter(item -> "CUSTOMER".equals(item.domain()))
            .findFirst()
            .orElseThrow();
    assertThat(customer.subjectName()).isEqualTo("客户甲");
    assertThat(customer.actorName()).isEqualTo("统一查询审计员");
    assertThat(customer.schoolName()).isEqualTo("统一查询学校");
    assertThat(customer.domainLabel()).isEqualTo("客户");
    assertThat(customer.actionLabel()).isNotEqualTo("FOLLOWUP_ADDED");
    var teaching =
        page.items().stream()
            .filter(item -> "TEACHING".equals(item.domain()))
            .findFirst()
            .orElseThrow();
    assertThat(teaching.subjectType()).isEqualTo("LESSON");
    assertThat(teaching.subjectName()).isEqualTo("一次函数");
  }

  @Test
  void schoolScopeExcludesOtherSchoolsAndDeniesForeignSchool() {
    var page =
        as(
            ACCOUNT,
            () -> audit.events(null, null, null, null, null, "2026-12-01", "2026-12-12", 0, 50));
    assertThat(page.items()).noneMatch(item -> OTHER_SCHOOL.equals(item.schoolId()));
    assertThatThrownBy(
            () ->
                as(
                    ACCOUNT,
                    () ->
                        audit.events(
                            null,
                            null,
                            null,
                            null,
                            OTHER_SCHOOL,
                            "2026-12-01",
                            "2026-12-12",
                            0,
                            20)))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该校审计查询权限");
    assertThatThrownBy(
            () ->
                as(OUTSIDER, () -> audit.events(null, null, null, null, SCHOOL, null, null, 0, 20)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void spanAndPaginationLimitsAreEnforced() {
    assertThatThrownBy(
            () ->
                as(
                    ACCOUNT,
                    () ->
                        audit.events(
                            null, null, null, null, SCHOOL, "2025-01-01", "2026-12-12", 0, 20)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("查询区间不能超过 366 天");
    var first =
        as(
            ACCOUNT,
            () -> audit.events(null, null, null, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 1));
    assertThat(first.items()).hasSize(1);
    assertThat(first.hasMore()).isTrue();
    assertThatThrownBy(
            () ->
                as(ACCOUNT, () -> audit.events(null, null, null, null, SCHOOL, null, null, -1, 20)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("页码不能为负数");
    assertThatThrownBy(
            () ->
                as(ACCOUNT, () -> audit.events(null, null, null, null, SCHOOL, null, null, 0, 201)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("每页条数需在 1 到 200 之间");
  }

  @Test
  void phoneNoteMaskedByDefaultAndPlaintextWritesPhoneViewedAudit() throws Exception {
    var masked =
        as(
            ACCOUNT,
            () ->
                audit.events(
                    "CUSTOMER", null, null, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
    var note = masked.items().getFirst().note();
    assertThat(note).doesNotContain("13912345678").contains("139****5678");

    grant(ACCOUNT, TENANT, SCHOOL, "CUSTOMER_PHONE_READ");
    try {
      var plain =
          as(
              ACCOUNT,
              () ->
                  audit.events(
                      "CUSTOMER", null, null, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
      assertThat(plain.items().getFirst().note()).contains("13912345678");
      try (var c = admin();
          var s =
              c.prepareStatement(
                  "select count(*) as total from audit.customer_event where tenant_id=? and customer_id=? and action='PHONE_VIEWED' and detail not like '%13912345678%'")) {
        s.setObject(1, TENANT);
        s.setObject(2, CUSTOMER);
        try (var r = s.executeQuery()) {
          r.next();
          assertThat(r.getInt("total")).isGreaterThanOrEqualTo(1);
        }
      }
    } finally {
      revoke(ACCOUNT, "CUSTOMER_PHONE_READ");
    }
  }

  @Test
  void everyAuditRouteIsRegistered() {
    var paths =
        mappings.getHandlerMethods().keySet().stream()
            .flatMap(info -> info.getPatternValues().stream())
            .filter(path -> path.startsWith("/api/audit"))
            .toList();
    assertThat(paths)
        .contains(
            "/api/audit/schools",
            "/api/audit/events",
            "/api/audit/events/export",
            "/api/audit/customer-changes",
            "/api/audit/contact-access",
            "/api/audit/student-changes",
            "/api/audit/student-memberships",
            "/api/audit/lesson-operations",
            "/api/audit/export-tasks");
  }
}
