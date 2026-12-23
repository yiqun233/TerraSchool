package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import org.jooq.DSLContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.*;
import org.teraschool.identity.api.*;
import org.teraschool.identity.api.AuthorizationManagement.*;
import org.teraschool.identity.api.RoleCurriculumScopeManagement.*;
import org.teraschool.identity.api.RoleTemplateManagement.*;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RoleTemplateManagementTest {
  @Autowired RoleTemplateManagement roles;
  @Autowired AuthorizationManagement accounts;
  @Autowired CurrentActor actors;
  @Autowired RoleCurriculumScopeManagement curriculumScopes;
  @Autowired org.teraschool.product.api.ProductQueries productQueries;
  @Autowired org.teraschool.teaching.api.TeachingQueries teachingQueries;
  @Autowired TenantTransactions tx;
  @Autowired DSLContext sql;
  @LocalServerPort int port;
  AuthorizationManagementTest f;
  final JsonMapper json = JsonMapper.builder().build();

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    f = new AuthorizationManagementTest();
    f.seed();
  }

  @AfterEach
  void clear() {
    f.clear();
  }

  RoleAction allow(String action) {
    return new RoleAction(action, "ALLOW");
  }

  RoleTemplate create(String code, RoleAction... actions) {
    return roles.createRole(new CreateRole(UUID.randomUUID(), code, "测试角色", List.of(actions)));
  }

  AccountAuthorization assign(UUID account, RoleTemplate role, UUID... schools) {
    var old = accounts.get(account);
    return accounts.replace(
        account,
        new Replacement(
            old.version(),
            old.rules(),
            Arrays.stream(schools)
                .map(s -> new Assignment(role.id(), s, roles.getRole(role.id()).version()))
                .toList()));
  }

  RoleTemplate changeRole(UUID id, RoleChange input) {
    var preview = roles.previewRoleChange(id, input);
    return roles.replaceRole(
        id,
        new RoleChange(
            input.expectedVersion(),
            input.name(),
            input.active(),
            input.actions(),
            preview.impactToken(),
            input.teamScopes()));
  }

  /** 目录里的每个动作都必须能通过公开授权接口保存，否则该权限永远授不出去。 */
  @Test
  void everyCatalogActionCanBeSavedInARole() {
    var role =
        create(
            "ALL_CATALOG",
            PermissionCatalog.ACTIONS.stream()
                .map(action -> allow(action.code()))
                .toArray(RoleAction[]::new));
    assertThat(role.actions())
        .extracting(RoleAction::action)
        .containsExactlyInAnyOrderElementsOf(PermissionCatalog.CODES);
  }

  @Test
  void explicitTeamScopeIsSchoolBoundAndRolePreviewBindsTheMemberSet() throws Exception {
    var scope = new TeamScope("CUSTOMER", f.a, List.of(f.delegate), List.of(f.root));
    var role =
        roles.createRole(
            new CreateRole(
                UUID.randomUUID(),
                "CUSTOMER_TEAM",
                "招生团队",
                List.of(allow("CUSTOMER_READ"), allow("CUSTOMER_MAINTAIN")),
                List.of(scope)));
    assign(f.target, role, f.a);

    f.as(f.target);
    assertThat(actors.teamMemberAccounts("CUSTOMER", f.a, false)).containsExactly(f.delegate);
    assertThat(actors.teamMemberAccounts("CUSTOMER", f.a, true)).containsExactly(f.root);
    assertThatThrownBy(() -> actors.teamMemberAccounts("CUSTOMER", f.b, false))
        .isInstanceOf(AccessDeniedException.class);

    f.as(f.root);
    var before = roles.getRole(role.id());
    var nextScope = new TeamScope("CUSTOMER", f.a, List.of(f.root), List.of(f.delegate));
    var draft =
        new RoleChange(
            before.version(), before.name(), true, before.actions(), null, List.of(nextScope));
    var preview = roles.previewRoleChange(role.id(), draft);
    assertThat(preview.teamScopesBefore()).containsExactly(scope);
    assertThat(preview.teamScopesAfter()).containsExactly(nextScope);

    var changedAfterPreview =
        new RoleChange(
            before.version(),
            before.name(),
            true,
            before.actions(),
            preview.impactToken(),
            List.of(scope));
    assertThatThrownBy(() -> roles.replaceRole(role.id(), changedAfterPreview))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_IMPACT_CHANGED");

    var saved =
        roles.replaceRole(
            role.id(),
            new RoleChange(
                before.version(),
                before.name(),
                true,
                before.actions(),
                preview.impactToken(),
                List.of(nextScope)));
    assertThat(saved.teamScopes()).containsExactly(nextScope);
  }

  @Test
  void studentTeamScopePreservesAnExplicitEmptyAccessLevel() {
    var scope = new TeamScope("STUDENT", f.a, List.of(f.delegate), List.of());
    var role =
        roles.createRole(
            new CreateRole(
                UUID.randomUUID(),
                "STUDENT_TEAM",
                "学员团队",
                List.of(allow("STUDENT_READ"), allow("STUDENT_MAINTAIN")),
                List.of(scope)));
    assertThat(role.teamScopes()).containsExactly(scope);
  }

  @Test
  void explicitTeamScopeCanRepresentSelfOnlyWithNoAdditionalMembers() {
    var scope = new TeamScope("STUDENT", f.a, List.of(), List.of());
    var role =
        roles.createRole(
            new CreateRole(
                UUID.randomUUID(),
                "STUDENT_SELF_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                "仅本人学员档案",
                List.of(allow("STUDENT_READ"), allow("STUDENT_MAINTAIN")),
                List.of(scope)));
    assertThat(role.teamScopes()).containsExactly(scope);
  }

  @Test
  void studentCampusScopeSnapshotsCurrentCampusesAndPreviewBindsModes() throws Exception {
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    var future = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'CAMPUS','快照校区甲'),(?,?,?,'CAMPUS','快照校区乙')",
        first,
        f.tenant,
        f.a,
        second,
        f.tenant,
        f.a);
    var requested =
        new CampusScope("STUDENT", f.a, "ALL_CURRENT", List.of(), "SELECTED", List.of(first));
    var role =
        roles.createRole(
            new CreateRole(
                UUID.randomUUID(),
                "STUDENT_CAMPUS_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                "学员校区角色",
                List.of(allow("STUDENT_READ"), allow("STUDENT_MAINTAIN")),
                List.of(),
                List.of(requested)));
    assertThat(role.campusScopes()).hasSize(1);
    assertThat(role.campusScopes().getFirst().readCampusIds())
        .containsExactlyInAnyOrder(first, second);
    assertThat(role.campusScopes().getFirst().maintainCampusIds()).containsExactly(first);

    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','后续校区')",
        future,
        f.tenant,
        f.a);
    var before = roles.getRole(role.id());
    var next =
        new CampusScope(
            "STUDENT",
            f.a,
            "ALL_CURRENT",
            before.campusScopes().getFirst().readCampusIds(),
            "ALL_CURRENT_AND_FUTURE",
            List.of());
    var draft =
        new RoleChange(
            before.version(), before.name(), true, before.actions(), null, null, List.of(next));
    var preview = roles.previewRoleChange(role.id(), draft);
    assertThat(preview.campusScopesBefore()).containsExactlyElementsOf(before.campusScopes());
    assertThat(preview.campusScopesAfter().getFirst().readCampusIds())
        .containsExactlyInAnyOrder(first, second);
    assertThat(preview.campusScopesAfter().getFirst().maintainMode())
        .isEqualTo("ALL_CURRENT_AND_FUTURE");

    var changedAfterPreview =
        new RoleChange(
            before.version(),
            before.name(),
            true,
            before.actions(),
            preview.impactToken(),
            null,
            List.of(
                new CampusScope(
                    "STUDENT",
                    f.a,
                    "ALL_CURRENT",
                    before.campusScopes().getFirst().readCampusIds(),
                    "SELECTED",
                    List.of())));
    assertThatThrownBy(() -> roles.replaceRole(role.id(), changedAfterPreview))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_IMPACT_CHANGED");

    var saved =
        roles.replaceRole(
            role.id(),
            new RoleChange(
                before.version(),
                before.name(),
                true,
                before.actions(),
                preview.impactToken(),
                null,
                List.of(next)));
    assertThat(saved.campusScopes()).containsExactlyElementsOf(preview.campusScopesAfter());

    assertThatThrownBy(
            () ->
                roles.createRole(
                    new CreateRole(
                        UUID.randomUUID(),
                        "BAD_CAMPUS_"
                            + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                        "无效校区角色",
                        List.of(allow("STUDENT_READ")),
                        List.of(),
                        List.of(
                            new CampusScope(
                                "STUDENT", f.a, "SELECTED", List.of(f.b), "SELECTED", List.of())))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("校区必须属于所选学校");
  }

  @Test
  void employeeDepartmentScopeSnapshotsDepartmentsAndPreviewBindsHierarchy() throws Exception {
    var parent = UUID.randomUUID();
    var child = UUID.randomUUID();
    var sibling = UUID.randomUUID();
    var campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','部门甲'),(?,?,?,'DEPARTMENT','部门乙')",
        parent,
        f.tenant,
        f.a,
        sibling,
        f.tenant,
        f.a);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,parent_id,parent_kind) values (?,?,?,'DEPARTMENT','子部门',?,'DEPARTMENT')",
        child,
        f.tenant,
        f.a,
        parent);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','员工校区')",
        campus,
        f.tenant,
        f.a);
    var requested =
        new DepartmentScope(
            "EMPLOYEE", f.a, "SELECTED", List.of(parent), true, "ALL_CURRENT", List.of(), false);
    var studentOwnerDepartmentScope =
        new DepartmentScope(
            "STUDENT",
            f.a,
            "ALL_CURRENT_AND_FUTURE",
            List.of(),
            false,
            "SELECTED",
            List.of(child),
            false);
    var customerOwnerDepartmentScope =
        new DepartmentScope(
            "CUSTOMER", f.a, "SELECTED", List.of(parent), true, "SELECTED", List.of(child), false);
    var employeeCampusScope =
        new CampusScope("EMPLOYEE", f.a, "SELECTED", List.of(campus), "SELECTED", List.of(campus));
    var roomCampusScope =
        new CampusScope("ROOM", f.a, "SELECTED", List.of(campus), "SELECTED", List.of(campus));
    var customerSourceScope =
        new CustomerSourceScope(
            f.a, "ALL_AVAILABLE", List.of(), false, "ALL_AVAILABLE", List.of(), false);
    var createInput =
        new CreateRole(
            UUID.randomUUID(),
            "EMPLOYEE_DEPARTMENT_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
            "员工部门范围",
            List.of(
                allow("EMPLOYEE_READ"),
                allow("EMPLOYEE_MAINTAIN"),
                allow("STUDENT_READ"),
                allow("STUDENT_MAINTAIN"),
                allow("CUSTOMER_READ"),
                allow("CUSTOMER_MAINTAIN"),
                allow("ROOM_READ"),
                allow("ROOM_MAINTAIN")),
            List.of(),
            List.of(employeeCampusScope, roomCampusScope),
            List.of(requested, studentOwnerDepartmentScope, customerOwnerDepartmentScope),
            List.of(customerSourceScope));
    var role = roles.createRole(createInput);
    assertThat(role.campusScopes()).containsExactly(employeeCampusScope, roomCampusScope);
    assertThat(role.departmentScopes()).hasSize(3);
    var employeeDepartmentScope =
        role.departmentScopes().stream()
            .filter(scope -> scope.resourceKind().equals("EMPLOYEE"))
            .findFirst()
            .orElseThrow();
    assertThat(employeeDepartmentScope.readIncludeSubdepartments()).isTrue();
    assertThat(employeeDepartmentScope.maintainDepartmentIds())
        .containsExactlyInAnyOrder(parent, child, sibling);
    assertThat(role.departmentScopes()).contains(studentOwnerDepartmentScope);
    assertThat(role.departmentScopes()).contains(customerOwnerDepartmentScope);
    assertThat(role.customerSourceScopes()).containsExactly(customerSourceScope);

    var future = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'DEPARTMENT','后续部门')",
        future,
        f.tenant,
        f.a);
    var replay = roles.createRole(createInput);
    assertThat(replay.id()).isEqualTo(role.id());
    assertThat(replay.departmentScopes()).containsExactlyElementsOf(role.departmentScopes());
    assertThat(replay.customerSourceScopes()).containsExactly(customerSourceScope);
    var before = roles.getRole(role.id());
    var next =
        new DepartmentScope(
            "EMPLOYEE",
            f.a,
            "ALL_CURRENT_AND_FUTURE",
            List.of(),
            false,
            "SELECTED",
            List.of(child),
            false);
    var nextSourceScope =
        new CustomerSourceScope(
            f.a, "SELECTED", List.of(), false, "ALL_AVAILABLE", List.of(), false);
    var draft =
        new RoleChange(
            before.version(),
            before.name(),
            true,
            before.actions(),
            null,
            null,
            null,
            List.of(next),
            List.of(nextSourceScope));
    var preview = roles.previewRoleChange(role.id(), draft);
    assertThat(preview.departmentScopesBefore())
        .containsExactlyElementsOf(before.departmentScopes());
    assertThat(preview.departmentScopesAfter().getFirst().readMode())
        .isEqualTo("ALL_CURRENT_AND_FUTURE");
    assertThat(preview.departmentScopesAfter().getFirst().maintainDepartmentIds())
        .containsExactly(child);
    assertThat(preview.customerSourceScopesBefore()).containsExactly(customerSourceScope);
    assertThat(preview.customerSourceScopesAfter()).containsExactly(nextSourceScope);

    var changedAfterPreview =
        new RoleChange(
            before.version(),
            before.name(),
            true,
            before.actions(),
            preview.impactToken(),
            null,
            null,
            List.of(
                new DepartmentScope(
                    "EMPLOYEE",
                    f.a,
                    "ALL_CURRENT_AND_FUTURE",
                    List.of(),
                    false,
                    "SELECTED",
                    List.of(child),
                    true)),
            List.of(
                new CustomerSourceScope(
                    f.a, "SELECTED", List.of(), true, "ALL_AVAILABLE", List.of(), false)));
    assertThatThrownBy(() -> roles.replaceRole(role.id(), changedAfterPreview))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_IMPACT_CHANGED");

    var saved =
        roles.replaceRole(
            role.id(),
            new RoleChange(
                before.version(),
                before.name(),
                true,
                before.actions(),
                preview.impactToken(),
                null,
                null,
                List.of(next),
                List.of(nextSourceScope)));
    assertThat(saved.departmentScopes()).containsExactlyElementsOf(preview.departmentScopesAfter());
    assertThat(saved.customerSourceScopes())
        .containsExactlyElementsOf(preview.customerSourceScopesAfter());
  }

  @Test
  void batchRoleAssignmentPreservesOtherAuthorizationAndReplaysIdempotently() throws Exception {
    var requested = create("BATCH_READER", allow("ORGANIZATION_READ"));
    var unrelated = create("BATCH_OTHER", allow("ORGANIZATION_MAINTAIN"));
    var before = assign(f.target, unrelated, f.a);
    var previewInput =
        new RoleAssignmentPreviewRequest(
            requested.id(),
            f.a,
            RoleAssignmentOperation.ADD,
            requested.version(),
            List.of(f.target));
    var impact = accounts.previewRoleAssignments(previewInput);
    assertThat(impact.changedCount()).isEqualTo(1);
    assertThat(impact.unchangedCount()).isZero();

    var request =
        new RoleAssignmentBatchRequest(
            UUID.randomUUID(),
            requested.id(),
            f.a,
            RoleAssignmentOperation.ADD,
            requested.version(),
            List.of(f.target),
            impact.impactToken());
    var result = accounts.batchRoleAssignments(request);
    var after = accounts.get(f.target);
    assertThat(result.changedCount()).isEqualTo(1);
    assertThat(result.accounts())
        .singleElement()
        .satisfies(change -> assertThat(change.changed()).isTrue());
    assertThat(after.rules()).isEqualTo(before.rules());
    assertThat(after.assignments())
        .extracting(Assignment::roleId)
        .containsExactlyInAnyOrder(unrelated.id(), requested.id());
    assertThat(after.version()).isEqualTo(before.version() + 1);
    assertThat(roles.getRole(requested.id()).version()).isEqualTo(requested.version() + 1);
    String auditedRoleVersion;
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select assignment->>'expectedRoleVersion' from audit.authorization_event e,"
                    + " jsonb_array_elements(e.after_rules->'assignments') assignment"
                    + " where e.target_account_id=? and assignment->>'roleId'=?"
                    + " order by e.happened_at desc limit 1")) {
      statement.setObject(1, f.target);
      statement.setString(2, requested.id().toString());
      try (var row = statement.executeQuery()) {
        assertThat(row.next()).isTrue();
        auditedRoleVersion = row.getString(1);
      }
    }
    assertThat(auditedRoleVersion).isEqualTo(Long.toString(requested.version() + 1));
    assertThat(accounts.batchRoleAssignments(request)).isEqualTo(result);
    assertThat(accounts.get(f.target).version()).isEqualTo(after.version());
    assertThat(
            f.count(
                "select count(*) from audit.authorization_event where target_account_id=? and previous_version=? and next_version=?",
                f.target,
                before.version(),
                after.version()))
        .isEqualTo(1);
  }

  @Test
  void batchRoleAssignmentRejectsStalePreviewWithoutPartialWrite() {
    var requested = create("STALE_BATCH", allow("ORGANIZATION_READ"));
    var before = accounts.get(f.target);
    var impact =
        accounts.previewRoleAssignments(
            new RoleAssignmentPreviewRequest(
                requested.id(),
                f.a,
                RoleAssignmentOperation.ADD,
                requested.version(),
                List.of(f.target)));
    accounts.replace(
        f.target,
        new Replacement(
            before.version(),
            List.of(
                new Rule("ORGANIZATION_READ", f.a, "ALLOW"),
                new Rule("ORGANIZATION_MAINTAIN", f.a, "ALLOW")),
            before.assignments()));
    var stale =
        new RoleAssignmentBatchRequest(
            UUID.randomUUID(),
            requested.id(),
            f.a,
            RoleAssignmentOperation.ADD,
            requested.version(),
            List.of(f.target),
            impact.impactToken());
    assertThatThrownBy(() -> accounts.batchRoleAssignments(stale))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_ASSIGNMENT_IMPACT_CHANGED");
    assertThat(accounts.get(f.target).assignments()).isEmpty();
  }

  @Test
  void batchRemovalCannotRemoveTheLastAdministrator() throws Exception {
    UUID tenant = UUID.randomUUID(), school = UUID.randomUUID(), role = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'最后管理员批量移除')", tenant);
    UUID administrator = f.user(tenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','唯一学校')",
        school,
        tenant,
        school);
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        tenant,
        "LAST_ADMIN_BATCH",
        "最后管理员");
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,'AUTHORIZATION_MANAGE','ALLOW')",
        tenant,
        role);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        tenant,
        administrator,
        role,
        school);
    f.as(administrator);
    var preview =
        accounts.previewRoleAssignments(
            new RoleAssignmentPreviewRequest(
                role, school, RoleAssignmentOperation.REMOVE, 0L, List.of(administrator)));
    var request =
        new RoleAssignmentBatchRequest(
            UUID.randomUUID(),
            role,
            school,
            RoleAssignmentOperation.REMOVE,
            0L,
            List.of(administrator),
            preview.impactToken());
    assertThatThrownBy(() -> accounts.batchRoleAssignments(request))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("LAST_AUTHORIZATION_ADMINISTRATOR");
    assertThat(accounts.get(administrator).assignments())
        .extracting(Assignment::roleId)
        .containsExactly(role);
    assertThat(accounts.get(administrator).version()).isZero();
  }

  @Test
  void createIsIdempotentAndCodeIsTenantUnique() {
    UUID request = UUID.randomUUID();
    var a =
        roles.createRole(
            new CreateRole(
                request, " test_role ", "  测试角色  ", List.of(allow("ORGANIZATION_READ"))));
    var b =
        roles.createRole(
            new CreateRole(request, "TEST_ROLE", "测试角色", List.of(allow("ORGANIZATION_READ"))));
    assertThat(b).isEqualTo(a);
    assertThat(a.code()).isEqualTo("TEST_ROLE");
    assertThat(a.version()).isZero();
    assertThat(roles.listRoles("TEST_ROLE", true))
        .extracting(RoleSummary::id)
        .containsExactly(a.id());
    assertThatThrownBy(
            () -> roles.createRole(new CreateRole(request, "TEST_ROLE", "不同名称", List.of())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_REQUEST_MISMATCH");
    assertThatThrownBy(() -> create("TEST_ROLE"))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_CODE_EXISTS");
  }

  /** 预设模板是页面“从模板生成”的服务端来源，必须与已确认的岗位矩阵逐项一致。 */
  @Test
  void startingTemplatesMatchTheConfirmedMatrix() {
    var templates = roles.startingTemplates();
    assertThat(templates)
        .extracting(StartingTemplate::code)
        .containsExactly(
            "START_ORG_ADMIN",
            "START_FRONT_DESK",
            "START_FINANCE",
            "START_MARKETING",
            "START_CONSULTANT",
            "START_CONSULTANT_LEAD",
            "START_LEARNING_ADVISOR",
            "START_ACADEMIC",
            "START_TEACHER",
            "START_HR");
    assertThat(templates)
        .extracting(StartingTemplate::actionCount)
        .containsExactly(138, 28, 39, 16, 31, 47, 26, 54, 5, 9);
    var byCode =
        templates.stream()
            .collect(java.util.stream.Collectors.toMap(StartingTemplate::code, item -> item));
    assertThat(byCode.get("START_TEACHER").actions())
        .containsExactly(
            "TEACHING_SELF_READ",
            "TEACHING_CHECK_IN",
            "TEACHING_CONTENT_MAINTAIN",
            "HOMEWORK_MAINTAIN",
            "FEEDBACK_MAINTAIN");
    assertThat(byCode.get("START_FINANCE").actions())
        .contains("TEACHING_READ", "LESSON_CLOSE")
        .doesNotContain("TEACHING_MAINTAIN", "ATTENDANCE_RECORD");
    assertThat(byCode.get("START_LEARNING_ADVISOR").actions()).contains("CONTRACT_USE");
    // 报名变更四条动作按岗位矩阵下发：管理员全量，前台/顾问只延期，顾问主管额外可开自选课报价，教务管退班与延期。
    assertThat(byCode.get("START_ORG_ADMIN").actions())
        .contains(
            "ENROLLMENT_CORRECT",
            "ENROLLMENT_WITHDRAW",
            "ENROLLMENT_DEFER",
            "ENROLLMENT_CUSTOM_QUOTE",
            "NOTIFICATION_TEMPLATE_READ",
            "NOTIFICATION_TEMPLATE_MANAGE",
            "APPROVAL_CONFIG_READ",
            "APPROVAL_CONFIG_MANAGE",
            "APPROVAL_CONFIG_PREVIEW");
    assertThat(byCode.get("START_FRONT_DESK").actions())
        .contains("ENROLLMENT_DEFER")
        .doesNotContain("ENROLLMENT_CORRECT", "ENROLLMENT_WITHDRAW", "ENROLLMENT_CUSTOM_QUOTE");
    assertThat(byCode.get("START_CONSULTANT_LEAD").actions())
        .contains("ENROLLMENT_DEFER", "ENROLLMENT_CUSTOM_QUOTE")
        .doesNotContain("ENROLLMENT_CORRECT", "ENROLLMENT_WITHDRAW");
    assertThat(byCode.get("START_ACADEMIC").actions())
        .contains("TEACHING_MAINTAIN", "ATTENDANCE_RECORD", "ENROLLMENT_APPROVE")
        .doesNotContain("LESSON_CLOSE");
    // 停课按报名变更口径下发（与延期同岗位），提醒配置给管理员/教务/学习顾问，问卷按学员下发给管理员与教务。
    assertThat(byCode.get("START_ORG_ADMIN").actions())
        .contains("ENROLLMENT_SUSPEND", "LESSON_REMINDER_MAINTAIN", "SURVEY_STUDENT_TARGET");
    assertThat(byCode.get("START_FRONT_DESK").actions()).contains("ENROLLMENT_SUSPEND");
    assertThat(byCode.get("START_CONSULTANT").actions()).contains("ENROLLMENT_SUSPEND");
    assertThat(byCode.get("START_LEARNING_ADVISOR").actions())
        .contains("LESSON_REMINDER_MAINTAIN")
        .doesNotContain("SURVEY_STUDENT_TARGET", "ENROLLMENT_SUSPEND");
    assertThat(byCode.get("START_TEACHER").actions())
        .doesNotContain("LESSON_REMINDER_MAINTAIN", "SURVEY_STUDENT_TARGET");
    for (var template : templates) {
      assertThat(template.actions())
          .as(template.code())
          .doesNotHaveDuplicates()
          .allMatch(PermissionCatalog.CODES::contains)
          .doesNotContain("AUTHORIZATION_MANAGE");
      assertThat(template.actionCount()).isEqualTo(template.actions().size());
      assertThat(template.name()).isNotBlank();
      assertThat(template.purpose()).isNotBlank();
    }
  }

  @Test
  void roleChangePreviewSummarizesAssignedAccountsAndActionChanges() {
    var role = create("PREVIEW_ROLE", allow("ORGANIZATION_READ"));
    assign(f.target, role, f.a);

    var preview =
        roles.previewRoleChange(
            role.id(), new RoleChange(1L, "停用预览", false, List.of(allow("TEACHING_READ"))));

    assertThat(preview.version()).isEqualTo(1L);
    assertThat(preview.activeBefore()).isTrue();
    assertThat(preview.activeAfter()).isFalse();
    assertThat(preview.affectedAccounts()).isEqualTo(1);
    assertThat(preview.actionsAdded()).containsExactly(allow("TEACHING_READ"));
    assertThat(preview.actionsRemoved()).containsExactly(allow("ORGANIZATION_READ"));
    assertThat(roles.getRole(role.id()).version()).isEqualTo(1L);
  }

  @Test
  void roleChangeRequiresMatchingImpactPreview() {
    var role = create("PREVIEW_TOKEN", allow("ORGANIZATION_READ"));
    var draft = new RoleChange(0L, "更新", true, List.of(allow("TEACHING_READ")));
    var preview = roles.previewRoleChange(role.id(), draft);

    assertThatThrownBy(
            () ->
                roles.replaceRole(
                    role.id(), new RoleChange(0L, "更新", true, List.of(allow("TEACHING_READ")))))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_IMPACT_PREVIEW_REQUIRED");
    assertThatThrownBy(
            () ->
                roles.replaceRole(
                    role.id(),
                    new RoleChange(
                        0L,
                        "更新",
                        true,
                        List.of(allow("ORGANIZATION_READ")),
                        preview.impactToken())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_IMPACT_CHANGED");
    assertThat(roles.getRole(role.id()).name()).isEqualTo("测试角色");
  }

  @Test
  void generateFromTemplateCreatesOrdinaryEditableRoleAndIsIdempotent() throws Exception {
    var template =
        roles.startingTemplates().stream()
            .filter(item -> item.code().equals("START_FINANCE"))
            .findFirst()
            .orElseThrow();
    var request = UUID.randomUUID();
    var generated =
        roles.generateFromTemplate(new GenerateFromTemplate(request, "START_FINANCE", null, null));
    assertThat(generated.code()).isEqualTo("START_FINANCE");
    assertThat(generated.name()).isEqualTo("财务");
    assertThat(generated.version()).isZero();
    assertThat(generated.active()).isTrue();
    assertThat(generated.actions())
        .extracting(RoleAction::action)
        .containsExactlyInAnyOrderElementsOf(template.actions());
    assertThat(generated.assignedAccounts()).isZero();
    assertThat(
            f.count("select count(*) from identity.account_role where role_id=?", generated.id()))
        .isZero();
    assertThat(
            f.count(
                "select count(*) from audit.role_template_event where role_id=? and action='ROLE_TEMPLATE_CREATE'",
                generated.id()))
        .isEqualTo(1);

    // 同请求重放返回同一角色，不重复创建。
    assertThat(
            roles.generateFromTemplate(
                new GenerateFromTemplate(request, "START_FINANCE", null, null)))
        .isEqualTo(generated);

    // 生成后就是普通角色，可继续编辑动作。
    var changed =
        changeRole(
            generated.id(), new RoleChange(0L, "财务（调整）", true, List.of(allow("PERIOD_READ"))));
    assertThat(changed.version()).isEqualTo(1);
    assertThat(changed.actions()).extracting(RoleAction::action).containsExactly("PERIOD_READ");
  }

  @Test
  void generateFromTemplateUsesEditedDefaultsAndRejectsConflicts() {
    var edited =
        roles.generateFromTemplate(
            new GenerateFromTemplate(UUID.randomUUID(), "START_HR", "人力二组", "HR_TEAM_2"));
    assertThat(edited.code()).isEqualTo("HR_TEAM_2");
    assertThat(edited.name()).isEqualTo("人力二组");
    assertThat(edited.actions()).hasSize(9);

    assertThatThrownBy(
            () ->
                roles.generateFromTemplate(
                    new GenerateFromTemplate(UUID.randomUUID(), "NOT_A_TEMPLATE", null, null)))
        .isInstanceOf(IllegalArgumentException.class);

    var existing = create("START_ACADEMIC", allow("ORGANIZATION_READ"));
    assertThatThrownBy(
            () ->
                roles.generateFromTemplate(
                    new GenerateFromTemplate(UUID.randomUUID(), "START_ACADEMIC", null, null)))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_CODE_EXISTS");
    assertThat(roles.getRole(existing.id()).actions()).hasSize(1);
  }

  @Test
  void sharedDefinitionAndMembershipInvalidateBothKindsOfEditors() throws Exception {
    var original = create("SHARED", allow("ORGANIZATION_READ"));
    var beforeAccount = assign(f.target, original, f.a);
    assertThatThrownBy(
            () -> changeRole(original.id(), new RoleChange(0L, "旧影响范围", true, List.of())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_VERSION_CONFLICT");
    var current = roles.getRole(original.id());
    assertThat(current.assignedAccounts()).isEqualTo(1);
    assertThat(current.version()).isEqualTo(1);
    var changed =
        changeRole(
            current.id(),
            new RoleChange(
                current.version(),
                "已修改角色",
                true,
                List.of(allow("ORGANIZATION_READ"), allow("ORGANIZATION_MAINTAIN"))));
    assertThat(changed.code()).isEqualTo("SHARED");
    assertThat(accounts.get(f.target).effective().maintainableSchoolIds()).containsExactly(f.a);
    assertThat(accounts.get(f.target).version()).isEqualTo(beforeAccount.version() + 1);
    assertThatThrownBy(
            () ->
                accounts.replace(
                    f.target, new Replacement(beforeAccount.version(), List.of(), List.of())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("AUTHORIZATION_VERSION_CONFLICT");
    assertThat(
            f.count(
                "select count(*) from audit.role_template_event where role_id=? and affected_accounts=1 and action='ROLE_TEMPLATE_REPLACE'",
                changed.id()))
        .isEqualTo(1);
  }

  @Test
  void authorizationPreviewShowsDirectAndRoleSourcesWithDenyPrecedenceWithoutWriting() {
    var roleA = create("PREVIEW_SOURCE_A", allow("ORGANIZATION_READ"));
    var roleB = create("PREVIEW_SOURCE_B", allow("ORGANIZATION_READ"));
    var before = accounts.get(f.target);
    var draft =
        new Replacement(
            before.version(),
            List.of(
                new Rule("ORGANIZATION_READ", f.a, "DENY"),
                new Rule("ORGANIZATION_READ", f.b, "ALLOW")),
            List.of(
                new Assignment(roleA.id(), f.a, roleA.version()),
                new Assignment(roleB.id(), f.b, roleB.version())));

    var preview = accounts.preview(f.target, draft);

    var read =
        preview.actions().stream()
            .filter(action -> action.action().equals("ORGANIZATION_READ"))
            .findFirst()
            .orElseThrow();
    assertThat(read.granted()).isTrue();
    assertThat(read.tenantAdminOverride()).isFalse();
    assertThat(read.schools()).extracting(Option::id).containsExactly(f.b);
    assertThat(read.sources())
        .extracting(AuthorizationSource::type, AuthorizationSource::effect)
        .containsExactlyInAnyOrder(
            tuple("DIRECT", "DENY"),
            tuple("DIRECT", "ALLOW"),
            tuple("ROLE", "ALLOW"),
            tuple("ROLE", "ALLOW"));
    assertThat(read.sources())
        .filteredOn(source -> source.type().equals("ROLE"))
        .extracting(AuthorizationSource::name)
        .containsExactlyInAnyOrder(roleA.name(), roleB.name());
    assertThat(accounts.get(f.target)).isEqualTo(before);
  }

  @Test
  void authorizationPreviewMakesTenantAdministratorOverrideVisible() throws Exception {
    EngineeringTest.update("update identity.account set tenant_admin=true where id=?", f.target);
    var before = accounts.get(f.target);
    var preview =
        accounts.preview(
            f.target,
            new Replacement(
                before.version(), List.of(new Rule("ORGANIZATION_READ", null, "DENY")), List.of()));

    assertThat(preview.tenantAdmin()).isTrue();
    var read =
        preview.actions().stream()
            .filter(action -> action.action().equals("ORGANIZATION_READ"))
            .findFirst()
            .orElseThrow();
    assertThat(read.granted()).isTrue();
    assertThat(read.tenantAdminOverride()).isTrue();
    assertThat(read.schools()).extracting(Option::id).containsExactlyInAnyOrder(f.a, f.b);
    var branding =
        preview.actions().stream()
            .filter(action -> action.action().equals("TENANT_BRANDING_WRITE"))
            .findFirst()
            .orElseThrow();
    assertThat(branding.granted()).isTrue();
    assertThat(branding.scope()).isEqualTo(PermissionCatalog.Scope.TENANT);
    assertThat(branding.schools()).isEmpty();
  }

  @Test
  void authorizationPreviewRejectsStaleVersionsAndOutOfDelegationDrafts() {
    var before = accounts.get(f.target);
    assertThatThrownBy(
            () ->
                accounts.preview(
                    f.target, new Replacement(before.version() + 1, List.of(), List.of())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("AUTHORIZATION_VERSION_CONFLICT");

    f.as(f.delegate);
    assertThatThrownBy(
            () ->
                accounts.preview(
                    f.target,
                    new Replacement(
                        before.version(),
                        List.of(new Rule("ORGANIZATION_READ", f.b, "ALLOW")),
                        List.of())))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessage("规则超出委派范围");
  }

  @Test
  void creationReplayCannotBypassChangedDelegationBoundary() {
    f.as(f.delegate);
    var input =
        new CreateRole(
            UUID.randomUUID(), "ORIGINAL_CREATOR", "原创建者角色", List.of(allow("ORGANIZATION_READ")));
    var created = roles.createRole(input);
    f.as(f.root);
    assign(f.target, created, f.b);
    f.as(f.delegate);
    assertThatThrownBy(() -> roles.createRole(input)).isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void selectingAnUnassignedRoleBindsItsDefinitionVersion() {
    var role = create("SELECTED_READER", allow("ORGANIZATION_READ"));
    var target = accounts.get(f.target);
    var changed =
        changeRole(
            role.id(),
            new RoleChange(
                role.version(), role.name(), true, List.of(allow("AUTHORIZATION_MANAGE"))));
    assertThat(accounts.get(f.target).version()).isEqualTo(target.version());
    assertThatThrownBy(
            () ->
                accounts.replace(
                    f.target,
                    new Replacement(
                        target.version(),
                        target.rules(),
                        List.of(new Assignment(role.id(), f.a, role.version())))))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_VERSION_CONFLICT");
    assertThat(accounts.get(f.target).effective().manageableSchoolIds()).isEmpty();
    assertThat(
            accounts
                .replace(
                    f.target,
                    new Replacement(
                        target.version(),
                        target.rules(),
                        List.of(new Assignment(role.id(), f.a, changed.version()))))
                .effective()
                .manageableSchoolIds())
        .containsExactly(f.a);
  }

  @Test
  void allAffectedAccountConfigurationMustFitDelegationEvenWhenMasked() throws Exception {
    var role = create("DELEGATED", allow("ORGANIZATION_READ"));
    assign(f.target, role, f.a);
    f.grant(f.target, "ORGANIZATION_READ", f.b, "ALLOW");
    f.grant(f.target, "ORGANIZATION_READ", null, "DENY");
    f.as(f.delegate);
    assertThat(roles.listRoles("", true)).extracting(RoleSummary::id).doesNotContain(role.id());
    assertThatThrownBy(() -> roles.getRole(role.id())).isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> changeRole(role.id(), new RoleChange(1L, "无权改名", true, List.of())))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                roles.createRole(new CreateRole(UUID.randomUUID(), "DELEGATED", "测试角色", List.of())))
        .isInstanceOf(AuthorizationConflict.class);
    f.as(f.root);
    update(
        "delete from identity.account_permission where account_id=? and (school_id=? or school_id is null)",
        f.target,
        f.b);
    f.as(f.delegate);
    assertThat(
            changeRole(
                    role.id(),
                    new RoleChange(
                        1L,
                        "校内维护角色",
                        true,
                        List.of(allow("ORGANIZATION_READ"), allow("ORGANIZATION_MAINTAIN"))))
                .name())
        .isEqualTo("校内维护角色");
  }

  @Test
  void assignmentOutsideSchoolBlocksEditAndForeignOrNonManagerDenied() {
    var role = create("OUTSIDE", allow("ORGANIZATION_READ"));
    assign(f.target, role, f.b);
    f.as(f.delegate);
    assertThatThrownBy(() -> roles.getRole(role.id())).isInstanceOf(AccessDeniedException.class);
    f.as(f.foreignUser);
    assertThatThrownBy(() -> roles.getRole(role.id())).isInstanceOf(AccessDeniedException.class);
    f.as(f.target);
    assertThatThrownBy(() -> create("FORBIDDEN")).isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void lastAdministratorRoleCannotBeDisabledEmptiedOrDenied() throws Exception {
    var role = create("ADMIN_ROLE", allow("AUTHORIZATION_MANAGE"));
    UUID reviewer = f.user(f.tenant);
    f.grant(reviewer, "AUTHORIZATION_MANAGE", f.a, "ALLOW");
    f.grant(reviewer, "AUTHORIZATION_MANAGE", f.b, "ALLOW");
    f.as(reviewer);
    accounts.replace(
        f.root,
        new Replacement(
            0L,
            List.of(),
            List.of(
                new Assignment(role.id(), f.a, role.version()),
                new Assignment(role.id(), f.b, role.version()))));
    update("delete from identity.account_permission where account_id=?", reviewer);
    f.as(f.root);
    var before = roles.getRole(role.id());
    for (var change :
        List.of(
            new RoleChange(before.version(), "管理员", false, before.actions()),
            new RoleChange(before.version(), "管理员", true, List.of()),
            new RoleChange(
                before.version(),
                "管理员",
                true,
                List.of(
                    allow("AUTHORIZATION_MANAGE"),
                    new RoleAction("AUTHORIZATION_MANAGE", "DENY"))))) {
      assertThatThrownBy(() -> changeRole(role.id(), change))
          .isInstanceOf(AuthorizationConflict.class)
          .hasMessage("LAST_AUTHORIZATION_ADMINISTRATOR");
    }
    assertThat(roles.getRole(role.id()).version()).isEqualTo(before.version());
    assertThat(accounts.get(f.root).version()).isEqualTo(1);
    UUID backup = f.user(f.tenant);
    f.grant(backup, "AUTHORIZATION_MANAGE", f.a, "ALLOW");
    f.grant(backup, "AUTHORIZATION_MANAGE", f.b, "ALLOW");
    assertThatThrownBy(
            () ->
                changeRole(
                    role.id(), new RoleChange(before.version(), "管理员", false, before.actions())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    f.as(backup);
    var disabled =
        changeRole(role.id(), new RoleChange(before.version(), "管理员", false, before.actions()));
    assertThat(disabled.active()).isFalse();
    f.as(f.root);
    assertThat(actors.permissions().manageableSchoolIds()).isEmpty();
    f.as(backup);
    assertThat(accounts.get(f.root).version()).isEqualTo(2);
  }

  @Test
  void disableAndEnableRetainAssignmentsAndReapplyDenyPriority() {
    var role = create("SWITCHED", allow("ORGANIZATION_READ"), allow("ORGANIZATION_MAINTAIN"));
    assign(f.target, role, f.a);
    var before = roles.getRole(role.id());
    var disabled =
        changeRole(
            role.id(), new RoleChange(before.version(), before.name(), false, before.actions()));
    assertThat(accounts.get(f.target).assignments()).hasSize(1);
    assertThat(accounts.get(f.target).effective().maintainableSchoolIds()).isEmpty();
    var enabled =
        changeRole(
            role.id(),
            new RoleChange(
                disabled.version(),
                before.name(),
                true,
                List.of(
                    allow("ORGANIZATION_READ"),
                    allow("ORGANIZATION_MAINTAIN"),
                    new RoleAction("ORGANIZATION_MAINTAIN", "DENY"))));
    assertThat(enabled.active()).isTrue();
    assertThat(accounts.get(f.target).effective().maintainableSchoolIds()).isEmpty();
    assertThat(accounts.get(f.target).effective().readableSchoolIds()).containsExactly(f.a);
  }

  @Test
  void concurrentTemplateChangesNeverMerge() throws Exception {
    var role = create("CONCURRENT");
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var tasks = new ArrayList<Future<Boolean>>();
      for (String action : List.of("ORGANIZATION_READ", "ORGANIZATION_MAINTAIN"))
        tasks.add(
            pool.submit(
                () -> {
                  f.as(f.root);
                  try {
                    start.await();
                    changeRole(role.id(), new RoleChange(0L, "并发", true, List.of(allow(action))));
                    return true;
                  } catch (AuthorizationConflict conflict) {
                    return false;
                  } finally {
                    f.clear();
                  }
                }));
      start.countDown();
      int successes = 0;
      for (var task : tasks) if (task.get(20, TimeUnit.SECONDS)) successes++;
      assertThat(successes).isEqualTo(1);
      assertThat(roles.getRole(role.id()).actions()).hasSize(1);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void queuedCreatorLosesAccessAfterRevocationCommits() throws Exception {
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var holder =
          pool.submit(
              () -> {
                f.as(f.root);
                try {
                  return tx.execute(
                      f.tenant,
                      () -> {
                        accounts.replace(f.delegate, new Replacement(0L, List.of(), List.of()));
                        held.countDown();
                        try {
                          release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException error) {
                          throw new RuntimeException(error);
                        }
                        return true;
                      });
                } finally {
                  f.clear();
                }
              });
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      var queued =
          pool.submit(
              () -> {
                f.as(f.delegate);
                try {
                  create("QUEUED");
                  return false;
                } catch (AccessDeniedException denied) {
                  return true;
                } finally {
                  f.clear();
                }
              });
      boolean waiting = false;
      for (int n = 0; n < 100; n++) {
        if (f.count(
                "select count(*) from pg_stat_activity where usename='ts_app' and wait_event='advisory' and query like '%pg_advisory_xact_lock%'")
            > 0) {
          waiting = true;
          break;
        }
        Thread.sleep(25);
      }
      assertThat(waiting).isTrue();
      release.countDown();
      assertThat(holder.get(20, TimeUnit.SECONDS)).isTrue();
      assertThat(queued.get(20, TimeUnit.SECONDS)).isTrue();
      assertThat(roles.listRoles("", true)).extracting(RoleSummary::code).doesNotContain("QUEUED");
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void rollbackIncludesTemplateAccountVersionsAndAuditAndKeepsFailure() throws Exception {
    var role = create("ROLLBACK", allow("ORGANIZATION_READ"));
    assign(f.target, role, f.a);
    var before = roles.getRole(role.id());
    long accountVersion = accounts.get(f.target).version();
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () -> {
                      changeRole(
                          role.id(), new RoleChange(before.version(), "应回滚", false, List.of()));
                      throw new IllegalStateException("outer");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(roles.getRole(role.id())).isEqualTo(before);
    assertThat(accounts.get(f.target).version()).isEqualTo(accountVersion);
    assertThat(
            f.count(
                "select count(*) from audit.role_template_event where role_id=? and action='ROLE_TEMPLATE_REPLACE'",
                role.id()))
        .isZero();
    assertThat(
            f.count(
                "select count(*) from audit.operation_failure where resource_id=? and action='ROLE_TEMPLATE_REPLACE' and code='TRANSACTION_ROLLED_BACK'",
                role.id()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () -> {
                      create("ROLLBACK_CREATE");
                      throw new IllegalStateException("outer");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(roles.listRoles("", true))
        .extracting(RoleSummary::code)
        .doesNotContain("ROLLBACK_CREATE");
    assertThat(
            f.count(
                "select count(*) from audit.operation_failure where tenant_id=? and action='ROLE_TEMPLATE_CREATE' and code='TRANSACTION_ROLLED_BACK'",
                f.tenant))
        .isEqualTo(1);
  }

  @Test
  void validatesInputsAndKeepsCodeAndHistoryImmutableAtDatabaseBoundary() {
    assertThatThrownBy(() -> create("bad-code")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                create("DUPLICATE_ACTION", allow("ORGANIZATION_READ"), allow("ORGANIZATION_READ")))
        .isInstanceOf(IllegalArgumentException.class);
    var role = create("IMMUTABLE");
    assertThatThrownBy(() -> changeRole(role.id(), new RoleChange(0L, "x", null, List.of())))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () ->
                        sql.execute(
                            "update identity.permission_role set code='NEW_CODE' where id=?",
                            role.id())))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () ->
                        sql.execute("delete from identity.permission_role where id=?", role.id())))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () -> tx.execute(f.tenant, () -> sql.fetch("select * from audit.role_template_event")))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                tx.execute(
                    f.tenant,
                    () ->
                        sql.execute(
                            "insert into identity.permission_role(tenant_id,code,name) values (?,'CROSS_TENANT','越界')",
                            f.other)))
        .isInstanceOf(RuntimeException.class);
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void openApiIncludesBatchRoleAssignmentContracts() throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    String csrfToken = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var login =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-CSRF-TOKEN", csrfToken)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "username=" + f.root + "&password=" + AuthorizationManagementTest.PASSWORD))
            .build();
    assertThat(client.send(login, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(204);
    var response = get(client, "/v3/api-docs");
    assertThat(response.statusCode()).isEqualTo(200);
    var document = json.readTree(response.body());
    assertThat(document.path("paths").has("/api/authorization/role-assignments/preview")).isTrue();
    assertThat(document.path("paths").has("/api/authorization/role-assignments/batch")).isTrue();
    assertThat(document.path("paths").has("/api/authorization/accounts/{id}/preview")).isTrue();
    assertThat(
            document.path("paths").has("/api/authorization/role-templates/{id}/curriculum-scopes"))
        .isTrue();
    assertThat(
            document
                .path("paths")
                .has("/api/authorization/role-templates/{id}/curriculum-scopes/preview"))
        .isTrue();
    assertThat(document.path("paths").has("/api/product/curriculum-role-scope-options")).isTrue();
    assertThat(response.body())
        .contains(
            "RoleAssignmentImpact",
            "RoleAssignmentBatchRequest",
            "RoleAssignmentBatchResult",
            "AuthorizationImpactPreview",
            "ActionPreview",
            "AuthorizationSource",
            "CurriculumScope",
            "CurriculumScopePreview",
            "CurriculumScopeOption");
    String export = System.getenv("TERASCHOOL_OPENAPI_EXPORT");
    if (export != null && !export.isBlank())
      java.nio.file.Files.writeString(java.nio.file.Path.of(export), response.body());
  }

  @Test
  void accountAuthorizationPreviewIsCsrfProtectedAndReturnsServerCalculatedSources()
      throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    String token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var login =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-CSRF-TOKEN", token)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "username=" + f.root + "&password=" + AuthorizationManagementTest.PASSWORD))
            .build();
    assertThat(client.send(login, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(204);
    String path = "/api/authorization/accounts/" + f.target + "/preview";
    String body =
        json.writeValueAsString(
            new Replacement(0L, List.of(new Rule("ORGANIZATION_READ", f.a, "ALLOW")), List.of()));
    var missingCsrf =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    assertThat(client.send(missingCsrf, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(403);
    token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();

    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    var document = json.readTree(response.body());
    var read =
        java.util.stream.StreamSupport.stream(document.path("actions").spliterator(), false)
            .filter(action -> action.path("action").asText().equals("ORGANIZATION_READ"))
            .findFirst()
            .orElseThrow();
    assertThat(read.path("granted").asBoolean()).isTrue();
    assertThat(read.path("schools").get(0).path("id").asText()).isEqualTo(f.a.toString());
    assertThat(read.path("sources").get(0).path("type").asText()).isEqualTo("DIRECT");
  }

  @Test
  void httpCreateReplayStrictInputAndDisabledListAreReal() throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    String token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var login =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-CSRF-TOKEN", token)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "username=" + f.root + "&password=" + AuthorizationManagementTest.PASSWORD))
            .build();
    assertThat(client.send(login, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(204);
    String path = "/api/authorization/role-templates",
        body =
            json.writeValueAsString(
                new CreateRole(
                    UUID.randomUUID(), "HTTP_ROLE", "HTTP角色", List.of(allow("ORGANIZATION_READ"))));
    var raw =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    assertThat(client.send(raw, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var request =
        HttpRequest.newBuilder(raw.uri())
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    var created = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).body())
        .isEqualTo(created.body());
    UUID id = UUID.fromString(json.readTree(created.body()).get("id").asText());
    var change =
        HttpRequest.newBuilder(URI.create(raw.uri() + "/" + id + "/replace"))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "{\"expectedVersion\":0.5,\"name\":\"bad\",\"active\":false,\"actions\":[]}"))
            .build();
    assertThat(client.send(change, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(400);
    var unknown =
        HttpRequest.newBuilder(raw.uri())
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    body.substring(0, body.length() - 1) + ",\"tenantId\":\"forged\"}"))
            .build();
    assertThat(client.send(unknown, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(400);
    changeRole(id, new RoleChange(0L, "HTTP角色", false, List.of()));
    assertThat(get(client, path).body()).doesNotContain(id.toString());
    assertThat(get(client, path + "?includeInactive=true").body()).contains(id.toString());
  }

  @Test
  void amountTypeScopeIsPersistedAndAppliedPerRoleAction() {
    var scope =
        new AmountTypeScope(f.a, "SELECTED", List.of("TUITION"), "SELECTED", List.of("TUITION"));
    var role =
        roles.createRole(
            new CreateRole(
                UUID.randomUUID(),
                "AMOUNT_TYPE_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                "收款金额类型范围",
                List.of(allow("FUNDS_READ"), allow("FUNDS_RECEIPT")),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(scope)));
    assertThat(role.amountTypeScopes()).containsExactly(scope);
    assign(f.target, role, f.a);

    f.as(f.target);
    var read = actors.requireAmountTypeScope(f.a, false);
    assertThat(read.unrestricted()).isFalse();
    assertThat(read.itemCodes()).containsExactly("TUITION");
    assertThat(read.allows("DEPOSIT")).isFalse();
    var maintain = actors.requireAmountTypeScope(f.a, true);
    assertThat(maintain.unrestricted()).isFalse();
    assertThat(maintain.allows("TUITION")).isTrue();
    assertThat(maintain.allows("UNSPECIFIED")).isFalse();
  }

  @Test
  void channelEntityScopeIsPersistedAppliedAndBoundToRoleImpactPreview() throws Exception {
    var firstChannel = UUID.randomUUID();
    var secondChannel = UUID.randomUUID();
    update(
        "insert into admissions.channel(id,tenant_id,school_id,name) values (?,? ,?,'甲渠道'),(?,?,?,'乙渠道')",
        firstChannel,
        f.tenant,
        f.a,
        secondChannel,
        f.tenant,
        f.a);
    var scope =
        new ChannelEntityScope(
            f.a, "SELECTED", List.of(firstChannel), "SELECTED", List.of(firstChannel));
    var role =
        roles.createRole(
            new CreateRole(
                UUID.randomUUID(),
                "CHANNEL_SCOPE_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                "招生渠道范围",
                List.of(allow("CHANNEL_READ"), allow("CHANNEL_MAINTAIN")),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(scope)));
    assertThat(role.channelEntityScopes()).containsExactly(scope);
    assign(f.target, role, f.a);

    f.as(f.target);
    assertThat(actors.requireChannelEntityScope(f.a, false).allows(firstChannel)).isTrue();
    assertThat(actors.requireChannelEntityScope(f.a, false).allows(secondChannel)).isFalse();
    assertThat(actors.requireChannelEntityScope(f.a, true).allows(secondChannel)).isFalse();

    f.as(f.root);
    var before = roles.getRole(role.id());
    var nextScope =
        new ChannelEntityScope(
            f.a, "SELECTED", List.of(secondChannel), "SELECTED", List.of(secondChannel));
    var draft =
        new RoleChange(
            before.version(),
            before.name(),
            true,
            before.actions(),
            null,
            before.teamScopes(),
            before.campusScopes(),
            before.departmentScopes(),
            before.customerSourceScopes(),
            before.amountTypeScopes(),
            List.of(nextScope));
    var preview = roles.previewRoleChange(role.id(), draft);
    assertThat(preview.channelEntityScopesBefore()).containsExactly(scope);
    assertThat(preview.channelEntityScopesAfter()).containsExactly(nextScope);
    var changed =
        roles.replaceRole(
            role.id(),
            new RoleChange(
                before.version(),
                before.name(),
                true,
                before.actions(),
                preview.impactToken(),
                before.teamScopes(),
                before.campusScopes(),
                before.departmentScopes(),
                before.customerSourceScopes(),
                before.amountTypeScopes(),
                List.of(nextScope)));
    assertThat(changed.channelEntityScopes()).containsExactly(nextScope);
  }

  @Test
  void curriculumScopeFiltersProductAndTeachingDirectoriesAndBindsPreview() throws Exception {
    var visibleCurriculum = UUID.randomUUID();
    var hiddenCurriculum = UUID.randomUUID();
    var visibleProduct = UUID.randomUUID();
    var hiddenProduct = UUID.randomUUID();
    var visibleClass = UUID.randomUUID();
    var hiddenClass = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values "
            + "(?,?,?,'可见课程'),(?,?,?,'隐藏课程')",
        visibleCurriculum,
        f.tenant,
        f.a,
        hiddenCurriculum,
        f.tenant,
        f.a);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name) values "
            + "(?,?,?,?, '可见产品'),(?,?,?,?, '隐藏产品')",
        visibleProduct,
        f.tenant,
        f.a,
        visibleCurriculum,
        hiddenProduct,
        f.tenant,
        f.a,
        hiddenCurriculum);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values "
            + "(?,?,?,?, '可见班级'),(?,?,?,?, '隐藏班级')",
        visibleClass,
        f.tenant,
        f.a,
        visibleCurriculum,
        hiddenClass,
        f.tenant,
        f.a,
        hiddenCurriculum);

    var role =
        roles.createRole(
            new CreateRole(
                UUID.randomUUID(),
                "PROJECT_READER",
                "项目范围读取者",
                List.of(allow("PRODUCT_READ"), allow("TEACHING_READ"))));
    assign(f.target, role, f.a);
    var scope =
        new CurriculumScope(
            f.a, "SELECTED", List.of(visibleCurriculum), "SELECTED", List.of(visibleCurriculum));

    f.as(f.root);
    assertThat(productQueries.curriculumScopeOptions(List.of(f.a)))
        .extracting(org.teraschool.product.api.ProductQueries.CurriculumScopeOption::id)
        .containsExactlyInAnyOrder(visibleCurriculum, hiddenCurriculum);
    var before = roles.getRole(role.id());
    var draft = new CurriculumScopeChange(before.version(), List.of(scope), null);
    var preview = curriculumScopes.previewCurriculumScopes(role.id(), draft);
    assertThat(preview.affectedAccounts()).isEqualTo(1);
    assertThat(preview.before()).isEmpty();
    assertThat(preview.after()).containsExactly(scope);
    assertThatThrownBy(
            () ->
                curriculumScopes.replaceCurriculumScopes(
                    role.id(),
                    new CurriculumScopeChange(
                        before.version(),
                        List.of(
                            new CurriculumScope(
                                f.a,
                                "SELECTED",
                                List.of(hiddenCurriculum),
                                "SELECTED",
                                List.of(hiddenCurriculum))),
                        preview.impactToken())))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("ROLE_IMPACT_CHANGED");
    curriculumScopes.replaceCurriculumScopes(
        role.id(),
        new CurriculumScopeChange(before.version(), List.of(scope), preview.impactToken()));
    assertThat(
            f.count(
                "select count(*) from audit.role_template_event where tenant_id=? and role_id=?"
                    + " and action='ROLE_CURRICULUM_SCOPE_REPLACE' and trace_id is not null",
                f.tenant,
                role.id()))
        .isEqualTo(1);

    f.as(f.target);
    var effective = actors.requireCurriculumScope(f.a, "PRODUCT_READ", false);
    assertThat(effective.allows(visibleCurriculum)).isTrue();
    assertThat(effective.allows(hiddenCurriculum)).isFalse();
    assertThat(productQueries.catalog(f.a).products())
        .extracting(org.teraschool.product.api.CourseProduct::id)
        .containsExactly(visibleProduct);
    assertThat(teachingQueries.classes(f.a))
        .extracting(org.teraschool.teaching.api.ClassView::id)
        .containsExactly(visibleClass);
  }

  @Test
  void curriculumScopeInAnUnmanagedSchoolHidesTheRoleFromDelegates() throws Exception {
    var curriculum = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'乙校课程')",
        curriculum,
        f.tenant,
        f.b);
    var role =
        roles.createRole(
            new CreateRole(
                UUID.randomUUID(),
                "CURRICULUM_OTHER_SCHOOL_"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 8),
                "跨学校教学项目范围",
                List.of(allow("PRODUCT_READ"))));
    assign(f.target, role, f.a);

    var before = roles.getRole(role.id());
    var scope = new CurriculumScope(f.b, "SELECTED", List.of(curriculum), "SELECTED", List.of());
    var preview =
        curriculumScopes.previewCurriculumScopes(
            role.id(), new CurriculumScopeChange(before.version(), List.of(scope), null));
    curriculumScopes.replaceCurriculumScopes(
        role.id(),
        new CurriculumScopeChange(before.version(), List.of(scope), preview.impactToken()));

    f.as(f.delegate);
    assertThatThrownBy(() -> curriculumScopes.curriculumScopes(role.id()))
        .isInstanceOf(AccessDeniedException.class);
  }
}
