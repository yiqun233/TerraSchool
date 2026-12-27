package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.archive.api.*;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/** 学员与家长档案：真实 PostgreSQL 下的范围、敏感字段、重复、幂等、版本、审计与两个入口。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StudentProfileTest {
  static final UUID TENANT = UUID.randomUUID(),
      OTHER_TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CAMPUS_FUTURE = UUID.randomUUID(),
      MAINTAINER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      SENSITIVE = UUID.randomUUID(),
      PHONE_ONLY = UUID.randomUUID(),
      BASIC_MAINTAINER = UUID.randomUUID(),
      FIELD_ADMIN = UUID.randomUUID(),
      ASSIGNEE = UUID.randomUUID(),
      TEAMMATE = UUID.randomUUID(),
      SCOPED_READER = UUID.randomUUID(),
      MAINTAINER_WITH_NARROW_READ = UUID.randomUUID(),
      OTHER_ACCOUNT = UUID.randomUUID(),
      LIST_ROLE = UUID.randomUUID();
  static final String MAINTAINER_PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired StudentCommands commands;
  @Autowired StudentQueries queries;
  @Autowired StudentAccess studentAccess;
  @Autowired StudentProfileFormPolicy formPolicy;
  @Autowired org.teraschool.identity.api.ListViewPreferences listViewPreferences;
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
        "档案机构甲",
        OTHER_TENANT,
        "档案机构乙");
    for (var pair : new UUID[][] {{SCHOOL, SCHOOL}, {OTHER_SCHOOL, OTHER_SCHOOL}, {CAMPUS, SCHOOL}})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,?,?)",
          pair[0],
          TENANT,
          pair[1],
          pair[0].equals(CAMPUS) ? "CAMPUS" : "SCHOOL",
          pair[0].equals(SCHOOL) ? "档案学校甲" : pair[0].equals(OTHER_SCHOOL) ? "档案学校乙" : "档案校区甲");
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values"
            + " (?,?,'archive-staff',?)",
        MAINTAINER,
        TENANT,
        encoder.encode(MAINTAINER_PASSWORD));
    for (var id :
        new UUID[] {
          READER,
          SENSITIVE,
          PHONE_ONLY,
          BASIC_MAINTAINER,
          FIELD_ADMIN,
          ASSIGNEE,
          TEAMMATE,
          SCOPED_READER,
          MAINTAINER_WITH_NARROW_READ
        })
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          id,
          TENANT,
          "archive-" + id,
          encoder.encode(MAINTAINER_PASSWORD));
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        OTHER_ACCOUNT,
        OTHER_TENANT,
        "archive-other-tenant",
        encoder.encode(MAINTAINER_PASSWORD));
    for (var action : new String[] {"STUDENT_READ", "STUDENT_MAINTAIN", "STUDENT_ASSIGN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          MAINTAINER,
          SCHOOL,
          action);
    update(
        "insert into organization.employee(tenant_id,school_id,name,account_id) values (?,?,?,?)",
        TENANT,
        SCHOOL,
        "学员负责人甲",
        ASSIGNEE);
    update(
        "insert into organization.employee(tenant_id,school_id,name,account_id) values (?,?,?,?)",
        TENANT,
        SCHOOL,
        "学员负责人乙",
        TEAMMATE);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'STUDENT_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'STUDENT_READ','ALLOW')",
        TENANT,
        PHONE_ONLY,
        SCHOOL);
    update(
        "insert into identity.field_grant(tenant_id,account_id,school_id,field_key,effect)"
            + " values (?,?,?,'STUDENT_PHONE','ALLOW')",
        TENANT,
        PHONE_ONLY,
        SCHOOL);
    for (var action : new String[] {"STUDENT_READ", "STUDENT_MAINTAIN", "STUDENT_SENSITIVE_READ"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          SENSITIVE,
          SCHOOL,
          action);
    for (var action : new String[] {"STUDENT_READ", "STUDENT_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          BASIC_MAINTAINER,
          SCHOOL,
          action);
    for (var school : new UUID[] {SCHOOL, OTHER_SCHOOL})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'ORGANIZATION_MAINTAIN','ALLOW')",
          TENANT,
          FIELD_ADMIN,
          school);
    for (var action : new String[] {"STUDENT_READ", "STUDENT_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          FIELD_ADMIN,
          SCHOOL,
          action);
    for (var school : new UUID[] {SCHOOL, OTHER_SCHOOL})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'AUTHORIZATION_MANAGE','ALLOW')",
          TENANT,
          FIELD_ADMIN,
          school);
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        LIST_ROLE,
        TENANT,
        "STUDENT_LIST_ROLE",
        "学员列表测试岗位");
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values"
            + " (?,?,?,?),(?,?,?,?)",
        TENANT,
        FIELD_ADMIN,
        LIST_ROLE,
        SCHOOL,
        TENANT,
        READER,
        LIST_ROLE,
        SCHOOL);
  }

  @BeforeEach
  void resetFormPolicy() throws Exception {
    update("delete from archive.student_profile_form_policy where tenant_id=?", TENANT);
    update(
        "delete from identity.list_view_user_preference where tenant_id in (?,?)",
        TENANT,
        OTHER_TENANT);
    update(
        "delete from identity.list_view_role_default where tenant_id in (?,?)",
        TENANT,
        OTHER_TENANT);
  }

  @Test
  void listViewPreferenceUsesRoleDefaultPersonalOverrideAndRestore() {
    var rolePreference =
        new org.teraschool.identity.api.ListViewPreferences.Preference(
            List.of(
                new org.teraschool.identity.api.ListViewPreferences.Column("student", true, 0, 280),
                new org.teraschool.identity.api.ListViewPreferences.Column("phone", false, 1, 150)),
            new org.teraschool.identity.api.ListViewPreferences.Sort("name", "ASC"),
            Map.of("status", "ACTIVE", "schoolId", SCHOOL.toString()));
    var roleSaved =
        asActor(
            FIELD_ADMIN,
            () ->
                listViewPreferences.saveRoleDefault(
                    "archive.students",
                    LIST_ROLE,
                    new org.teraschool.identity.api.ListViewPreferences.SaveRoleDefault(
                        0, rolePreference)));
    assertThat(roleSaved.manageableRoles())
        .filteredOn(role -> role.id().equals(LIST_ROLE))
        .singleElement()
        .satisfies(role -> assertThat(role.preferenceVersion()).isEqualTo(1));

    var roleView = asActor(READER, () -> listViewPreferences.get("archive.students"));
    assertThat(roleView.effective().sort().field()).isEqualTo("name");
    assertThat(roleView.effective().filters().get("status")).isEqualTo("ACTIVE");
    assertThat(roleView.personalOverride()).isFalse();

    var personalPreference =
        new org.teraschool.identity.api.ListViewPreferences.Preference(
            List.of(
                new org.teraschool.identity.api.ListViewPreferences.Column("student", true, 0, 240),
                new org.teraschool.identity.api.ListViewPreferences.Column("phone", false, 1, 130)),
            new org.teraschool.identity.api.ListViewPreferences.Sort("studentNo", "DESC"),
            Map.of("status", "INACTIVE", "schoolId", ""));
    var personal =
        asActor(
            READER,
            () ->
                listViewPreferences.savePersonal(
                    "archive.students",
                    new org.teraschool.identity.api.ListViewPreferences.SavePersonal(
                        0, LIST_ROLE, personalPreference)));
    assertThat(personal.personalOverride()).isTrue();
    assertThat(personal.personalVersion()).isEqualTo(1);
    assertThat(personal.effective().sort().direction()).isEqualTo("DESC");
    assertThat(personal.effective().filters().get("status")).isEqualTo("INACTIVE");

    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        listViewPreferences.savePersonal(
                            "archive.students",
                            new org.teraschool.identity.api.ListViewPreferences.SavePersonal(
                                0, LIST_ROLE, personalPreference))))
        .isInstanceOf(org.teraschool.identity.api.AuthorizationConflict.class)
        .hasMessage("LIST_VIEW_VERSION_CONFLICT");

    var restored =
        asActor(
            READER,
            () ->
                listViewPreferences.resetPersonal(
                    "archive.students",
                    new org.teraschool.identity.api.ListViewPreferences.ResetPersonal(
                        1, LIST_ROLE)));
    assertThat(restored.personalOverride()).isFalse();
    assertThat(restored.personal()).isEqualTo(personal.personal());
    assertThat(restored.personalVersion()).isEqualTo(2);
    assertThat(restored.effective().sort().field()).isEqualTo("name");
    assertThat(restored.effective().filters().get("status")).isEqualTo("ACTIVE");

    var otherTenant = asActor(OTHER_ACCOUNT, () -> listViewPreferences.get("archive.students"));
    assertThat(otherTenant.effective().sort().field()).isEqualTo("studentNo");
    assertThat(otherTenant.personalOverride()).isFalse();
  }

  @Test
  void studentListSupportsStableAllowlistedServerSorting() throws Exception {
    asActor(MAINTAINER, () -> commands.create(commandWithPhone("排序学员甲", "13900007001")));
    asActor(MAINTAINER, () -> commands.create(commandWithPhone("排序学员乙", "13900007002")));
    var sorted =
        asActor(MAINTAINER, () -> queries.list(0, 20, "排序学员", "", SCHOOL, "studentNo", "DESC"));
    assertThat(sorted.items()).extracting(StudentSummary::name).containsExactly("排序学员乙", "排序学员甲");
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () -> queries.list(0, 20, "排序学员", "", SCHOOL, "studentNo desc;--", "ASC")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("学员排序字段无效");
  }

  @Test
  void explicitStudentTeamScopeFiltersReadsCountsExportsAndRechecksWrites() throws Exception {
    var teamOwned =
        asActor(MAINTAINER, () -> commands.create(commandWithPhone("A11-03团队档案", "13755550101")));
    var outsideOwned =
        asActor(MAINTAINER, () -> commands.create(commandWithPhone("A11-03非团队档案", "13755550102")));
    asActor(MAINTAINER, () -> commands.create(commandWithPhone("A11-03未分配档案", "13755550103")));
    var teamAssigned =
        asActor(
            MAINTAINER,
            () ->
                commands.assignOwner(
                    teamOwned.profile().id(),
                    new AssignStudent(
                        UUID.randomUUID(), teamOwned.profile().version(), ASSIGNEE, "纳入团队范围")));
    var outsideAssigned =
        asActor(
            MAINTAINER,
            () ->
                commands.assignOwner(
                    outsideOwned.profile().id(),
                    new AssignStudent(
                        UUID.randomUUID(), outsideOwned.profile().version(), TEAMMATE, "团队外负责人")));

    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "STUDENT_TEAM_" + role.toString().replace("-", "").substring(0, 12),
        "学员团队范围测试角色");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values"
            + " (?,?,'STUDENT_READ','ALLOW'),(?,?,'STUDENT_MAINTAIN','ALLOW'),"
            + " (?,?,'STUDENT_EXPORT','ALLOW')",
        TENANT,
        role,
        TENANT,
        role,
        TENANT,
        role);
    update(
        "insert into identity.role_team_scope(tenant_id,role_id,school_id,resource_kind,access_level)"
            + " values (?,?,?,'STUDENT','READ'),(?,?,?,'STUDENT','MAINTAIN')",
        TENANT,
        role,
        SCHOOL,
        TENANT,
        role,
        SCHOOL);
    update(
        "insert into identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id)"
            + " values (?,?,?,'STUDENT','READ',?),(?,?,?,'STUDENT','MAINTAIN',?)",
        TENANT,
        role,
        SCHOOL,
        ASSIGNEE,
        TENANT,
        role,
        SCHOOL,
        ASSIGNEE);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        SCOPED_READER,
        role,
        SCHOOL);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        MAINTAINER_WITH_NARROW_READ,
        role,
        SCHOOL);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?, ?, ?, 'STUDENT_MAINTAIN', 'ALLOW')",
        TENANT,
        MAINTAINER_WITH_NARROW_READ,
        SCHOOL);

    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER_WITH_NARROW_READ,
                    () ->
                        commands.changeStatus(
                            outsideOwned.profile().id(),
                            new ChangeStudentStatus(outsideAssigned.version(), "INACTIVE"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("学员档案不存在或不可访问");

    var scopedCreated =
        asActor(
            SCOPED_READER, () -> commands.create(commandWithPhone("A11-03本人新建档案", "13755550104")));
    assertThat(scopedCreated.profile().ownerAccountId()).isEqualTo(SCOPED_READER);

    var rows = asActor(SCOPED_READER, () -> queries.list(0, 20, "A11-03", "", SCHOOL));
    assertThat(rows.items())
        .extracting(StudentSummary::name)
        .containsExactlyInAnyOrder("A11-03团队档案", "A11-03本人新建档案");
    assertThat(rows.total()).isEqualTo(2);
    assertThat(asActor(SCOPED_READER, () -> queries.counts("A11-03", SCHOOL)).total()).isEqualTo(2);
    assertThat(
            asActor(
                    SCOPED_READER,
                    () ->
                        commands.changeStatus(
                            teamOwned.profile().id(),
                            new ChangeStudentStatus(teamAssigned.version(), "INACTIVE")))
                .status())
        .isEqualTo("INACTIVE");
    assertThatThrownBy(
            () -> asActor(SCOPED_READER, () -> queries.detail(outsideOwned.profile().id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    SCOPED_READER,
                    () ->
                        commands.changeStatus(
                            outsideOwned.profile().id(),
                            new ChangeStudentStatus(outsideAssigned.version(), "INACTIVE"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(
            asActor(SCOPED_READER, () -> queries.countExportRows(SCHOOL, "A11-03", "", List.of())))
        .isEqualTo(2);
    assertThat(
            asActor(SCOPED_READER, () -> queries.exportCsvArtifact(SCHOOL, "A11-03", "", List.of()))
                .content())
        .contains("A11-03团队档案", "A11-03本人新建档案")
        .doesNotContain("A11-03非团队档案", "A11-03未分配档案");
    var export =
        asActor(SCOPED_READER, () -> queries.exportCsvArtifact(SCHOOL, "A11-03", "", List.of()));
    asActor(
        SCOPED_READER,
        () -> {
          queries.authorizeCsvDownload(SCHOOL, "A11-03", "", List.of(), 2, export.exposedFields());
          return null;
        });
    update(
        "delete from identity.role_team_member where tenant_id=? and role_id=?"
            + " and resource_kind='STUDENT' and access_level='READ'",
        TENANT,
        role);
    assertThatThrownBy(
            () ->
                asActor(
                    SCOPED_READER,
                    () -> {
                      queries.authorizeCsvDownload(
                          SCHOOL, "A11-03", "", List.of(), 2, export.exposedFields());
                      return null;
                    }))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("导出数据范围已变化，请重新生成文件");
  }

  @Test
  void configuredStudentScopeWithNoAdditionalMembersIsSelfOnlyAcrossReadsAndWrites()
      throws Exception {
    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "STUDENT_SELF_" + role.toString().replace("-", "").substring(0, 12),
        "学员本人范围测试角色");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values"
            + " (?,?,'STUDENT_READ','ALLOW'),(?,?,'STUDENT_MAINTAIN','ALLOW'),"
            + " (?,?,'STUDENT_EXPORT','ALLOW')",
        TENANT,
        role,
        TENANT,
        role,
        TENANT,
        role);
    update(
        "insert into identity.role_team_scope(tenant_id,role_id,school_id,resource_kind,access_level)"
            + " values (?,?,?,'STUDENT','READ'),(?,?,?,'STUDENT','MAINTAIN')",
        TENANT,
        role,
        SCHOOL,
        TENANT,
        role,
        SCHOOL);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        SCOPED_READER,
        role,
        SCHOOL);

    var outsideOwned =
        asActor(MAINTAINER, () -> commands.create(commandWithPhone("本人范围独立外部档案", "13755550121")));
    var unassigned =
        asActor(MAINTAINER, () -> commands.create(commandWithPhone("本人范围独立未分配档案", "13755550122")));
    var own =
        asActor(SCOPED_READER, () -> commands.create(commandWithPhone("本人范围独立档案", "13755550123")));

    assertThat(own.profile().ownerAccountId()).isEqualTo(SCOPED_READER);
    assertThat(asActor(SCOPED_READER, () -> queries.list(0, 20, "本人范围独立", "", SCHOOL)).items())
        .extracting(StudentSummary::name)
        .containsExactly("本人范围独立档案");
    assertThat(asActor(SCOPED_READER, () -> queries.counts("本人范围独立", SCHOOL)).total()).isEqualTo(1);
    assertThat(
            asActor(SCOPED_READER, () -> queries.countExportRows(SCHOOL, "本人范围独立", "", List.of())))
        .isEqualTo(1);
    assertThatThrownBy(
            () -> asActor(SCOPED_READER, () -> queries.detail(outsideOwned.profile().id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("学员档案不存在或不可访问");
    assertThatThrownBy(
            () -> asActor(SCOPED_READER, () -> queries.detail(unassigned.profile().id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("学员档案不存在或不可访问");
    assertThat(
            asActor(
                    SCOPED_READER,
                    () ->
                        commands.changeStatus(
                            own.profile().id(),
                            new ChangeStudentStatus(own.profile().version(), "INACTIVE")))
                .status())
        .isEqualTo("INACTIVE");
    assertThatThrownBy(
            () ->
                asActor(
                    SCOPED_READER,
                    () ->
                        commands.changeStatus(
                            outsideOwned.profile().id(),
                            new ChangeStudentStatus(outsideOwned.profile().version(), "INACTIVE"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("学员档案不存在或不可访问");
  }

  @Test
  void studentDepartmentScopeUsesOwnersDepartmentForReadsAndWrites() throws Exception {
    var departmentReader = UUID.randomUUID();
    var parentDepartment = UUID.randomUUID();
    var childDepartment = UUID.randomUUID();
    var outsideDepartment = UUID.randomUUID();
    var parentOwner = UUID.randomUUID();
    var childOwner = UUID.randomUUID();
    var outsideOwner = UUID.randomUUID();
    var role = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values"
            + " (?,?,?,?),(?,?,?,?),(?,?,?,?),(?,?,?,?)",
        departmentReader,
        TENANT,
        "student-department-reader-" + departmentReader,
        "{noop}unused-test-account",
        parentOwner,
        TENANT,
        "student-department-parent-" + parentOwner,
        "{noop}unused-test-account",
        childOwner,
        TENANT,
        "student-department-child-" + childOwner,
        "{noop}unused-test-account",
        outsideOwner,
        TENANT,
        "student-department-outside-" + outsideOwner,
        "{noop}unused-test-account");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','学员范围父部门'),(?,?,?,'DEPARTMENT','学员范围外部门')",
        parentDepartment,
        TENANT,
        SCHOOL,
        outsideDepartment,
        TENANT,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,parent_id,parent_kind)"
            + " values (?,?,?,'DEPARTMENT','学员范围子部门',?,'DEPARTMENT')",
        childDepartment,
        TENANT,
        SCHOOL,
        parentDepartment);
    update(
        "insert into organization.employee(id,tenant_id,school_id,department_id,name,account_id)"
            + " values (?,?,?,?,'父部门负责人',?),(?,?,?,?,'子部门负责人',?),(?,?,?,?,'范围外负责人',?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        parentDepartment,
        parentOwner,
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        childDepartment,
        childOwner,
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        outsideDepartment,
        outsideOwner);
    var parentOwned =
        asActor(MAINTAINER, () -> commands.create(commandWithPhone("A11-03学员部门-父", "13755550301")));
    var childOwned =
        asActor(MAINTAINER, () -> commands.create(commandWithPhone("A11-03学员部门-子", "13755550302")));
    var outsideOwned =
        asActor(MAINTAINER, () -> commands.create(commandWithPhone("A11-03学员部门-外", "13755550303")));
    var parentAssigned =
        asActor(
            MAINTAINER,
            () ->
                commands.assignOwner(
                    parentOwned.profile().id(),
                    new AssignStudent(
                        UUID.randomUUID(), parentOwned.profile().version(), parentOwner, "父部门")));
    var childAssigned =
        asActor(
            MAINTAINER,
            () ->
                commands.assignOwner(
                    childOwned.profile().id(),
                    new AssignStudent(
                        UUID.randomUUID(), childOwned.profile().version(), childOwner, "子部门")));
    asActor(
        MAINTAINER,
        () ->
            commands.assignOwner(
                outsideOwned.profile().id(),
                new AssignStudent(
                    UUID.randomUUID(), outsideOwned.profile().version(), outsideOwner, "范围外")));

    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "STUDENT_DEPARTMENT_" + role.toString().replace("-", "").substring(0, 12),
        "学员负责人部门范围测试角色");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values"
            + " (?,?,'STUDENT_READ','ALLOW'),(?,?,'STUDENT_MAINTAIN','ALLOW'),"
            + " (?,?,'STUDENT_EXPORT','ALLOW')",
        TENANT,
        role,
        TENANT,
        role,
        TENANT,
        role);
    update(
        "insert into identity.role_department_scope(tenant_id,role_id,school_id,resource_kind,access_level,scope_mode)"
            + " values (?,?,?,'STUDENT','READ','SELECTED'),"
            + " (?,?,?,'STUDENT','MAINTAIN','SELECTED')",
        TENANT,
        role,
        SCHOOL,
        TENANT,
        role,
        SCHOOL);
    update(
        "insert into identity.role_department_member(tenant_id,role_id,school_id,resource_kind,access_level,department_id,include_subdepartments)"
            + " values (?,?,?,'STUDENT','READ',?,true),(?,?,?,'STUDENT','MAINTAIN',?,false)",
        TENANT,
        role,
        SCHOOL,
        parentDepartment,
        TENANT,
        role,
        SCHOOL,
        childDepartment);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        departmentReader,
        role,
        SCHOOL);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        childOwner,
        role,
        SCHOOL);

    assertThat(
            asActor(departmentReader, () -> queries.list(0, 20, "A11-03学员部门", "", SCHOOL)).items())
        .extracting(StudentSummary::name)
        .containsExactlyInAnyOrder("A11-03学员部门-子", "A11-03学员部门-父");
    assertThat(asActor(departmentReader, () -> queries.counts("A11-03学员部门", SCHOOL)).total())
        .isEqualTo(2);
    assertThat(
            asActor(
                departmentReader,
                () -> queries.countExportRows(SCHOOL, "A11-03学员部门", "", List.of())))
        .isEqualTo(2);
    assertThat(asActor(departmentReader, () -> queries.detail(parentAssigned.id())).name())
        .isEqualTo("A11-03学员部门-父");
    assertThatThrownBy(
            () -> asActor(departmentReader, () -> queries.detail(outsideOwned.profile().id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    StudentProfile childProfile =
        asActor(departmentReader, () -> queries.detail(childAssigned.id()));
    var childUpdate =
        new UpdateStudent(
            childProfile.version(),
            childProfile.campusId(),
            childProfile.name(),
            childProfile.nameEnglish(),
            childProfile.sex(),
            childProfile.birthday(),
            childProfile.certType(),
            childProfile.certCode(),
            childProfile.phone(),
            childProfile.email(),
            childProfile.status(),
            List.of(),
            false);
    StudentProfile updatedChild =
        asActor(departmentReader, () -> commands.update(childProfile.id(), childUpdate));
    assertThat(updatedChild.id()).isEqualTo(childProfile.id());
    StudentProfile parentProfile =
        asActor(departmentReader, () -> queries.detail(parentAssigned.id()));
    var parentUpdate =
        new UpdateStudent(
            parentProfile.version(),
            parentProfile.campusId(),
            parentProfile.name(),
            parentProfile.nameEnglish(),
            parentProfile.sex(),
            parentProfile.birthday(),
            parentProfile.certType(),
            parentProfile.certCode(),
            parentProfile.phone(),
            parentProfile.email(),
            parentProfile.status(),
            List.of(),
            false);
    assertThatThrownBy(
            () ->
                asActor(departmentReader, () -> commands.update(parentProfile.id(), parentUpdate)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("学员档案不存在或不可访问");

    var createdByScopedOwner =
        asActor(
            childOwner, () -> commands.create(commandWithPhone("A11-03学员部门-本人新建", "13755550304")));
    assertThat(createdByScopedOwner.profile().ownerAccountId()).isEqualTo(childOwner);
    assertThat(
            asActor(childOwner, () -> queries.detail(createdByScopedOwner.profile().id())).name())
        .isEqualTo("A11-03学员部门-本人新建");
  }

  @Test
  void studentCampusScopeFiltersReadsAndRechecksCampusChangesForWrites() throws Exception {
    var campusScopedReader = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        campusScopedReader,
        TENANT,
        "archive-campus-" + campusScopedReader,
        "{noop}unused-test-account");
    var inSnapshot =
        asActor(
            MAINTAINER,
            () -> commands.create(commandWithCampus("A11-03校区范围-已纳入", "13755550201", CAMPUS)));
    var unassigned =
        asActor(
            MAINTAINER,
            () -> commands.create(commandWithCampus("A11-03校区范围-未分配", "13755550202", null)));
    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "STUDENT_CAMPUS_" + role.toString().replace("-", "").substring(0, 12),
        "学员校区范围测试角色");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values"
            + " (?,?,'STUDENT_READ','ALLOW'),(?,?,'STUDENT_MAINTAIN','ALLOW'),"
            + " (?,?,'STUDENT_EXPORT','ALLOW')",
        TENANT,
        role,
        TENANT,
        role,
        TENANT,
        role);
    update(
        "insert into identity.role_campus_scope(tenant_id,role_id,school_id,resource_kind,access_level,scope_mode)"
            + " values (?,?,?,'STUDENT','READ','ALL_CURRENT'),"
            + " (?,?,?,'STUDENT','MAINTAIN','ALL_CURRENT')",
        TENANT,
        role,
        SCHOOL,
        TENANT,
        role,
        SCHOOL);
    update(
        "insert into identity.role_campus_member(tenant_id,role_id,school_id,resource_kind,access_level,campus_id)"
            + " values (?,?,?,'STUDENT','READ',?),(?,?,?,'STUDENT','MAINTAIN',?)",
        TENANT,
        role,
        SCHOOL,
        CAMPUS,
        TENANT,
        role,
        SCHOOL,
        CAMPUS);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        campusScopedReader,
        role,
        SCHOOL);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS',?)",
        CAMPUS_FUTURE,
        TENANT,
        SCHOOL,
        "学员后续新增校区");
    var futureCampus =
        asActor(
            MAINTAINER,
            () ->
                commands.create(commandWithCampus("A11-03校区范围-快照外", "13755550203", CAMPUS_FUTURE)));

    assertThat(
            asActor(campusScopedReader, () -> queries.list(0, 20, "A11-03校区范围", "", SCHOOL))
                .items())
        .extracting(StudentSummary::name)
        .containsExactly("A11-03校区范围-已纳入");
    assertThat(asActor(campusScopedReader, () -> queries.counts("A11-03校区范围", SCHOOL)).total())
        .isEqualTo(1);
    assertThat(
            asActor(
                campusScopedReader,
                () -> queries.countExportRows(SCHOOL, "A11-03校区范围", "", List.of())))
        .isEqualTo(1);
    assertThat(
            asActor(
                    campusScopedReader,
                    () -> queries.exportCsvArtifact(SCHOOL, "A11-03校区范围", "", List.of()))
                .content())
        .contains("A11-03校区范围-已纳入")
        .doesNotContain("A11-03校区范围-未分配", "A11-03校区范围-快照外");
    assertThatThrownBy(
            () -> asActor(campusScopedReader, () -> queries.detail(unassigned.profile().id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(campusScopedReader, () -> queries.detail(futureCampus.profile().id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var moveOutsideSnapshot =
        new UpdateStudent(
            inSnapshot.profile().version(),
            CAMPUS_FUTURE,
            inSnapshot.profile().name(),
            inSnapshot.profile().nameEnglish(),
            inSnapshot.profile().sex(),
            inSnapshot.profile().birthday(),
            inSnapshot.profile().certType(),
            inSnapshot.profile().certCode(),
            inSnapshot.profile().phone(),
            inSnapshot.profile().email(),
            inSnapshot.profile().status(),
            List.of(),
            false);
    assertThatThrownBy(
            () ->
                asActor(
                    campusScopedReader,
                    () -> commands.update(inSnapshot.profile().id(), moveOutsideSnapshot)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(asActor(MAINTAINER, () -> queries.detail(inSnapshot.profile().id())).campusId())
        .isEqualTo(CAMPUS);

    update(
        "update identity.role_campus_scope set scope_mode='ALL_CURRENT_AND_FUTURE'"
            + " where tenant_id=? and role_id=? and resource_kind='STUDENT'",
        TENANT,
        role);
    var rowsAfterDynamicExpansion =
        asActor(campusScopedReader, () -> queries.list(0, 20, "A11-03校区范围", "", SCHOOL));
    assertThat(rowsAfterDynamicExpansion.items())
        .extracting(StudentSummary::name)
        .containsExactlyInAnyOrder("A11-03校区范围-已纳入", "A11-03校区范围-快照外");
    var moveWithinDynamicScope =
        new UpdateStudent(
            inSnapshot.profile().version(),
            CAMPUS_FUTURE,
            inSnapshot.profile().name(),
            inSnapshot.profile().nameEnglish(),
            inSnapshot.profile().sex(),
            inSnapshot.profile().birthday(),
            inSnapshot.profile().certType(),
            inSnapshot.profile().certCode(),
            inSnapshot.profile().phone(),
            inSnapshot.profile().email(),
            inSnapshot.profile().status(),
            List.of(),
            false);
    assertThat(
            asActor(
                    campusScopedReader,
                    () -> commands.update(inSnapshot.profile().id(), moveWithinDynamicScope))
                .campusId())
        .isEqualTo(CAMPUS_FUTURE);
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

  CreateStudent command(
      String name, String birthday, String certCode, StudentContactInput... contacts) {
    return new CreateStudent(
        UUID.randomUUID(),
        SCHOOL,
        CAMPUS,
        name,
        null,
        "FEMALE",
        birthday,
        certCode == null ? null : "ID_CARD",
        certCode,
        "13800005678",
        "student@example.test",
        List.of(contacts),
        false,
        null);
  }

  CreateStudent commandWithPhone(String name, String phone) {
    var defaults = command(name, null, null);
    return new CreateStudent(
        defaults.requestId(),
        defaults.schoolId(),
        defaults.campusId(),
        defaults.name(),
        defaults.nameEnglish(),
        defaults.sex(),
        defaults.birthday(),
        defaults.certType(),
        defaults.certCode(),
        phone,
        defaults.email(),
        defaults.contacts(),
        defaults.confirmDuplicate(),
        defaults.studentNo());
  }

  CreateStudent commandWithCampus(String name, String phone, UUID campusId) {
    var defaults = commandWithPhone(name, phone);
    return new CreateStudent(
        defaults.requestId(),
        defaults.schoolId(),
        campusId,
        defaults.name(),
        defaults.nameEnglish(),
        defaults.sex(),
        defaults.birthday(),
        defaults.certType(),
        defaults.certCode(),
        defaults.phone(),
        defaults.email(),
        defaults.contacts(),
        defaults.confirmDuplicate(),
        defaults.studentNo());
  }

  static StudentContactInput guardian(String name, String phone, boolean primary) {
    return new StudentContactInput(name, "MOTHER", phone, null, null, null, primary);
  }

  long count(String table, UUID resource) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select count(*) from " + table + " where resource_id=?")) {
      s.setObject(1, resource);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  long studentCount() {
    return sql.fetchOne("select count(*) from archive.student").get(0, Long.class);
  }

  @Test
  void studentOwnerAssignmentRequiresDedicatedScopeAndIsVersionedAndIdempotent() throws Exception {
    var created = asActor(MAINTAINER, () -> commands.create(command("归属学员", null, null)));
    var options = asActor(MAINTAINER, () -> queries.assignmentOptions(SCHOOL));
    assertThat(options).extracting(item -> item.accountId()).contains(ASSIGNEE);
    var requestId = UUID.randomUUID();
    var assignment =
        new AssignStudent(requestId, created.profile().version(), ASSIGNEE, "分派给校区负责人");
    assertThatThrownBy(
            () -> asActor(READER, () -> commands.assignOwner(created.profile().id(), assignment)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var assigned =
        asActor(MAINTAINER, () -> commands.assignOwner(created.profile().id(), assignment));
    assertThat(assigned.ownerAccountId()).isEqualTo(ASSIGNEE);
    assertThat(assigned.version()).isEqualTo(created.profile().version() + 1);
    assertThat(
            asActor(MAINTAINER, () -> commands.assignOwner(created.profile().id(), assignment))
                .ownerAccountId())
        .isEqualTo(ASSIGNEE);
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.assignOwner(
                            created.profile().id(),
                            new AssignStudent(
                                requestId, created.profile().version(), ASSIGNEE, "变更原因"))))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from archive.student_owner_assignment where student_id=?",
                            created.profile().id())
                        .get(0, Long.class)))
        .isEqualTo(1);
    try (var c = EngineeringTest.admin();
        var statement =
            c.prepareStatement(
                "select count(*) from audit.student_event where resource_id=?"
                    + " and action='STUDENT_ASSIGNED'")) {
      statement.setObject(1, created.profile().id());
      try (var result = statement.executeQuery()) {
        result.next();
        assertThat(result.getLong(1)).isEqualTo(1);
      }
    }
    var clear = new AssignStudent(UUID.randomUUID(), assigned.version(), null, "撤销负责人分派", true);
    assertThatThrownBy(
            () -> asActor(READER, () -> commands.assignOwner(created.profile().id(), clear)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var unassigned = asActor(MAINTAINER, () -> commands.assignOwner(created.profile().id(), clear));
    assertThat(unassigned.ownerAccountId()).isNull();
    assertThat(
            asActor(MAINTAINER, () -> commands.assignOwner(created.profile().id(), clear))
                .version())
        .isEqualTo(assigned.version() + 1);
  }

  @Test
  void phoneSearchRequiresPhoneFieldPermissionAndNormalisesSeparators() throws Exception {
    var created = asActor(MAINTAINER, () -> commands.create(command("电话检索学员", null, null)));
    assertThat(asActor(SENSITIVE, () -> queries.list(0, 20, "138-0000-5678")).items())
        .allSatisfy(item -> assertThat(item.phone()).isEqualTo("138****5678"))
        .extracting(StudentSummary::id)
        .contains(created.profile().id());
    assertThat(asActor(READER, () -> queries.list(0, 20, "138-0000-5678")).items())
        .extracting(StudentSummary::id)
        .doesNotContain(created.profile().id());
    assertThat(asActor(PHONE_ONLY, () -> queries.list(0, 20, "138-0000-5678")).items())
        .extracting(StudentSummary::id)
        .contains(created.profile().id());
    assertThat(asActor(PHONE_ONLY, () -> queries.list(0, 20, "567")).items())
        .extracting(StudentSummary::id)
        .doesNotContain(created.profile().id());
    update(
        "insert into identity.field_grant(tenant_id,account_id,school_id,field_key,effect)"
            + " values (?,?,?,'STUDENT_PHONE','DENY')",
        TENANT,
        SENSITIVE,
        SCHOOL);
    try {
      assertThat(asActor(SENSITIVE, () -> queries.list(0, 20, "138-0000-5678")).items())
          .extracting(StudentSummary::id)
          .doesNotContain(created.profile().id());
    } finally {
      update(
          "delete from identity.field_grant where tenant_id=? and account_id=?"
              + " and school_id=? and field_key='STUDENT_PHONE' and effect='DENY'",
          TENANT,
          SENSITIVE,
          SCHOOL);
    }
  }

  @Test
  void createStoresProfileContactsAndAudit() throws Exception {
    var result =
        asActor(
            MAINTAINER,
            () ->
                commands.create(
                    command(
                        "档案学员甲",
                        "2015-03-04",
                        "110101201503041234",
                        guardian("档案家长甲", "13900001111", true))));
    assertThat(result.profile().studentNo()).matches("S\\d{6}");
    assertThat(result.profile().schoolName()).isEqualTo("档案学校甲");
    assertThat(result.profile().contacts()).hasSize(1);
    assertThat(result.profile().contacts().getFirst().primary()).isTrue();
    assertThat(result.profile().sensitiveFieldsMasked()).isTrue();
    assertThat(count("audit.student_event", result.profile().id())).isEqualTo(1);
  }

  @Test
  void retryKeepsFirstResultAndRejectsChangedInput() {
    var input = command("档案学员乙", "2016-05-06", "110101201605061234");
    var first = asActor(MAINTAINER, () -> commands.create(input));
    assertThat(asActor(MAINTAINER, () -> commands.create(input)).profile().id())
        .isEqualTo(first.profile().id());
    var changed =
        new CreateStudent(
            input.requestId(),
            SCHOOL,
            CAMPUS,
            "改了名字",
            null,
            "FEMALE",
            "2016-05-06",
            "ID_CARD",
            "110101201605061234",
            "13800005678",
            "student@example.test",
            List.of(),
            false,
            null);
    assertThatThrownBy(() -> asActor(MAINTAINER, () -> commands.create(changed)))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void duplicateCertificateIsRejectedByDatabaseRule() {
    asActor(
        MAINTAINER, () -> commands.create(command("同证件一号", "2014-01-02", "110101201401021111")));
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () -> commands.create(command("同证件二号", "2014-01-02", "110101201401021111"))))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("DUPLICATE_CERTIFICATE");
  }

  @Test
  void sameNameAndBirthdayOnlyHints() {
    var existing = asActor(MAINTAINER, () -> commands.create(command("档案学员丙", "2013-07-08", null)));
    var later = asActor(MAINTAINER, () -> commands.create(command("档案学员丙", "2013-07-08", null)));
    assertThat(later.profile().id()).isNotEqualTo(existing.profile().id());
    assertThat(later.possibleDuplicates())
        .extracting(DuplicateHint::studentId)
        .contains(existing.profile().id());
    assertThat(later.possibleDuplicates().getFirst().reason())
        .isEqualTo(DuplicateHint.SAME_NAME_AND_BIRTHDAY);
  }

  @Test
  void contactReusedOnlyWhenNameAndPhoneMatch() throws Exception {
    var shared = guardian("档案家长丁", "13700002222", true);
    asActor(MAINTAINER, () -> commands.create(command("档案学员丁一", "2012-02-03", null, shared)));
    var second =
        asActor(MAINTAINER, () -> commands.create(command("档案学员丁二", "2012-09-10", null, shared)));
    assertThat(second.reusedContactIds()).hasSize(1);
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement("select count(*) from archive.contact where phone='13700002222'")) {
      var r = s.executeQuery();
      r.next();
      assertThat(r.getLong(1)).isEqualTo(1);
    }
  }

  @Test
  void sensitiveFieldsMaskedWithoutPermission() throws Exception {
    var created =
        asActor(
            MAINTAINER,
            () -> commands.create(command("档案学员戊", "2011-11-12", "110101201111121234")));
    var masked = asActor(MAINTAINER, () -> queries.detail(created.profile().id()));
    assertThat(masked.sensitiveFieldsMasked()).isTrue();
    assertThat(masked.phone()).isEqualTo("138****5678");
    assertThat(masked.certCode()).isEqualTo("****1234");
    assertThat(masked.birthday()).isEqualTo("2011-11");
    var full = asActor(SENSITIVE, () -> queries.detail(created.profile().id()));
    assertThat(full.sensitiveFieldsMasked()).isFalse();
    assertThat(full.phone()).isEqualTo("13800005678");
    assertThat(full.certCode()).isEqualTo("110101201111121234");
    assertThat(full.birthday()).isEqualTo("2011-11-12");
    assertThat(count("audit.student_event", created.profile().id())).isEqualTo(2);
  }

  @Test
  void scopeFiltersReadsAndBlocksWrites() {
    asActor(MAINTAINER, () -> commands.create(command("档案学员己", "2010-04-05", null)));
    assertThat(asActor(READER, () -> queries.list(0, 100, "档案学员己")).items())
        .isNotEmpty()
        .allMatch(item -> item.schoolId().equals(SCHOOL));
    var unauthorized =
        new CreateStudent(
            UUID.randomUUID(),
            OTHER_SCHOOL,
            null,
            "越权学员",
            null,
            "MALE",
            null,
            null,
            null,
            null,
            null,
            List.of(),
            false,
            null);
    assertThatThrownBy(() -> asActor(MAINTAINER, () -> commands.create(unauthorized)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(READER, () -> commands.create(command("只读越权学员", "2010-01-01", null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(asActor(MAINTAINER, () -> queries.capabilities()).maintainableSchools())
        .extracting(StudentCapabilities.StudentSchoolOption::id)
        .containsExactly(SCHOOL);
  }

  @Test
  void staleUpdateConflictsAndValidUpdateBumpsVersion() throws Exception {
    var created =
        asActor(
            MAINTAINER,
            () -> commands.create(command("档案学员庚", "2009-09-09", "110101200909091234")));
    var stale =
        new UpdateStudent(
            99L,
            CAMPUS,
            "档案学员庚",
            null,
            "FEMALE",
            "2009-09-09",
            "ID_CARD",
            "110101200909091234",
            "13800005678",
            "student@example.test",
            "ACTIVE",
            List.of(guardian("档案家长庚", "13600003333", true)),
            false);
    assertThatThrownBy(
            () -> asActor(MAINTAINER, () -> commands.update(created.profile().id(), stale)))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("VERSION_CONFLICT");
    var valid =
        new UpdateStudent(
            created.profile().version(),
            CAMPUS,
            "档案学员庚改名",
            null,
            "FEMALE",
            "2009-09-09",
            "ID_CARD",
            "110101200909091234",
            "13800005678",
            "student@example.test",
            "INACTIVE",
            List.of(guardian("档案家长庚", "13600003333", true)),
            false);
    var updated = asActor(MAINTAINER, () -> commands.update(created.profile().id(), valid));
    assertThat(updated.name()).isEqualTo("档案学员庚改名");
    assertThat(updated.status()).isEqualTo("INACTIVE");
    assertThat(updated.version()).isEqualTo(created.profile().version() + 1);
    assertThat(updated.contacts()).hasSize(1);
    assertThat(count("audit.student_event", created.profile().id())).isEqualTo(2);
  }

  @Test
  void statusChangeIsSeparateAndVersioned() throws Exception {
    var created =
        asActor(
            MAINTAINER,
            () -> commands.create(command("档案学员壬", "2007-07-07", "110101200707071234")));
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.changeStatus(
                            created.profile().id(), new ChangeStudentStatus(99L, "INACTIVE"))))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("VERSION_CONFLICT");
    var changed =
        asActor(
            MAINTAINER,
            () ->
                commands.changeStatus(
                    created.profile().id(),
                    new ChangeStudentStatus(created.profile().version(), "INACTIVE")));
    assertThat(changed.status()).isEqualTo("INACTIVE");
    assertThat(changed.version()).isEqualTo(created.profile().version() + 1);
    assertThat(count("audit.student_event", created.profile().id())).isEqualTo(2);
    // 状态变更不提交敏感字段，因此返回仍按权限脱敏，数据库中的原文不受影响。
    var full = asActor(SENSITIVE, () -> queries.detail(created.profile().id()));
    assertThat(full.phone()).isEqualTo("13800005678");
    assertThat(full.status()).isEqualTo("INACTIVE");
    // 完整字段读取本身也留下独立审计。
    assertThat(count("audit.student_event", created.profile().id())).isEqualTo(3);
  }

  @Test
  void maskedSensitiveValuesAreRetainedOnProfileUpdate() {
    var created = asActor(MAINTAINER, () -> commands.create(command("档案学员癸", "2006-06-06", null)));
    var masked =
        new UpdateStudent(
            created.profile().version(),
            CAMPUS,
            "档案学员癸",
            null,
            "FEMALE",
            null,
            null,
            null,
            "138****5678",
            "s***@example.test",
            "ACTIVE",
            List.of(),
            false);
    var updated = asActor(MAINTAINER, () -> commands.update(created.profile().id(), masked));
    assertThat(updated.name()).isEqualTo("档案学员癸");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                        "select phone,email from archive.student where id=?",
                        created.profile().id())))
        .satisfies(
            row -> {
              assertThat(row.get("phone", String.class)).isEqualTo("13800005678");
              assertThat(row.get("email", String.class)).isEqualTo("student@example.test");
            });
  }

  @Test
  void studentProfileFormRulesInheritAndEnforceRequiredFields() {
    var defaults = asActor(FIELD_ADMIN, () -> formPolicy.tenantDefaults());
    assertThat(defaults.fields())
        .extracting(StudentProfileFormPolicy.Field::key)
        .contains("phone", "email", "birthday");
    var legacyCommand =
        new CreateStudent(
            UUID.randomUUID(),
            SCHOOL,
            CAMPUS,
            "规则启用前旧档",
            null,
            "FEMALE",
            null,
            null,
            null,
            null,
            "student@example.test",
            List.of(),
            false,
            null);
    var legacy = asActor(FIELD_ADMIN, () -> commands.create(legacyCommand));
    var current = asActor(FIELD_ADMIN, () -> formPolicy.effective(SCHOOL));
    var changed =
        current.fields().stream()
            .map(
                field ->
                    field.key().equals("phone")
                        ? new StudentProfileFormPolicy.Field(field.key(), field.label(), true, true)
                        : field)
            .toList();
    var saved =
        asActor(
            FIELD_ADMIN,
            () -> formPolicy.saveSchool(SCHOOL, new StudentProfileFormPolicy.Update(0L, changed)));
    assertThat(saved.schoolOverride()).isTrue();
    assertThat(saved.fields())
        .filteredOn(field -> field.key().equals("phone"))
        .singleElement()
        .extracting(StudentProfileFormPolicy.Field::required)
        .isEqualTo(true);
    var studentsBefore =
        tx.execute(
            TENANT, () -> sql.fetchOne("select count(*) from archive.student").get(0, Long.class));
    var missingPhone =
        new CreateStudent(
            UUID.randomUUID(),
            SCHOOL,
            CAMPUS,
            "缺电话学员",
            null,
            "FEMALE",
            null,
            null,
            null,
            null,
            "student@example.test",
            List.of(),
            false,
            null);
    assertThatThrownBy(() -> asActor(FIELD_ADMIN, () -> commands.create(missingPhone)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("学员电话为当前建档规则的必填项");
    assertThat(
            tx.execute(
                TENANT,
                () -> sql.fetchOne("select count(*) from archive.student").get(0, Long.class)))
        .isEqualTo(studentsBefore);
    var completedLegacy =
        asActor(
            FIELD_ADMIN,
            () ->
                commands.update(
                    legacy.profile().id(),
                    new UpdateStudent(
                        legacy.profile().version(),
                        CAMPUS,
                        legacy.profile().name(),
                        legacy.profile().nameEnglish(),
                        legacy.profile().sex(),
                        legacy.profile().birthday(),
                        legacy.profile().certType(),
                        legacy.profile().certCode(),
                        "13700000000",
                        legacy.profile().email(),
                        legacy.profile().status(),
                        List.of(),
                        false)));
    assertThat(completedLegacy.version()).isEqualTo(legacy.profile().version() + 1);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                        "select phone from archive.student where id=?", legacy.profile().id())))
        .satisfies(row -> assertThat(row.get("phone", String.class)).isEqualTo("13700000000"));
    assertThatThrownBy(
            () ->
                asActor(
                    FIELD_ADMIN,
                    () ->
                        formPolicy.saveSchool(
                            SCHOOL,
                            new StudentProfileFormPolicy.Update(
                                saved.version(),
                                changed.stream()
                                    .map(
                                        field ->
                                            field.key().equals("phone")
                                                ? new StudentProfileFormPolicy.Field(
                                                    field.key(), field.label(), false, true)
                                                : field)
                                    .toList()))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void updateRetainsSensitiveFieldsTheEditorCannotRead() throws Exception {
    var created =
        asActor(
            MAINTAINER,
            () ->
                commands.create(
                    command(
                        "脱敏维护学员", "2001-02-03", "ABCD1234", guardian("家长甲", "13900000000", true))));
    var profile = created.profile();
    assertThat(profile.maskedFields())
        .contains(
            "STUDENT_PHONE", "STUDENT_CERT", "STUDENT_BIRTHDAY", "STUDENT_EMAIL", "CONTACT_PHONE");
    var changed =
        asActor(
            BASIC_MAINTAINER,
            () ->
                commands.update(
                    profile.id(),
                    new UpdateStudent(
                        profile.version(),
                        profile.campusId(),
                        "脱敏维护学员已改名",
                        profile.nameEnglish(),
                        profile.sex(),
                        "2001-02",
                        profile.certType(),
                        "****1234",
                        "138****5678",
                        "s***@example.test",
                        profile.status(),
                        List.of(guardian("家长甲已更名", "139****0000", true)),
                        false)));
    assertThat(changed.name()).isEqualTo("脱敏维护学员已改名");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                        "select phone,cert_code,birthday,email from archive.student where id=?",
                        profile.id())))
        .satisfies(
            row -> {
              assertThat(row.get("phone", String.class)).isEqualTo("13800005678");
              assertThat(row.get("cert_code", String.class)).isEqualTo("ABCD1234");
              assertThat(row.get("birthday", java.time.LocalDate.class).toString())
                  .isEqualTo("2001-02-03");
              assertThat(row.get("email", String.class)).isEqualTo("student@example.test");
            });
    var contact =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select c.name,c.phone from archive.student_contact sc join archive.contact c"
                        + " on c.tenant_id=sc.tenant_id and c.id=sc.contact_id where sc.student_id=?",
                    profile.id()));
    assertThat(contact.get("name", String.class)).isEqualTo("家长甲已更名");
    assertThat(contact.get("phone", String.class)).isEqualTo("13900000000");
  }

  @Test
  void inactiveSchoolBlocksWrite() throws Exception {
    update("update organization.unit set active=false where id=?", SCHOOL);
    try {
      assertThatThrownBy(
              () -> asActor(MAINTAINER, () -> commands.create(command("停用学校学员", null, null))))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
          .hasMessageContaining("停用");
    } finally {
      update("update organization.unit set active=true where id=?", SCHOOL);
    }
  }

  @Test
  void crossTenantWriteRejectedByRls() {
    assertThatThrownBy(
            () ->
                tx.execute(
                    OTHER_TENANT,
                    () ->
                        sql.execute(
                            "insert into archive.student(tenant_id,student_no,name,sex,school_id)"
                                + " values (?,?,?,'UNKNOWN',?)",
                            TENANT,
                            "S999997",
                            "越租户学员",
                            SCHOOL)))
        .satisfies(
            error -> {
              Throwable cause = error;
              while (cause.getCause() != null) cause = cause.getCause();
              assertThat(cause).isInstanceOf(java.sql.SQLException.class);
              assertThat(((java.sql.SQLException) cause).getSQLState()).isEqualTo("42501");
            });
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> post(HttpClient client, String path, String body, String token)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header(
                "Content-Type",
                path.endsWith("login") ? "application/x-www-form-urlencoded" : "application/json");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void httpMasksFieldsAndSharesServiceRules() throws Exception {
    HttpClient client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    assertThat(get(client, "/api/archive/students").statusCode()).isEqualTo(401);
    var csrf = json.readTree(get(client, "/api/session/csrf").body());
    assertThat(
            post(
                    client,
                    "/api/session/login",
                    "username=archive-staff&password=" + MAINTAINER_PASSWORD,
                    csrf.get("token").asText())
                .statusCode())
        .isEqualTo(204);
    var token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    // 缺少 CSRF 头的写请求必须被拒绝，避免页面外入口绕过。
    assertThat(post(client, "/api/archive/students", "{}", null).statusCode()).isEqualTo(403);
    var input = command("档案学员辛", "2008-08-08", "110101200808081234");
    var body = json.writeValueAsString(input);
    var created = post(client, "/api/archive/students", body, token);
    assertThat(created.statusCode()).isEqualTo(201);
    var profile = json.readTree(created.body()).get("profile");
    var id = UUID.fromString(profile.get("id").asText());
    assertThat(profile.get("phone").asText()).isEqualTo("138****5678");
    assertThat(profile.get("certCode").asText()).isEqualTo("****1234");
    assertThat(profile.get("sensitiveFieldsMasked").asBoolean()).isTrue();
    var service = asActor(MAINTAINER, () -> queries.detail(id));
    assertThat(service.studentNo()).isEqualTo(profile.get("studentNo").asText());
    var listed = json.readTree(get(client, "/api/archive/students?size=100").body());
    assertThat(listed.get("total").asLong())
        .isEqualTo(asActor(MAINTAINER, () -> queries.list(0, 100, "").total()));
    // 同请求号重试返回首次结果；换参数则拒绝，HTTP 与直接入口使用同一套幂等规则。
    var retried = post(client, "/api/archive/students", body, token);
    assertThat(retried.statusCode()).isEqualTo(201);
    assertThat(json.readTree(retried.body()).get("profile").get("id").asText())
        .isEqualTo(id.toString());
    var changed =
        new CreateStudent(
            input.requestId(),
            SCHOOL,
            CAMPUS,
            "改过的名字",
            null,
            "FEMALE",
            "2008-08-08",
            "ID_CARD",
            "110101200808081234",
            "13800005678",
            "student@example.test",
            List.of(),
            false,
            null);
    var mismatch = post(client, "/api/archive/students", json.writeValueAsString(changed), token);
    assertThat(mismatch.statusCode()).isEqualTo(409);
    assertThat(json.readTree(mismatch.body()).get("code").asText())
        .isEqualTo("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void mergeUnlinkedDuplicateIsReversibleAndFinancialFactsBlockMerge() throws Exception {
    var source = asActor(MAINTAINER, () -> commands.create(command("待并档学员", null, null)).profile());
    var primary = asActor(MAINTAINER, () -> commands.create(command("主档学员", null, null)).profile());
    var merged =
        asActor(
            MAINTAINER,
            () ->
                commands.merge(
                    source.id(),
                    new MergeStudent(
                        UUID.randomUUID(),
                        primary.id(),
                        source.version(),
                        primary.version(),
                        "确认重复")));
    assertThat(merged.sourceStudentId()).isEqualTo(source.id());
    assertThat(merged.primaryStudentId()).isEqualTo(primary.id());
    assertThat(merged.sourceVersion()).isEqualTo(source.version() + 1);
    assertThat(asActor(MAINTAINER, () -> queries.list(0, 100, "待并档学员")).total()).isZero();
    assertThat(asActor(MAINTAINER, () -> queries.mergeHistory(primary.id())))
        .singleElement()
        .satisfies(item -> assertThat(item.sourceStudentId()).isEqualTo(source.id()));
    assertThatThrownBy(() -> asActor(MAINTAINER, () -> studentAccess.require(source.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var reversed =
        asActor(
            MAINTAINER,
            () ->
                commands.reverseMerge(
                    source.id(),
                    new ReverseStudentMerge(UUID.randomUUID(), merged.sourceVersion(), "人工核验后撤销")));
    assertThat(reversed.sourceStudentId()).isEqualTo(source.id());
    assertThat(asActor(MAINTAINER, () -> queries.list(0, 100, "待并档学员")).total()).isEqualTo(1);
    assertThat(asActor(MAINTAINER, () -> queries.mergeHistory(primary.id()).get(0).reversedAt()))
        .isNotNull();

    var funded = asActor(MAINTAINER, () -> commands.create(command("有资金学员", null, null)).profile());
    update(
        "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
            + " values (?,?,'RECEIPT',?,?)",
        TENANT,
        funded.id(),
        new java.math.BigDecimal("10.00"),
        UUID.randomUUID());
    var target = asActor(MAINTAINER, () -> commands.create(command("备用主档", null, null)).profile());
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.merge(
                            funded.id(),
                            new MergeStudent(
                                UUID.randomUUID(),
                                target.id(),
                                funded.version(),
                                target.version(),
                                "重复档案"))))
        .isInstanceOf(StudentConflict.class)
        .hasMessageContaining("MERGE_HAS_LINKED_FACTS");
  }

  @Test
  void mergeRecordsListOperatorReverseTrailAndCsvForSchool() throws Exception {
    var source =
        asActor(
            MAINTAINER, () -> commands.create(commandWithPhone("合并记录原档", "13800009101")).profile());
    var primary =
        asActor(
            MAINTAINER, () -> commands.create(commandWithPhone("合并记录主档", "13800009102")).profile());
    var merged =
        asActor(
            MAINTAINER,
            () ->
                commands.merge(
                    source.id(),
                    new MergeStudent(
                        UUID.randomUUID(),
                        primary.id(),
                        source.version(),
                        primary.version(),
                        "记录合并")));
    // 有效合并：展示原档-主档关系、操作人登录名与合并原因。
    var active =
        asActor(MAINTAINER, () -> queries.mergeRecords(SCHOOL, null, null, "ACTIVE", 0, 10))
            .items();
    assertThat(active)
        .anySatisfy(
            item -> {
              assertThat(item.mergeId()).isEqualTo(merged.mergeId());
              assertThat(item.sourceStudentNo()).isEqualTo(source.studentNo());
              assertThat(item.primaryStudentNo()).isEqualTo(primary.studentNo());
              assertThat(item.primaryName()).isEqualTo("合并记录主档");
              assertThat(item.operatorName()).isEqualTo("archive-staff");
              assertThat(item.reason()).isEqualTo("记录合并");
              assertThat(item.reversedAt()).isNull();
            });
    var activeCsv =
        asActor(MAINTAINER, () -> queries.mergeRecordsCsv(SCHOOL, null, null, "ACTIVE"));
    assertThat(activeCsv).contains("原档学员号").contains(source.studentNo()).contains("有效");

    // 撤销后记录不删除：状态改为已撤销并留下撤销人、原因与撤销时间。
    asActor(
        MAINTAINER,
        () ->
            commands.reverseMerge(
                source.id(),
                new ReverseStudentMerge(UUID.randomUUID(), merged.sourceVersion(), "重复核销")));
    assertThat(
            asActor(MAINTAINER, () -> queries.mergeRecords(SCHOOL, null, null, "ACTIVE", 0, 10))
                .items())
        .noneSatisfy(item -> assertThat(item.mergeId()).isEqualTo(merged.mergeId()));
    var reversed =
        asActor(MAINTAINER, () -> queries.mergeRecords(SCHOOL, null, null, "REVERSED", 0, 10))
            .items();
    assertThat(reversed)
        .anySatisfy(
            item -> {
              assertThat(item.mergeId()).isEqualTo(merged.mergeId());
              assertThat(item.reversedAt()).isNotBlank();
              assertThat(item.reversedByName()).isEqualTo("archive-staff");
              assertThat(item.reverseReason()).isEqualTo("重复核销");
            });
    // 跨租户账号、非法状态与越界分页都要拒绝。
    assertThatThrownBy(
            () -> asActor(OTHER_ACCOUNT, () -> queries.mergeRecords(SCHOOL, null, null, "", 0, 10)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(MAINTAINER, () -> queries.mergeRecords(SCHOOL, null, null, "BAD", 0, 10)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("合并状态无效");
    assertThatThrownBy(
            () -> asActor(MAINTAINER, () -> queries.mergeRecords(SCHOOL, null, null, "", 0, 0)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("分页超出范围");
  }

  @Test
  void mergeMovesContactLinksToPrimaryAndRestoresExactLinksOnReverse() throws Exception {
    var source =
        asActor(
            MAINTAINER,
            () ->
                commands
                    .create(command("联系人来源档", null, null, guardian("源监护人", "13900006001", true)))
                    .profile());
    var primary =
        asActor(
            MAINTAINER,
            () ->
                commands
                    .create(command("联系人主档", null, null, guardian("主监护人", "13900006002", true)))
                    .profile());
    var sourceContact = source.contacts().getFirst();
    var primaryContact = primary.contacts().getFirst();
    var merged =
        asActor(
            MAINTAINER,
            () ->
                commands.merge(
                    source.id(),
                    new MergeStudent(
                        UUID.randomUUID(),
                        primary.id(),
                        source.version(),
                        primary.version(),
                        "相同学员档案并入主档")));
    var primaryAfter = asActor(MAINTAINER, () -> queries.detail(primary.id()));
    assertThat(primaryAfter.version()).isEqualTo(primary.version() + 1);
    assertThat(primaryAfter.contacts())
        .extracting(org.teraschool.archive.api.StudentContact::id)
        .containsExactlyInAnyOrder(primaryContact.id(), sourceContact.id());
    assertThat(
            primaryAfter.contacts().stream()
                .filter(org.teraschool.archive.api.StudentContact::primary))
        .extracting(org.teraschool.archive.api.StudentContact::id)
        .containsExactly(primaryContact.id());
    assertThat(asActor(MAINTAINER, () -> queries.list(0, 100, "联系人来源档")).total()).isZero();

    asActor(
        MAINTAINER,
        () ->
            commands.reverseMerge(
                source.id(),
                new ReverseStudentMerge(UUID.randomUUID(), merged.sourceVersion(), "恢复原联系人关系")));
    assertThat(asActor(MAINTAINER, () -> queries.detail(source.id())).contacts())
        .singleElement()
        .satisfies(
            contact -> {
              assertThat(contact.id()).isEqualTo(sourceContact.id());
              assertThat(contact.primary()).isTrue();
            });
    assertThat(asActor(MAINTAINER, () -> queries.detail(primary.id())).contacts())
        .singleElement()
        .satisfies(contact -> assertThat(contact.id()).isEqualTo(primaryContact.id()));

    var conflictSource =
        asActor(
            MAINTAINER,
            () ->
                commands
                    .create(command("关系冲突源档", null, null, guardian("重叠联系人", "13900006003", false)))
                    .profile());
    var conflictPrimary =
        asActor(
            MAINTAINER,
            () ->
                commands
                    .create(
                        command(
                            "关系冲突主档",
                            null,
                            null,
                            new StudentContactInput(
                                "重叠联系人", "FATHER", "13900006003", null, null, null, true)))
                    .profile());
    assertThat(conflictSource.contacts().getFirst().id())
        .isEqualTo(conflictPrimary.contacts().getFirst().id());
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.merge(
                            conflictSource.id(),
                            new MergeStudent(
                                UUID.randomUUID(),
                                conflictPrimary.id(),
                                conflictSource.version(),
                                conflictPrimary.version(),
                                "联系人关系需要先核对"))))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("MERGE_CONTACT_RELATION_CONFLICT");
    assertThat(asActor(MAINTAINER, () -> queries.list(0, 100, "关系冲突源档")).total()).isEqualTo(1);

    var changedSource =
        asActor(
            MAINTAINER,
            () ->
                commands
                    .create(command("撤销前修改档", null, null, guardian("待修改联系人", "13900006004", false)))
                    .profile());
    var changedPrimary =
        asActor(MAINTAINER, () -> commands.create(command("撤销前修改主档", null, null)).profile());
    var changedContact = changedSource.contacts().getFirst();
    var changedMerge =
        asActor(
            MAINTAINER,
            () ->
                commands.merge(
                    changedSource.id(),
                    new MergeStudent(
                        UUID.randomUUID(),
                        changedPrimary.id(),
                        changedSource.version(),
                        changedPrimary.version(),
                        "验证联系人变更保护")));
    update(
        "update archive.student_contact set position=position+1 where student_id=? and contact_id=?",
        changedPrimary.id(),
        changedContact.id());
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.reverseMerge(
                            changedSource.id(),
                            new ReverseStudentMerge(
                                UUID.randomUUID(), changedMerge.sourceVersion(), "拒绝覆盖后续联系人变更"))))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("MERGE_CONTACT_CHANGED");
    assertThat(asActor(MAINTAINER, () -> queries.list(0, 100, "撤销前修改档")).total()).isZero();
  }
}
