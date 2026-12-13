package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.archive.api.StudentQueries;
import org.teraschool.archive.api.StudentSummary;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.Supervision;
import org.teraschool.teaching.api.ClassView;
import org.teraschool.teaching.api.TeachingQueries;

/**
 * EX27-01 员工直属主管与下属团队数据范围的真实 PostgreSQL 集成：主管链推导、写入口的拒绝分支、幂等重放与按团队收窄的学员/班级列表。
 *
 * <p>每个用例使用独立租户与学校；主管链直接以管理员连接预置，服务写入只覆盖被测顺序。数据范围用例只给角色授权、不给直接动作授权， 才能走到
 * identity.role_supervision_scope 收窄分支。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SupervisionChainTest {
  static final String PASSWORD = "supervision-" + UUID.randomUUID();

  @Autowired Supervision supervision;
  @Autowired StudentQueries students;
  @Autowired TeachingQueries teaching;

  UUID tenant;
  UUID school;
  UUID otherSchool;
  UUID manager;
  UUID directAccount;
  UUID indirectAccount;
  UUID deepAccount;
  UUID outsider;
  UUID otherSchoolAccount;
  UUID empA;
  UUID empB;
  UUID empC;
  UUID empD;
  UUID empOtherSchool;
  UUID empInactive;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    otherSchool = UUID.randomUUID();
    manager = UUID.randomUUID();
    directAccount = UUID.randomUUID();
    indirectAccount = UUID.randomUUID();
    deepAccount = UUID.randomUUID();
    outsider = UUID.randomUUID();
    otherSchoolAccount = UUID.randomUUID();
    empA = UUID.randomUUID();
    empB = UUID.randomUUID();
    empC = UUID.randomUUID();
    empD = UUID.randomUUID();
    empOtherSchool = UUID.randomUUID();
    empInactive = UUID.randomUUID();
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update("insert into identity.tenant(id,name) values (?, '主管链测试机构')", tenant);
    for (var id : List.of(school, otherSchool))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
              + " (?,?,?,'SCHOOL','主管链测试学校')",
          id,
          tenant,
          id);
    for (var id :
        List.of(manager, directAccount, indirectAccount, deepAccount, outsider, otherSchoolAccount))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          id,
          tenant,
          "supervision-" + id,
          encoder.encode(PASSWORD));
    for (var action : List.of("EMPLOYEE_READ", "EMPLOYEE_MAINTAIN", "EMPLOYEE_SUPERVISOR_MAINTAIN"))
      for (var target : List.of(school, otherSchool))
        update(
            "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
                + " values (?,?,?,?,'ALLOW')",
            manager,
            tenant,
            target,
            action);
    insertEmployee(empA, school, "A-主管", manager, null, true);
    insertEmployee(empB, school, "B-直接", directAccount, empA, true);
    insertEmployee(empC, school, "C-间接", indirectAccount, empB, true);
    insertEmployee(empD, school, "D-三级", deepAccount, empC, true);
    insertEmployee(empOtherSchool, otherSchool, "O-跨校主管", otherSchoolAccount, null, true);
    insertEmployee(empInactive, school, "E-停用主管", null, null, false);
    authenticate(manager);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  void insertEmployee(
      UUID id, UUID schoolId, String name, UUID accountId, UUID managerId, boolean active)
      throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id,manager_id,active)"
            + " values (?,?,?,?,?,?,?)",
        id,
        tenant,
        schoolId,
        name,
        accountId,
        managerId,
        active);
  }

  static void authenticate(UUID account) {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(account), null, List.of()));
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

  <T> T asManager(Supplier<T> work) {
    return asActor(manager, work);
  }

  long versionOf(UUID employeeId) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement("select version from organization.employee where id=?")) {
      statement.setObject(1, employeeId);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  int auditCount(UUID employeeId) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select count(*) from audit.resource_event where tenant_id=? and resource_id=?"
                    + " and kind='EMPLOYEE' and action='UPDATE'")) {
      statement.setObject(1, tenant);
      statement.setObject(2, employeeId);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getInt(1);
      }
    }
  }

  @Test
  void derivesChainMembersAndTeamScopes() {
    var supervisor = asManager(() -> supervision.supervisorOf(empB));
    assertThat(supervisor.managerEmployeeId()).isEqualTo(empA);
    assertThat(supervisor.managerName()).isEqualTo("A-主管");
    assertThat(supervisor.version()).isZero();

    assertThat(asManager(() -> supervision.teamMemberIds(school, manager, false)))
        .containsExactly(directAccount);
    assertThat(asManager(() -> supervision.teamMemberIds(school, manager, true)))
        .containsExactly(directAccount, indirectAccount, deepAccount);

    var directTeam = asManager(() -> supervision.teamOf(school, empA, false));
    assertThat(directTeam)
        .extracting(Supervision.TeamMemberView::name, Supervision.TeamMemberView::depth)
        .containsExactly(tuple("B-直接", 1));
    var fullTeam = asManager(() -> supervision.teamOf(school, empA, true));
    assertThat(fullTeam)
        .extracting(Supervision.TeamMemberView::name, Supervision.TeamMemberView::depth)
        .containsExactly(tuple("B-直接", 1), tuple("C-间接", 2), tuple("D-三级", 3));

    var scopes = asManager(() -> supervision.teamScopes(List.of(school, otherSchool), manager));
    assertThat(scopes).hasSize(1);
    assertThat(scopes.getFirst().schoolId()).isEqualTo(school);
    assertThat(scopes.getFirst().directAccountIds()).containsExactly(directAccount);
    assertThat(scopes.getFirst().indirectAccountIds())
        .containsExactly(indirectAccount, deepAccount);
  }

  @Test
  void deniesTeamQueriesForOtherAccountsAndMissingPermission() {
    assertThatThrownBy(() -> asManager(() -> supervision.teamMemberIds(school, directAccount)))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessage("只能查询本人下属团队");
    assertThatThrownBy(() -> asActor(outsider, () -> supervision.supervisorOf(empB)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(outsider, () -> supervision.teamOf(school, empA, true)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void rejectsSelfCrossSchoolInactiveAndCyclicSupervisors() throws Exception {
    var version = versionOf(empB);
    assertThatThrownBy(
            () ->
                asManager(
                    () ->
                        supervision.setSupervisor(
                            empB,
                            new Supervision.SetSupervisor(UUID.randomUUID(), version, empB, "自指"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SUPERVISOR_SELF");
    assertThatThrownBy(
            () ->
                asManager(
                    () ->
                        supervision.setSupervisor(
                            empB,
                            new Supervision.SetSupervisor(
                                UUID.randomUUID(), version, empOtherSchool, "跨校"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SUPERVISOR_OTHER_SCHOOL");
    assertThatThrownBy(
            () ->
                asManager(
                    () ->
                        supervision.setSupervisor(
                            empB,
                            new Supervision.SetSupervisor(
                                UUID.randomUUID(), version, empInactive, "停用"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SUPERVISOR_INACTIVE");
    var versionOfA = versionOf(empA);
    assertThatThrownBy(
            () ->
                asManager(
                    () ->
                        supervision.setSupervisor(
                            empA,
                            new Supervision.SetSupervisor(
                                UUID.randomUUID(), versionOfA, empD, "成环"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SUPERVISOR_CYCLE");
    assertThat(asManager(() -> supervision.supervisorOf(empB)).managerEmployeeId()).isEqualTo(empA);
  }

  @Test
  void replaysSameRequestAndRejectsStaleVersion() throws Exception {
    var version = versionOf(empD);
    var requestId = UUID.randomUUID();
    var command = new Supervision.SetSupervisor(requestId, version, empA, "越级汇报");
    var first = asManager(() -> supervision.setSupervisor(empD, command));
    assertThat(first.managerEmployeeId()).isEqualTo(empA);
    assertThat(first.version()).isEqualTo(version + 1);
    var replay = asManager(() -> supervision.setSupervisor(empD, command));
    assertThat(replay.managerEmployeeId()).isEqualTo(empA);
    assertThat(replay.version()).isEqualTo(version + 1);
    assertThat(auditCount(empD)).isEqualTo(1);

    assertThatThrownBy(
            () ->
                asManager(
                    () ->
                        supervision.setSupervisor(
                            empD, new Supervision.SetSupervisor(requestId, version, empC, "越级汇报"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                asManager(
                    () ->
                        supervision.setSupervisor(
                            empD,
                            new Supervision.SetSupervisor(
                                UUID.randomUUID(), version, empA, "旧版本"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("VERSION_CONFLICT");

    var cleared =
        asManager(
            () ->
                supervision.setSupervisor(
                    empD,
                    new Supervision.SetSupervisor(UUID.randomUUID(), version + 1, null, "清空主管")));
    assertThat(cleared.managerEmployeeId()).isNull();
    assertThat(cleared.version()).isEqualTo(version + 2);
    assertThat(asManager(() -> supervision.supervisorOf(empD)).managerName()).isNull();
  }

  @Test
  void narrowsStudentAndClassListsByConfiguredTeamScope() throws Exception {
    var curriculum = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        curriculum,
        tenant,
        school,
        "主管链测试课程");
    var ownStudent = seedStudent("SUP-本人", manager);
    var directStudent = seedStudent("SUP-直接", directAccount);
    var indirectStudent = seedStudent("SUP-间接", indirectAccount);
    var deepStudent = seedStudent("SUP-三级", deepAccount);
    seedStudent("SUP-无主", null);
    seedClass(curriculum, "SUPC-本人", manager);
    seedClass(curriculum, "SUPC-直接", directAccount);
    seedClass(curriculum, "SUPC-间接", indirectAccount);
    seedClass(curriculum, "SUPC-三级", deepAccount);
    seedClass(curriculum, "SUPC-无主", null);

    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        tenant,
        "SUPERVISION_SCOPE_" + role.toString().replace("-", "").substring(0, 12),
        "主管链范围角色");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values"
            + " (?,?,'STUDENT_READ','ALLOW'),(?,?,'TEACHING_READ','ALLOW')",
        tenant,
        role,
        tenant,
        role);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        tenant,
        manager,
        role,
        school);
    update(
        "insert into identity.role_supervision_scope"
            + "(tenant_id,role_id,school_id,resource_kind,access_level,include_indirect) values"
            + " (?,?,?,'STUDENT','READ',false),(?,?,?,'CLASS','READ',false)",
        tenant,
        role,
        school,
        tenant,
        role,
        school);

    assertThat(asManager(() -> students.list(0, 20, "", "", school).items()))
        .extracting(StudentSummary::name)
        .containsExactlyInAnyOrder("SUP-本人", "SUP-直接");
    assertThat(asManager(() -> students.counts("", school).total())).isEqualTo(2);
    assertThat(asManager(() -> teaching.classes(school)))
        .extracting(ClassView::name)
        .containsExactlyInAnyOrder("SUPC-本人", "SUPC-直接");
    assertThatThrownBy(() -> asManager(() -> students.detail(indirectStudent)))
        .isInstanceOf(AccessDeniedException.class);

    update(
        "update identity.role_supervision_scope set include_indirect=true where role_id=?", role);

    assertThat(asManager(() -> students.list(0, 20, "", "", school).items()))
        .extracting(StudentSummary::name)
        .containsExactlyInAnyOrder("SUP-本人", "SUP-直接", "SUP-间接", "SUP-三级");
    assertThat(asManager(() -> students.counts("", school).total())).isEqualTo(4);
    assertThat(asManager(() -> teaching.classes(school)))
        .extracting(ClassView::name)
        .containsExactlyInAnyOrder("SUPC-本人", "SUPC-直接", "SUPC-间接", "SUPC-三级");
    assertThat(asManager(() -> students.detail(indirectStudent)).name()).isEqualTo("SUP-间接");
    assertThat(asManager(() -> students.detail(directStudent)).name()).isEqualTo("SUP-直接");
    assertThat(asManager(() -> students.detail(ownStudent)).name()).isEqualTo("SUP-本人");
    assertThat(asManager(() -> students.detail(deepStudent)).name()).isEqualTo("SUP-三级");
  }

  UUID seedStudent(String name, UUID owner) throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,owner_id)"
            + " values (?,?,?,?,'UNKNOWN',?,?)",
        id,
        tenant,
        "SUP-" + id.toString().substring(0, 12),
        name,
        school,
        owner);
    return id;
  }

  void seedClass(UUID curriculumId, String name, UUID owner) throws Exception {
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,owner_account_id)"
            + " values (?,?,?,?,?,?)",
        UUID.randomUUID(),
        tenant,
        school,
        curriculumId,
        name,
        owner);
  }
}
