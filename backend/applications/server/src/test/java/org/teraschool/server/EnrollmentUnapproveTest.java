package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.activateTestClass;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.*;
import org.teraschool.finance.api.*;
import org.teraschool.funds.api.*;
import org.teraschool.teaching.api.*;
import tools.jackson.databind.json.JsonMapper;

/** D11-02 报名反审核：阻塞口径、回退、幂等与权限。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EnrollmentUnapproveTest {
  @org.springframework.beans.factory.annotation.Autowired
  org.teraschool.approval.api.ApprovalCommands cashApprovals;

  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      LOCKER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  static final String LOGIN_SUFFIX = UUID.randomUUID().toString().substring(0, 8);

  @LocalServerPort int port;
  @Autowired EnrollmentCommands enrollments;
  @Autowired FundsCommands funds;
  @Autowired FundsQueries fundsQueries;
  @Autowired TeachingCommands teaching;
  @Autowired PeriodCommands periods;
  @Autowired org.jooq.DSLContext sql;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "反审核机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "反审核学校");
    EngineeringTest.seedExplicitApprovalPolicy(TENANT, SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'反审核课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'反审核产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                OPS, "unapprove-ops-" + LOGIN_SUFFIX,
                READER, "unapprove-reader-" + LOGIN_SUFFIX,
                LOCKER, "unapprove-locker-" + LOGIN_SUFFIX)
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "ENROLLMENT_APPROVE",
          "ENROLLMENT_UNAPPROVE",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE",
          "TEACHING_READ",
          "TEACHING_MAINTAIN",
          "ATTENDANCE_RECORD",
          "LESSON_CLOSE",
          "REFUND_READ",
          "REFUND_APPLY",
          "REFUND_CANCEL",
          "REFUND_PAY"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'ENROLLMENT_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    // 锁月与解锁需要独立的财务期间动作，不复用反审核账号的授权。
    for (var action : new String[] {"PERIOD_LOCK", "PERIOD_UNLOCK", "ENROLLMENT_READ"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          LOCKER,
          SCHOOL,
          action);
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

  UUID freshStudent() {
    var id = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          id,
          TENANT,
          "U" + id.toString().replace("-", "").substring(0, 8),
          "反审核学员" + id.toString().substring(0, 4),
          "FEMALE",
          SCHOOL);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  EnrollmentView activeEnrollment(UUID student) {
    var created =
        asActor(
            OPS,
            () ->
                enrollments.create(
                    new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10")));
    return asActor(
        OPS, () -> enrollments.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  Receipt receipt(UUID student, String amount) {
    return asActor(
        OPS,
        () ->
            funds.createReceipt(
                new CreateReceipt(
                    UUID.randomUUID(), SCHOOL, student, amount, "CASH", "2026-02-10")));
  }

  EnrollmentView unapprove(UUID id, UUID requestId, String reason) {
    return asActor(
        OPS, () -> enrollments.unapprove(id, new UnapproveEnrollment(requestId, reason)));
  }

  static long auditCount(UUID enrollmentId, String action) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.enrollment_event where resource_id=? and action=?")) {
      s.setObject(1, enrollmentId);
      s.setString(2, action);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  static String auditChangedFields(UUID enrollmentId, String action) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select changed_fields from audit.enrollment_event where resource_id=? and action=?")) {
      s.setObject(1, enrollmentId);
      s.setString(2, action);
      var r = s.executeQuery();
      return r.next() ? r.getString(1) : null;
    }
  }

  @Test
  void unapproveReturnsToPendingAuditWithAuditAndReplay() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var requestId = UUID.randomUUID();

    var pending = unapprove(enrollment.id(), requestId, "录错价格需重审");
    assertThat(pending.status()).isEqualTo("PENDING_AUDIT");
    assertThat(pending.version()).isEqualTo(enrollment.version() + 1);
    assertThat(pending.netAmount()).isEqualTo("1000.00");
    assertThat(auditCount(enrollment.id(), "ENROLLMENT_UNAPPROVED")).isEqualTo(1);
    assertThat(auditChangedFields(enrollment.id(), "ENROLLMENT_UNAPPROVED"))
        .contains("ACTIVE->PENDING_AUDIT", "录错价格需重审");

    // 同一个 requestId 重放只返回当前视图，不再改状态、不再写审计。
    var replay = unapprove(enrollment.id(), requestId, "录错价格需重审");
    assertThat(replay.status()).isEqualTo("PENDING_AUDIT");
    assertThat(replay.version()).isEqualTo(pending.version());
    assertThat(auditCount(enrollment.id(), "ENROLLMENT_UNAPPROVED")).isEqualTo(1);

    assertThatThrownBy(() -> unapprove(enrollment.id(), UUID.randomUUID(), "重复反审核"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_NOT_ACTIVE");

    // 退回到待审核后可以再次审核，版本继续递增。
    var approved =
        asActor(
            OPS, () -> enrollments.approve(pending.id(), new EnrollmentVersion(pending.version())));
    assertThat(approved.status()).isEqualTo("ACTIVE");
  }

  @Test
  void activeAllocationBlocksUntilReleased() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    var allocation =
        asActor(
            OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));

    assertThatThrownBy(() -> unapprove(enrollment.id(), UUID.randomUUID(), "有分配"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_HAS_ALLOCATION");

    asActor(OPS, () -> funds.releaseAllocation(allocation.id()));
    var pending = unapprove(enrollment.id(), UUID.randomUUID(), "释放后反审核");
    assertThat(pending.status()).isEqualTo("PENDING_AUDIT");
  }

  @Test
  void activeReservationBlocksUntilCashRefundCancelled() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));
    asActor(
        OPS,
        () ->
            funds.cancelHoursAndReturnToAccount(
                enrollment.id(),
                new CancelHoursAndReturnCommand(UUID.randomUUID(), "2.00", "部分退课", null)));
    var prepared =
        asActor(
            OPS,
            () ->
                funds.prepareCashRefund(
                    new PrepareCashRefund(
                        UUID.randomUUID(),
                        enrollment.id(),
                        "200.00",
                        RefundFixture.approved(
                            cashApprovals, TENANT, SCHOOL, enrollment.id(), "200.00"))));

    // 退课时重平衡会留下 ACTIVE 分配；先释放分配，才能单独验证预占这一阻塞项。
    for (var allocation : asActor(OPS, () -> fundsQueries.allocations(enrollment.id())))
      if ("ACTIVE".equals(allocation.status()))
        asActor(OPS, () -> funds.releaseAllocation(allocation.id()));

    assertThatThrownBy(() -> unapprove(enrollment.id(), UUID.randomUUID(), "有预占"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_HAS_RESERVATION");

    asActor(OPS, () -> funds.cancelCashRefund(prepared.id(), new FundsVersion(prepared.version())));
    assertThat(unapprove(enrollment.id(), UUID.randomUUID(), "取消预占后反审核").status())
        .isEqualTo("PENDING_AUDIT");
  }

  @Test
  void classMembershipBlocksUnapprove() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var classView =
        asActor(
            OPS,
            () ->
                teaching.createClass(
                    new CreateClass(
                        UUID.randomUUID(), SCHOOL, CURRICULUM, "反审核班" + UUID.randomUUID())));
    activateTestClass(classView.id());
    asActor(OPS, () -> teaching.addMember(classView.id(), new AddClassMember(enrollment.id())));

    assertThatThrownBy(() -> unapprove(enrollment.id(), UUID.randomUUID(), "已进班"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_IN_CLASS");
  }

  @Test
  void consumptionBlocksUnapprove() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    update(
        "insert into teaching.consumption(tenant_id,enrollment_id,lesson_id,hours,amount,"
            + "settlement_mode,price_snapshot,hours_snapshot) values (?,?,null,2.00,200.00,1,1000.00,10.00)",
        TENANT,
        enrollment.id());

    assertThatThrownBy(() -> unapprove(enrollment.id(), UUID.randomUUID(), "已消费"))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_HAS_CONSUMPTION");
  }

  @Test
  void requiresUnapprovePermission() {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);

    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        enrollments.unapprove(
                            enrollment.id(), new UnapproveEnrollment(UUID.randomUUID(), "越权"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  /** D06：已锁月不能反审核，拒绝时报名仍是已审核；解锁后同一报名可以反审核。 */
  @Test
  void lockedPeriodBlocksUnapproveUntilUnlocked() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var period = YearMonth.now(ZoneId.of("Asia/Shanghai")).toString();
    asActor(LOCKER, () -> periods.lock(SCHOOL, new LockPeriod(SCHOOL, period, "D06 锁月", null)));
    try {
      assertThatThrownBy(() -> unapprove(enrollment.id(), UUID.randomUUID(), "锁月反审核"))
          .isInstanceOf(PeriodConflict.class)
          .hasMessage("PERIOD_LOCKED");
      assertThat(statusOf(enrollment.id())).isEqualTo("ACTIVE");
    } finally {
      // 本类用例共享同一学校：用管理员 SQL 直接恢复开放状态，避开“锁月人与解锁人必须不同”
      // 的人事规则，避免清理失败后把当前月锁死、连带其余用例报 PERIOD_LOCKED。
      update(
          "update finance.period set status='OPEN',locked_at=null,locked_by=null"
              + " where school_id=? and period=?",
          SCHOOL,
          period);
    }
    assertThat(unapprove(enrollment.id(), UUID.randomUUID(), "解锁后反审核").status())
        .isEqualTo("PENDING_AUDIT");
  }

  static String statusOf(UUID enrollmentId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select status from enrollment.enrollment where id=?")) {
      s.setObject(1, enrollmentId);
      var r = s.executeQuery();
      r.next();
      return r.getString(1);
    }
  }

  @Test
  void httpConflictExposesStableCode() throws Exception {
    var student = freshStudent();
    var enrollment = activeEnrollment(student);
    var receipt = receipt(student, "1000");
    asActor(OPS, () -> funds.allocate(new AllocateReceipt(receipt.id(), enrollment.id(), "1000")));

    var mapper = JsonMapper.builder().build();
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var csrf = mapper.readTree(get(client, "/api/session/csrf").body());
    var token = csrf.get("token").asText();
    var login =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-CSRF-TOKEN", token)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "username=unapprove-ops-" + LOGIN_SUFFIX + "&password=" + PASSWORD))
            .build();
    assertThat(client.send(login, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(204);
    // 登录会轮换会话，CSRF 令牌必须重新获取后再提交。
    token = mapper.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var body =
        mapper.writeValueAsString(
            Map.of("requestId", UUID.randomUUID().toString(), "reason", "HTTP 阻塞"));
    var response =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + port
                            + "/api/enrollment/enrollments/"
                            + enrollment.id()
                            + "/unapprove"))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", token)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(409);
    assertThat(mapper.readTree(response.body()).get("code").asText())
        .isEqualTo("ENROLLMENT_HAS_ALLOCATION");
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
