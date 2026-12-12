package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.*;

/**
 * 学校软删除：只允许删除没有任何业务数据的误建学校。
 *
 * <p>阻断检查依赖真实业务表，因此全部用例跑迁移后的空库；审计断言用管理员连接读 audit 模式， 应用角色只持有追加授权。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SchoolDeletionTest {
  static final String SCHOOL_NAME = "误建学校";
  @Autowired SchoolManagement schools;
  @Autowired OrganizationQueries queries;
  UUID tenant, account, school;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    account = UUID.randomUUID();
    school = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'删除测试机构')", tenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'SCHOOL',?)",
        school,
        tenant,
        school,
        SCHOOL_NAME);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin)"
            + " values (?,?,?,?,true)",
        account,
        tenant,
        "sdel-" + account,
        PasswordEncoderFactories.createDelegatingPasswordEncoder()
            .encode(UUID.randomUUID().toString()));
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(account), null, List.of()));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void emptySchoolCanBeDeletedAndLeavesAuditTrail() throws Exception {
    var preview = schools.deletionPreview(school);
    assertThat(preview.deletable()).isTrue();
    assertThat(preview.blockers()).isEmpty();
    assertThat(preview.name()).isEqualTo(SCHOOL_NAME);

    assertThat(schools.deleteSchool(school, new SchoolManagement.DeleteSchool(0L, "误建学校")))
        .isNotNull();

    assertThat(
            count(
                "select count(*) from organization.unit where id=? and deleted_at is not null",
                school))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from organization.unit where id=? and deleted_by=? and delete_reason=?",
                school,
                account,
                "误建学校"))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.business_event"
                    + " where action='SCHOOL_DELETED' and resource_id=?"
                    + " and (detail_after::jsonb)->>'deleteReason'=?",
                school,
                "误建学校"))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.resource_event"
                    + " where action='DELETE' and resource_id=? and kind='SCHOOL'",
                school))
        .isEqualTo(1);
    // 已删除学校对历史读取不可见：详情、组织总览、目录检索都查不到。
    assertThatThrownBy(() -> schools.getSchool(school)).isInstanceOf(AccessDeniedException.class);
    assertThat(queries.overview().schools()).isEmpty();
    assertThat(queries.directory(SCHOOL_NAME, null, "SCHOOL", null, 0, 20).items()).isEmpty();
    assertThat(schools.deletedSchools())
        .extracting(SchoolManagement.DeletedSchool::id)
        .containsExactly(school);
  }

  @Test
  void campusBlocksDeletionWithBlockerDetail() throws Exception {
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','未删校区')",
        UUID.randomUUID(),
        tenant,
        school);

    var preview = schools.deletionPreview(school);
    assertThat(preview.deletable()).isFalse();
    assertThat(preview.blockers())
        .extracting(SchoolManagement.DeletionBlocker::category)
        .containsExactly("CAMPUS");
    assertThat(preview.blockers().get(0).count()).isEqualTo(1);

    assertThatThrownBy(
            () -> schools.deleteSchool(school, new SchoolManagement.DeleteSchool(0L, "误建学校")))
        .isInstanceOfSatisfying(
            OrganizationBlocked.class,
            blocked -> {
              assertThat(blocked.code()).isEqualTo("SCHOOL_HAS_BLOCKERS");
              assertThat(blocked.blockers())
                  .extracting(OrganizationStateCheck.Blocker::code)
                  .containsExactly("SCHOOL_HAS_CAMPUS");
            });
    assertThat(
            count(
                "select count(*) from organization.unit where id=? and deleted_at is null", school))
        .isEqualTo(1);
  }

  @Test
  void employeeBlocksDeletion() throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name) values (?,?,?,'在册员工')",
        UUID.randomUUID(),
        tenant,
        school);

    assertThat(schools.deletionPreview(school).blockers())
        .extracting(SchoolManagement.DeletionBlocker::category)
        .containsExactly("EMPLOYEE");

    assertThatThrownBy(
            () -> schools.deleteSchool(school, new SchoolManagement.DeleteSchool(0L, "误建学校")))
        .isInstanceOf(OrganizationBlocked.class);
  }

  @Test
  void enrollmentBlocksDeletion() throws Exception {
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,"
            + "price_version_id,curriculum_name,product_name,price,hours,service_fee,"
            + "settlement_mode,status) values (?,?,?,?,?,?,'课程','产品',100,10,0,1,'ACTIVE')",
        UUID.randomUUID(),
        tenant,
        school,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID());

    assertThat(schools.deletionPreview(school).blockers())
        .extracting(SchoolManagement.DeletionBlocker::category)
        .containsExactly("ENROLLMENT");

    assertThatThrownBy(
            () -> schools.deleteSchool(school, new SchoolManagement.DeleteSchool(0L, "误建学校")))
        .isInstanceOf(OrganizationBlocked.class);
  }

  @Test
  void deletedNameCanBeRecreatedBySameTenant() throws Exception {
    schools.deleteSchool(school, new SchoolManagement.DeleteSchool(0L, "误建学校"));

    var recreated =
        schools.createSchool(new SchoolManagement.CreateSchool(UUID.randomUUID(), SCHOOL_NAME));

    assertThat(recreated.id()).isNotEqualTo(school);
    assertThat(queries.overview().schools())
        .extracting(OrganizationQueries.SchoolOverview::id)
        .containsExactly(recreated.id());
    assertThat(queries.directory(SCHOOL_NAME, null, "SCHOOL", null, 0, 20).items())
        .extracting(OrganizationQueries.DirectoryHit::id)
        .containsExactly(recreated.id());
  }

  @Test
  void restoreBringsSchoolBackToList() throws Exception {
    schools.deleteSchool(school, new SchoolManagement.DeleteSchool(0L, "误建学校"));

    var restored = schools.restoreSchool(school, new SchoolManagement.RestoreSchool(1L));

    assertThat(restored.id()).isEqualTo(school);
    assertThat(restored.version()).isEqualTo(2L);
    assertThat(queries.overview().schools())
        .extracting(OrganizationQueries.SchoolOverview::id)
        .containsExactly(school);
    assertThat(schools.deletedSchools()).isEmpty();
    assertThat(
            count(
                "select count(*) from audit.business_event where action='SCHOOL_RESTORED' and resource_id=?",
                school))
        .isEqualTo(1);
  }

  @Test
  void deletionRequiresReasonAndMatchingVersion() throws Exception {
    assertThatThrownBy(
            () -> schools.deleteSchool(school, new SchoolManagement.DeleteSchool(0L, "  ")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("删除原因");
    assertThatThrownBy(
            () ->
                schools.deleteSchool(
                    school, new SchoolManagement.DeleteSchool(0L, "误建学校".repeat(100))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> schools.deleteSchool(school, new SchoolManagement.DeleteSchool(99L, "误建学校")))
        .isInstanceOf(OrganizationConflict.class)
        .satisfies(
            error ->
                assertThat(((OrganizationConflict) error).code()).isEqualTo("VERSION_CONFLICT"));
    assertThat(
            count(
                "select count(*) from organization.unit where id=? and deleted_at is null", school))
        .isEqualTo(1);
  }

  private static long count(String text, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(text)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }
}
