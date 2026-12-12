package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.finance.api.DifferenceLedger;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.AttendanceInput;
import org.teraschool.teaching.api.LessonCorrections;
import org.teraschool.teaching.api.TeachingConflict;

@Service
class LessonCorrectionService implements LessonCorrections {
  private static final String READ = "TEACHING_READ";
  private static final String MAINTAIN = "TEACHING_MAINTAIN";
  private static final String RECORD = "ATTENDANCE_RECORD";
  private static final String REVIEW = "LESSON_CLOSE";
  private static final Set<String> STATUSES =
      Set.of("PRESENT", "LATE", "PARTIAL", "ABSENT", "LEAVE", "CANCELLED");

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final PeriodGate periods;
  private final DifferenceLedger differences;
  private final EnrollmentAccess enrollments;
  private final TeachingLookups lookups;
  private final LessonExceptions exceptions;
  private final LessonPricing pricing;
  private final TeachingAdmission admission;

  LessonCorrectionService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      PeriodGate periods,
      DifferenceLedger differences,
      EnrollmentAccess enrollments,
      TeachingLookups lookups,
      LessonExceptions exceptions,
      LessonPricing pricing,
      TeachingAdmission admission) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.periods = periods;
    this.differences = differences;
    this.enrollments = enrollments;
    this.lookups = lookups;
    this.exceptions = exceptions;
    this.pricing = pricing;
    this.admission = admission;
  }

  @Override
  public LessonCorrectionContext context(UUID lessonId) {
    var actor = actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var lesson = requireSettled(lessonId, actors.requireActionInTransaction(READ));
          var school = school(lesson);
          var canRequest =
              allowed(MAINTAIN, school)
                  && allowed(RECORD, school)
                  && schools.require(school).active();
          var canReview = allowed(REVIEW, school) && schools.require(school).active();
          var members =
              sql.fetch(
                      "select roster.enrollment_id,roster.status,roster.attended_minutes,s.name as student_name"
                          + " from (select a.enrollment_id,a.status,a.attended_minutes from teaching.effective_attendance a"
                          + " where a.lesson_id=? union all select i.enrollment_id,'CANCELLED',null"
                          + " from teaching.lesson_exception_impact i where i.lesson_id=? and ?='CANCELLED') roster"
                          + " join enrollment.enrollment e on e.id=roster.enrollment_id join archive.student s on s.id=e.student_id"
                          + " order by s.name,roster.enrollment_id",
                      lessonId,
                      lessonId,
                      lesson.get("status", String.class))
                  .map(
                      row ->
                          new CorrectionMember(
                              row.get("enrollment_id", UUID.class),
                              row.get("student_name", String.class),
                              row.get("status", String.class),
                              row.get("attended_minutes", Integer.class)));
          var period = period(lesson);
          var locked = locked(school, period);
          var history =
              sql.fetch(
                      "select x.*,s.name as student_name from teaching.lesson_correction x"
                          + " join enrollment.enrollment e on e.id=x.enrollment_id join archive.student s on s.id=e.student_id"
                          + " where x.lesson_id=? order by x.submitted_at desc,x.id desc limit 100",
                      lessonId)
                  .map(row -> entry(row, lesson, period, locked, canReview, actor.accountId()));
          return new LessonCorrectionContext(
              canRequest, cancelled(lesson), version(lesson), members, history);
        });
  }

  @Override
  public List<PendingLessonCorrection> pending(UUID schoolId) {
    var actor = actors.requireAction(REVIEW);
    return tx.execute(
        actor.tenantId(),
        () -> {
          if (!actors.requireActionInTransaction(REVIEW).schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的财务复核权限");
          var rows =
              sql.fetch(
                  "select x.*,l.lesson_date,l.starts_at,c.name as class_name,s.name as student_name"
                      + " from teaching.lesson_correction x join teaching.lesson l on l.id=x.lesson_id"
                      + " join teaching.class c on c.id=l.class_id join enrollment.enrollment e on e.id=x.enrollment_id"
                      + " join archive.student s on s.id=e.student_id where c.school_id=? and x.status='PENDING'"
                      + " order by x.submitted_at,x.id limit 100",
                  schoolId);
          var months =
              rows.map(row -> YearMonth.from(row.get("lesson_date", LocalDate.class))).stream()
                  .distinct()
                  .toList();
          var locked = periods.lockedMonths(schoolId, months);
          return rows.map(
              row -> {
                var date = row.get("lesson_date", LocalDate.class);
                var month = YearMonth.from(date);
                return new PendingLessonCorrection(
                    row.get("id", UUID.class),
                    row.get("lesson_id", UUID.class),
                    row.get("class_name", String.class),
                    date.toString(),
                    lookups.time(row.get("starts_at", LocalTime.class)),
                    row.get("student_name", String.class),
                    row.get("request_reason", String.class),
                    lookups.hours(
                        row.get("after_hours", BigDecimal.class)
                            .subtract(row.get("before_hours", BigDecimal.class))),
                    lookups.money(
                        row.get("after_amount", BigDecimal.class)
                            .subtract(row.get("before_amount", BigDecimal.class))),
                    month.toString(),
                    locked.contains(month));
              });
        });
  }

  @Override
  public LessonCorrectionPreview preview(UUID lessonId, PreviewLessonCorrection command) {
    validate(command);
    var actor = actors.requireAction(MAINTAIN);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var lesson = requestable(lessonId);
          checkVersion(lesson, command.expectedVersion());
          return plan(lesson, command).impact();
        });
  }

  @Override
  public LessonCorrectionEntry request(UUID lessonId, RequestLessonCorrection command) {
    if (command == null || command.requestId() == null || command.previewToken() == null)
      throw new IllegalArgumentException("需要请求编号与预览凭证");
    validate(command.change());
    var reason = reason(command.reason());
    var actor = actors.requireAction(MAINTAIN);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var lesson = requestable(lessonId);
            var previous =
                sql.fetchOne(
                    "select id,lesson_id,request_reason,preview_token,enrollment_id,after_status,"
                        + "after_minutes from teaching.lesson_correction where requested_by=? and request_id=?",
                    actor.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!lessonId.equals(previous.get("lesson_id", UUID.class))
                  || !reason.equals(previous.get("request_reason", String.class))
                  || !command.previewToken().equals(previous.get("preview_token", String.class))
                  || !command
                      .change()
                      .enrollmentId()
                      .equals(previous.get("enrollment_id", UUID.class))
                  || !command.change().status().equals(previous.get("after_status", String.class))
                  || !Objects.equals(
                      command.change().attendedMinutes(),
                      previous.get("after_minutes", Integer.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return result(previous.get("id", UUID.class), lesson, actor, false);
            }
            checkVersion(lesson, command.change().expectedVersion());
            var impact = plan(lesson, command.change()).impact();
            if (!impact.previewToken().equals(command.previewToken()))
              throw new TeachingConflict("CORRECTION_PREVIEW_CHANGED");
            if (sql.fetchOne(
                    "select 1 from teaching.lesson_correction where lesson_id=? and status='PENDING'",
                    lessonId)
                != null) throw new TeachingConflict("CORRECTION_ALREADY_PENDING");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.lesson_correction"
                    + " (id,tenant_id,lesson_id,enrollment_id,requested_by,request_id,request_reason,preview_token,"
                    + "before_status,after_status,before_minutes,after_minutes,before_hours,after_hours,before_amount,"
                    + "after_amount,before_makeup,after_makeup,rule_revision,pricing_source)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                lessonId,
                command.change().enrollmentId(),
                actor.accountId(),
                command.requestId(),
                reason,
                impact.previewToken(),
                impact.beforeStatus(),
                impact.afterStatus(),
                impact.beforeMinutes(),
                impact.afterMinutes(),
                new BigDecimal(impact.beforeHours()),
                new BigDecimal(impact.afterHours()),
                new BigDecimal(impact.beforeAmount()),
                new BigDecimal(impact.afterAmount()),
                impact.beforeMakeup(),
                impact.afterMakeup(),
                impact.ruleRevision(),
                impact.pricingSource());
            // 课次更正提交即登记财务差额（DEC-036）：财务独立复核后按原月追加金额与课时。
            var amountDelta =
                new BigDecimal(impact.afterAmount())
                    .subtract(new BigDecimal(impact.beforeAmount()));
            var hoursDelta =
                new BigDecimal(impact.afterHours()).subtract(new BigDecimal(impact.beforeHours()));
            if (amountDelta.signum() != 0 || hoursDelta.signum() != 0)
              differences.record(
                  new DifferenceLedger.RecordDifference(
                      school(lesson),
                      DifferenceLedger.LESSON_CORRECTION,
                      id,
                      command.change().enrollmentId(),
                      lesson.get("class_id", UUID.class),
                      period(lesson).toString(),
                      amountDelta,
                      hoursDelta,
                      "课次更正：" + reason));
            audit(actor, school(lesson), id, "LESSON_CORRECTION_REQUESTED", reason);
            return result(id, lesson, actor, false);
          });
    }
  }

  @Override
  public LessonCorrectionEntry review(
      UUID lessonId, UUID requestId, ReviewLessonCorrection command) {
    if (command == null || command.action() == null || requestId == null)
      throw new IllegalArgumentException("需要更正单与复核决定");
    var reason = reason(command.reason());
    var actor = actors.requireAction(REVIEW);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(REVIEW);
            var lesson = requireSettled(lessonId, verified);
            if (!schools.require(school(lesson)).active()) throw new AccessDeniedException("学校已停用");
            var request = correction(requestId, lessonId);
            if (actor.accountId().equals(request.get("requested_by", UUID.class)))
              throw new AccessDeniedException("更正申请人不能复核自己的申请");
            var next = command.action() == ReviewAction.APPROVE ? "APPLIED" : "REJECTED";
            if (!"PENDING".equals(request.get("status", String.class))) {
              if (next.equals(request.get("status", String.class))
                  && actor.accountId().equals(request.get("reviewed_by", UUID.class))
                  && reason.equals(request.get("review_reason", String.class)))
                return result(requestId, lesson, actor, false);
              throw new TeachingConflict("CORRECTION_ALREADY_REVIEWED");
            }
            if (command.action() == ReviewAction.APPROVE) apply(actor, lesson, request);
            sql.execute(
                "update teaching.lesson_correction set status=?,reviewed_by=?,review_reason=?,"
                    + "reviewed_at=clock_timestamp() where id=?",
                next,
                actor.accountId(),
                reason,
                requestId);
            if ("REJECTED".equals(next))
              differences.cancelPending(DifferenceLedger.LESSON_CORRECTION, requestId);
            audit(actor, school(lesson), requestId, "LESSON_CORRECTION_" + next, reason);
            return result(requestId, lesson, actor, false);
          });
    }
  }

  private void apply(Actor actor, Record lesson, Record correction) {
    var lessonId = lesson.get("id", UUID.class);
    var enrollment = correction.get("enrollment_id", UUID.class);
    var date = lesson.get("lesson_date", LocalDate.class);
    periods.requireOpen(school(lesson), date);
    var change =
        new PreviewLessonCorrection(
            version(lesson),
            enrollment,
            correction.get("after_status", String.class),
            correction.get("after_minutes", Integer.class));
    var plan = plan(lesson, change);
    var impact = plan.impact();
    if (!impact.previewToken().equals(correction.get("preview_token", String.class)))
      throw new TeachingConflict("CORRECTION_PREVIEW_CHANGED");
    if (plan.hoursDelta().signum() != 0 || plan.amountDelta().signum() != 0) {
      var basis = plan.basis();
      sql.execute(
          "insert into teaching.consumption(tenant_id,enrollment_id,lesson_id,hours,amount,"
              + " settlement_mode,price_snapshot,hours_snapshot,curriculum_id,source,correction_id)"
              + " values (?,?,?,?,?,?,?,?,?,'CORRECTION',?)",
          actor.tenantId(),
          enrollment,
          lessonId,
          plan.hoursDelta(),
          plan.amountDelta(),
          basis.mode(),
          basis.price(),
          basis.hours(),
          basis.curriculum(),
          correction.get("id", UUID.class));
    }
    sql.execute("update teaching.lesson set version=version+1 where id=?", lessonId);
  }

  private record Plan(
      LessonCorrectionPreview impact,
      LessonPricing.Basis basis,
      BigDecimal hoursDelta,
      BigDecimal amountDelta) {}

  private Plan plan(Record lesson, PreviewLessonCorrection change) {
    var id = lesson.get("id", UUID.class);
    var enrollmentId = change.enrollmentId();
    var attendance =
        sql.fetchOne(
            "select status,attended_minutes from teaching.effective_attendance"
                + " where lesson_id=? and enrollment_id=?",
            id,
            enrollmentId);
    var originalImpact =
        sql.fetchOne(
            "select makeup_allowed from teaching.lesson_exception_impact"
                + " where lesson_id=? and enrollment_id=?",
            id,
            enrollmentId);
    var cancelled = cancelled(lesson);
    if (cancelled
        ? originalImpact == null || !"CANCELLED".equals(change.status())
        : attendance == null || "CANCELLED".equals(change.status()))
      throw new TeachingConflict("CORRECTION_MEMBER_NOT_FOUND");
    var beforeStatus = cancelled ? "CANCELLED" : attendance.get("status", String.class);
    var beforeMinutes = cancelled ? null : attendance.get("attended_minutes", Integer.class);
    var before = pricing.netLesson(id, enrollmentId);
    var beforeHours = before.get("hours", BigDecimal.class);
    var beforeAmount = before.get("amount", BigDecimal.class);
    var latest =
        sql.fetchOne(
            "select after_makeup from teaching.lesson_correction where lesson_id=? and enrollment_id=?"
                + " and status='APPLIED' order by reviewed_at desc,id desc limit 1",
            id,
            enrollmentId);
    var makeupSource = lookups.makeupSources(id).forEnrollment(enrollmentId);
    var beforeMakeup =
        latest != null
            ? latest.get("after_makeup", Boolean.class)
            : originalImpact != null
                ? originalImpact.get("makeup_allowed", Boolean.class)
                : makeupSource == null
                    && ("ABSENT".equals(beforeStatus) || "LEAVE".equals(beforeStatus));
    var ruleId = lesson.get("exception_rule_id", UUID.class);
    var hours = lesson.get("hours", BigDecimal.class);
    var desiredHours = BigDecimal.ZERO;
    var afterMakeup = cancelled && beforeMakeup;
    var afterStatus = change.status();
    if ("PRESENT".equals(afterStatus)
        || "LATE".equals(afterStatus)
        || "PARTIAL".equals(afterStatus)) {
      // 迟到与出勤同价：整节课时；只有部分缺勤按实际出勤分钟折算。
      desiredHours = "PARTIAL".equals(afterStatus) ? partialHours(lesson, change, hours) : hours;
      if (makeupSource != null) {
        if (!lookups.makeupEligible(makeupSource.id(), id).contains(enrollmentId))
          throw new TeachingConflict("MAKEUP_ATTENDANCE_NOT_ELIGIBLE");
        desiredHours =
            desiredHours
                .min(makeupSource.hours())
                .subtract(pricing.lessonHours(makeupSource.id(), enrollmentId))
                .max(BigDecimal.ZERO);
      }
    } else if (!cancelled && makeupSource == null) {
      var outcome =
          exceptions.absenceOutcome(ruleId, hours, new AttendanceInput(enrollmentId, afterStatus));
      desiredHours = new BigDecimal(outcome.chargeHours());
      afterMakeup = outcome.makeupAllowed();
    }
    if (cancelled
        ? beforeHours.signum() == 0 && beforeAmount.signum() == 0
        : beforeStatus.equals(afterStatus)
            && Objects.equals(beforeMinutes, change.attendedMinutes()))
      throw new TeachingConflict("CORRECTION_NO_CHANGE");
    if ((beforeMakeup != afterMakeup || beforeHours.compareTo(desiredHours) != 0)
        && sql.fetchOne(
                "select 1 from teaching.lesson_makeup_assignment m join teaching.lesson l on l.id=m.target_lesson_id"
                    + " join teaching.effective_attendance a on a.lesson_id=l.id"
                    + " where m.source_lesson_id=? and (m.enrollment_id is null or m.enrollment_id=?)"
                    + " and a.enrollment_id=? and l.status in ('CONFIRMED','CLOSED')"
                    + " and a.status in ('PRESENT','LATE','PARTIAL') limit 1",
                id,
                enrollmentId,
                enrollmentId)
            != null) throw new TeachingConflict("CORRECTION_REVIEW_MAKEUP_FIRST");
    var enrollment = enrollments.require(enrollmentId);
    if (!school(lesson).equals(enrollment.schoolId())) throw new AccessDeniedException("报名不属于课次学校");
    var snapshot =
        sql.fetchOne(
            "select settlement_mode,price_snapshot,hours_snapshot,curriculum_id"
                + " from teaching.lesson_settlement_basis where lesson_id=? and enrollment_id=?",
            id,
            enrollmentId);
    var pricingSource = "AT_CLOSE";
    if (snapshot == null) {
      snapshot =
          sql.fetchOne(
              "select settlement_mode,price_snapshot,hours_snapshot,curriculum_id"
                  + " from teaching.consumption where lesson_id=? and enrollment_id=?"
                  + " order by (source='LESSON') desc,posted_at,id limit 1",
              id,
              enrollmentId);
      pricingSource = snapshot == null ? "CURRENT_ENROLLMENT" : "ORIGINAL_CHARGE";
    }
    var basis =
        snapshot == null
            ? pricing.currentBasis(enrollment, lesson.get("curriculum_id", UUID.class))
            : new LessonPricing.Basis(
                snapshot.get("settlement_mode", Integer.class),
                snapshot.get("curriculum_id", UUID.class),
                snapshot.get("price_snapshot", BigDecimal.class),
                snapshot.get("hours_snapshot", BigDecimal.class));
    var hoursDelta = desiredHours.subtract(beforeHours);
    if (hoursDelta.signum() != 0 && basis == null)
      throw new TeachingConflict("LESSON_PRICING_UNAVAILABLE");
    var desiredAmount = beforeAmount;
    if (hoursDelta.signum() < 0) {
      // 少扣时按该课已入账的单价冲回，保留原尾差及历史折扣。全量冲回的净额为零。
      desiredAmount =
          beforeAmount.multiply(desiredHours).divide(beforeHours, 2, RoundingMode.HALF_UP);
    } else if (hoursDelta.signum() > 0) {
      var date = lesson.get("lesson_date", LocalDate.class);
      if (enrollment.validUntil() != null && date.isAfter(enrollment.validUntil()))
        throw new TeachingConflict("ENROLLMENT_TERM_EXPIRED");
      if ("PRESENT".equals(afterStatus)
          || "LATE".equals(afterStatus)
          || "PARTIAL".equals(afterStatus))
        admission.requireLessonPayment(
            makeupSource == null ? lesson.get("class_id", UUID.class) : makeupSource.classId(),
            enrollmentId,
            date,
            id);
      desiredAmount =
          pricing
              .amount(enrollment, basis, desiredHours, beforeHours, beforeAmount, true)
              .max(beforeAmount);
    }
    var amountDelta = desiredAmount.subtract(beforeAmount);
    var beforeText = lookups.hours(beforeHours);
    var afterText = lookups.hours(desiredHours);
    var beforeMoney = lookups.money(beforeAmount);
    var afterMoney = lookups.money(desiredAmount);
    var revision = exceptions.ruleRevision(ruleId);
    var period = period(lesson);
    var token =
        LessonExceptions.hash(
            id
                + "|"
                + version(lesson)
                + "|"
                + enrollmentId
                + "|"
                + beforeStatus
                + "|"
                + beforeMinutes
                + "|"
                + afterStatus
                + "|"
                + change.attendedMinutes()
                + "|"
                + revision
                + "|"
                + beforeMakeup
                + "|"
                + afterMakeup
                + "|"
                + beforeText
                + "|"
                + afterText
                + "|"
                + beforeMoney
                + "|"
                + afterMoney
                + "|"
                + basis);
    var impact =
        new LessonCorrectionPreview(
            version(lesson),
            token,
            period.toString(),
            locked(school(lesson), period),
            revision,
            pricingSource,
            beforeStatus,
            beforeMinutes,
            afterStatus,
            change.attendedMinutes(),
            beforeText,
            afterText,
            beforeMoney,
            afterMoney,
            beforeMakeup,
            afterMakeup,
            lookups.hours(hoursDelta),
            lookups.money(amountDelta));
    return new Plan(impact, basis, hoursDelta, amountDelta);
  }

  private static BigDecimal partialHours(
      Record lesson, PreviewLessonCorrection change, BigDecimal hours) {
    var minutes =
        Duration.between(
                lesson.get("starts_at", LocalTime.class), lesson.get("ends_at", LocalTime.class))
            .toMinutes();
    if (change.attendedMinutes() <= 0 || change.attendedMinutes() >= minutes)
      throw new IllegalArgumentException("实际出勤分钟必须大于零且少于课次时长");
    var fraction =
        hours
            .multiply(BigDecimal.valueOf(change.attendedMinutes()))
            .divide(BigDecimal.valueOf(minutes), 2, RoundingMode.HALF_UP);
    if (fraction.signum() == 0) throw new TeachingConflict("PARTIAL_ATTENDANCE_TOO_SHORT_TO_BILL");
    return fraction;
  }

  private Record requestable(UUID id) {
    var lesson = requireSettled(id, actors.requireActionInTransaction(MAINTAIN));
    if (!schools.require(school(lesson)).active() || !allowed(RECORD, school(lesson)))
      throw new AccessDeniedException("无该学校的考勤更正权限");
    return lesson;
  }

  private Record requireSettled(UUID id, Actor actor) {
    var lesson =
        sql.fetchOne(
            "select l.*,c.school_id from teaching.lesson l"
                + " join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id where l.id=?",
            id);
    if (lesson == null || !actor.schools().contains(school(lesson)))
      throw new AccessDeniedException("课次不存在或不可访问");
    if (!"CLOSED".equals(lesson.get("status", String.class))
        && !(cancelled(lesson) && lesson.get("closed_at") != null))
      throw new TeachingConflict("CORRECTION_REQUIRES_SETTLEMENT");
    return lesson;
  }

  private boolean allowed(String action, UUID school) {
    try {
      return actors.requireActionInTransaction(action).schools().contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private Record correction(UUID id, UUID lessonId) {
    var row =
        sql.fetchOne(
            "select x.*,s.name as student_name from teaching.lesson_correction x"
                + " join enrollment.enrollment e on e.id=x.enrollment_id join archive.student s on s.id=e.student_id"
                + " where x.id=? and x.lesson_id=?",
            id,
            lessonId);
    if (row == null) throw new AccessDeniedException("更正单不存在或不可访问");
    return row;
  }

  private LessonCorrectionEntry result(
      UUID requestId, Record lesson, Actor actor, boolean canReview) {
    var period = period(lesson);
    return entry(
        correction(requestId, lesson.get("id", UUID.class)),
        lesson,
        period,
        locked(school(lesson), period),
        canReview,
        actor.accountId());
  }

  private LessonCorrectionEntry entry(
      Record row,
      Record lesson,
      YearMonth period,
      boolean locked,
      boolean canReview,
      UUID account) {
    var beforeHours = row.get("before_hours", BigDecimal.class);
    var afterHours = row.get("after_hours", BigDecimal.class);
    var beforeAmount = row.get("before_amount", BigDecimal.class);
    var afterAmount = row.get("after_amount", BigDecimal.class);
    var impact =
        new LessonCorrectionPreview(
            version(lesson),
            null,
            period.toString(),
            locked,
            row.get("rule_revision", Long.class),
            row.get("pricing_source", String.class),
            row.get("before_status", String.class),
            row.get("before_minutes", Integer.class),
            row.get("after_status", String.class),
            row.get("after_minutes", Integer.class),
            lookups.hours(beforeHours),
            lookups.hours(afterHours),
            lookups.money(beforeAmount),
            lookups.money(afterAmount),
            row.get("before_makeup", Boolean.class),
            row.get("after_makeup", Boolean.class),
            lookups.hours(afterHours.subtract(beforeHours)),
            lookups.money(afterAmount.subtract(beforeAmount)));
    var applicant = row.get("requested_by", UUID.class);
    var status = row.get("status", String.class);
    var reviewed = row.get("reviewed_at", OffsetDateTime.class);
    return new LessonCorrectionEntry(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("student_name", String.class),
        status,
        row.get("request_reason", String.class),
        row.get("review_reason", String.class),
        applicant,
        row.get("reviewed_by", UUID.class),
        row.get("submitted_at", OffsetDateTime.class).toInstant().toString(),
        reviewed == null ? null : reviewed.toInstant().toString(),
        canReview && "PENDING".equals(status) && !applicant.equals(account),
        impact);
  }

  private void audit(Actor actor, UUID schoolId, UUID id, String action, String reason) {
    sql.execute(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        id,
        schoolId,
        reason,
        RequestTrace.id());
  }

  private static void validate(PreviewLessonCorrection command) {
    if (command == null
        || command.expectedVersion() == null
        || command.enrollmentId() == null
        || command.status() == null
        || !STATUSES.contains(command.status())
        || ("PARTIAL".equals(command.status()) != (command.attendedMinutes() != null)))
      throw new IllegalArgumentException("需要版本、报名和考勤，部分缺勤需要出勤分钟");
  }

  private static String reason(String input) {
    if (input == null || input.isBlank() || input.strip().length() > 200)
      throw new IllegalArgumentException("请填写 1 到 200 字的原因");
    return input.strip();
  }

  private static void checkVersion(Record lesson, Long version) {
    if (!Objects.equals(version, lesson.get("version", Long.class)))
      throw new TeachingConflict("VERSION_CONFLICT");
  }

  private static boolean cancelled(Record lesson) {
    return "CANCELLED".equals(lesson.get("status", String.class));
  }

  private static long version(Record lesson) {
    return lesson.get("version", Long.class);
  }

  private static UUID school(Record lesson) {
    return lesson.get("school_id", UUID.class);
  }

  private static YearMonth period(Record lesson) {
    return YearMonth.from(lesson.get("lesson_date", LocalDate.class));
  }

  private boolean locked(UUID schoolId, YearMonth period) {
    return periods.lockedMonths(schoolId, List.of(period)).contains(period);
  }
}
