package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.DepartmentManagement;
import org.teraschool.organization.api.DepartmentView;
import org.teraschool.organization.api.OrganizationBlocked;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.OrganizationStateCheck;

/**
 * 第六批流 4（A06-01）：部门负责人快照、停用恢复、改名上级调整与无引用软删。
 *
 * <p>负责人关联存员工 id，姓名快照只在建立或更换关联时写入；员工后续改名不覆盖历史快照。 删除是软删：仍有下级、成员或角色部门范围引用时拒绝，成功后列表不再返回该部门但历史行保留。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DepartmentLeaderTest {
  @Autowired DepartmentManagement departments;
  @Autowired OrganizationQueries queries;

  UUID tenant;
  UUID school;
  UUID user;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    user = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'部门测试机构')", tenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','部门学校')",
        school,
        tenant,
        school);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,'unused',true)",
        user,
        tenant,
        "department-" + user);
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(user), null, List.of()));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void leaderSnapshotSurvivesEmployeeRenameAndProfileMaintenance() throws Exception {
    var leader = employee("张主任");
    var created =
        departments.create(
            new DepartmentManagement.CreateDepartment(
                UUID.randomUUID(), school, null, "DEPT-1", "教学部", "负责教学", leader, null));
    assertThat(created.leaderEmployeeId()).isEqualTo(leader);
    assertThat(created.leaderEmployeeName()).isEqualTo("张主任");
    assertThat(created.leaderName()).isEqualTo("张主任");

    // 员工改名只影响“当前姓名”，历史姓名快照保留，用于追溯当时的负责人。
    update("update organization.employee set name='张主任（改）' where id=?", leader);
    var renamed =
        departments.update(
            created.id(),
            new DepartmentManagement.UpdateDepartment(
                created.version(), "教学教研部", "DEPT-1", "负责教学教研", leader, null, false));
    assertThat(renamed.name()).isEqualTo("教学教研部");
    assertThat(renamed.leaderEmployeeName()).isEqualTo("张主任（改）");
    assertThat(renamed.leaderName()).isEqualTo("张主任");

    var textOnly =
        departments.update(
            created.id(),
            new DepartmentManagement.UpdateDepartment(
                renamed.version(), null, null, null, null, "李主任", false));
    assertThat(textOnly.leaderEmployeeId()).isEqualTo(leader);
    assertThat(textOnly.leaderName()).isEqualTo("李主任");

    var cleared =
        departments.update(
            created.id(),
            new DepartmentManagement.UpdateDepartment(
                textOnly.version(), null, null, null, null, null, true));
    assertThat(cleared.leaderEmployeeId()).isNull();
    assertThat(cleared.leaderEmployeeName()).isNull();
    assertThat(cleared.leaderName()).isEqualTo("李主任");
    assertThat(
            count(
                "select count(*) from audit.business_event where tenant_id=? and action='ORGANIZATION_DEPARTMENT_UPDATE'",
                tenant))
        .isEqualTo(3);
  }

  @Test
  void leaderMustBeActiveEmployeeInsideTheSchool() throws Exception {
    var inactive = employee("停用主任");
    update("update organization.employee set active=false where id=?", inactive);
    assertThatThrownBy(
            () ->
                departments.create(
                    new DepartmentManagement.CreateDepartment(
                        UUID.randomUUID(), school, null, null, "停用负责人部门", null, inactive, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("DEPARTMENT_LEADER_INACTIVE");

    var outsider = UUID.randomUUID();
    var otherSchool = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','外校')",
        otherSchool,
        tenant,
        otherSchool);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name) values (?,?,?,'外校主任')",
        outsider,
        tenant,
        otherSchool);
    assertThatThrownBy(
            () ->
                departments.create(
                    new DepartmentManagement.CreateDepartment(
                        UUID.randomUUID(), school, null, null, "共享负责人部门", null, outsider, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("DEPARTMENT_LEADER_NOT_SHARED_TO_SCHOOL");
  }

  @Test
  void departmentCanBeRenamedMovedDeactivatedAndRestored() throws Exception {
    var root =
        departments.create(
            new DepartmentManagement.CreateDepartment(
                UUID.randomUUID(), school, null, "ROOT", "总部", null, null, null));
    var target =
        departments.create(
            new DepartmentManagement.CreateDepartment(
                UUID.randomUUID(), school, null, "CHILD", "教学部", null, null, null));
    var moved =
        departments.move(
            target.id(), new DepartmentManagement.MoveDepartment(target.version(), root.id()));
    assertThat(moved.parentId()).isEqualTo(root.id());
    var disabled =
        departments.changeStatus(
            target.id(), new DepartmentManagement.UpdateDepartmentStatus(moved.version(), false));
    assertThat(disabled.active()).isFalse();
    var restored =
        departments.changeStatus(
            target.id(), new DepartmentManagement.UpdateDepartmentStatus(disabled.version(), true));
    assertThat(restored.active()).isTrue();
    assertThatThrownBy(
            () ->
                departments.changeStatus(
                    root.id(),
                    new DepartmentManagement.UpdateDepartmentStatus(root.version(), false)))
        .isInstanceOf(OrganizationBlocked.class)
        .hasMessage("DEPARTMENT_HAS_BLOCKERS");
    assertThat(
            count(
                "select count(*) from audit.business_event where tenant_id=? and action like 'ORGANIZATION_DEPARTMENT_%'",
                tenant))
        .isGreaterThanOrEqualTo(4);
  }

  @Test
  void deletionRequiresNoChildrenMembersOrRoleScope() throws Exception {
    var root =
        departments.create(
            new DepartmentManagement.CreateDepartment(
                UUID.randomUUID(), school, null, null, "总务处", null, null, null));
    var child =
        departments.create(
            new DepartmentManagement.CreateDepartment(
                UUID.randomUUID(), school, root.id(), null, "总务一组", null, null, null));
    var member = employee("总务干事");
    update("update organization.employee set department_id=? where id=?", root.id(), member);

    var blocked = departments.deletionBlockers(root.id());
    assertThat(blocked.items())
        .extracting(OrganizationStateCheck.Blocker::category)
        .contains("DEPARTMENT_DESCENDANTS", "DEPARTMENT_MEMBERS");
    assertThatThrownBy(
            () ->
                departments.delete(
                    root.id(), new DepartmentManagement.DeleteDepartment(root.version(), "清理")))
        .isInstanceOf(OrganizationBlocked.class)
        .hasMessage("DEPARTMENT_HAS_REFERENCES");

    var deletedChild =
        departments.delete(
            child.id(), new DepartmentManagement.DeleteDepartment(child.version(), "合并到总部"));
    assertThat(deletedChild.id()).isEqualTo(child.id());
    update("update organization.employee set department_id=null where id=?", member);

    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        tenant,
        "ROLE-" + role,
        "总务角色");
    update(
        "insert into identity.role_department_scope(tenant_id,role_id,school_id,resource_kind,access_level,scope_mode) values (?,?,?,'EMPLOYEE','READ','SELECTED')",
        tenant,
        role,
        school);
    update(
        "insert into identity.role_department_member(tenant_id,role_id,school_id,resource_kind,access_level,department_id) values (?,?,?,'EMPLOYEE','READ',?)",
        tenant,
        role,
        school,
        root.id());
    assertThat(departments.deletionBlockers(root.id()).items())
        .extracting(OrganizationStateCheck.Blocker::category)
        .contains("DEPARTMENT_ROLE_SCOPE");
    assertThatThrownBy(
            () ->
                departments.delete(
                    root.id(), new DepartmentManagement.DeleteDepartment(root.version(), "清理")))
        .isInstanceOf(OrganizationBlocked.class)
        .hasMessage("DEPARTMENT_HAS_REFERENCES");
    update(
        "delete from identity.role_department_member where tenant_id=? and role_id=?",
        tenant,
        role);

    var deleted =
        departments.delete(
            root.id(), new DepartmentManagement.DeleteDepartment(root.version(), "并入教学部"));
    assertThat(deleted.id()).isEqualTo(root.id());
    assertThat(
            count(
                "select count(*) from organization.unit where id=? and deleted_at is not null"
                    + " and deleted_by=? and delete_reason='并入教学部'",
                root.id(),
                user))
        .isEqualTo(1);
    assertThat(queries.departments(school, null, null, false, null, 0, 50).items())
        .extracting(DepartmentView::id)
        .doesNotContain(root.id());
    assertThat(
            count(
                "select count(*) from audit.business_event where tenant_id=? and action='ORGANIZATION_DEPARTMENT_DELETE'",
                tenant))
        .isEqualTo(2);
  }

  UUID employee(String name) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name) values (?,?,?,?)",
        id,
        tenant,
        school,
        name);
    return id;
  }

  int count(String query, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getInt(1);
      }
    }
  }
}
