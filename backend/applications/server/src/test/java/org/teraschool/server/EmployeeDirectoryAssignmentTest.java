package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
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
import org.teraschool.organization.api.EmployeeAssignments.*;
import org.teraschool.organization.api.ResourceManagement.*;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/**
 * A07-01 员工目录组合检索与所选员工批量归属、A09-01 跨校共享员工的真实 PostgreSQL 集成。
 *
 * <p>覆盖员工目录授权与过滤、批量归属、共享关系及权限隔离、撤销交接门禁、并发撤销与业务关联，以及新表的 RLS/运行角色最小权限。测试不依赖其他用例的执行顺序。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EmployeeDirectoryAssignmentTest {
  static final String PASSWORD = "employee-directory-" + UUID.randomUUID();

  @LocalServerPort int port;

  @Autowired ResourceManagement resources;
  @Autowired EmployeeAssignments assignments;
  @Autowired EmployeeSharing sharing;
  @Autowired OrganizationQueries organizationQueries;
  @Autowired TenantTransactions tenantTransactions;

  UUID tenant;
  UUID school;
  UUID otherSchool;
  UUID foreignSchool;
  UUID campusA;
  UUID campusA2;
  UUID departmentA;
  UUID inactiveDepartment;
  UUID campusOther;
  UUID departmentOther;
  UUID reader;
  UUID maintainer;
  UUID otherMaintainer;
  String maintainerLogin;
  String readerLogin;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    var foreignTenant = UUID.randomUUID();
    school = UUID.randomUUID();
    otherSchool = UUID.randomUUID();
    foreignSchool = UUID.randomUUID();
    campusA = UUID.randomUUID();
    campusA2 = UUID.randomUUID();
    departmentA = UUID.randomUUID();
    inactiveDepartment = UUID.randomUUID();
    campusOther = UUID.randomUUID();
    departmentOther = UUID.randomUUID();
    reader = UUID.randomUUID();
    maintainer = UUID.randomUUID();
    otherMaintainer = UUID.randomUUID();
    maintainerLogin = "employee-maintainer-" + maintainer;
    readerLogin = "employee-reader-" + reader;

    update(
        "insert into identity.tenant(id,name) values (?,'员工目录测试机构'),(?,'外机构')",
        tenant,
        foreignTenant);
    for (var id : List.of(school, otherSchool))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','员工目录学校')",
          id,
          tenant,
          id);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','外语学校')",
        foreignSchool,
        foreignTenant,
        foreignSchool);
    for (var row :
        List.of(
            new Object[] {campusA, school, "CAMPUS", "东校区", true},
            new Object[] {campusA2, school, "CAMPUS", "西校区", true},
            new Object[] {departmentA, school, "DEPARTMENT", "教学部", true},
            new Object[] {inactiveDepartment, school, "DEPARTMENT", "停用教学部", false},
            new Object[] {campusOther, otherSchool, "CAMPUS", "他校校区", true},
            new Object[] {departmentOther, otherSchool, "DEPARTMENT", "他校部门", true}))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name,active) values (?,?,?,?,?,?)",
          row[0],
          tenant,
          school.equals(row[1]) ? school : otherSchool,
          row[2],
          row[3],
          row[4]);
    // 上面的 row[1] 只用于区分学校；学校 id 必须与 kind 对应的 school_id 一致。
    update("update organization.unit set school_id=? where id=?", otherSchool, campusOther);
    update("update organization.unit set school_id=? where id=?", otherSchool, departmentOther);

    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (var pair :
        List.of(
            new Object[] {maintainer, maintainerLogin},
            new Object[] {reader, readerLogin},
            new Object[] {otherMaintainer, "employee-other-" + otherMaintainer}))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair[0],
          tenant,
          pair[1],
          encoder.encode(PASSWORD));
    for (var account : List.of(maintainer, reader, otherMaintainer))
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,'EMPLOYEE_READ','ALLOW')",
          account,
          tenant,
          school);
    // 只读账号还能读取另一所同租户学校，用来验证筛选仍按可读学校收窄而不是全表。
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'EMPLOYEE_READ','ALLOW')",
        reader,
        tenant,
        otherSchool);
    for (var account : List.of(maintainer, otherMaintainer))
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,'EMPLOYEE_MAINTAIN','ALLOW')",
          account,
          tenant,
          school);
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
      // 直接应用层调用没有 TraceFilter，按测试约定显式建立 APPLICATION 追踪。
      try (var scope = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
        return work.get();
      }
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  UUID employee(
      UUID employeeSchool,
      String name,
      String code,
      String jobNumber,
      String type,
      UUID campus,
      UUID department,
      boolean active)
      throws Exception {
    UUID id = UUID.randomUUID();
    update(
        "insert into organization.employee"
            + "(id,tenant_id,school_id,name,campus_id,department_id,active,code,job_number,employee_type)"
            + " values (?,?,?,?,?,?,?,?,?,?)",
        id,
        tenant,
        employeeSchool,
        name,
        campus,
        department,
        active,
        code,
        jobNumber,
        type);
    return id;
  }

  EmployeeFilter filter(
      String search, UUID schoolId, UUID campusId, UUID departmentId, String type, Boolean active) {
    return filter(search, schoolId, campusId, departmentId, type, active, null);
  }

  EmployeeFilter filter(
      String search,
      UUID schoolId,
      UUID campusId,
      UUID departmentId,
      String type,
      Boolean active,
      Boolean accountLinked) {
    return new EmployeeFilter(
        search, schoolId, campusId, departmentId, type, active, accountLinked);
  }

  EmployeeAssignmentRequest request(
      UUID requestId,
      UUID schoolId,
      List<EmployeeAssignmentMember> employees,
      boolean campusSelected,
      UUID campusId,
      boolean departmentSelected,
      UUID departmentId) {
    return new EmployeeAssignmentRequest(
        requestId,
        schoolId,
        employees,
        campusSelected,
        campusId,
        departmentSelected,
        departmentId,
        (long) employees.size());
  }

  EmployeeAssignmentMember member(UUID id, long version) {
    return new EmployeeAssignmentMember(id, version);
  }

  Object adminScalar(String sql, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        assertThat(r.next()).isTrue();
        return r.getObject(1);
      }
    }
  }

  long auditCount(UUID employee, String action) throws Exception {
    return ((Number)
            adminScalar(
                "select count(*) from audit.resource_event where resource_id=? and action=?",
                employee,
                action))
        .longValue();
  }

  @Test
  void employeeListCombinesFiltersWithinReadableSchoolsBeforePaging() throws Exception {
    var zhang = employee(school, "张三", "E-001", "J-001", "OFFICIAL", campusA, departmentA, true);
    var li = employee(school, "李四", "E-002", "J-002", "TRIAL", campusA2, departmentA, true);
    var wang = employee(school, "王五", "X-003", "J-003", "TEMP", null, null, false);
    var percent = employee(school, "百分%员工", "P-004", "J-004", "OFFICIAL", null, null, true);
    UUID linkedAccount = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        linkedAccount,
        tenant,
        "employee-list-account-" + linkedAccount,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    update("update organization.employee set account_id=? where id=?", linkedAccount, zhang);
    var batch = new ArrayList<UUID>();
    for (int i = 0; i < 25; i++)
      batch.add(
          employee(
              school,
              String.format("筛选员工%02d", i),
              String.format("F%02d", i),
              String.format("G%02d", i),
              "OFFICIAL",
              campusA,
              departmentA,
              true));
    var other = employee(otherSchool, "外校员工", "O-001", "OJ-001", "OFFICIAL", null, null, true);

    asActor(
        reader,
        () -> {
          try {
            var byName =
                resources.listEmployees(filter("张三", school, null, null, null, null), 0, 20);
            assertThat(byName.total()).isEqualTo(1);
            assertThat(byName.items()).extracting(ResourceView::id).containsExactly(zhang);
            assertThat(
                    resources
                        .listEmployees(filter("E-00", school, null, null, null, null), 0, 20)
                        .total())
                .isEqualTo(2);
            assertThat(
                    resources
                        .listEmployees(filter("J-001", school, null, null, null, null), 0, 20)
                        .total())
                .isEqualTo(1);
            // 用户输入的 % 是字面量，不能当成通配符把全部员工查出来。
            var literal =
                resources.listEmployees(filter("%", school, null, null, null, null), 0, 20);
            assertThat(literal.total()).isEqualTo(1);
            assertThat(literal.items()).extracting(ResourceView::id).containsExactly(percent);

            var unlinked =
                resources.listEmployees(filter(null, school, null, null, null, null, false), 0, 50);
            assertThat(unlinked.total()).isEqualTo(28);
            assertThat(unlinked.items()).extracting(ResourceView::id).doesNotContain(zhang);
            var linked =
                resources.listEmployees(filter(null, school, null, null, null, null, true), 0, 20);
            assertThat(linked.total()).isEqualTo(1);
            assertThat(linked.items()).extracting(ResourceView::id).containsExactly(zhang);

            var combined =
                resources.listEmployees(
                    filter("筛选员工", school, campusA, departmentA, "OFFICIAL", true), 0, 10);
            assertThat(combined.total()).isEqualTo(25);
            assertThat(combined.items()).hasSize(10);
            var secondPage =
                resources.listEmployees(
                    filter("筛选员工", school, campusA, departmentA, "OFFICIAL", true), 2, 10);
            assertThat(secondPage.total()).isEqualTo(25);
            assertThat(secondPage.items()).hasSize(5);
            assertThat(
                    secondPage.items().stream()
                        .map(ResourceView::id)
                        .noneMatch(
                            combined.items().stream().map(ResourceView::id).toList()::contains))
                .isTrue();
            // 同一排序下两页不重不漏，合计等于总数。
            var allIds = new HashSet<>(combined.items().stream().map(ResourceView::id).toList());
            allIds.addAll(secondPage.items().stream().map(ResourceView::id).toList());
            assertThat(allIds).hasSize(15);
            assertThat(batch).containsAll(allIds);

            // 不指定学校时仍只跨可读学校，不能读到未授权学校。
            assertThat(
                    resources
                        .listEmployees(filter(null, null, null, null, null, null), 0, 100)
                        .total())
                .isEqualTo(30);
            assertThat(
                    resources
                        .listEmployees(filter(null, otherSchool, null, null, null, null), 0, 20)
                        .total())
                .isEqualTo(1);
            assertThatThrownBy(
                    () ->
                        resources.listEmployees(
                            filter(null, foreignSchool, null, null, null, null), 0, 20))
                .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(
                    () ->
                        resources.listEmployees(
                            filter(null, school, campusOther, null, null, null), 0, 20))
                .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(
                    () ->
                        resources.listEmployees(
                            filter(null, school, null, departmentOther, null, null), 0, 20))
                .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(
                    () ->
                        resources.listEmployees(
                            filter(null, school, null, null, "UNKNOWN", null), 0, 20))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(
                    () ->
                        resources.listEmployees(
                            filter(null, school, null, null, null, null), 0, 101))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(li).isNotNull();
            assertThat(wang).isNotNull();
            assertThat(other).isNotNull();
          } catch (Exception failure) {
            throw new RuntimeException(failure);
          }
          return null;
        });
  }

  @Test
  void employeeReadOnlyCanUseOptionsWithinReadableSchools() throws Exception {
    for (int i = 0; i < 25; i++)
      employee(school, "选项员工" + i, null, null, "OFFICIAL", null, null, true);
    employee(school, "停用选项员工", null, null, "OFFICIAL", null, null, false);
    employee(otherSchool, "他校选项员工", null, null, "OFFICIAL", null, null, true);

    asActor(
        reader,
        () -> {
          var schools = resources.options(Kind.EMPLOYEE, "SCHOOL", null, "");
          assertThat(schools)
              .extracting(ResourceOption::id)
              .contains(school, otherSchool)
              .doesNotContain(foreignSchool);
          assertThat(resources.options(Kind.EMPLOYEE, "CAMPUS", school, ""))
              .extracting(ResourceOption::id)
              .contains(campusA, campusA2)
              .doesNotContain(campusOther);
          assertThat(resources.options(Kind.EMPLOYEE, "DEPARTMENT", school, ""))
              .extracting(ResourceOption::id)
              .contains(departmentA, inactiveDepartment)
              .doesNotContain(departmentOther);
          // 候选员工只查本校、只列启用，且遵守 20 条上限，不默认全表加载。
          var employees = resources.options(Kind.EMPLOYEE, "EMPLOYEE", school, "");
          assertThat(employees).hasSize(20);
          assertThat(employees).allMatch(option -> option.name().startsWith("选项员工"));
          assertThat(resources.options(Kind.EMPLOYEE, "EMPLOYEE", otherSchool, ""))
              .extracting(ResourceOption::name)
              .containsExactly("他校选项员工");
          assertThatThrownBy(() -> resources.options(Kind.EMPLOYEE, "CAMPUS", foreignSchool, ""))
              .isInstanceOf(AccessDeniedException.class);
          assertThatCode(() -> resources.options(Kind.EMPLOYEE, "DEPARTMENT", otherSchool, ""))
              .doesNotThrowAnyException();
          return null;
        });
  }

  @Test
  void batchAssignmentOnlyChangesSelectedFieldsAndRejectsCrossSchoolTargets() throws Exception {
    var first = employee(school, "批量甲", "B-001", null, "OFFICIAL", campusA, departmentA, true);
    var second = employee(school, "批量乙", "B-002", null, "OFFICIAL", null, null, true);
    var cross = employee(otherSchool, "外校批量", "B-003", null, "OFFICIAL", null, null, true);

    var firstRequest =
        request(
            UUID.randomUUID(),
            school,
            List.of(member(first, 0), member(second, 0)),
            true,
            campusA2,
            true,
            departmentA);
    var firstResult = asActor(maintainer, () -> assignments.assign(firstRequest));
    assertThat(firstResult.succeeded()).isEqualTo(2);
    assertThat(firstResult.failed()).isZero();
    assertThat(adminScalar("select campus_id from organization.employee where id=?", first))
        .isEqualTo(campusA2);
    assertThat(adminScalar("select department_id from organization.employee where id=?", first))
        .isEqualTo(departmentA);
    assertThat(adminScalar("select version from organization.employee where id=?", first))
        .isEqualTo(1L);
    assertThat(auditCount(first, "BATCH_ASSIGN")).isEqualTo(1);
    assertThat(auditCount(second, "BATCH_ASSIGN")).isEqualTo(1);

    // 只勾选部门并清空；校区保持上次结果。
    var clearDepartment =
        request(
            UUID.randomUUID(),
            school,
            List.of(member(first, 1), member(second, 1)),
            false,
            null,
            true,
            null);
    assertThat(asActor(maintainer, () -> assignments.assign(clearDepartment)).succeeded())
        .isEqualTo(2);
    assertThat(adminScalar("select campus_id from organization.employee where id=?", first))
        .isEqualTo(campusA2);
    assertThat(adminScalar("select department_id from organization.employee where id=?", first))
        .isNull();
    assertThat(adminScalar("select department_id from organization.employee where id=?", second))
        .isNull();

    // 未勾选任何字段、跨校目标、跨校员工和超过 100 名都在写请求前拒绝。
    assertThatThrownBy(
            () ->
                asActor(
                    maintainer,
                    () ->
                        assignments.assign(
                            request(
                                UUID.randomUUID(),
                                school,
                                List.of(member(first, 2)),
                                false,
                                null,
                                false,
                                null))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    maintainer,
                    () ->
                        assignments.assign(
                            request(
                                UUID.randomUUID(),
                                school,
                                List.of(member(first, 2)),
                                true,
                                campusOther,
                                false,
                                null))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    maintainer,
                    () ->
                        assignments.assign(
                            request(
                                UUID.randomUUID(),
                                school,
                                List.of(member(first, 2)),
                                false,
                                null,
                                true,
                                departmentOther))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    maintainer,
                    () ->
                        assignments.assign(
                            request(
                                UUID.randomUUID(),
                                school,
                                List.of(member(cross, 0)),
                                true,
                                campusA,
                                false,
                                null))))
        .isInstanceOf(AccessDeniedException.class);
    var tooMany = new ArrayList<EmployeeAssignmentMember>();
    for (int i = 0; i < 101; i++) tooMany.add(member(UUID.randomUUID(), 0));
    assertThatThrownBy(
            () ->
                asActor(
                    maintainer,
                    () ->
                        assignments.assign(
                            new EmployeeAssignmentRequest(
                                UUID.randomUUID(),
                                school,
                                tooMany,
                                false,
                                null,
                                true,
                                null,
                                101L))))
        .isInstanceOf(IllegalArgumentException.class);

    // 改设到停用部门按逐项失败返回，不把员工写成新归属。
    var inactive =
        asActor(
            maintainer,
            () ->
                assignments.assign(
                    request(
                        UUID.randomUUID(),
                        school,
                        List.of(member(first, 2)),
                        false,
                        null,
                        true,
                        inactiveDepartment)));
    assertThat(inactive.succeeded()).isZero();
    assertThat(inactive.failed()).isEqualTo(1);
    assertThat(inactive.items().get(0).code()).isEqualTo("DEPARTMENT_INACTIVE");
    assertThat(adminScalar("select department_id from organization.employee where id=?", first))
        .isNull();

    // 历史归属已是停用部门时，原样保留不算“新设”，允许成功；这是 A06 的边界。
    update(
        "update organization.employee set department_id=? where id=?", inactiveDepartment, first);
    var retained =
        asActor(
            maintainer,
            () ->
                assignments.assign(
                    request(
                        UUID.randomUUID(),
                        school,
                        List.of(member(first, 2)),
                        false,
                        null,
                        true,
                        inactiveDepartment)));
    assertThat(retained.succeeded()).isEqualTo(1);
    assertThat(adminScalar("select department_id from organization.employee where id=?", first))
        .isEqualTo(inactiveDepartment);
  }

  @Test
  void batchReplayKeepsSuccessesAndOnlyContinuesUnfinishedItems() throws Exception {
    var first = employee(school, "重放甲", "R-001", null, "OFFICIAL", campusA, null, true);
    var second = employee(school, "重放乙", "R-002", null, "OFFICIAL", campusA, null, true);
    // 让第二项在本次请求的确认版本之外，制造逐项版本冲突。
    update("update organization.employee set version=5 where id=?", second);
    UUID requestId = UUID.randomUUID();
    var frozen =
        request(
            requestId,
            school,
            List.of(member(first, 0), member(second, 0)),
            true,
            campusA2,
            false,
            null);
    var firstRun = asActor(maintainer, () -> assignments.assign(frozen));
    assertThat(firstRun.succeeded()).isEqualTo(1);
    assertThat(firstRun.failed()).isEqualTo(1);
    assertThat(
            firstRun.items().stream()
                .filter(item -> item.employeeId().equals(second))
                .findFirst()
                .orElseThrow()
                .code())
        .isEqualTo("VERSION_CONFLICT");
    assertThat(adminScalar("select campus_id from organization.employee where id=?", first))
        .isEqualTo(campusA2);
    assertThat(adminScalar("select campus_id from organization.employee where id=?", second))
        .isEqualTo(campusA);
    assertThat(auditCount(first, "BATCH_ASSIGN")).isEqualTo(1);

    // 模拟成功项在请求之外被改动；原样重放必须返回历史成功结果，不再次写入。
    update("update organization.employee set campus_id=? where id=?", campusA, first);
    var replay = asActor(maintainer, () -> assignments.assign(frozen));
    assertThat(replay.succeeded()).isEqualTo(1);
    assertThat(replay.failed()).isEqualTo(1);
    assertThat(
            replay.items().stream()
                .filter(item -> item.employeeId().equals(first))
                .findFirst()
                .orElseThrow()
                .version())
        .isEqualTo(1L);
    assertThat(adminScalar("select campus_id from organization.employee where id=?", first))
        .isEqualTo(campusA);
    assertThat(auditCount(first, "BATCH_ASSIGN")).isEqualTo(1);

    // 修正失败项版本后重放，只续办未成功项；成功项仍不重复写。
    update("update organization.employee set version=0 where id=?", second);
    var finished = asActor(maintainer, () -> assignments.assign(frozen));
    assertThat(finished.succeeded()).isEqualTo(2);
    assertThat(finished.failed()).isZero();
    assertThat(adminScalar("select campus_id from organization.employee where id=?", second))
        .isEqualTo(campusA2);
    assertThat(auditCount(first, "BATCH_ASSIGN")).isEqualTo(1);
    assertThat(auditCount(second, "BATCH_ASSIGN")).isEqualTo(1);

    // 同一请求号换目标直接拒绝，不能借旧请求号改另一批。
    assertThatThrownBy(
            () ->
                asActor(
                    maintainer,
                    () ->
                        assignments.assign(
                            request(
                                requestId,
                                school,
                                List.of(member(first, 0), member(second, 0)),
                                true,
                                campusA,
                                false,
                                null))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    // 历史结果仍按当前账号和当前学校授权读取；其他维护人看不到别人请求。
    var history = asActor(maintainer, () -> assignments.history(requestId)).orElseThrow();
    assertThat(history.scopeCount()).isEqualTo(2);
    assertThat(history.succeeded()).isEqualTo(2);
    assertThat(asActor(otherMaintainer, () -> assignments.history(requestId))).isEmpty();
    assertThat(asActor(maintainer, () -> assignments.history(UUID.randomUUID()))).isEmpty();

    // 撤权后执行和读取历史都拒绝；恢复权限后历史仍可读。
    update(
        "delete from identity.account_permission where account_id=? and school_id=?"
            + " and action='EMPLOYEE_MAINTAIN'",
        maintainer,
        school);
    try {
      assertThatThrownBy(() -> asActor(maintainer, () -> assignments.assign(frozen)))
          .isInstanceOf(AccessDeniedException.class);
      assertThatThrownBy(() -> asActor(maintainer, () -> assignments.history(requestId)))
          .isInstanceOf(AccessDeniedException.class);
    } finally {
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,'EMPLOYEE_MAINTAIN','ALLOW')",
          maintainer,
          tenant,
          school);
    }
    assertThat(asActor(maintainer, () -> assignments.history(requestId))).isPresent();
  }

  @Test
  void actualHttpExposesEmployeeFiltersAndBatchContractWithoutMaintainForRead() throws Exception {
    var first =
        employee(school, "HTTP员工甲", "H-001", "HJ-001", "OFFICIAL", campusA, departmentA, true);
    var second =
        employee(school, "HTTP员工乙", "H-002", "HJ-002", "TRIAL", campusA2, departmentA, true);
    UUID linkedAccount = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        linkedAccount,
        tenant,
        "employee-http-account-" + linkedAccount,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    update("update organization.employee set account_id=? where id=?", linkedAccount, first);
    var client = httpLogin(reader);
    var json = JsonMapper.builder().build();

    var list =
        httpGet(
            client,
            "/api/organization/resources/EMPLOYEE?schoolId="
                + school
                + "&search=HTTP&campusId="
                + campusA
                + "&departmentId="
                + departmentA
                + "&type=OFFICIAL&active=true");
    assertThat(list.statusCode()).isEqualTo(200);
    var listBody = json.readTree(list.body());
    assertThat(listBody.path("total").asInt()).isEqualTo(1);
    assertThat(listBody.path("items").get(0).path("id").asText()).isEqualTo(first.toString());
    assertThat(listBody.path("size").asInt()).isEqualTo(20);
    var unlinked =
        httpGet(
            client,
            "/api/organization/resources/EMPLOYEE?schoolId="
                + school
                + "&search=HTTP&accountLinked=false");
    assertThat(unlinked.statusCode()).isEqualTo(200);
    var unlinkedBody = json.readTree(unlinked.body());
    assertThat(unlinkedBody.path("total").asInt()).isEqualTo(1);
    assertThat(unlinkedBody.path("items").get(0).path("id").asText()).isEqualTo(second.toString());
    var linked =
        httpGet(
            client,
            "/api/organization/resources/EMPLOYEE?schoolId="
                + school
                + "&search=HTTP&accountLinked=true");
    assertThat(linked.statusCode()).isEqualTo(200);
    var linkedBody = json.readTree(linked.body());
    assertThat(linkedBody.path("total").asInt()).isEqualTo(1);
    assertThat(linkedBody.path("items").get(0).path("id").asText()).isEqualTo(first.toString());
    var options =
        httpGet(
            client, "/api/organization/resources/EMPLOYEE/options?type=CAMPUS&schoolId=" + school);
    assertThat(options.statusCode()).isEqualTo(200);
    assertThat(json.readTree(options.body()).size()).isGreaterThanOrEqualTo(2);

    // 只读账号直接读取员工能力：可读学校来自 EMPLOYEE_READ，维护范围为空但不拒绝请求。
    var capability = httpGet(client, "/api/organization/resources/EMPLOYEE/capabilities");
    assertThat(capability.statusCode()).isEqualTo(200);
    var capabilityBody = json.readTree(capability.body());
    var readableSchoolIds = new ArrayList<String>();
    capabilityBody.path("readableSchoolIds").forEach(node -> readableSchoolIds.add(node.asText()));
    assertThat(readableSchoolIds)
        .containsExactlyInAnyOrder(school.toString(), otherSchool.toString());
    assertThat(capabilityBody.path("editableSchoolIds").size()).isZero();

    // 只读账号不能执行批量写入。
    var csrf = json.readTree(httpGet(client, "/api/session/csrf").body());
    var denied =
        httpPost(
            client,
            "/api/organization/resources/EMPLOYEE/batch-assignment",
            "{\"requestId\":\""
                + UUID.randomUUID()
                + "\",\"schoolId\":\""
                + school
                + "\",\"employees\":[{\"employeeId\":\""
                + first
                + "\",\"expectedVersion\":0}],\"campusSelected\":true,\"campusId\":\""
                + campusA2
                + "\",\"departmentSelected\":false,\"expectedCount\":1}",
            csrf.path("token").asText());
    assertThat(denied.statusCode()).isEqualTo(403);

    var maintainerClient = httpLogin(maintainer);
    var maintainerJson = JsonMapper.builder().build();
    var maintainerCapability =
        httpGet(maintainerClient, "/api/organization/resources/EMPLOYEE/capabilities");
    assertThat(maintainerCapability.statusCode()).isEqualTo(200);
    var maintainableSchoolIds = new ArrayList<String>();
    maintainerJson
        .readTree(maintainerCapability.body())
        .path("editableSchoolIds")
        .forEach(node -> maintainableSchoolIds.add(node.asText()));
    assertThat(maintainableSchoolIds).contains(school.toString());
    var maintainerCsrf =
        maintainerJson.readTree(httpGet(maintainerClient, "/api/session/csrf").body());
    var requestId = UUID.randomUUID();
    var batchBody =
        "{\"requestId\":\""
            + requestId
            + "\",\"schoolId\":\""
            + school
            + "\",\"employees\":[{\"employeeId\":\""
            + first
            + "\",\"expectedVersion\":0},{\"employeeId\":\""
            + second
            + "\",\"expectedVersion\":0}],\"campusSelected\":true,\"campusId\":\""
            + campusA2
            + "\",\"departmentSelected\":true,\"departmentId\":\""
            + departmentA
            + "\",\"expectedCount\":2}";
    var batch =
        httpPost(
            maintainerClient,
            "/api/organization/resources/EMPLOYEE/batch-assignment",
            batchBody,
            maintainerCsrf.path("token").asText());
    assertThat(batch.statusCode()).isEqualTo(200);
    assertThat(maintainerJson.readTree(batch.body()).path("succeeded").asInt()).isEqualTo(2);
    var history =
        httpGet(
            maintainerClient, "/api/organization/resources/EMPLOYEE/batch-assignment/" + requestId);
    assertThat(history.statusCode()).isEqualTo(200);
    assertThat(maintainerJson.readTree(history.body()).path("scopeCount").asInt()).isEqualTo(2);
    assertThat(
            httpGet(
                    maintainerClient,
                    "/api/organization/resources/EMPLOYEE/batch-assignment/" + UUID.randomUUID())
                .statusCode())
        .isEqualTo(404);

    update(
        "delete from identity.account_permission where account_id=? and school_id=?"
            + " and action='EMPLOYEE_MAINTAIN'",
        maintainer,
        school);
    try {
      assertThat(
              httpGet(
                      maintainerClient,
                      "/api/organization/resources/EMPLOYEE/batch-assignment/" + requestId)
                  .statusCode())
          .isEqualTo(403);
    } finally {
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,'EMPLOYEE_MAINTAIN','ALLOW')",
          maintainer,
          tenant,
          school);
    }
  }

  @Test
  void batchTablesEnforceRlsLeastPrivilegeAndCompositeSchoolBinding() throws Exception {
    for (var table :
        List.of(
            "organization.employee_assignment_batch_request",
            "organization.employee_assignment_batch_item")) {
      assertThat(
              adminScalar(
                  "select relrowsecurity from pg_class where oid=to_regclass(?::text)", table))
          .isEqualTo(true);
      assertThat(
              adminScalar(
                  "select relforcerowsecurity from pg_class where oid=to_regclass(?::text)", table))
          .isEqualTo(true);
      for (var privilege : List.of("SELECT", "INSERT"))
        assertThat(
                adminScalar(
                    "select has_table_privilege('ts_app',?::text,?::text)", table, privilege))
            .isEqualTo(true);
    }
    for (var table :
        List.of(
            "organization.employee_school_share", "organization.employee_share_batch_request")) {
      assertThat(
              adminScalar(
                  "select relrowsecurity from pg_class where oid=to_regclass(?::text)", table))
          .isEqualTo(true);
      assertThat(
              adminScalar(
                  "select relforcerowsecurity from pg_class where oid=to_regclass(?::text)", table))
          .isEqualTo(true);
    }
    for (var privilege : List.of("SELECT", "INSERT", "DELETE"))
      assertThat(
              adminScalar(
                  "select has_table_privilege('ts_app',?::text,?::text)",
                  "organization.employee_school_share",
                  privilege))
          .isEqualTo(true);
    for (var privilege : List.of("SELECT", "INSERT"))
      assertThat(
              adminScalar(
                  "select has_table_privilege('ts_app',?::text,?::text)",
                  "organization.employee_share_batch_request",
                  privilege))
          .isEqualTo(true);
    var definition =
        (String)
            adminScalar(
                "select pg_get_constraintdef(oid) from pg_constraint"
                    + " where conname='operation_failure_action_check'");
    assertThat(definition).contains("ORGANIZATION_EMPLOYEE_BATCH_ASSIGN");
    assertThat(definition).contains("ORGANIZATION_EMPLOYEE_SHARE");
    // 成功项必须以同校员工为外键；跨校员工不能借历史结果冒用。
    assertThat(
            adminScalar(
                "select count(*) from pg_constraint"
                    + " where conrelid='organization.employee_assignment_batch_item'::regclass"
                    + " and confrelid='organization.employee'::regclass"))
        .isEqualTo(1L);
  }

  @Test
  void sharedEmployeeRemainsOwnedAtSourceAndDoesNotReceiveTargetPrivileges() throws Exception {
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'EMPLOYEE_MAINTAIN','ALLOW')",
        maintainer,
        tenant,
        otherSchool);
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'EMPLOYEE_READ','ALLOW')",
        maintainer,
        tenant,
        otherSchool);
    var shared = employee(school, "跨校共享员工", "SH-001", null, "OFFICIAL", null, null, true);
    update("update organization.employee set account_id=? where id=?", reader, shared);

    assertThat(asActor(maintainer, () -> sharing.targetSchools(school)))
        .extracting(EmployeeSharing.EmployeeShareTarget::id)
        .containsExactly(otherSchool);
    var result =
        asActor(
            maintainer,
            () ->
                sharing.batch(
                    new EmployeeSharing.EmployeeShareBatchRequest(
                        UUID.randomUUID(),
                        otherSchool,
                        EmployeeSharing.EmployeeShareOperation.SHARE,
                        List.of(new EmployeeSharing.EmployeeShareMember(shared, 0L)),
                        1L)));
    assertThat(result.succeeded()).isEqualTo(1);
    assertThat(adminScalar("select school_id from organization.employee where id=?", shared))
        .isEqualTo(school);
    assertThat(asActor(maintainer, () -> sharing.shares(shared)).schools())
        .extracting(EmployeeSharing.EmployeeSharedSchool::id)
        .containsExactly(otherSchool);

    var visibleOptions =
        asActor(reader, () -> resources.options(Kind.EMPLOYEE, "EMPLOYEE", otherSchool, "跨校共享"));
    assertThat(visibleOptions).extracting(ResourceOption::id).containsExactly(shared);
    var ownedList =
        asActor(
            reader,
            () ->
                resources.listEmployees(
                    new EmployeeFilter("", otherSchool, null, null, null, null, null), 0, 20));
    assertThat(ownedList.items()).isEmpty();
    assertThat(
            adminScalar(
                "select count(*) from identity.account_permission where account_id=?"
                    + " and school_id=? and action='CUSTOMER_ASSIGN'",
                reader,
                otherSchool))
        .isEqualTo(0L);
    assertThatThrownBy(
            () -> asActor(reader, () -> organizationQueries.customerAssignmentOptions(otherSchool)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void revokePreviewsAndBlocksAdmissionsArchiveAndOrganizationHandover() throws Exception {
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'EMPLOYEE_MAINTAIN','ALLOW')",
        maintainer,
        tenant,
        otherSchool);
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'EMPLOYEE_READ','ALLOW')",
        maintainer,
        tenant,
        otherSchool);
    var shared = employee(school, "需交接员工", "SH-002", null, "OFFICIAL", null, null, true);
    update("update organization.employee set account_id=? where id=?", reader, shared);
    asActor(
        maintainer,
        () ->
            sharing.batch(
                new EmployeeSharing.EmployeeShareBatchRequest(
                    UUID.randomUUID(),
                    otherSchool,
                    EmployeeSharing.EmployeeShareOperation.SHARE,
                    List.of(new EmployeeSharing.EmployeeShareMember(shared, 0L)),
                    1L)));
    update(
        "delete from identity.account_permission where account_id=? and school_id=?"
            + " and action='EMPLOYEE_MAINTAIN'",
        maintainer,
        otherSchool);
    assertThatThrownBy(
            () ->
                asActor(
                    maintainer,
                    () ->
                        sharing.preview(
                            new EmployeeSharing.EmployeeSharePreviewRequest(
                                otherSchool,
                                List.of(new EmployeeSharing.EmployeeShareMember(shared, 0L))))))
        .isInstanceOf(AccessDeniedException.class);
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'EMPLOYEE_MAINTAIN','ALLOW')",
        maintainer,
        tenant,
        otherSchool);

    UUID customer = UUID.randomUUID();
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,normalized_phone)"
            + " values (?,?,?,?,?,'共享员工客户','13800000001','13800000001')",
        customer,
        tenant,
        otherSchool,
        reader,
        reader);
    UUID student = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,owner_id)"
            + " values (?,?,?,'共享员工学员','UNKNOWN',?,?)",
        student,
        tenant,
        "SH" + student.toString().replace("-", "").substring(0, 8),
        otherSchool,
        reader);
    update(
        "update organization.unit set manager_employee_id=?,manager_name='交接前负责人' where id=?",
        shared,
        campusOther);

    var preview =
        asActor(
            maintainer,
            () ->
                sharing.preview(
                    new EmployeeSharing.EmployeeSharePreviewRequest(
                        otherSchool,
                        List.of(new EmployeeSharing.EmployeeShareMember(shared, 0L)))));
    assertThat(preview.employees().getFirst().blockers())
        .extracting(EmployeeSharing.EmployeeShareBlocker::module)
        .containsExactlyInAnyOrder("ADMISSIONS", "ARCHIVE", "ORGANIZATION");
    var revoke =
        new EmployeeSharing.EmployeeShareBatchRequest(
            UUID.randomUUID(),
            otherSchool,
            EmployeeSharing.EmployeeShareOperation.REVOKE,
            List.of(new EmployeeSharing.EmployeeShareMember(shared, 0L)),
            1L);
    assertThatThrownBy(() -> asActor(maintainer, () -> sharing.batch(revoke)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("EMPLOYEE_SHARE_HAS_BLOCKERS");

    update("update admissions.customer set owner_id=null,in_pool=true where id=?", customer);
    update("update archive.student set owner_id=null where id=?", student);
    update("update organization.unit set manager_employee_id=null where id=?", campusOther);
    update("update organization.unit set active=false where id=?", otherSchool);
    var targets = asActor(maintainer, () -> sharing.targetSchools(school));
    assertThat(targets)
        .filteredOn(target -> target.id().equals(otherSchool))
        .singleElement()
        .satisfies(target -> assertThat(target.active()).isFalse());
    assertThatThrownBy(
            () ->
                asActor(
                    maintainer,
                    () ->
                        sharing.batch(
                            new EmployeeSharing.EmployeeShareBatchRequest(
                                UUID.randomUUID(),
                                otherSchool,
                                EmployeeSharing.EmployeeShareOperation.SHARE,
                                List.of(new EmployeeSharing.EmployeeShareMember(shared, 0L)),
                                1L))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SCHOOL_INACTIVE");
    var revoked = asActor(maintainer, () -> sharing.batch(revoke));
    assertThat(revoked.succeeded()).isEqualTo(1);
    assertThat(adminScalar("select manager_name from organization.unit where id=?", campusOther))
        .isEqualTo("交接前负责人");
    assertThat(
            adminScalar(
                "select count(*) from organization.employee_school_share where employee_id=?",
                shared))
        .isEqualTo(0L);

    var replay = asActor(maintainer, () -> sharing.batch(revoke));
    assertThat(replay.succeeded()).isEqualTo(1);
    var mismatch =
        new EmployeeSharing.EmployeeShareBatchRequest(
            revoke.requestId(),
            otherSchool,
            EmployeeSharing.EmployeeShareOperation.SHARE,
            List.of(new EmployeeSharing.EmployeeShareMember(shared, 0L)),
            1L);
    assertThatThrownBy(() -> asActor(maintainer, () -> sharing.batch(mismatch)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void assignmentRechecksSharedEmployeeAfterWaitingForShareRevocation() throws Exception {
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'EMPLOYEE_MAINTAIN','ALLOW'),(?,?,?,'EMPLOYEE_READ','ALLOW'),"
            + "(?,?,?,'CUSTOMER_ASSIGN','ALLOW')",
        maintainer,
        tenant,
        otherSchool,
        maintainer,
        tenant,
        otherSchool,
        reader,
        tenant,
        otherSchool);
    var shared = employee(school, "并发撤销员工", "SH-003", null, "OFFICIAL", null, null, true);
    update("update organization.employee set account_id=? where id=?", reader, shared);
    asActor(
        maintainer,
        () ->
            sharing.batch(
                new EmployeeSharing.EmployeeShareBatchRequest(
                    UUID.randomUUID(),
                    otherSchool,
                    EmployeeSharing.EmployeeShareOperation.SHARE,
                    List.of(new EmployeeSharing.EmployeeShareMember(shared, 0L)),
                    1L)));

    var assignmentStarted = new CountDownLatch(1);
    var pool = Executors.newSingleThreadExecutor();
    try (var revoke = EngineeringTest.admin()) {
      revoke.setAutoCommit(false);
      try (var lock =
          revoke.prepareStatement("select id from organization.employee where id=? for update")) {
        lock.setObject(1, shared);
        try (var row = lock.executeQuery()) {
          assertThat(row.next()).isTrue();
        }
      }
      try (var delete =
          revoke.prepareStatement(
              "delete from organization.employee_school_share where employee_id=? and target_school_id=?")) {
        delete.setObject(1, shared);
        delete.setObject(2, otherSchool);
        assertThat(delete.executeUpdate()).isEqualTo(1);
      }

      var assignment =
          pool.submit(
              () -> {
                assignmentStarted.countDown();
                return asActor(
                    reader,
                    () ->
                        tenantTransactions.execute(
                            tenant,
                            () ->
                                organizationQueries.isActiveCustomerAssignee(otherSchool, reader)));
              });
      assertThat(assignmentStarted.await(5, TimeUnit.SECONDS)).isTrue();
      Thread.sleep(250);
      assertThat(assignment.isDone()).as("负责人资格校验应等待共享撤销的员工锁").isFalse();

      revoke.commit();
      assertThat(assignment.get(5, TimeUnit.SECONDS)).as("等待撤销提交后，新的业务关联必须读到已删除的共享关系").isFalse();
    } finally {
      pool.shutdownNow();
    }
  }

  HttpClient httpClient() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  HttpResponse<String> httpGet(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> httpPost(HttpClient client, String path, String body, String token)
      throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpClient httpLogin(UUID account) throws Exception {
    var client = httpClient();
    var json = JsonMapper.builder().build();
    var csrf = json.readTree(httpGet(client, "/api/session/csrf").body());
    var body =
        "username="
            + java.net.URLEncoder.encode(login(account), java.nio.charset.StandardCharsets.UTF_8)
            + "&password="
            + java.net.URLEncoder.encode(PASSWORD, java.nio.charset.StandardCharsets.UTF_8)
            + "&"
            + csrf.get("parameterName").asText()
            + "="
            + java.net.URLEncoder.encode(
                csrf.get("token").asText(), java.nio.charset.StandardCharsets.UTF_8);
    var response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(204);
    return client;
  }

  String login(UUID account) {
    if (account.equals(maintainer)) return maintainerLogin;
    if (account.equals(reader)) return readerLogin;
    return "employee-other-" + account;
  }
}
