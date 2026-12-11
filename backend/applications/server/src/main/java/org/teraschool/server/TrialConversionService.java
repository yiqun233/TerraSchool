package org.teraschool.server;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.TrialBookingCommands;
import org.teraschool.admissions.api.TrialBookingQueries;
import org.teraschool.admissions.api.TrialConflict;
import org.teraschool.admissions.api.TrialFingerprints;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentQueries;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 试听转报名：复用现有「客户转学员」与「报名登记」两条命令，不另写一套报名。
 *
 * <p>整段在同一租户事务内完成：客户转学员 → 登记报名 → 预约置 CONVERTED 并关联报名。 任一环节失败即整体回滚；同一 requestId
 * 重复提交由预约上的转化指纹识别，返回既有学员与报名。
 */
@Service
class TrialConversionService {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final TrialBookingCommands bookings;
  private final TrialBookingQueries bookingQueries;
  private final CustomerConversionService conversions;
  private final EnrollmentCommands enrollments;
  private final EnrollmentQueries enrollmentQueries;
  private final OrganizationQueries organization;

  TrialConversionService(
      CurrentActor actors,
      TenantTransactions tx,
      TrialBookingCommands bookings,
      TrialBookingQueries bookingQueries,
      CustomerConversionService conversions,
      EnrollmentCommands enrollments,
      EnrollmentQueries enrollmentQueries,
      OrganizationQueries organization) {
    this.actors = actors;
    this.tx = tx;
    this.bookings = bookings;
    this.bookingQueries = bookingQueries;
    this.conversions = conversions;
    this.enrollments = enrollments;
    this.enrollmentQueries = enrollmentQueries;
    this.organization = organization;
  }

  TrialConversionResult convert(UUID bookingId, ConvertTrialBooking command) {
    if (bookingId == null) throw new IllegalArgumentException("缺少预约标识");
    if (command == null || command.requestId() == null) {
      throw new IllegalArgumentException("缺少请求标识");
    }
    if (command.expectedVersion() == null) throw new IllegalArgumentException("需要预约版本号");
    if (command.expectedCustomerVersion() == null) {
      throw new IllegalArgumentException("需要客户版本号");
    }
    if (command.priceVersionId() == null) throw new IllegalArgumentException("缺少价格版本");
    if (command.enrolledOn() == null || command.enrolledOn().isBlank()) {
      throw new IllegalArgumentException("缺少报名日期");
    }
    var fingerprint =
        TrialFingerprints.of(
            bookingId,
            command.expectedVersion(),
            command.expectedCustomerVersion(),
            command.priceVersionId(),
            command.enrolledOn(),
            command.campusId(),
            command.studentName(),
            command.studentNameEnglish(),
            command.sex(),
            command.birthday(),
            command.certType(),
            command.certCode(),
            command.studentPhone(),
            command.email(),
            command.customerContactRelation(),
            command.confirmDuplicate());
    var scope = actors.requireAction("TRIAL_MAINTAIN");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          scope.tenantId(),
          () -> {
            var state =
                bookings.prepareConversion(bookingId, command.expectedVersion(), fingerprint);
            if (state.enrollmentId() != null) {
              var existing = enrollmentQueries.detail(state.enrollmentId());
              return new TrialConversionResult(
                  bookingQueries.detail(bookingId),
                  existing.studentId(),
                  existing.id(),
                  existing.enrollmentNo());
            }
            if (conversions.link(state.customerId()) != null) {
              throw new TrialConflict("TRIAL_CUSTOMER_ALREADY_STUDENT");
            }
            var conversionRequestId =
                derived(
                    scope.tenantId(),
                    scope.accountId(),
                    "trial-customer-conversion:",
                    command.requestId());
            var converted =
                conversions.convert(
                    state.customerId(),
                    new ConvertCustomerToStudent(
                        conversionRequestId,
                        command.expectedCustomerVersion(),
                        command.campusId(),
                        command.studentName(),
                        command.studentNameEnglish(),
                        command.sex(),
                        command.birthday(),
                        command.certType(),
                        command.certCode(),
                        command.studentPhone(),
                        command.email(),
                        command.customerContactRelation(),
                        command.confirmDuplicate()));
            var studentId = converted.conversion().studentId();
            var enrollmentRequestId =
                derived(
                    scope.tenantId(), scope.accountId(), "trial-enrollment:", command.requestId());
            var enrollment =
                enrollments.create(
                    new CreateEnrollment(
                        enrollmentRequestId,
                        studentId,
                        command.priceVersionId(),
                        command.enrolledOn().strip(),
                        null,
                        command.campusId(),
                        organization.employeeId(state.schoolId(), state.advisorId())));
            if (!state.schoolId().equals(enrollment.schoolId())) {
              throw new TrialConflict("TRIAL_ENROLLMENT_SCHOOL_MISMATCH");
            }
            var booking =
                bookings.completeConversion(
                    bookingId, enrollment.id(), command.requestId(), fingerprint);
            return new TrialConversionResult(
                booking, studentId, enrollment.id(), enrollment.enrollmentNo());
          });
    }
  }

  private static UUID derived(UUID tenant, UUID account, String prefix, UUID requestId) {
    return UUID.nameUUIDFromBytes(
        (prefix + tenant + ":" + account + ":" + requestId).getBytes(StandardCharsets.UTF_8));
  }
}
