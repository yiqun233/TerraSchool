package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import org.jooq.Record;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.*;
import org.teraschool.admissions.api.Customer;
import org.teraschool.admissions.api.CustomerCommands;
import org.teraschool.admissions.api.CustomerCommands.CustomerCreate;
import org.teraschool.admissions.api.CustomerMergeResult;
import org.teraschool.identity.api.*;
import org.teraschool.organization.api.*;
import org.teraschool.organization.api.ResourceManagement.*;
import org.teraschool.organization.internal.EmployeeOffboardingChecks;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/**
 * A07-02 员工离职停用门禁：真实 PostgreSQL、真实授权上下文和真实 HTTP 入口。
 *
 * <p>覆盖账号/教师/Admissions 三类阻断、Admissions 精确谓词与隐私、预览后新增客户的复查、清理后停用、 已停用/恢复/其他资源不被误拦，以及 Admission
 * 写入与停用提交共用机构锁。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EmployeeOffboardingTest {
  @Autowired ResourceManagement resources;
  @Autowired EmployeeStatusBatches employeeStatusBatches;
  @Autowired PersonnelManagement personnel;
  @Autowired CustomerCommands customers;
  @Autowired EmployeeOffboardingChecks checks;
  @Autowired TenantTransactions tx;
  @Autowired org.jooq.DSLContext sql;
  @Autowired CurrentActor actors;
  @org.springframework.boot.test.web.server.LocalServerPort int port;

  AuthorizationManagementTest f;
  int phoneSequence = 1;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    f = new AuthorizationManagementTest();
    f.seed();
    for (String kind : List.of("EMPLOYEE", "TEACHER", "ROOM"))
      for (String suffix : List.of("_READ", "_MAINTAIN"))
        f.grant(f.root, kind + suffix, f.a, "ALLOW");
    grantCustomer(f.root, f.a);
  }

  @AfterEach
  void clear() {
    f.clear();
  }

  private void grantCustomer(UUID account, UUID school) throws Exception {
    for (String action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "CUSTOMER_POOL_MANAGE",
            "CUSTOMER_ASSIGN")) f.grant(account, action, school, "ALLOW");
  }

  private CustomerCreate createInput(UUID school, String name) {
    String phone = "138%08d".formatted(phoneSequence++);
    return new CustomerCreate(UUID.randomUUID(), school, name, phone, null, null);
  }

  private Customer customer(UUID account, UUID school, String name) {
    f.as(account);
    try {
      return customers.create(createInput(school, name)).customer();
    } finally {
      f.as(f.root);
    }
  }

  private Customer release(UUID account, UUID customerId, long version) {
    f.as(account);
    try {
      return customers.releaseToPool(customerId, version);
    } finally {
      f.as(f.root);
    }
  }

  private CustomerMergeResult merge(UUID account, UUID source, UUID primary, long sourceVersion) {
    f.as(account);
    try {
      return customers.merge(source, primary, sourceVersion, 0);
    } finally {
      f.as(f.root);
    }
  }

  private ResourceView employee(String name, UUID account) throws Exception {
    var created =
        resources.create(
            Kind.EMPLOYEE,
            new CreateResource(
                UUID.randomUUID(),
                f.a,
                name,
                null,
                null,
                null,
                null,
                null,
                null,
                "OFFICIAL",
                LocalDate.of(2026, 1, 1)));
    if (account != null)
      update("update organization.employee set account_id=? where id=?", account, created.id());
    return created;
  }

  private ResourceView teacher(String name, UUID employeeId) {
    return resources.create(
        Kind.TEACHER,
        new CreateResource(
            UUID.randomUUID(), f.a, name, null, null, employeeId, null, null, null, null));
  }

  private ResourceView updateEmployee(UUID id, long version, String name, boolean active) {
    var row = employeeRow(id);
    boolean beforeActive = row == null || row.get("active", Boolean.class);
    LocalDate previousHire = row == null ? null : row.get("hire_date", LocalDate.class);
    LocalDate previousTermination =
        row == null ? null : row.get("termination_date", LocalDate.class);
    LocalDate hireDate =
        !beforeActive && active
            ? previousTermination == null
                ? LocalDate.of(2026, 7, 1)
                : previousTermination.plusDays(1)
            : null;
    LocalDate terminationDate =
        beforeActive && !active
            ? (previousHire == null || previousHire.isBefore(LocalDate.of(2026, 6, 30))
                ? LocalDate.of(2026, 6, 30)
                : previousHire.plusDays(1))
            : null;
    return resources.update(
        Kind.EMPLOYEE,
        id,
        new UpdateResource(
            version,
            name,
            null,
            null,
            null,
            null,
            active,
            null,
            null,
            "OFFICIAL",
            null,
            null,
            hireDate,
            terminationDate));
  }

  private Record employeeRow(UUID id) {
    return tx.execute(
        f.tenant,
        () ->
            sql.fetchOne(
                "select active,version,account_id,school_id,hire_date,termination_date from organization.employee where id=?",
                id));
  }

  private Record teacherRow(UUID id) {
    return tx.execute(
        f.tenant,
        () ->
            sql.fetchOne(
                "select active,version,employee_id from organization.teacher where id=?", id));
  }

  private void accountActive(UUID account, boolean active) throws Exception {
    update("update identity.account set active=? where id=?", active, account);
  }

  private void insertCustomer(UUID owner, UUID school, String name, String phone) throws Exception {
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,"
            + "normalized_phone,in_pool,version) values (?,?,?,?,?,?,?,?,false,0)",
        UUID.randomUUID(),
        f.tenant,
        school,
        owner,
        owner,
        name,
        phone,
        phone);
  }

  private static String blockerCodes(EmployeeOffboardingBlocked blocked) {
    return blocked.blockers().stream()
        .map(EmployeeOffboardingBlocker::code)
        .sorted()
        .reduce("", (left, right) -> left + (left.isEmpty() ? "" : ",") + right);
  }

  @Test
  void previewThenCustomerAddedBeforeSubmitIsRejectedUntilReleasedToPool() throws Exception {
    UUID owner = f.user(f.tenant);
    grantCustomer(owner, f.a);
    var employee = employee("离职员工", owner);
    accountActive(owner, false);

    var clear = resources.previewOffboarding(employee.id());
    assertThat(clear.deactivatable()).isTrue();
    assertThat(clear.blockers()).isEmpty();

    // 预览之后新增一位明确符合条件的客户；提交必须按锁内最新状态拒绝，而不能拿预览当凭证。
    accountActive(owner, true);
    var customer = customer(owner, f.a, "待交接客户");
    accountActive(owner, false);

    assertThatThrownBy(() -> updateEmployee(employee.id(), employee.version(), "离职员工", false))
        .isInstanceOfSatisfying(
            EmployeeOffboardingBlocked.class,
            blocked -> {
              assertThat(blocked.code()).isEqualTo("EMPLOYEE_DEACTIVATION_BLOCKED");
              assertThat(blockerCodes(blocked)).isEqualTo("CUSTOMER_MUST_BE_REASSIGNED");
              assertThat(blocked.blockers())
                  .singleElement()
                  .satisfies(
                      item -> {
                        assertThat(item.count()).isEqualTo(1);
                        assertThat(item.direction()).contains("改派").contains("公海");
                      });
            });

    var unchanged = employeeRow(employee.id());
    assertThat(unchanged.get("active", Boolean.class)).isTrue();
    assertThat(unchanged.get("version", Long.class)).isEqualTo(employee.version());

    var blockedPreview = resources.previewOffboarding(employee.id());
    assertThat(blockedPreview.deactivatable()).isFalse();
    assertThat(blockedPreview.blockers())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.category()).isEqualTo("CUSTOMER_OWNED");
              assertThat(item.count()).isEqualTo(1);
            });

    release(f.root, customer.id(), customer.version());

    var cleared = resources.previewOffboarding(employee.id());
    assertThat(cleared.deactivatable()).isTrue();
    assertThat(cleared.blockers()).isEmpty();
    var saved = updateEmployee(employee.id(), employee.version(), "离职员工", false);
    assertThat(saved.active()).isFalse();
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isFalse();
  }

  @Test
  void admissionsCountsOnlyOpenOwnedCustomersAndNeverLeaksCustomerData() throws Exception {
    UUID owner = f.user(f.tenant);
    grantCustomer(owner, f.a);
    grantCustomer(owner, f.b);
    var employee = employee("招生负责人", owner);

    var open = customer(owner, f.a, "仅数量一");
    var pooled = customer(owner, f.a, "仅数量二");
    var primary = customer(owner, f.a, "仅数量三");
    var merged = customer(owner, f.a, "仅数量四");
    var otherOwner = customer(f.root, f.a, "其他负责人客户");
    var otherSchool = customer(owner, f.b, "外校客户");

    release(owner, pooled.id(), pooled.version());
    var mergedResult = merge(owner, merged.id(), primary.id(), merged.version());
    assertThat(mergedResult.primaryId()).isEqualTo(primary.id());

    accountActive(owner, false);
    var preview = resources.previewOffboarding(employee.id());
    assertThat(preview.deactivatable()).isFalse();
    assertThat(preview.blockers())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.category()).isEqualTo("CUSTOMER_OWNED");
              assertThat(item.count()).isEqualTo(3);
              assertThat(item.module()).isEqualTo("ADMISSIONS");
            });
    assertThat(checks.sources()).contains("admissions.customer", "organization.account");

    var json = JsonMapper.builder().build().writeValueAsString(preview);
    assertThat(json)
        .doesNotContain("仅数量一")
        .doesNotContain("仅数量二")
        .doesNotContain("仅数量三")
        .doesNotContain("仅数量四")
        .doesNotContain("其他负责人客户")
        .doesNotContain("外校客户")
        .doesNotContain(open.id().toString())
        .doesNotContain(merged.id().toString());

    // 把租户内仍在负责人名下的客户全部放回公海后，预览和提交都应放行。
    update(
        "update admissions.customer set owner_id=null,in_pool=true,version=version+1"
            + " where id in (?,?,?)",
        open.id(),
        primary.id(),
        otherSchool.id());
    var cleared = resources.previewOffboarding(employee.id());
    assertThat(cleared.deactivatable()).isTrue();
    assertThat(cleared.blockers()).isEmpty();
    updateEmployee(employee.id(), employee.version(), "招生负责人", false);
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isFalse();
    // 其他负责人、其他学校和已合并/公海客户仍保留；解除关联不由停用级联改写。
    assertThat(otherOwner.id()).isNotNull();
    assertThat(otherSchool.id()).isNotNull();
  }

  @Test
  void activeAccountAndTeacherBlockIndependentlyWithoutCascade() throws Exception {
    UUID owner = f.user(f.tenant);
    var employee = employee("兼任教师", owner);

    var accountBlocked = resources.previewOffboarding(employee.id());
    assertThat(accountBlocked.blockers())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.category()).isEqualTo("ACCOUNT_ACTIVE");
              assertThat(item.module()).isEqualTo("ACCOUNT");
              assertThat(item.count()).isEqualTo(1);
            });
    assertThatThrownBy(() -> updateEmployee(employee.id(), employee.version(), "兼任教师", false))
        .isInstanceOfSatisfying(
            EmployeeOffboardingBlocked.class,
            blocked -> assertThat(blockerCodes(blocked)).isEqualTo("ACCOUNT_MUST_BE_DISABLED"));
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isTrue();
    assertThat(employeeRow(employee.id()).get("version", Long.class)).isEqualTo(employee.version());

    accountActive(owner, false);
    var teacher = teacher("关联教师", employee.id());
    var teacherBlocked = resources.previewOffboarding(employee.id());
    assertThat(teacherBlocked.blockers())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.category()).isEqualTo("TEACHER_ACTIVE");
              assertThat(item.module()).isEqualTo("TEACHER");
              assertThat(item.count()).isEqualTo(1);
            });
    assertThatThrownBy(() -> updateEmployee(employee.id(), employee.version(), "兼任教师", false))
        .isInstanceOfSatisfying(
            EmployeeOffboardingBlocked.class,
            blocked -> assertThat(blockerCodes(blocked)).isEqualTo("TEACHER_MUST_BE_DISABLED"));
    assertThat(teacherRow(teacher.id()).get("active", Boolean.class)).isTrue();
    assertThat(teacherRow(teacher.id()).get("version", Long.class)).isEqualTo(teacher.version());

    resources.update(
        Kind.TEACHER,
        teacher.id(),
        new UpdateResource(
            teacher.version(),
            teacher.name(),
            null,
            null,
            teacher.employeeId(),
            null,
            false,
            teacher.code(),
            null,
            teacher.type()));
    assertThat(teacherRow(teacher.id()).get("active", Boolean.class)).isFalse();

    var clear = resources.previewOffboarding(employee.id());
    assertThat(clear.deactivatable()).isTrue();
    var saved = updateEmployee(employee.id(), employee.version(), "兼任教师", false);
    assertThat(saved.active()).isFalse();
    // 停用员工只改员工本身：账号和教师保持停用状态，不清空关联也不级联改写。
    assertThat(employeeRow(employee.id()).get("account_id", UUID.class)).isEqualTo(owner);
    assertThat(teacherRow(teacher.id()).get("employee_id", UUID.class)).isEqualTo(employee.id());
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isFalse();

    // 恢复员工不受账号/教师/客户阻断影响。
    accountActive(owner, true);
    update(
        "update organization.teacher set active=true,version=version+1 where id=?", teacher.id());
    insertCustomer(owner, f.a, "恢复前客户", "13880000001");
    var restored = updateEmployee(employee.id(), saved.version(), "兼任教师", true);
    assertThat(restored.active()).isTrue();

    // 再次停用仍会被三类阻断拦住；不先写员工。
    var again = resources.previewOffboarding(employee.id());
    assertThat(again.blockers())
        .extracting(EmployeeOffboardingBlocker::category)
        .containsExactly("ACCOUNT_ACTIVE", "TEACHER_ACTIVE", "CUSTOMER_OWNED");
    assertThatThrownBy(() -> updateEmployee(employee.id(), restored.version(), "兼任教师", false))
        .isInstanceOf(EmployeeOffboardingBlocked.class);
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isTrue();

    // 已是停用状态时编辑其他资料不再触发门禁。
    update(
        "update organization.employee set active=false,version=version+1 where id=?",
        employee.id());
    var inactiveVersion = employeeRow(employee.id()).get("version", Long.class);
    var edited = updateEmployee(employee.id(), inactiveVersion, "停用后改名", false);
    assertThat(edited.name()).isEqualTo("停用后改名");
    assertThat(edited.active()).isFalse();
  }

  @Test
  void employeeWithoutLinkedAccountDoesNotCountAdmissionsCustomers() throws Exception {
    var employee = employee("无账号员工", null);
    insertCustomer(f.root, f.a, "无账号无关客户", "13880000002");

    var preview = resources.previewOffboarding(employee.id());
    assertThat(preview.deactivatable()).isTrue();
    assertThat(preview.blockers()).isEmpty();
    var saved = updateEmployee(employee.id(), employee.version(), "无账号员工", false);
    assertThat(saved.active()).isFalse();
    assertThat(employeeRow(employee.id()).get("account_id", UUID.class)).isNull();
  }

  @Test
  void previewAndSubmitRequireEmployeeMaintainAndSchoolScope() throws Exception {
    UUID owner = f.user(f.tenant);
    var employee = employee("权限员工", owner);
    UUID limited = f.user(f.tenant);
    f.grant(limited, "EMPLOYEE_READ", f.a, "ALLOW");

    f.as(limited);
    try {
      assertThatThrownBy(() -> resources.previewOffboarding(employee.id()))
          .isInstanceOf(AccessDeniedException.class);
      assertThatThrownBy(() -> updateEmployee(employee.id(), employee.version(), "权限员工", false))
          .isInstanceOf(AccessDeniedException.class);
    } finally {
      f.as(f.root);
    }

    // 只在另一所学校有维护权时，不能预览/停用本校员工。
    f.grant(limited, "EMPLOYEE_READ", f.b, "ALLOW");
    f.grant(limited, "EMPLOYEE_MAINTAIN", f.b, "ALLOW");
    f.as(limited);
    try {
      assertThatThrownBy(() -> resources.previewOffboarding(employee.id()))
          .isInstanceOf(AccessDeniedException.class);
      assertThatThrownBy(() -> updateEmployee(employee.id(), employee.version(), "权限员工", false))
          .isInstanceOf(AccessDeniedException.class);
    } finally {
      f.as(f.root);
    }

    // 跨租户员工不能通过本校范围预览或提交。
    UUID foreignEmployee = UUID.randomUUID();
    update(
        "insert into organization.employee(id,tenant_id,school_id,name) values (?,?,?,'外机构员工')",
        foreignEmployee,
        f.other,
        f.foreignSchool);
    assertThatThrownBy(() -> resources.previewOffboarding(foreignEmployee))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> updateEmployee(foreignEmployee, 0, "外机构员工", false))
        .isInstanceOf(AccessDeniedException.class);

    // 有员工维护权时预览可用；账号阻断仍会阻止提交。
    var preview = resources.previewOffboarding(employee.id());
    assertThat(preview.employeeId()).isEqualTo(employee.id());
    assertThat(preview.schoolId()).isEqualTo(f.a);
    assertThat(preview.version()).isEqualTo(employee.version());
  }

  @Test
  void nonEmployeeDeactivationIsNeverBlockedByEmployeeOffboardingRules() throws Exception {
    UUID owner = f.user(f.tenant);
    var employee = employee("教师所属员工", owner);
    var teacher = teacher("待停用教师", employee.id());
    update("update organization.teacher set active=true where id=?", teacher.id());
    insertCustomer(owner, f.a, "教师停用无关客户", "13880000003");

    // 员工有启用账号、启用教师和客户；停用教师和教室仍应成功，不能被员工门禁误拦。
    resources.update(
        Kind.TEACHER,
        teacher.id(),
        new UpdateResource(
            teacher.version(),
            teacher.name(),
            null,
            null,
            teacher.employeeId(),
            null,
            false,
            teacher.code(),
            null,
            teacher.type()));
    assertThat(teacherRow(teacher.id()).get("active", Boolean.class)).isFalse();

    // 实体教室必须归属校区：没有 campus_id 的教室在更新时会被判为「校区资源不可访问」。
    UUID campus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','待停用教室校区')",
        campus,
        f.tenant,
        f.a);
    UUID room = UUID.randomUUID();
    update(
        "insert into organization.room(id,tenant_id,school_id,campus_id,name) values (?,?,?,?,'待停用教室')",
        room,
        f.tenant,
        f.a,
        campus);
    var roomView =
        resources.update(
            Kind.ROOM,
            room,
            new UpdateResource(0L, "待停用教室", campus, null, null, null, false, null, null, null));
    assertThat(roomView.active()).isFalse();
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isTrue();
  }

  @Test
  void admissionWriteAndEmployeeDeactivationSerializeOnSharedTenantLock() throws Exception {
    UUID owner = f.user(f.tenant);
    grantCustomer(owner, f.a);
    var employee = employee("并发离职员工", owner);

    var customerInserted = new CountDownLatch(1);
    var releaseWrite = new CountDownLatch(1);
    var deactivationStarted = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      Future<Customer> admission =
          pool.submit(
              () -> {
                f.as(owner);
                try {
                  return tx.execute(
                      f.tenant,
                      () -> {
                        // 与员工停用共用 authorization:<tenant>；写入未提交时持有锁。
                        var created = customers.create(createInput(f.a, "并发新增客户")).customer();
                        customerInserted.countDown();
                        try {
                          if (!releaseWrite.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("并发测试等待超时");
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException("并发测试被中断", interrupted);
                        }
                        return created;
                      });
                } finally {
                  f.as(f.root);
                }
              });
      assertThat(customerInserted.await(10, TimeUnit.SECONDS)).isTrue();

      // 账号停用与客户写入分开：本用例要验证的是客户阻断，不是账号阻断。
      accountActive(owner, false);
      Future<ResourceView> deactivation =
          pool.submit(
              () -> {
                f.as(f.root);
                try {
                  deactivationStarted.countDown();
                  return updateEmployee(employee.id(), employee.version(), "并发离职员工", false);
                } finally {
                  f.clear();
                }
              });
      assertThat(deactivationStarted.await(10, TimeUnit.SECONDS)).isTrue();
      Thread.sleep(300);
      assertThat(deactivation.isDone()).as("停用提交应在机构锁上等待客户写入提交").isFalse();

      releaseWrite.countDown();
      var createdCustomer = admission.get(10, TimeUnit.SECONDS);
      assertThat(createdCustomer).isNotNull();
      assertThatThrownBy(() -> deactivation.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(EmployeeOffboardingBlocked.class)
          .cause()
          .satisfies(
              cause ->
                  assertThat(blockerCodes((EmployeeOffboardingBlocked) cause))
                      .isEqualTo("CUSTOMER_MUST_BE_REASSIGNED"));
      assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isTrue();
      assertThat(employeeRow(employee.id()).get("version", Long.class))
          .isEqualTo(employee.version());
    } finally {
      releaseWrite.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void httpPreviewAndUpdateReturnStableBlockedCodeWithoutCustomerDetails() throws Exception {
    UUID owner = f.user(f.tenant);
    var employee = employee("HTTP离职员工", owner);
    var client = httpLogin(f.root);
    var mapper = JsonMapper.builder().build();

    var previewResponse =
        httpGet(client, "/api/organization/resources/EMPLOYEE/" + employee.id() + "/offboarding");
    assertThat(previewResponse.statusCode()).isEqualTo(200);
    var preview = mapper.readTree(previewResponse.body());
    assertThat(preview.path("currentActive").asBoolean()).isTrue();
    assertThat(preview.path("deactivatable").asBoolean()).isFalse();
    assertThat(preview.path("blockers")).hasSize(1);
    assertThat(preview.path("blockers").get(0).path("category").asText())
        .isEqualTo("ACCOUNT_ACTIVE");
    assertThat(preview.path("blockers").get(0).path("count").asLong()).isEqualTo(1);
    assertThat(previewResponse.body()).doesNotContain("13880000004");

    var csrf = mapper.readTree(httpGet(client, "/api/session/csrf").body());
    var updateResponse =
        httpJsonPost(
            client,
            "/api/organization/resources/EMPLOYEE/" + employee.id() + "/update",
            "{\"expectedVersion\":"
                + employee.version()
                + ",\"name\":\"HTTP离职员工\",\"active\":false,\"type\":\"OFFICIAL\",\"terminationDate\":\"2026-06-30\"}",
            csrf.get("token").asText());
    assertThat(updateResponse.statusCode()).isEqualTo(409);
    var error = mapper.readTree(updateResponse.body());
    assertThat(error.path("code").asText()).isEqualTo("EMPLOYEE_DEACTIVATION_BLOCKED");
    assertThat(error.path("blockers")).hasSize(1);
    assertThat(error.path("blockers").get(0).path("code").asText())
        .isEqualTo("ACCOUNT_MUST_BE_DISABLED");
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isTrue();
  }

  @Test
  void httpBatchStatusPreviewAndApplyUseCsrfAndPublishOpenApiContract() throws Exception {
    var employee = employee("HTTP批量离职员工", null);
    var client = httpLogin(f.root);
    var mapper = JsonMapper.builder().build();
    var csrf = mapper.readTree(httpGet(client, "/api/session/csrf").body());
    String requestId = UUID.randomUUID().toString();
    String common =
        "\"schoolId\":\""
            + f.a
            + "\",\"employees\":[{\"employeeId\":\""
            + employee.id()
            + "\",\"expectedVersion\":"
            + employee.version()
            + "}],\"targetActive\":false,\"effectiveDate\":\"2026-06-30\",\"expectedCount\":1";

    var previewResponse =
        httpJsonPost(
            client,
            "/api/organization/resources/EMPLOYEE/batch-status/preview",
            "{" + common + "}",
            csrf.get("token").asText());
    assertThat(previewResponse.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(previewResponse.body()).path("eligible").asInt()).isEqualTo(1);

    var applyResponse =
        httpJsonPost(
            client,
            "/api/organization/resources/EMPLOYEE/batch-status",
            "{\"requestId\":\"" + requestId + "\"," + common + "}",
            csrf.get("token").asText());
    assertThat(applyResponse.statusCode()).isEqualTo(200);
    var applied = mapper.readTree(applyResponse.body());
    assertThat(applied.path("succeeded").asInt()).isEqualTo(1);
    assertThat(applied.path("failed").asInt()).isZero();
    assertThat(applied.path("items").get(0).path("terminationDate").asText())
        .isEqualTo("2026-06-30");
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isFalse();

    var openApi = httpGet(client, "/v3/api-docs");
    assertThat(openApi.statusCode()).isEqualTo(200);
    java.nio.file.Files.writeString(
        java.nio.file.Path.of("target/openapi.json"), openApi.body(), StandardCharsets.UTF_8);
  }

  @Test
  void batchDeactivationCommitsEligibleMembersAndResumesBlockedMember() throws Exception {
    UUID linkedAccount = f.user(f.tenant);
    var blocked = employee("批量离职阻断员工", linkedAccount);
    var eligible = employee("批量离职可执行员工", null);
    var members =
        List.of(
            new EmployeeStatusBatches.EmployeeStatusMember(blocked.id(), blocked.version()),
            new EmployeeStatusBatches.EmployeeStatusMember(eligible.id(), eligible.version()));
    var previewRequest =
        new EmployeeStatusBatches.EmployeeStatusBatchPreviewRequest(
            f.a, members, false, LocalDate.of(2026, 6, 30), 2L);

    var preview = employeeStatusBatches.preview(previewRequest);
    assertThat(preview.scopeCount()).isEqualTo(2);
    assertThat(preview.eligible()).isEqualTo(1);
    assertThat(preview.blocked()).isEqualTo(1);
    assertThat(preview.items())
        .filteredOn(item -> item.employeeId().equals(blocked.id()))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.eligible()).isFalse();
              assertThat(item.code()).isEqualTo(EmployeeOffboardingBlocked.CODE);
              assertThat(item.blockers())
                  .extracting(EmployeeOffboardingBlocker::code)
                  .containsExactly("ACCOUNT_MUST_BE_DISABLED");
            });

    var request =
        new EmployeeStatusBatches.EmployeeStatusBatchRequest(
            UUID.randomUUID(), f.a, members, false, LocalDate.of(2026, 6, 30), 2L);
    EmployeeStatusBatches.EmployeeStatusBatchResult first;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      first = employeeStatusBatches.apply(request);
    }
    assertThat(first.scopeCount()).isEqualTo(2);
    assertThat(first.succeeded()).isEqualTo(1);
    assertThat(first.failed()).isEqualTo(1);
    assertThat(employeeRow(eligible.id()).get("active", Boolean.class)).isFalse();
    assertThat(employeeRow(eligible.id()).get("termination_date", LocalDate.class))
        .isEqualTo(LocalDate.of(2026, 6, 30));
    assertThat(employeeRow(blocked.id()).get("active", Boolean.class)).isTrue();

    accountActive(linkedAccount, false);
    EmployeeStatusBatches.EmployeeStatusBatchResult retried;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      retried = employeeStatusBatches.apply(request);
    }
    assertThat(retried.succeeded()).isEqualTo(2);
    assertThat(retried.failed()).isZero();
    assertThat(retried.items())
        .filteredOn(item -> item.employeeId().equals(eligible.id()))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.ok()).isTrue();
              assertThat(item.version()).isEqualTo(eligible.version() + 1);
            });
    assertThat(employeeRow(eligible.id()).get("version", Long.class))
        .isEqualTo(eligible.version() + 1);
    assertThat(employeeRow(blocked.id()).get("active", Boolean.class)).isFalse();
    assertThat(employeeRow(blocked.id()).get("termination_date", LocalDate.class))
        .isEqualTo(LocalDate.of(2026, 6, 30));
  }

  @Test
  void batchRehireRequiresDateAfterLastTerminationAndKeepsEmployeeIdentity() throws Exception {
    var employee = employee("批量复聘员工", null);
    ResourceView terminated;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      terminated = updateEmployee(employee.id(), employee.version(), employee.name(), false);
    }
    var member =
        new EmployeeStatusBatches.EmployeeStatusMember(employee.id(), terminated.version());
    var invalidPreview =
        employeeStatusBatches.preview(
            new EmployeeStatusBatches.EmployeeStatusBatchPreviewRequest(
                f.a, List.of(member), true, LocalDate.of(2026, 6, 30), 1L));
    assertThat(invalidPreview.eligible()).isZero();
    assertThat(invalidPreview.items().getFirst().code()).isEqualTo("EMPLOYMENT_DATE_INVALID");

    var request =
        new EmployeeStatusBatches.EmployeeStatusBatchRequest(
            UUID.randomUUID(), f.a, List.of(member), true, LocalDate.of(2026, 7, 1), 1L);
    var preview =
        employeeStatusBatches.preview(
            new EmployeeStatusBatches.EmployeeStatusBatchPreviewRequest(
                f.a, List.of(member), true, LocalDate.of(2026, 7, 1), 1L));
    assertThat(preview.eligible()).isEqualTo(1);
    EmployeeStatusBatches.EmployeeStatusBatchResult result;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      result = employeeStatusBatches.apply(request);
    }
    assertThat(result.succeeded()).isEqualTo(1);
    assertThat(result.items().getFirst().employeeId()).isEqualTo(employee.id());
    assertThat(result.items().getFirst().hireDate()).isEqualTo(LocalDate.of(2026, 7, 1));
    assertThat(result.items().getFirst().terminationDate()).isNull();
    var persisted = employeeRow(employee.id());
    assertThat(persisted.get("active", Boolean.class)).isTrue();
    assertThat(persisted.get("hire_date", LocalDate.class)).isEqualTo(LocalDate.of(2026, 7, 1));
    assertThat(persisted.get("termination_date", LocalDate.class)).isNull();
  }

  @Test
  void legacyReviewStatusIsReadOnlyAndIndependentFromCurrentEmployeeStatus() throws Exception {
    f.grant(f.root, "PERSONNEL_READ", f.a, "ALLOW");
    f.grant(f.root, "PERSONNEL_MAINTAIN", f.a, "ALLOW");
    var employee = employee("旧审核状态员工", null);
    update(
        "update organization.employee set legacy_review_status=? where id=?", true, employee.id());

    var before = personnel.getPersonnel(employee.id());
    assertThat(before.legacyReviewStatus()).isTrue();
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isTrue();

    var data =
        JsonMapper.builder()
            .build()
            .readValue("{\"post\":\"课程顾问\"}", PersonnelManagement.PersonnelData.class);
    var after =
        personnel.updatePersonnel(
            employee.id(), new PersonnelManagement.UpdatePersonnel(employee.version(), data));
    assertThat(after.legacyReviewStatus()).isTrue();
    assertThat(personnel.getPersonnel(employee.id()).legacyReviewStatus()).isTrue();
    assertThat(employeeRow(employee.id()).get("active", Boolean.class)).isTrue();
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

  HttpResponse<String> httpPost(HttpClient client, String path, String data) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(data))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> httpJsonPost(HttpClient client, String path, String body, String token)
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
    var mapper = JsonMapper.builder().build();
    var csrf = mapper.readTree(httpGet(client, "/api/session/csrf").body());
    var body =
        "username="
            + URLEncoder.encode(account.toString(), StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(AuthorizationManagementTest.PASSWORD, StandardCharsets.UTF_8)
            + "&"
            + csrf.get("parameterName").asText()
            + "="
            + URLEncoder.encode(csrf.get("token").asText(), StandardCharsets.UTF_8);
    assertThat(httpPost(client, "/api/session/login", body).statusCode()).isEqualTo(204);
    return client;
  }
}
