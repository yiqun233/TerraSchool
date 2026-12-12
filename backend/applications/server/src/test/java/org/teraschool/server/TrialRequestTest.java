package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.admissions.api.Customer;
import org.teraschool.admissions.api.CustomerCommands;
import org.teraschool.admissions.api.TrialBooking;
import org.teraschool.admissions.api.TrialBookingQueries;
import org.teraschool.admissions.api.TrialCourse;
import org.teraschool.admissions.api.TrialCourseCommands;
import org.teraschool.admissions.api.TrialRequest;
import org.teraschool.admissions.api.TrialRequestCommands;
import org.teraschool.admissions.api.TrialRequestConflict;
import org.teraschool.admissions.api.TrialRequestQueries;
import org.teraschool.approval.api.ApprovalCommands;
import org.teraschool.approval.api.ApprovalQueries;
import org.teraschool.approval.api.ApprovalRequestView;
import org.teraschool.approval.api.DecideApproval;

/** 试听申请审批闭环：提交生成审批单、审批回写、撤回、批准后转预约与幂等。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TrialRequestTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      EMPLOYEE = UUID.randomUUID();

  @Autowired TrialRequestCommands requests;
  @Autowired TrialRequestQueries requestQueries;
  @Autowired TrialCourseCommands courses;
  @Autowired CustomerCommands customers;
  @Autowired TrialBookingQueries bookingQueries;
  @Autowired ApprovalCommands approvals;
  @Autowired ApprovalQueries approvalQueries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'试听申请机构')", TENANT);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'SCHOOL','试听申请学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    for (var user : List.of(ADMIN, APPROVER, OUTSIDER))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,'unused')",
          user,
          TENANT,
          "trial-request-" + user);
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id)"
            + " values (?,?,?,'试听申请顾问',?)",
        EMPLOYEE,
        TENANT,
        SCHOOL,
        ADMIN);
    for (var action :
        List.of(
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ",
            "TRIAL_READ",
            "TRIAL_MAINTAIN")) grant(ADMIN, action);
    for (var action : List.of("APPROVAL_READ", "APPROVAL_DECIDE")) grant(APPROVER, action);
    grant(OUTSIDER, "TRIAL_READ");
  }

  static void grant(UUID user, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW') on conflict do nothing",
        TENANT,
        user,
        SCHOOL,
        action);
  }

  static void as(UUID user, Runnable work) {
    as(
        user,
        () -> {
          work.run();
          return null;
        });
  }

  static <T> T as(UUID user, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(user), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  Customer freshCustomer() {
    var phone =
        String.format(
            Locale.ROOT,
            "138%08d",
            Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 100_000_000L));
    return as(
            ADMIN,
            () ->
                customers.create(
                    new CustomerCommands.CustomerCreate(
                        UUID.randomUUID(), SCHOOL, "试听申请家长", phone, null, null)))
        .customer();
  }

  TrialCourse freshCourse() {
    return as(
        ADMIN,
        () ->
            courses.create(
                new TrialCourseCommands.CreateTrialCourse(
                    UUID.randomUUID(),
                    SCHOOL,
                    "试听申请课程" + UUID.randomUUID().toString().substring(0, 6),
                    "数学",
                    60,
                    6)));
  }

  TrialRequest submit(Customer customer, UUID courseId) {
    return submit(UUID.randomUUID(), customer, courseId);
  }

  TrialRequest submit(UUID requestId, Customer customer, UUID courseId) {
    return as(
        ADMIN,
        () ->
            requests.create(
                new org.teraschool.admissions.api.CreateTrialRequest(
                    requestId,
                    SCHOOL,
                    customer.id(),
                    courseId,
                    LocalDate.of(2026, 3, 2),
                    "下午时段",
                    "第一次试听")));
  }

  ApprovalRequestView approvalOf(TrialRequest request) {
    return as(APPROVER, () -> approvalQueries.requests(SCHOOL, null)).stream()
        .filter(view -> view.id().equals(request.approvalId()))
        .findFirst()
        .orElseThrow();
  }

  ApprovalRequestView decide(TrialRequest request, String decision) {
    var current = approvalOf(request);
    return as(
        APPROVER,
        () ->
            approvals.decide(
                current.id(), new DecideApproval(current.version(), decision, "测试决定")));
  }

  TrialBooking convert(TrialRequest request, UUID courseId) {
    return as(
        ADMIN,
        () ->
            requests.convert(
                request.id(),
                new TrialRequestCommands.ConvertTrialRequest(
                    UUID.randomUUID(), courseId, "2026-03-09T10:00:00+08:00", null)));
  }

  @Test
  void submitCreatesPendingApprovalLinkedToRequest() {
    var customer = freshCustomer();
    var course = freshCourse();
    var created = submit(customer, course.id());
    assertThat(created.status()).isEqualTo("PENDING");
    assertThat(created.approvalId()).isNotNull();
    assertThat(created.bookingId()).isNull();
    assertThat(created.customerName()).isEqualTo("试听申请家长");
    assertThat(created.courseName()).isEqualTo(course.name());
    var approval = approvalOf(created);
    assertThat(approval.action()).isEqualTo("TRIAL_REQUEST");
    assertThat(approval.status()).isEqualTo("PENDING");
    assertThat(approval.trialRequestId()).isEqualTo(created.id());
    assertThat(approval.enrollmentId()).isNull();
    assertThat(approval.amount()).isNull();
    assertThat(approval.requestedBy()).isEqualTo(ADMIN);
    assertThat(approval.reason()).contains("2026-03-02").contains("下午时段");
  }

  @Test
  void sameRequestIdReplaysWithoutDuplicateApproval() throws Exception {
    var customer = freshCustomer();
    var course = freshCourse();
    var requestId = UUID.randomUUID();
    var first = submit(requestId, customer, course.id());
    var replay = submit(requestId, customer, course.id());
    assertThat(replay.id()).isEqualTo(first.id());
    assertThat(
            count(
                "select count(*) from approval.request where tenant_id=? and trial_request_id=?",
                TENANT,
                first.id()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    ADMIN,
                    () ->
                        requests.create(
                            new org.teraschool.admissions.api.CreateTrialRequest(
                                requestId,
                                SCHOOL,
                                customer.id(),
                                null,
                                LocalDate.of(2026, 3, 2),
                                "下午时段",
                                "第一次试听"))))
        .isInstanceOf(TrialRequestConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void secondPendingRequestForSameCustomerCourseIsRejected() {
    var customer = freshCustomer();
    var course = freshCourse();
    submit(customer, course.id());
    assertThatThrownBy(() -> submit(customer, course.id()))
        .isInstanceOf(TrialRequestConflict.class)
        .hasMessage("TRIAL_REQUEST_ALREADY_PENDING");
  }

  @Test
  void secondPendingRequestForAnotherCourseIsAllowed() {
    var customer = freshCustomer();
    var first = freshCourse();
    var second = freshCourse();
    var pending = submit(customer, first.id());
    var other = submit(customer, second.id());
    assertThat(other.status()).isEqualTo("PENDING");
    assertThat(other.id()).isNotEqualTo(pending.id());
    assertThat(as(ADMIN, () -> requestQueries.list(SCHOOL, "PENDING")))
        .extracting(TrialRequest::id)
        .contains(pending.id(), other.id());
  }

  @Test
  void approvalWritesBackStatusAndAudit() throws Exception {
    var customer = freshCustomer();
    var course = freshCourse();
    var request = submit(customer, course.id());
    var decided = decide(request, "APPROVED");
    assertThat(decided.status()).isEqualTo("APPROVED");
    assertThat(decided.decidedBy()).isEqualTo(APPROVER);
    assertThat(as(ADMIN, () -> requestQueries.detail(request.id())).status()).isEqualTo("APPROVED");
    assertThat(
            count(
                "select count(*) from audit.trial_event"
                    + " where trial_request_id=? and action='TRIAL_REQUEST_APPROVED'",
                request.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from approval.request where id=? and status='APPROVED'",
                request.approvalId()))
        .isEqualTo(1);
  }

  @Test
  void rejectionWritesBackStatus() throws Exception {
    var request = submit(freshCustomer(), freshCourse().id());
    var decided = decide(request, "REJECTED");
    assertThat(decided.status()).isEqualTo("REJECTED");
    assertThat(as(ADMIN, () -> requestQueries.detail(request.id())).status()).isEqualTo("REJECTED");
    assertThat(
            count(
                "select count(*) from audit.trial_event"
                    + " where trial_request_id=? and action='TRIAL_REQUEST_REJECTED'",
                request.id()))
        .isEqualTo(1);
  }

  @Test
  void cancelWithdrawsPendingApproval() throws Exception {
    var request = submit(freshCustomer(), freshCourse().id());
    var canceled = as(ADMIN, () -> requests.cancel(request.id(), request.version()));
    assertThat(canceled.status()).isEqualTo("CANCELED");
    assertThat(
            count(
                "select count(*) from approval.request where id=? and status='WITHDRAWN'",
                request.approvalId()))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from audit.trial_event"
                    + " where trial_request_id=? and action='TRIAL_REQUEST_CANCELED'",
                request.id()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                as(
                    APPROVER,
                    () ->
                        approvals.decide(
                            request.approvalId(),
                            new DecideApproval(
                                approvalOf(request).version(), "APPROVED", "迟到的同意"))))
        .isInstanceOf(org.teraschool.approval.api.ApprovalConflict.class);
  }

  @Test
  void convertRequiresApproval() {
    var request = submit(freshCustomer(), freshCourse().id());
    assertThatThrownBy(() -> convert(request, null))
        .isInstanceOf(TrialRequestConflict.class)
        .hasMessage("TRIAL_REQUEST_NOT_APPROVED");
  }

  @Test
  void approvedRequestConvertsToBookingWithIdempotentReplay() throws Exception {
    var customer = freshCustomer();
    var course = freshCourse();
    var request = submit(customer, course.id());
    decide(request, "APPROVED");
    var approved = as(ADMIN, () -> requestQueries.detail(request.id()));
    var convertRequestId = UUID.randomUUID();
    var scheduledAt = "2026-03-09T10:00:00+08:00";
    var command =
        new TrialRequestCommands.ConvertTrialRequest(
            convertRequestId, course.id(), scheduledAt, null);
    var booking = as(ADMIN, () -> requests.convert(request.id(), command));
    assertThat(booking.status()).isEqualTo("BOOKED");
    assertThat(booking.customerId()).isEqualTo(customer.id());
    assertThat(booking.trialCourseId()).isEqualTo(course.id());
    var replay = as(ADMIN, () -> requests.convert(request.id(), command));
    assertThat(replay.id()).isEqualTo(booking.id());
    var detail = as(ADMIN, () -> requestQueries.detail(request.id()));
    assertThat(detail.bookingId()).isEqualTo(booking.id());
    assertThat(detail.version()).isEqualTo(approved.version() + 1);
    assertThat(
            count(
                "select count(*) from audit.trial_event"
                    + " where trial_request_id=? and action='TRIAL_REQUEST_CONVERTED'",
                request.id()))
        .isEqualTo(1);
    assertThat(as(ADMIN, () -> bookingQueries.detail(booking.id())).id()).isEqualTo(booking.id());
  }

  @Test
  void outsiderWithoutMaintainPermissionCannotSubmit() {
    var customer = freshCustomer();
    var command =
        new org.teraschool.admissions.api.CreateTrialRequest(
            UUID.randomUUID(),
            SCHOOL,
            customer.id(),
            null,
            LocalDate.of(2026, 3, 2),
            "下午时段",
            "第一次试听");
    assertThatThrownBy(() -> as(OUTSIDER, () -> requests.create(command)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void listFiltersByStatus() {
    var request = submit(freshCustomer(), null);
    assertThat(as(ADMIN, () -> requestQueries.list(SCHOOL, "PENDING")))
        .extracting(TrialRequest::id)
        .contains(request.id());
    assertThat(as(ADMIN, () -> requestQueries.list(SCHOOL, "APPROVED")))
        .extracting(TrialRequest::id)
        .doesNotContain(request.id());
  }

  private static long count(String query, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }
}
