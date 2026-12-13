package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * A06-01 部门层级的真实 PostgreSQL 集成：同校树、负责人快照、上级校验、并发版本、停用阻断与批量逐项结果。
 *
 * <p>每个用例使用独立租户/学校，不依赖执行顺序。校区与部门平行，部门父级只能是学校直属或同校部门；测试数据中的 旧库字段只用于迁移对照，不通过当前页面写入。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DepartmentHierarchyTest {
  static final String PASSWORD = "department-" + UUID.randomUUID();

  @LocalServerPort int port;

  @Autowired DepartmentManagement departments;
  @Autowired ResourceManagement resources;
  @Autowired OrganizationQueries queries;

  UUID tenant;
  UUID school;
  UUID otherSchool;
  UUID maintainer;
  UUID reader;
  String maintainerLogin;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    otherSchool = UUID.randomUUID();
    maintainer = UUID.randomUUID();
    reader = UUID.randomUUID();
    maintainerLogin = "department-maintainer-" + maintainer;
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    update("insert into identity.tenant(id,name) values (?, '部门层级测试机构')", tenant);
    for (var id : List.of(school, otherSchool))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
              + " (?,?,?,'SCHOOL','部门测试学校')",
          id,
          tenant,
          id);
    for (var pair :
        List.of(
            new Object[] {maintainer, maintainerLogin},
            new Object[] {reader, "department-reader-" + reader}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair[0],
          tenant,
          pair[1],
          encoder.encode(PASSWORD));
    for (var id : List.of(maintainer, reader))
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,'ORGANIZATION_READ','ALLOW')",
          id,
          tenant,
          school);
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'ORGANIZATION_MAINTAIN','ALLOW')",
        maintainer,
        tenant,
        school);
    for (var action : List.of("EMPLOYEE_READ", "EMPLOYEE_MAINTAIN"))
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          maintainer,
          tenant,
          school,
          action);
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(maintainer), null, List.of()));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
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

  <T> T asMaintainer(Supplier<T> work) {
    return asActor(maintainer, work);
  }

  DepartmentView createRoot(String name, String code) {
    return asMaintainer(
        () ->
            departments.create(
                new DepartmentManagement.CreateDepartment(
                    UUID.randomUUID(), school, null, code, name, null, null, null)));
  }

  DepartmentView createChild(UUID parent, String name, String code) {
    return asMaintainer(
        () ->
            departments.create(
                new DepartmentManagement.CreateDepartment(
                    UUID.randomUUID(), school, parent, code, name, null, null, null)));
  }

  UUID employee(String name, boolean active) throws Exception {
    UUID id = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,active) values (?,?,?,?,?)",
        id,
        tenant,
        school,
        name,
        active);
    return id;
  }

  List<DepartmentView> all() {
    return asMaintainer(() -> queries.departments(school, "", null, false, null, 0, 200)).items();
  }

  DepartmentView byId(UUID id) {
    return all().stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
  }

  String moveCode(UUID id, long version, UUID parent) {
    try {
      asMaintainer(
          () -> departments.move(id, new DepartmentManagement.MoveDepartment(version, parent)));
      return "OK";
    } catch (OrganizationConflict conflict) {
      return conflict.code();
    } catch (AccessDeniedException denied) {
      return "ACCESS_DENIED";
    }
  }

  String statusCode(UUID id, long version, boolean active) {
    try {
      asMaintainer(
          () ->
              departments.changeStatus(
                  id, new DepartmentManagement.UpdateDepartmentStatus(version, active)));
      return "OK";
    } catch (OrganizationBlocked blocked) {
      return blocked.code();
    } catch (OrganizationConflict conflict) {
      return conflict.code();
    } catch (AccessDeniedException denied) {
      return "ACCESS_DENIED";
    }
  }

  long auditCount(String action, UUID resource) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.business_event where action=? and resource_id=?")) {
      s.setString(1, action);
      s.setObject(2, resource);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  record AuditRow(String oldName, String newName, String detailBefore, String detailAfter) {}

  AuditRow latestAudit(String action, UUID resource) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select old_name,new_name,detail_before,detail_after from audit.business_event"
                    + " where action=? and resource_id=?"
                    + " order by happened_at desc,id desc")) {
      s.setString(1, action);
      s.setObject(2, resource);
      try (var r = s.executeQuery()) {
        assertThat(r.next()).isTrue();
        return new AuditRow(
            r.getString("old_name"),
            r.getString("new_name"),
            r.getString("detail_before"),
            r.getString("detail_after"));
      }
    }
  }

  long businessAuditCount(UUID resource) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement("select count(*) from audit.business_event where resource_id=?")) {
      s.setObject(1, resource);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  long failureCount(String action, String code) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.operation_failure where action=? and code=?")) {
      s.setString(1, action);
      s.setString(2, code);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  long failureWithResourceCount(String action, String code, UUID resource) throws Exception {
    String predicate = resource == null ? "resource_id is null" : "resource_id=?";
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.operation_failure"
                    + " where action=? and code=? and "
                    + predicate)) {
      s.setString(1, action);
      s.setString(2, code);
      if (resource != null) s.setObject(3, resource);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  ResourceManagement.ResourceView createEmployee(String name, UUID department) {
    return asMaintainer(
        () ->
            resources.create(
                ResourceManagement.Kind.EMPLOYEE,
                new ResourceManagement.CreateResource(
                    UUID.randomUUID(),
                    school,
                    name,
                    null,
                    department,
                    null,
                    null,
                    null,
                    null,
                    "OFFICIAL",
                    java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")))));
  }

  ResourceManagement.ResourceView updateEmployee(
      ResourceManagement.ResourceView current, UUID department, boolean active) {
    // 员工启停必须随状态变更提交任职日期：停用给离职日期，恢复给新的入职日期（晚于上次离职）。
    var today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    boolean changing = current.active() != active;
    java.time.LocalDate hireDate =
        changing && active
            ? (current.terminationDate() == null ? today : current.terminationDate().plusDays(1))
            : null;
    java.time.LocalDate terminationDate = changing && !active ? today : null;
    return asMaintainer(
        () ->
            resources.update(
                ResourceManagement.Kind.EMPLOYEE,
                current.id(),
                new ResourceManagement.UpdateResource(
                    current.version(),
                    current.name(),
                    null,
                    department,
                    null,
                    null,
                    active,
                    current.code(),
                    current.jobNumber(),
                    current.type(),
                    null,
                    null,
                    hireDate,
                    terminationDate)));
  }

  Object adminScalar(String sql, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getObject(1);
      }
    }
  }

  @Test
  void createDepartmentTreeAndQueryFilterKeepHierarchyAndLegacySnapshot() throws Exception {
    UUID leader = employee("旧负责人", true);
    var root =
        asMaintainer(
            () ->
                departments.create(
                    new DepartmentManagement.CreateDepartment(
                        UUID.randomUUID(), school, null, "D-ROOT", "教学部", "负责教学", leader, null)));
    assertThat(root.parentId()).isNull();
    assertThat(root.leaderEmployeeId()).isEqualTo(leader);
    assertThat(root.leaderName()).isEqualTo("旧负责人");
    var child = createChild(root.id(), "语文组", "D-CHILD");
    assertThat(child.parentId()).isEqualTo(root.id());
    assertThat(child.parentName()).isEqualTo("教学部");

    // 员工后来改名并停用：当前姓名变化，但部门负责人原姓名快照仍在。
    update("update organization.employee set name='新负责人',active=false where id=?", leader);
    var reloaded = byId(root.id());
    assertThat(reloaded.leaderEmployeeName()).isEqualTo("新负责人");
    assertThat(reloaded.leaderName()).isEqualTo("旧负责人");

    // 只改部门备注并重送现有关联：保留已存姓名快照，不因员工改名落掉，同时仍读取员工当前姓名。
    var profileOnly =
        asMaintainer(
            () ->
                departments.update(
                    root.id(),
                    new DepartmentManagement.UpdateDepartment(
                        reloaded.version(), null, null, "改名后改备注", leader, "旧负责人", false)));
    assertThat(profileOnly.remark()).isEqualTo("改名后改备注");
    assertThat(profileOnly.leaderEmployeeId()).isEqualTo(leader);
    assertThat(profileOnly.leaderName()).isEqualTo("旧负责人");
    assertThat(profileOnly.leaderEmployeeName()).isEqualTo("新负责人");
    assertThat(byId(root.id()).leaderName()).isEqualTo("旧负责人");

    assertThat(
            asMaintainer(() -> queries.departments(school, "D-CHILD", null, false, null, 0, 50))
                .items())
        .extracting(DepartmentView::id)
        .containsExactly(child.id());
    assertThat(
            asMaintainer(() -> queries.departments(school, "", root.id(), false, null, 0, 50))
                .items())
        .extracting(DepartmentView::id)
        .containsExactly(child.id());
    assertThat(asMaintainer(() -> queries.departments(school, "", null, true, null, 0, 50)).items())
        .extracting(DepartmentView::id)
        .containsExactly(root.id());
    assertThat(
            asMaintainer(() -> queries.departments(school, "", null, false, false, 0, 50)).items())
        .isEmpty();

    var overviewChild =
        queries.overview().schools().stream()
            .filter(item -> item.id().equals(school))
            .findFirst()
            .orElseThrow()
            .departments()
            .stream()
            .filter(item -> item.id().equals(child.id()))
            .findFirst()
            .orElseThrow();
    assertThat(overviewChild.parentId()).isEqualTo(root.id());

    // 旧库字段只做迁移对照：新 active 与旧 Is_Valid 分开保存，不能互相覆盖。
    UUID legacy = UUID.randomUUID();
    update(
        "insert into organization.unit"
            + "(id,tenant_id,school_id,kind,name,code,remark,leader_name,legacy_code,"
            + "legacy_school_code,legacy_parent_code,legacy_memo,legacy_leader_code,"
            + "legacy_leader_name,legacy_active,legacy_teaching_item_code,legacy_pr_distribution)"
            + " values (?,?,?,'DEPARTMENT','旧部门','OLD-NEW','旧备注','旧领导','OLD-CODE',"
            + "'OLD-SCHOOL','OLD-PARENT','旧备忘录','OLD-LEADER','旧负责人姓名',false,'T-1',true)",
        legacy,
        tenant,
        school);
    var legacyView = byId(legacy);
    assertThat(legacyView.legacyCode()).isEqualTo("OLD-CODE");
    assertThat(legacyView.legacySchoolCode()).isEqualTo("OLD-SCHOOL");
    assertThat(legacyView.legacyParentCode()).isEqualTo("OLD-PARENT");
    assertThat(legacyView.legacyMemo()).isEqualTo("旧备忘录");
    assertThat(legacyView.legacyLeaderCode()).isEqualTo("OLD-LEADER");
    assertThat(legacyView.legacyLeaderName()).isEqualTo("旧负责人姓名");
    assertThat(legacyView.legacyActive()).isFalse();
    assertThat(legacyView.legacyTeachingItemCode()).isEqualTo("T-1");
    assertThat(legacyView.legacyPrDistribution()).isTrue();
    assertThat(legacyView.leaderName()).isEqualTo("旧领导");
    assertThat(legacyView.remark()).isEqualTo("旧备注");

    // 同一请求身份重试返回首次创建结果；换参数重放拒绝。
    var request = UUID.randomUUID();
    var first =
        asMaintainer(
            () ->
                departments.create(
                    new DepartmentManagement.CreateDepartment(
                        request, school, null, "D-IDEM", "重试部", null, null, null)));
    var second =
        asMaintainer(
            () ->
                departments.create(
                    new DepartmentManagement.CreateDepartment(
                        request, school, null, "D-IDEM", "重试部", null, null, null)));
    assertThat(second).isEqualTo(first);
    assertThatThrownBy(
            () ->
                asMaintainer(
                    () ->
                        departments.create(
                            new DepartmentManagement.CreateDepartment(
                                request, school, null, "D-IDEM", "换名称", null, null, null))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void moveRejectsCrossSchoolNonDepartmentInactiveSelfAndCycle() throws Exception {
    var a = createRoot("部门A", "D-A");
    var b = createChild(a.id(), "部门B", "D-B");
    var c = createChild(b.id(), "部门C", "D-C");
    var d = createRoot("部门D", "D-D");
    var inactive = createRoot("停用部门E", "D-E");
    var inactiveOff =
        asMaintainer(
            () ->
                departments.changeStatus(
                    inactive.id(),
                    new DepartmentManagement.UpdateDepartmentStatus(inactive.version(), false)));
    assertThat(inactiveOff.active()).isFalse();
    UUID campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'CAMPUS','平行校区')",
        campus,
        tenant,
        school);
    UUID otherParent = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','他校部门')",
        otherParent,
        tenant,
        otherSchool);
    // 跨租户父级同样不可见：RLS + 学校条件都应把它当成不可访问，而不是可挂接的部门。
    UUID foreignTenant = UUID.randomUUID();
    UUID foreignSchool = UUID.randomUUID();
    UUID foreignParent = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'他租户')", foreignTenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'SCHOOL','他租户学校')",
        foreignSchool,
        foreignTenant,
        foreignSchool);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','他租户部门')",
        foreignParent,
        foreignTenant,
        foreignSchool);

    assertThat(moveCode(a.id(), a.version(), a.id())).isEqualTo("PARENT_SELF");
    assertThat(moveCode(a.id(), a.version(), b.id())).isEqualTo("PARENT_CYCLE");
    assertThat(moveCode(a.id(), a.version(), campus)).isEqualTo("PARENT_NOT_DEPARTMENT");
    assertThat(moveCode(a.id(), a.version(), inactive.id())).isEqualTo("PARENT_INACTIVE");
    assertThat(moveCode(a.id(), a.version(), otherParent)).isEqualTo("ACCESS_DENIED");
    assertThat(moveCode(a.id(), a.version(), foreignParent)).isEqualTo("ACCESS_DENIED");
    // 单项服务拒绝同样由入口职责写入 FailureAudit，不因异常转换丢失。
    assertThat(failureCount("ORGANIZATION_DEPARTMENT_PARENT", "ACCESS_DENIED"))
        .isGreaterThanOrEqualTo(1);

    // 目标上级未变是幂等成功，不递增版本，也不覆盖其他字段。
    var same =
        asMaintainer(
            () ->
                departments.move(
                    c.id(), new DepartmentManagement.MoveDepartment(c.version(), b.id())));
    assertThat(same.version()).isEqualTo(c.version());

    var moved =
        asMaintainer(
            () ->
                departments.move(
                    a.id(), new DepartmentManagement.MoveDepartment(a.version(), d.id())));
    assertThat(moved.parentId()).isEqualTo(d.id());
    assertThat(moved.version()).isEqualTo(a.version() + 1);
    // 把 A 挂到原下级 C 下会成环；失败请求不改变版本和上级。
    assertThat(moveCode(a.id(), moved.version(), c.id())).isEqualTo("PARENT_CYCLE");
    assertThat(failureCount("ORGANIZATION_DEPARTMENT_PARENT", "PARENT_CYCLE"))
        .isGreaterThanOrEqualTo(1);
    assertThat(byId(a.id()).parentId()).isEqualTo(d.id());
    assertThat(byId(a.id()).version()).isEqualTo(moved.version());
  }

  String moveWithConflict(DepartmentView target, UUID parent) {
    try {
      asMaintainer(
          () ->
              departments.move(
                  target.id(), new DepartmentManagement.MoveDepartment(target.version(), parent)));
      return "OK";
    } catch (OrganizationConflict conflict) {
      return conflict.code();
    }
  }

  @Test
  void concurrentMoveUsesVersionAndLeavesOneParent() throws Exception {
    var p1 = createRoot("并发上级一", "D-P1");
    var p2 = createRoot("并发上级二", "D-P2");
    var target = createRoot("并发部门", "D-MOVE");
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<String> toP1 =
          () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return moveWithConflict(target, p1.id());
          };
      Callable<String> toP2 =
          () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return moveWithConflict(target, p2.id());
          };
      var first = pool.submit(toP1);
      var second = pool.submit(toP2);
      assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder("OK", "VERSION_CONFLICT");
    }
    var current = byId(target.id());
    assertThat(current.parentId()).isIn(p1.id(), p2.id());
    assertThat(current.version()).isEqualTo(1);
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_PARENT", target.id())).isEqualTo(1);
  }

  @Test
  void deactivationBlocksOnActiveChildrenAndEmployeesThenRestoresWithoutCascade() throws Exception {
    var a = createRoot("停用部门A", "D-OFF-A");
    var b = createChild(a.id(), "停用部门B", "D-OFF-B");
    var c = createChild(b.id(), "停用部门C", "D-OFF-C");
    UUID member = employee("当前成员", true);
    update("update organization.employee set department_id=? where id=?", c.id(), member);
    UUID historic = employee("历史成员", false);
    update("update organization.employee set department_id=? where id=?", c.id(), historic);

    var previewA = asMaintainer(() -> departments.departmentBlockers(a.id()));
    assertThat(previewA.items())
        .extracting(OrganizationStateCheck.Blocker::category)
        .contains("DEPARTMENT_ACTIVE_CHILDREN");
    assertThat(previewA.pendingSources())
        .extracting(DepartmentManagement.PendingSource::code)
        .contains(
            "A07_EMPLOYEE_OFFBOARDING",
            "RESOURCE_ALLOCATION",
            "TEACHING_PROJECT",
            "SUPERVISOR_RELATION");
    assertThat(statusCode(a.id(), a.version(), false)).isEqualTo("DEPARTMENT_HAS_BLOCKERS");
    assertThat(failureCount("ORGANIZATION_DEPARTMENT_STATUS", "DEPARTMENT_HAS_BLOCKERS"))
        .isGreaterThanOrEqualTo(1);

    var previewC = asMaintainer(() -> departments.departmentBlockers(c.id()));
    assertThat(previewC.items())
        .extracting(OrganizationStateCheck.Blocker::category)
        .contains("DEPARTMENT_ACTIVE_EMPLOYEES");
    assertThat(statusCode(c.id(), c.version(), false)).isEqualTo("DEPARTMENT_HAS_BLOCKERS");

    update("update organization.employee set department_id=null where id=?", member);
    var cOff =
        asMaintainer(
            () ->
                departments.changeStatus(
                    c.id(), new DepartmentManagement.UpdateDepartmentStatus(c.version(), false)));
    assertThat(cOff.active()).isFalse();
    assertThat(cOff.parentId()).isEqualTo(b.id());
    var bOff =
        asMaintainer(
            () ->
                departments.changeStatus(
                    b.id(), new DepartmentManagement.UpdateDepartmentStatus(b.version(), false)));
    var aOff =
        asMaintainer(
            () ->
                departments.changeStatus(
                    a.id(), new DepartmentManagement.UpdateDepartmentStatus(a.version(), false)));

    // 父级已停用时不能把子部门恢复成活跃状态；恢复沿用原节点和原上级。
    assertThat(statusCode(b.id(), bOff.version(), true)).isEqualTo("PARENT_INACTIVE");
    var aOn =
        asMaintainer(
            () ->
                departments.changeStatus(
                    a.id(), new DepartmentManagement.UpdateDepartmentStatus(aOff.version(), true)));
    var bOn =
        asMaintainer(
            () ->
                departments.changeStatus(
                    b.id(), new DepartmentManagement.UpdateDepartmentStatus(bOff.version(), true)));
    assertThat(aOn.active()).isTrue();
    assertThat(bOn.active()).isTrue();
    assertThat(bOn.parentId()).isEqualTo(a.id());
    // 恢复父级不级联恢复已停用的子部门。
    assertThat(byId(c.id()).active()).isFalse();
    // 停用部门不解除历史成员的原部门归属。
    assertThat(adminScalar("select department_id from organization.employee where id=?", historic))
        .isEqualTo(c.id());
  }

  @Test
  void batchParentAndStatusReportPerItemAndDoNotOverwriteStaleVersions() throws Exception {
    var p1 = createRoot("批量上级一", "D-BP1");
    var p2 = createRoot("批量上级二", "D-BP2");
    var d1 = createChild(p1.id(), "批量部门一", "D-BD1");
    var d2 = createChild(p1.id(), "批量部门二", "D-BD2");
    var d3 = createChild(p1.id(), "批量部门三", "D-BD3");
    var d2Changed =
        asMaintainer(
            () ->
                departments.update(
                    d2.id(),
                    new DepartmentManagement.UpdateDepartment(
                        0L, "批量部门二改名", null, null, null, null, null)));
    assertThat(d2Changed.version()).isEqualTo(1);

    var parentResult =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        UUID.randomUUID(),
                        school,
                        p2.id(),
                        List.of(
                            new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                            new DepartmentManagement.DepartmentMember(d2.id(), 0L),
                            new DepartmentManagement.DepartmentMember(d3.id(), 0L)))));
    assertThat(parentResult.total()).isEqualTo(3);
    assertThat(parentResult.succeeded()).isEqualTo(2);
    assertThat(parentResult.failed()).isEqualTo(1);
    assertThat(
            parentResult.items().stream()
                .filter(item -> item.departmentId().equals(d2.id()))
                .findFirst()
                .orElseThrow()
                .code())
        .isEqualTo("VERSION_CONFLICT");
    assertThat(byId(d1.id()).parentId()).isEqualTo(p2.id());
    assertThat(byId(d3.id()).parentId()).isEqualTo(p2.id());
    assertThat(byId(d2.id()).parentId()).isEqualTo(p1.id());

    var retry =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        UUID.randomUUID(),
                        school,
                        p2.id(),
                        List.of(new DepartmentManagement.DepartmentMember(d2.id(), 1L)))));
    assertThat(retry.succeeded()).isEqualTo(1);
    assertThat(byId(d2.id()).parentId()).isEqualTo(p2.id());

    UUID member = employee("批量成员", true);
    update("update organization.employee set department_id=? where id=?", d1.id(), member);
    var statusResult =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        UUID.randomUUID(),
                        school,
                        false,
                        List.of(
                            new DepartmentManagement.DepartmentMember(d1.id(), 1L),
                            new DepartmentManagement.DepartmentMember(d2.id(), 2L)))));
    assertThat(statusResult.succeeded()).isEqualTo(1);
    assertThat(statusResult.failed()).isEqualTo(1);
    var blockedItem =
        statusResult.items().stream()
            .filter(item -> item.departmentId().equals(d1.id()))
            .findFirst()
            .orElseThrow();
    assertThat(blockedItem.ok()).isFalse();
    assertThat(blockedItem.code()).isEqualTo("DEPARTMENT_HAS_BLOCKERS");
    assertThat(blockedItem.blockers()).isNotEmpty();
    assertThat(byId(d1.id()).active()).isTrue();
    assertThat(byId(d2.id()).active()).isFalse();

    update("update organization.employee set department_id=null where id=?", member);
    var retryStatus =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        UUID.randomUUID(),
                        school,
                        false,
                        List.of(new DepartmentManagement.DepartmentMember(d1.id(), 1L)))));
    assertThat(retryStatus.succeeded()).isEqualTo(1);
    assertThat(byId(d1.id()).active()).isFalse();
  }

  @Test
  void batchOperationsStrictlyBindRequestSchoolAndLeaveOtherSchoolUntouched() throws Exception {
    // 同一操作人同时可维护两所学校：批量请求仍只能处理请求学校内的部门。
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'ORGANIZATION_MAINTAIN','ALLOW')",
        maintainer,
        tenant,
        otherSchool);
    UUID otherParent = UUID.randomUUID();
    UUID otherDepartment = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','他校上级')",
        otherParent,
        tenant,
        otherSchool);
    update(
        "insert into organization.unit"
            + "(id,tenant_id,school_id,kind,name,parent_id,parent_kind,version)"
            + " values (?,?,?,'DEPARTMENT','他校部门',?,'DEPARTMENT',4)",
        otherDepartment,
        tenant,
        otherSchool,
        otherParent);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,department_id,active)"
            + " values (?,?,?,'他校在职成员',?,true)",
        UUID.randomUUID(),
        tenant,
        otherSchool,
        otherDepartment);
    var normal = createRoot("本校批量部门", "D-SCOPE");
    var target = createRoot("本校目标上级", "D-TARGET");
    long otherAuditBefore = businessAuditCount(otherDepartment);
    long otherFailureBefore =
        failureWithResourceCount(
            "ORGANIZATION_DEPARTMENT_BATCH_PARENT", "ACCESS_DENIED", otherDepartment);

    var parentResult =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        UUID.randomUUID(),
                        school,
                        target.id(),
                        List.of(
                            new DepartmentManagement.DepartmentMember(normal.id(), 0L),
                            new DepartmentManagement.DepartmentMember(otherDepartment, 4L)))));
    assertThat(parentResult.succeeded()).isEqualTo(1);
    assertThat(parentResult.failed()).isEqualTo(1);
    var normalParentItem =
        parentResult.items().stream()
            .filter(item -> item.departmentId().equals(normal.id()))
            .findFirst()
            .orElseThrow();
    assertThat(normalParentItem.ok()).isTrue();
    assertThat(normalParentItem.parentId()).isEqualTo(target.id());
    var otherParentItem =
        parentResult.items().stream()
            .filter(item -> item.departmentId().equals(otherDepartment))
            .findFirst()
            .orElseThrow();
    assertThat(otherParentItem.ok()).isFalse();
    assertThat(otherParentItem.code()).isEqualTo("ACCESS_DENIED");
    // 越权项不泄露版本、状态或阻断明细。
    assertThat(otherParentItem.version()).isNull();
    assertThat(otherParentItem.parentId()).isNull();
    assertThat(otherParentItem.active()).isNull();
    assertThat(otherParentItem.blockers()).isEmpty();
    assertThat(byId(normal.id()).parentId()).isEqualTo(target.id());
    assertThat(adminScalar("select parent_id from organization.unit where id=?", otherDepartment))
        .isEqualTo(otherParent);
    assertThat(adminScalar("select version from organization.unit where id=?", otherDepartment))
        .isEqualTo(4L);
    assertThat(adminScalar("select active from organization.unit where id=?", otherDepartment))
        .isEqualTo(true);
    assertThat(businessAuditCount(otherDepartment)).isEqualTo(otherAuditBefore);
    // 拒绝审计不记录越权对象 ID；本次只新增一条无资源明细的拒绝记录。
    assertThat(
            failureWithResourceCount(
                "ORGANIZATION_DEPARTMENT_BATCH_PARENT", "ACCESS_DENIED", otherDepartment))
        .isEqualTo(otherFailureBefore);

    long statusAuditBefore = auditCount("ORGANIZATION_DEPARTMENT_STATUS", otherDepartment);
    var statusResult =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        UUID.randomUUID(),
                        school,
                        false,
                        List.of(
                            new DepartmentManagement.DepartmentMember(normal.id(), 1L),
                            new DepartmentManagement.DepartmentMember(otherDepartment, 4L)))));
    assertThat(statusResult.succeeded()).isEqualTo(1);
    var normalStatusItem =
        statusResult.items().stream()
            .filter(item -> item.departmentId().equals(normal.id()))
            .findFirst()
            .orElseThrow();
    assertThat(normalStatusItem.ok()).isTrue();
    assertThat(normalStatusItem.active()).isFalse();
    var otherStatusItem =
        statusResult.items().stream()
            .filter(item -> item.departmentId().equals(otherDepartment))
            .findFirst()
            .orElseThrow();
    assertThat(otherStatusItem.ok()).isFalse();
    assertThat(otherStatusItem.code()).isEqualTo("ACCESS_DENIED");
    assertThat(otherStatusItem.active()).isNull();
    // 他校有在职成员：若错误学校查阻断，会把该部门停用并写错审计学校。
    assertThat(adminScalar("select active from organization.unit where id=?", otherDepartment))
        .isEqualTo(true);
    assertThat(adminScalar("select version from organization.unit where id=?", otherDepartment))
        .isEqualTo(4L);
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_STATUS", otherDepartment))
        .isEqualTo(statusAuditBefore);

    var restore =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        UUID.randomUUID(),
                        school,
                        true,
                        List.of(
                            new DepartmentManagement.DepartmentMember(
                                normal.id(), normalStatusItem.version())))));
    assertThat(restore.succeeded()).isEqualTo(1);
    assertThat(byId(normal.id()).active()).isTrue();

    // 空上级与合法上级都走同一批量校验；同批其他学校、他租户、不存在和非部门 ID 一律拒绝。
    var toRoot =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        UUID.randomUUID(),
                        school,
                        null,
                        List.of(
                            new DepartmentManagement.DepartmentMember(
                                normal.id(), restore.items().get(0).version())))));
    assertThat(toRoot.succeeded()).isEqualTo(1);
    assertThat(byId(normal.id()).parentId()).isNull();

    UUID campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'CAMPUS','批量校区')",
        campus,
        tenant,
        school);
    UUID missing = UUID.randomUUID();
    UUID foreignTenant = UUID.randomUUID();
    UUID foreignSchool = UUID.randomUUID();
    UUID foreignDepartment = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'批量他租户')", foreignTenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'SCHOOL','批量他租户学校')",
        foreignSchool,
        foreignTenant,
        foreignSchool);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','批量他租户部门')",
        foreignDepartment,
        foreignTenant,
        foreignSchool);
    long deniedBefore =
        failureWithResourceCount("ORGANIZATION_DEPARTMENT_BATCH_PARENT", "ACCESS_DENIED", null);
    UUID mixedRequest = UUID.randomUUID();
    var mixedMembers =
        List.of(
            new DepartmentManagement.DepartmentMember(normal.id(), toRoot.items().get(0).version()),
            new DepartmentManagement.DepartmentMember(campus, 0L),
            new DepartmentManagement.DepartmentMember(missing, 0L),
            new DepartmentManagement.DepartmentMember(foreignDepartment, 0L));
    var denied =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        mixedRequest, school, target.id(), mixedMembers)));
    assertThat(denied.succeeded()).isEqualTo(1);
    assertThat(denied.failed()).isEqualTo(3);
    for (var item : denied.items()) {
      if (item.departmentId().equals(normal.id())) continue;
      assertThat(item.ok()).isFalse();
      assertThat(item.code()).isEqualTo("ACCESS_DENIED");
      assertThat(item.version()).isNull();
      assertThat(item.active()).isNull();
      assertThat(item.blockers()).isEmpty();
    }
    assertThat(
            failureWithResourceCount("ORGANIZATION_DEPARTMENT_BATCH_PARENT", "ACCESS_DENIED", null))
        .isEqualTo(deniedBefore + 3);
    assertThat(
            failureWithResourceCount(
                "ORGANIZATION_DEPARTMENT_BATCH_PARENT", "ACCESS_DENIED", campus))
        .isZero();
    assertThat(
            failureWithResourceCount(
                "ORGANIZATION_DEPARTMENT_BATCH_PARENT", "ACCESS_DENIED", foreignDepartment))
        .isZero();

    // 混入他校/非法 ID 的请求重放仍逐项返回原结果；已成功项不再移动，非法项继续统一拒绝。
    var mixedReplay =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        mixedRequest, school, target.id(), mixedMembers)));
    assertThat(mixedReplay.succeeded()).isEqualTo(1);
    assertThat(mixedReplay.failed()).isEqualTo(3);
    var replayedNormal =
        mixedReplay.items().stream()
            .filter(item -> item.departmentId().equals(normal.id()))
            .findFirst()
            .orElseThrow();
    assertThat(replayedNormal.ok()).isTrue();
    assertThat(replayedNormal.version()).isEqualTo(5L);
    assertThat(byId(normal.id()).version()).isEqualTo(5L);
    assertThat(adminScalar("select parent_id from organization.unit where id=?", otherDepartment))
        .isEqualTo(otherParent);
    assertThat(adminScalar("select version from organization.unit where id=?", otherDepartment))
        .isEqualTo(4L);

    // 启停沿用同一最小混合批次：本校项成功，他校/不存在项逐项拒绝；同请求号重放不再改本校版本。
    UUID mixedStatusRequest = UUID.randomUUID();
    var mixedStatusMembers =
        List.of(
            new DepartmentManagement.DepartmentMember(normal.id(), 5L),
            new DepartmentManagement.DepartmentMember(otherDepartment, 4L),
            new DepartmentManagement.DepartmentMember(missing, 0L));
    var mixedStatus =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        mixedStatusRequest, school, false, mixedStatusMembers)));
    assertThat(mixedStatus.succeeded()).isEqualTo(1);
    assertThat(mixedStatus.failed()).isEqualTo(2);
    var mixedStatusNormal =
        mixedStatus.items().stream()
            .filter(item -> item.departmentId().equals(normal.id()))
            .findFirst()
            .orElseThrow();
    assertThat(mixedStatusNormal.ok()).isTrue();
    assertThat(mixedStatusNormal.version()).isEqualTo(6L);
    assertThat(mixedStatusNormal.active()).isFalse();
    for (var item : mixedStatus.items()) {
      if (item.departmentId().equals(normal.id())) continue;
      assertThat(item.ok()).isFalse();
      assertThat(item.code()).isEqualTo("ACCESS_DENIED");
      assertThat(item.version()).isNull();
      assertThat(item.active()).isNull();
      assertThat(item.blockers()).isEmpty();
    }
    assertThat(byId(normal.id()).active()).isFalse();
    assertThat(byId(normal.id()).version()).isEqualTo(6L);
    assertThat(adminScalar("select active from organization.unit where id=?", otherDepartment))
        .isEqualTo(true);
    assertThat(adminScalar("select version from organization.unit where id=?", otherDepartment))
        .isEqualTo(4L);

    var mixedStatusReplay =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        mixedStatusRequest, school, false, mixedStatusMembers)));
    assertThat(mixedStatusReplay.succeeded()).isEqualTo(1);
    assertThat(mixedStatusReplay.failed()).isEqualTo(2);
    var replayedStatusNormal =
        mixedStatusReplay.items().stream()
            .filter(item -> item.departmentId().equals(normal.id()))
            .findFirst()
            .orElseThrow();
    assertThat(replayedStatusNormal.ok()).isTrue();
    assertThat(replayedStatusNormal.version()).isEqualTo(6L);
    assertThat(replayedStatusNormal.active()).isFalse();
    assertThat(
            mixedStatusReplay.items().stream()
                .filter(item -> !item.departmentId().equals(normal.id()))
                .map(DepartmentManagement.DepartmentItem::code))
        .containsOnly("ACCESS_DENIED");
    assertThat(byId(normal.id()).version()).isEqualTo(6L);
    assertThat(adminScalar("select version from organization.unit where id=?", otherDepartment))
        .isEqualTo(4L);
  }

  @Test
  void batchReplayReturnsStoredSuccessAndContinuesOnlyUnfinishedItems() throws Exception {
    var d1 = createRoot("重放部门一", "D-REPLAY1");
    var d2 = createRoot("重放部门二", "D-REPLAY2");
    var child = createChild(d2.id(), "重放阻断下级", "D-REPLAY-CHILD");
    long blockedBefore =
        failureCount("ORGANIZATION_DEPARTMENT_BATCH_STATUS", "DEPARTMENT_HAS_BLOCKERS");
    UUID requestId = UUID.randomUUID();
    var first =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        requestId,
                        school,
                        false,
                        List.of(
                            new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                            new DepartmentManagement.DepartmentMember(d2.id(), 0L)))));
    assertThat(first.succeeded()).isEqualTo(1);
    assertThat(first.failed()).isEqualTo(1);
    var storedD1 =
        first.items().stream()
            .filter(item -> item.departmentId().equals(d1.id()))
            .findFirst()
            .orElseThrow();
    assertThat(storedD1.ok()).isTrue();
    assertThat(storedD1.version()).isEqualTo(1L);
    assertThat(storedD1.active()).isFalse();
    assertThat(failureCount("ORGANIZATION_DEPARTMENT_BATCH_STATUS", "DEPARTMENT_HAS_BLOCKERS"))
        .isEqualTo(blockedBefore + 1);
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_STATUS", d1.id())).isEqualTo(1);

    // 模拟成功后别人直接恢复 d1；同请求重放必须返回历史结果，不能再次停用。
    update("update organization.unit set active=true where id=?", d1.id());
    var replay =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        requestId,
                        school,
                        false,
                        List.of(
                            new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                            new DepartmentManagement.DepartmentMember(d2.id(), 0L)))));
    assertThat(replay.succeeded()).isEqualTo(1);
    var replayD1 =
        replay.items().stream()
            .filter(item -> item.departmentId().equals(d1.id()))
            .findFirst()
            .orElseThrow();
    assertThat(replayD1.ok()).isTrue();
    assertThat(replayD1.version()).isEqualTo(1L);
    assertThat(replayD1.active()).isFalse();
    assertThat(adminScalar("select active from organization.unit where id=?", d1.id()))
        .isEqualTo(true);
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_STATUS", d1.id())).isEqualTo(1);
    // 失败项会再次独立记录，但已成功项不会重复写业务审计。
    assertThat(failureCount("ORGANIZATION_DEPARTMENT_BATCH_STATUS", "DEPARTMENT_HAS_BLOCKERS"))
        .isEqualTo(blockedBefore + 2);

    // 处理掉阻断后重放，只续办未完成项；d1 仍保持最初结果。
    update("update organization.unit set active=false where id=?", child.id());
    var finished =
        asMaintainer(
            () ->
                departments.batchStatus(
                    new DepartmentManagement.BatchDepartmentStatus(
                        requestId,
                        school,
                        false,
                        List.of(
                            new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                            new DepartmentManagement.DepartmentMember(d2.id(), 0L)))));
    assertThat(finished.succeeded()).isEqualTo(2);
    assertThat(finished.failed()).isZero();
    assertThat(adminScalar("select active from organization.unit where id=?", d1.id()))
        .isEqualTo(true);
    assertThat(adminScalar("select active from organization.unit where id=?", d2.id()))
        .isEqualTo(false);
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_STATUS", d1.id())).isEqualTo(1);
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_STATUS", d2.id())).isEqualTo(1);

    // 同请求号换目标状态直接拒绝。
    assertThatThrownBy(
            () ->
                asMaintainer(
                    () ->
                        departments.batchStatus(
                            new DepartmentManagement.BatchDepartmentStatus(
                                requestId,
                                school,
                                true,
                                List.of(
                                    new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                                    new DepartmentManagement.DepartmentMember(d2.id(), 0L))))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    // 同请求号换部门成员（即使目标状态相同）也必须拒绝，不能借旧请求号改操作范围。
    assertThatThrownBy(
            () ->
                asMaintainer(
                    () ->
                        departments.batchStatus(
                            new DepartmentManagement.BatchDepartmentStatus(
                                requestId,
                                school,
                                false,
                                List.of(
                                    new DepartmentManagement.DepartmentMember(d2.id(), 0L),
                                    new DepartmentManagement.DepartmentMember(child.id(), 0L))))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    // 读取历史结果仍复权：撤权后不能用旧请求号继续读或续办。
    update(
        "delete from identity.account_permission where account_id=? and school_id=?"
            + " and action='ORGANIZATION_MAINTAIN'",
        maintainer,
        school);
    try {
      assertThatThrownBy(
              () ->
                  asMaintainer(
                      () ->
                          departments.batchStatus(
                              new DepartmentManagement.BatchDepartmentStatus(
                                  requestId,
                                  school,
                                  false,
                                  List.of(
                                      new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                                      new DepartmentManagement.DepartmentMember(d2.id(), 0L))))))
          .isInstanceOf(AccessDeniedException.class);
    } finally {
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,'ORGANIZATION_MAINTAIN','ALLOW')",
          maintainer,
          tenant,
          school);
    }
  }

  @Test
  void batchParentReplayReturnsStoredSuccessEvenAfterExternalChange() throws Exception {
    var p1 = createRoot("重放上级一", "D-P-REPLAY1");
    var p2 = createRoot("重放上级二", "D-P-REPLAY2");
    var d1 = createRoot("重放移动一", "D-M-REPLAY1");
    var d2 = createRoot("重放移动二", "D-M-REPLAY2");
    asMaintainer(
        () ->
            departments.update(
                d2.id(),
                new DepartmentManagement.UpdateDepartment(
                    0L, "重放移动二改名", null, null, null, null, null)));
    UUID requestId = UUID.randomUUID();
    var first =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        requestId,
                        school,
                        p2.id(),
                        List.of(
                            new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                            new DepartmentManagement.DepartmentMember(d2.id(), 0L)))));
    assertThat(first.succeeded()).isEqualTo(1);
    assertThat(first.failed()).isEqualTo(1);
    assertThat(byId(d1.id()).parentId()).isEqualTo(p2.id());
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_PARENT", d1.id())).isEqualTo(1);

    // 成功后别人把 d1 移回学校直属；同请求重放仍返回首次成功结果，不再移动。
    update("update organization.unit set parent_id=null,parent_kind=null where id=?", d1.id());
    var replay =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        requestId,
                        school,
                        p2.id(),
                        List.of(
                            new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                            new DepartmentManagement.DepartmentMember(d2.id(), 0L)))));
    assertThat(replay.succeeded()).isEqualTo(1);
    var replayD1 =
        replay.items().stream()
            .filter(item -> item.departmentId().equals(d1.id()))
            .findFirst()
            .orElseThrow();
    assertThat(replayD1.ok()).isTrue();
    assertThat(replayD1.parentId()).isEqualTo(p2.id());
    assertThat(replayD1.version()).isEqualTo(1L);
    assertThat(byId(d1.id()).parentId()).isNull();
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_PARENT", d1.id())).isEqualTo(1);

    assertThatThrownBy(
            () ->
                asMaintainer(
                    () ->
                        departments.batchParent(
                            new DepartmentManagement.BatchDepartmentParent(
                                requestId,
                                school,
                                p1.id(),
                                List.of(
                                    new DepartmentManagement.DepartmentMember(d1.id(), 0L),
                                    new DepartmentManagement.DepartmentMember(d2.id(), 0L))))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    // 失败项在明确处理后可换新请求续办，并使用最新版本。
    var retry =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        UUID.randomUUID(),
                        school,
                        p2.id(),
                        List.of(new DepartmentManagement.DepartmentMember(d2.id(), 1L)))));
    assertThat(retry.succeeded()).isEqualTo(1);
    assertThat(byId(d2.id()).parentId()).isEqualTo(p2.id());
  }

  @Test
  void moveRejectsAttachingToExistingCycleAndKeepsHistoricAnomaly() throws Exception {
    var a = createRoot("历史环A", "D-CYCLE-A");
    var b = createRoot("历史环B", "D-CYCLE-B");
    var d = createRoot("待挂接部门", "D-CYCLE-D");
    var e = createChild(a.id(), "历史环下节点", "D-CYCLE-E");
    // 直接构造历史异常环：A↔B 互指。当前约束只拒绝自指，不自动修复历史环。
    update(
        "update organization.unit set parent_id=?,parent_kind='DEPARTMENT' where id=?",
        b.id(),
        a.id());
    update(
        "update organization.unit set parent_id=?,parent_kind='DEPARTMENT' where id=?",
        a.id(),
        b.id());
    assertThat(adminScalar("select parent_id from organization.unit where id=?", a.id()))
        .isEqualTo(b.id());
    assertThat(adminScalar("select parent_id from organization.unit where id=?", b.id()))
        .isEqualTo(a.id());

    // 父级链已存在环但不包含待移动节点：新挂接也必须拒绝，不能扩大异常。
    assertThat(moveCode(d.id(), d.version(), a.id())).isEqualTo("PARENT_CYCLE");
    assertThat(byId(d.id()).parentId()).isNull();
    assertThat(adminScalar("select parent_id from organization.unit where id=?", a.id()))
        .isEqualTo(b.id());
    assertThat(adminScalar("select parent_id from organization.unit where id=?", b.id()))
        .isEqualTo(a.id());

    // 新建和有父级的恢复复用同一“上级链成环”检查，不能给历史活跃环继续增加后代。
    assertThatThrownBy(() -> createChild(a.id(), "环下新建", "D-CYCLE-NEW"))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("PARENT_CYCLE");
    assertThat(statusCode(e.id(), e.version(), false)).isEqualTo("OK");
    assertThat(statusCode(e.id(), e.version() + 1, true)).isEqualTo("PARENT_CYCLE");
    assertThat(byId(e.id()).active()).isFalse();

    // 原地修改历史档案仍是正常纠错路径，不被环检查阻断。
    var edited =
        asMaintainer(
            () ->
                departments.update(
                    a.id(),
                    new DepartmentManagement.UpdateDepartment(
                        a.version(), null, null, "环内改备注", null, null, null)));
    assertThat(edited.remark()).isEqualTo("环内改备注");

    // 迁出异常节点可以解除环；之后新建和原停用节点恢复都不再被历史环阻断。
    assertThat(moveCode(a.id(), edited.version(), null)).isEqualTo("OK");
    assertThat(adminScalar("select parent_id from organization.unit where id=?", a.id())).isNull();
    assertThat(adminScalar("select parent_id from organization.unit where id=?", b.id()))
        .isEqualTo(a.id());
    var afterCorrection = createChild(b.id(), "环解除后新建", "D-CYCLE-AFTER");
    assertThat(afterCorrection.parentId()).isEqualTo(b.id());
    assertThat(statusCode(e.id(), e.version() + 1, true)).isEqualTo("OK");
    assertThat(byId(e.id()).active()).isTrue();
  }

  @Test
  void longRemarkProfileAuditKeepsNameColumnsFullJsonAndBatchRequestId() throws Exception {
    String longRemark = "部门资料长备注：" + "教务处课程与教师安排需要逐项核对，保留完整说明用于后续审计。".repeat(12);
    assertThat(longRemark.length()).isBetween(101, 500);

    var department =
        asMaintainer(
            () ->
                departments.create(
                    new DepartmentManagement.CreateDepartment(
                        UUID.randomUUID(),
                        school,
                        null,
                        "D-LONG-REMARK",
                        "长备注部门",
                        longRemark,
                        null,
                        null)));
    assertThat(department.remark()).isEqualTo(longRemark);

    var json = JsonMapper.builder().build();
    var created = latestAudit("ORGANIZATION_DEPARTMENT_CREATE", department.id());
    assertThat(created.oldName()).isNull();
    assertThat(created.newName()).isEqualTo("长备注部门");
    assertThat(created.detailBefore()).isNull();
    var createdDetail = json.readTree(created.detailAfter());
    assertThat(createdDetail.get("name").asText()).isEqualTo("长备注部门");
    assertThat(createdDetail.get("remark").asText()).isEqualTo(longRemark);
    assertThat(createdDetail.get("version").asLong()).isZero();
    assertThat(createdDetail.has("legacyCode")).isFalse();

    // 修改资料前后名称未变，名称列仍只放部门名称；长备注完整进入 detail text。
    String updatedRemark = longRemark + "-补充";
    var updated =
        asMaintainer(
            () ->
                departments.update(
                    department.id(),
                    new DepartmentManagement.UpdateDepartment(
                        department.version(), null, null, updatedRemark, null, null, null)));
    var changed = latestAudit("ORGANIZATION_DEPARTMENT_UPDATE", department.id());
    assertThat(changed.oldName()).isEqualTo("长备注部门");
    assertThat(changed.newName()).isEqualTo("长备注部门");
    var changedBefore = json.readTree(changed.detailBefore());
    assertThat(changedBefore.get("remark").asText()).isEqualTo(longRemark);
    var changedDetail = json.readTree(changed.detailAfter());
    assertThat(changedDetail.get("remark").asText()).isEqualTo(updatedRemark);
    assertThat(changedDetail.get("version").asLong()).isEqualTo(updated.version());
    assertThat(changedDetail.has("legacyParentCode")).isFalse();

    // 一次批量移动只写一条成功审计，requestId 归属 detail_after，并保留实际 parentId 快照。
    var parent =
        asMaintainer(
            () ->
                departments.create(
                    new DepartmentManagement.CreateDepartment(
                        UUID.randomUUID(),
                        school,
                        null,
                        "D-LONG-PARENT",
                        "长备注上级",
                        null,
                        null,
                        null)));
    UUID requestId = UUID.randomUUID();
    var batch =
        asMaintainer(
            () ->
                departments.batchParent(
                    new DepartmentManagement.BatchDepartmentParent(
                        requestId,
                        school,
                        parent.id(),
                        List.of(
                            new DepartmentManagement.DepartmentMember(
                                department.id(), updated.version())))));
    assertThat(batch.succeeded()).isEqualTo(1);
    assertThat(auditCount("ORGANIZATION_DEPARTMENT_PARENT", department.id())).isEqualTo(1);
    var moved = latestAudit("ORGANIZATION_DEPARTMENT_PARENT", department.id());
    assertThat(moved.oldName()).isEqualTo("长备注部门");
    assertThat(moved.newName()).isEqualTo("长备注部门");
    var movedDetail = json.readTree(moved.detailAfter());
    assertThat(movedDetail.get("parentId").asText()).isEqualTo(parent.id().toString());
    assertThat(movedDetail.get("requestId").asText()).isEqualTo(requestId.toString());
  }

  @Test
  void employeeAssignmentUsesSameInstitutionLockAndKeepsHistoricInactiveDepartment()
      throws Exception {
    var active = createRoot("员工在职部门", "D-EMP-ACTIVE");
    var closing = createRoot("员工停用部门", "D-EMP-CLOSING");
    assertThat(
            asMaintainer(
                    () ->
                        departments.changeStatus(
                            closing.id(),
                            new DepartmentManagement.UpdateDepartmentStatus(
                                closing.version(), false)))
                .active())
        .isFalse();

    // 新员工不能直接挂到停用部门。
    assertThatThrownBy(() -> createEmployee("新员工", closing.id()))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("DEPARTMENT_INACTIVE");
    var employee = createEmployee("在职员工", active.id());
    assertThat(employee.departmentId()).isEqualTo(active.id());

    // 先停用员工，再停用部门；保留原停用部门归属可以读取并原样保存。
    employee = updateEmployee(employee, active.id(), false);
    var activeOff =
        asMaintainer(
            () ->
                departments.changeStatus(
                    active.id(),
                    new DepartmentManagement.UpdateDepartmentStatus(active.version(), false)));
    assertThat(activeOff.active()).isFalse();
    var retained = updateEmployee(employee, active.id(), false);
    assertThat(retained.departmentId()).isEqualTo(active.id());
    // 恢复在职不能继续挂在停用部门。
    assertThatThrownBy(() -> updateEmployee(retained, active.id(), true))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("DEPARTMENT_INACTIVE");
    // 迁出到无部门后可以恢复在职。
    var movedOut = updateEmployee(retained, null, false);
    assertThat(updateEmployee(movedOut, null, true).active()).isTrue();

    // 先在新部门任职、后停用员工和部门：历史归属保留；新设到另一停用部门仍拒绝。
    var closingNowActive = createRoot("后续停用部门", "D-EMP-CLOSING2");
    var historic = createEmployee("历史归属员工", closingNowActive.id());
    historic = updateEmployee(historic, closingNowActive.id(), false);
    asMaintainer(
        () ->
            departments.changeStatus(
                closingNowActive.id(),
                new DepartmentManagement.UpdateDepartmentStatus(
                    closingNowActive.version(), false)));
    var historicRetained = updateEmployee(historic, closingNowActive.id(), false);
    assertThat(historicRetained.departmentId()).isEqualTo(closingNowActive.id());
    assertThatThrownBy(() -> updateEmployee(historicRetained, closingNowActive.id(), true))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("DEPARTMENT_INACTIVE");
    assertThat(updateEmployee(historicRetained, null, false).departmentId()).isNull();
  }

  @Test
  void migrationEnforcesParentKindAndRuntimeColumnPrivileges() throws Exception {
    var root = createRoot("约束部门父级", "D-CONSTRAINT-ROOT");
    var child = createChild(root.id(), "约束部门子级", "D-CONSTRAINT-CHILD");
    // parent_id 非空但 parent_kind 为空：复合 CHECK 曾可能得到 UNKNOWN，复合 FK 也会跳过。
    assertThatThrownBy(
            () -> update("update organization.unit set parent_kind=null where id=?", child.id()))
        .isInstanceOf(java.sql.SQLException.class);
    assertThatThrownBy(
            () ->
                update(
                    "insert into organization.unit"
                        + "(id,tenant_id,school_id,kind,name,parent_id,parent_kind)"
                        + " values (?,?,?,'DEPARTMENT','缺类型父级',?,null)",
                    UUID.randomUUID(),
                    tenant,
                    school,
                    root.id()))
        .isInstanceOf(java.sql.SQLException.class);
    // 跨校父级即使带上 DEPARTMENT 类型，也会被联合外键拒绝。
    var otherParent = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'DEPARTMENT','约束他校父级')",
        otherParent,
        tenant,
        otherSchool);
    assertThatThrownBy(
            () ->
                update(
                    "insert into organization.unit"
                        + "(id,tenant_id,school_id,kind,name,parent_id,parent_kind)"
                        + " values (?,?,?,'DEPARTMENT','跨校父级',?,'DEPARTMENT')",
                    UUID.randomUUID(),
                    tenant,
                    school,
                    otherParent))
        .isInstanceOf(java.sql.SQLException.class);

    // 运行角色必须能更新父级列、能写批量请求与成功项；迁移和测试数据走管理连接，不据此扩权。
    for (var column : List.of("parent_id", "parent_kind", "remark", "leader_employee_id"))
      assertThat(
              adminScalar(
                  "select has_column_privilege('ts_app','organization.unit',?::text,'UPDATE')",
                  column))
          .isEqualTo(true);
    for (var table :
        List.of("organization.department_batch_request", "organization.department_batch_item"))
      for (var privilege : List.of("SELECT", "INSERT"))
        assertThat(
                adminScalar(
                    "select has_table_privilege('ts_app',?::text,?::text)", table, privilege))
            .isEqualTo(true);
  }

  @Test
  void blockedDepartmentStatusReturnsProblemDetailTypeTraceAndBlockers() throws Exception {
    var root = createRoot("HTTP阻断部门", "D-HTTP-BLOCK");
    createChild(root.id(), "HTTP阻断下级", "D-HTTP-CHILD");
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    String token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    assertThat(
            post(
                    client,
                    "/api/session/login",
                    "username=" + maintainerLogin + "&password=" + PASSWORD,
                    token)
                .statusCode())
        .isEqualTo(204);
    token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var response =
        post(
            client,
            "/api/organization/departments/" + root.id() + "/status",
            "{\"expectedVersion\":" + root.version() + ",\"active\":false}",
            token);
    assertThat(response.statusCode()).isEqualTo(409);
    var body = json.readTree(response.body());
    assertThat(body.path("type").asText())
        .isEqualTo("urn:teraschool:error:department_has_blockers");
    assertThat(body.path("code").asText()).isEqualTo("DEPARTMENT_HAS_BLOCKERS");
    assertThat(body.path("traceId").asText()).isNotBlank();
    assertThat(body.path("blockers").isArray()).isTrue();
    assertThat(body.path("blockers").size()).isGreaterThan(0);
  }

  @Test
  void readerAndCrossSchoolWritesAreDenied() throws Exception {
    assertThatThrownBy(
            () ->
                asActor(
                    reader,
                    () ->
                        departments.create(
                            new DepartmentManagement.CreateDepartment(
                                UUID.randomUUID(),
                                school,
                                null,
                                "D-READER",
                                "读者不能建",
                                null,
                                null,
                                null))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asMaintainer(() -> queries.departments(otherSchool, "", null, false, null, 0, 50)))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(
            asActor(reader, () -> queries.departments(school, "", null, false, null, 0, 50))
                .items())
        .isEmpty();
    assertThatThrownBy(
            () ->
                asMaintainer(
                    () ->
                        departments.create(
                            new DepartmentManagement.CreateDepartment(
                                UUID.randomUUID(),
                                otherSchool,
                                null,
                                "D-CROSS",
                                "跨校部门",
                                null,
                                null,
                                null))))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(failureCount("ORGANIZATION_DEPARTMENT_CREATE", "ACCESS_DENIED"))
        .isGreaterThanOrEqualTo(2);
  }

  HttpResponse<String> get(HttpClient c, String path) throws Exception {
    return c.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> post(HttpClient c, String path, String body, String token) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header(
                "Content-Type",
                path.endsWith("login") ? "application/x-www-form-urlencoded" : "application/json");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return c.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void actualHttpExposesDepartmentContractAndRequiresCsrf() throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    String token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    assertThat(
            post(
                    client,
                    "/api/session/login",
                    "username=" + maintainerLogin + "&password=" + PASSWORD,
                    token)
                .statusCode())
        .isEqualTo(204);
    var openApi = get(client, "/v3/api-docs");
    assertThat(openApi.statusCode()).isEqualTo(200);
    var schema = json.readTree(openApi.body()).path("components").path("schemas");
    for (var field : List.of("parentId", "leaderName", "legacyCode", "legacyParentCode"))
      assertThat(schema.path("DepartmentView").path("properties").has(field)).isTrue();
    assertThat(json.readTree(openApi.body()).path("paths").has("/api/organization/departments"))
        .isTrue();

    token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body =
        json.writeValueAsString(
            java.util.Map.of(
                "requestId", UUID.randomUUID().toString(),
                "schoolId", school.toString(),
                "name", "HTTP部门"));
    assertThat(post(client, "/api/organization/departments", body, null).statusCode())
        .isEqualTo(403);
    var created = post(client, "/api/organization/departments", body, token);
    assertThat(created.statusCode()).isEqualTo(201);
    String id = json.readTree(created.body()).get("id").asText();
    assertThat(get(client, "/api/organization/departments?schoolId=" + school).statusCode())
        .isEqualTo(200);
    assertThat(
            post(
                    client,
                    "/api/organization/departments/" + id + "/parent",
                    "{\"parentId\":null}",
                    token)
                .statusCode())
        .isEqualTo(400);
  }
}
