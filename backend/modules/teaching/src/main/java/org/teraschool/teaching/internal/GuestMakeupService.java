package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.finance.api.DifferenceLedger;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.ClassMemberView;
import org.teraschool.teaching.api.GuestMakeup;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 换课：原课次换出、同校同课程课次换入。
 *
 * <p>三件事贯穿始终：容量（可配置校验 + 专用动作的例外放行）、差价（按课次时长差乘单价登记 PENDING 资金差额，不动当天结算）、 原课关系（换出/换入课次、操作人、时间全部落库，见
 * teaching.lesson_makeup_guest）。
 */
@Service
class GuestMakeupService implements GuestMakeup {
  private static final String MAINTAIN = "TEACHING_MAINTAIN";
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final SchoolAccess schools;
  private final CurrentActor actors;
  private final TeachingLookups lookups;
  private final TeachingNotices notices;
  private final LessonPricing pricing;
  private final EnrollmentAccess enrollments;
  private final DifferenceLedger differences;

  GuestMakeupService(
      DSLContext sql,
      TenantTransactions tx,
      SchoolAccess schools,
      CurrentActor actors,
      TeachingLookups lookups,
      TeachingNotices notices,
      LessonPricing pricing,
      EnrollmentAccess enrollments,
      DifferenceLedger differences) {
    this.sql = sql;
    this.tx = tx;
    this.schools = schools;
    this.actors = actors;
    this.lookups = lookups;
    this.notices = notices;
    this.pricing = pricing;
    this.enrollments = enrollments;
    this.differences = differences;
  }

  @Override
  public GuestMakeupOptions options(UUID sourceLessonId) {
    var actor = actors.requireAction(MAINTAIN);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(MAINTAIN);
          var source = lesson(verified, sourceLessonId);
          var school = source.get("school_id", UUID.class);
          requireSource(source);
          var eligible = lookups.makeupEligible(sourceLessonId, null);
          var allowOverCapacity = hasOverCapacity(verified, school);
          if (eligible.isEmpty())
            return new GuestMakeupOptions(List.of(), List.of(), allowOverCapacity);
          var members =
              sql.fetch(
                      "select e.id,s.name from enrollment.enrollment e"
                          + " join archive.student s on s.id=e.student_id where e.id=any(cast(? as uuid[])) order by s.name,e.id",
                      (Object) eligible.toArray(UUID[]::new))
                  .map(
                      item ->
                          new ClassMemberView(
                              item.get("id", UUID.class),
                              item.get("name", String.class),
                              null,
                              "ACTIVE"));
          var now = LocalDateTime.now();
          var targets =
              sql.fetch(
                      "select l.id,c.name,l.lesson_date,l.starts_at,l.ends_at,l.hours,c.capacity,"
                          + "r.capacity as room_capacity,"
                          + "(select count(*) from teaching.attendance_roster ar where ar.lesson_id=l.id) as roster_size"
                          + " from teaching.lesson l join teaching.class c on c.id=l.class_id"
                          + " left join organization.room r on r.id=l.room_id"
                          + " where c.school_id=? and c.id<>? and c.status in ('ACTIVE','STARTED') and c.class_type<>'ONE_ON_ONE'"
                          + " and l.status='PUBLISHED' and l.curriculum_id=? and l.lesson_date>?"
                          + " and l.lesson_date+l.starts_at>?"
                          + " and not exists(select 1 from teaching.school_closure sc"
                          + " where sc.school_id=c.school_id and sc.closed_on=l.lesson_date and sc.active)"
                          + " and not exists(select 1 from teaching.lesson_makeup m where m.makeup_lesson_id=l.id)"
                          + " and not exists(select 1 from teaching.attendance a where a.lesson_id=l.id)"
                          + " order by l.lesson_date,l.starts_at,c.name,l.id limit 100",
                      school,
                      source.get("class_id", UUID.class),
                      source.get("curriculum_id", UUID.class),
                      source.get("lesson_date", LocalDate.class),
                      now)
                  .map(
                      item ->
                          new GuestMakeupLesson(
                              item.get("id", UUID.class),
                              item.get("name", String.class),
                              lookups.date(item.get("lesson_date", LocalDate.class)),
                              lookups.time(item.get("starts_at", LocalTime.class)),
                              lookups.time(item.get("ends_at", LocalTime.class)),
                              item.get("hours", BigDecimal.class),
                              capacity(
                                  item.get("capacity", Integer.class),
                                  item.get("room_capacity", Integer.class)),
                              Math.toIntExact(item.get("roster_size", Long.class))));
          return new GuestMakeupOptions(members, targets, allowOverCapacity);
        });
  }

  @Override
  public GuestMakeupReservation schedule(UUID sourceLessonId, ScheduleGuestMakeup command) {
    if (command == null
        || command.requestId() == null
        || command.targetLessonId() == null
        || command.enrollmentId() == null
        || command.reason() == null) throw new IllegalArgumentException("需要请求编号、换入课次、学员与原因");
    var reason = command.reason().strip();
    if (reason.isEmpty() || reason.length() > 200)
      throw new IllegalArgumentException("请填写 1 到 200 字的原因");
    var actor = actors.requireAction(MAINTAIN);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            var source = lesson(verified, sourceLessonId);
            var target = lesson(verified, command.targetLessonId());
            var school = source.get("school_id", UUID.class);
            if (!school.equals(target.get("school_id", UUID.class)))
              throw new AccessDeniedException("换课须安排在同一学校");
            if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
            var previous =
                sql.fetchOne(
                    "select source_lesson_id,target_lesson_id,enrollment_id,reason,hours_delta,amount_delta,over_capacity"
                        + " from teaching.lesson_makeup_guest where requested_by=? and request_id=?",
                    actor.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!sourceLessonId.equals(previous.get("source_lesson_id", UUID.class))
                  || !command.targetLessonId().equals(previous.get("target_lesson_id", UUID.class))
                  || !command.enrollmentId().equals(previous.get("enrollment_id", UUID.class))
                  || !reason.equals(previous.get("reason", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return new GuestMakeupReservation(
                  sourceLessonId,
                  command.targetLessonId(),
                  command.enrollmentId(),
                  previous.get("hours_delta", BigDecimal.class),
                  previous.get("amount_delta", BigDecimal.class),
                  previous.get("over_capacity", Boolean.class));
            }
            requireSource(source);
            var capacityCheck = swapCapacityCheck(school);
            var overCapacityAllowed = hasOverCapacity(verified, school);
            var slot =
                requireTarget(
                    source, target, command.enrollmentId(), capacityCheck, overCapacityAllowed);
            if (!lookups.makeupEligible(sourceLessonId, null).contains(command.enrollmentId()))
              throw new TeachingConflict("MAKEUP_ATTENDANCE_NOT_ELIGIBLE");
            var swapId = UUID.randomUUID();
            var sourceHours = source.get("hours", BigDecimal.class);
            var targetHours = target.get("hours", BigDecimal.class);
            var hoursDelta = targetHours.subtract(sourceHours);
            var quote =
                quoteDifference(
                    school, command.enrollmentId(), source, sourceHours, targetHours, hoursDelta);
            UUID differenceId = null;
            if (quote.amountDelta().signum() != 0) {
              differenceId =
                  differences.record(
                      new DifferenceLedger.RecordDifference(
                          school,
                          DifferenceLedger.LESSON_SWAP,
                          swapId,
                          command.enrollmentId(),
                          target.get("class_id", UUID.class),
                          period(source),
                          quote.amountDelta(),
                          hoursDelta,
                          "换课差额：换出 "
                              + lookups.date(source.get("lesson_date", LocalDate.class))
                              + " "
                              + sourceHours.toPlainString()
                              + "h → 换入 "
                              + lookups.date(target.get("lesson_date", LocalDate.class))
                              + " "
                              + targetHours.toPlainString()
                              + "h，单价 "
                              + quote.unitPrice().toPlainString()
                              + "（"
                              + quote.basisLabel()
                              + "）"));
            }
            sql.execute(
                "insert into teaching.lesson_makeup_guest(id,tenant_id,source_lesson_id,target_lesson_id,enrollment_id,"
                    + "requested_by,request_id,reason,over_capacity,capacity_snapshot,roster_snapshot,hours_delta,amount_delta,difference_id)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                swapId,
                actor.tenantId(),
                sourceLessonId,
                command.targetLessonId(),
                command.enrollmentId(),
                actor.accountId(),
                command.requestId(),
                reason,
                slot.overCapacity(),
                slot.capacity(),
                slot.rosterSize(),
                hoursDelta,
                quote.amountDelta(),
                differenceId);
            sql.execute(
                "update teaching.lesson set version=version+1 where id=?",
                command.targetLessonId());
            sql.execute(
                "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
                    + " values (?,?,'LESSON_SWAP_CREATED',?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                swapId,
                school,
                "source="
                    + sourceLessonId
                    + " target="
                    + command.targetLessonId()
                    + " enrollment="
                    + command.enrollmentId()
                    + " overCapacity="
                    + slot.overCapacity()
                    + " hoursDelta="
                    + hoursDelta.toPlainString()
                    + " amountDelta="
                    + quote.amountDelta().toPlainString(),
                RequestTrace.id());
            notices.send(
                verified,
                school,
                "LESSON_SWAP_BOOKED",
                "换课已安排",
                target.get("class_name", String.class)
                    + " "
                    + target.get("lesson_date", LocalDate.class)
                    + " "
                    + lookups.time(target.get("starts_at", LocalTime.class)),
                command.targetLessonId(),
                command.requestId().toString());
            return new GuestMakeupReservation(
                sourceLessonId,
                command.targetLessonId(),
                command.enrollmentId(),
                hoursDelta,
                quote.amountDelta(),
                slot.overCapacity());
          });
    }
  }

  /** 容量与时间冲突校验：容量校验可被学校策略关闭，也可由超额换课动作例外放行（必须留原因）。 */
  private Slot requireTarget(
      Record source,
      Record target,
      UUID enrollment,
      boolean capacityCheck,
      boolean overCapacityAllowed) {
    var targetId = target.get("id", UUID.class);
    var day = target.get("lesson_date", LocalDate.class);
    if (lookups.schoolClosed(target.get("school_id", UUID.class), day))
      throw new TeachingConflict("SCHOOL_CLOSED");
    var start = target.get("starts_at", LocalTime.class);
    var end = target.get("ends_at", LocalTime.class);
    if (source.get("class_id", UUID.class).equals(target.get("class_id", UUID.class))
        || !source.get("curriculum_id", UUID.class).equals(target.get("curriculum_id", UUID.class))
        || !day.isAfter(source.get("lesson_date", LocalDate.class))
        || !LocalDateTime.now().isBefore(LocalDateTime.of(day, start))
        || !"PUBLISHED".equals(target.get("status", String.class))
        || (!"ACTIVE".equals(target.get("class_status", String.class))
            && !"STARTED".equals(target.get("class_status", String.class)))
        || "ONE_ON_ONE".equals(target.get("class_type", String.class))
        || sql.fetchOne("select 1 from teaching.lesson_makeup where makeup_lesson_id=?", targetId)
            != null
        || sql.fetchOne("select 1 from teaching.attendance where lesson_id=?", targetId) != null)
      throw new TeachingConflict("MAKEUP_TARGET_NOT_AVAILABLE");
    var roster = lookups.attendanceRoster(targetId);
    if (roster.contains(enrollment)) throw new TeachingConflict("MAKEUP_TARGET_ALREADY_MEMBER");
    var capacity =
        capacity(target.get("capacity", Integer.class), target.get("room_capacity", Integer.class));
    var rosterSize = roster.size();
    var overCapacity = capacity != null && rosterSize >= capacity;
    if (overCapacity && capacityCheck && !overCapacityAllowed)
      throw new TeachingConflict("MAKEUP_TARGET_CAPACITY_REACHED");
    if (sql.fetchOne(
            "select 1 from teaching.occupied_lesson l join teaching.attendance_roster roster on roster.lesson_id=l.id"
                + " join enrollment.enrollment e on e.id=roster.enrollment_id"
                + " join enrollment.enrollment guest on guest.student_id=e.student_id and guest.id=?"
                + " where l.lesson_date=? and l.starts_at<? and l.ends_at>? limit 1",
            enrollment,
            day,
            end,
            start)
        != null) throw new TeachingConflict("STUDENT_CLASH");
    return new Slot(overCapacity, capacity, rosterSize);
  }

  /** 换课差价：时长差 × 单价。单价优先取该学员在换出课次的冻结结算快照，没有快照再取当前有效价， 并在台账原因里写明取值来源。时长相同则差额为 0，不写台账、不生成审批。 */
  private Quote quoteDifference(
      UUID school,
      UUID enrollmentId,
      Record source,
      BigDecimal sourceHours,
      BigDecimal targetHours,
      BigDecimal hoursDelta) {
    if (hoursDelta.signum() == 0) return new Quote(BigDecimal.ZERO, BigDecimal.ZERO, "时长相同，无差额");
    var enrollment = enrollments.require(enrollmentId);
    if (!school.equals(enrollment.schoolId())) throw new AccessDeniedException("报名不属于课次学校");
    var snapshot =
        sql.fetchOne(
            "select price_snapshot,hours_snapshot from teaching.lesson_settlement_basis"
                + " where lesson_id=? and enrollment_id=?",
            source.get("id", UUID.class),
            enrollmentId);
    BigDecimal unitPrice;
    String basisLabel;
    if (snapshot != null && snapshot.get("hours_snapshot", BigDecimal.class).signum() > 0) {
      unitPrice =
          snapshot
              .get("price_snapshot", BigDecimal.class)
              .divide(snapshot.get("hours_snapshot", BigDecimal.class), 6, RoundingMode.HALF_UP);
      basisLabel = "换出课次冻结结算快照";
    } else {
      var basis = pricing.currentBasis(enrollment, source.get("curriculum_id", UUID.class));
      if (basis == null) return new Quote(BigDecimal.ZERO, BigDecimal.ZERO, "无可用单价，差额未计价");
      unitPrice = basis.price().divide(basis.hours(), 6, RoundingMode.HALF_UP);
      basisLabel = "当前有效价";
    }
    return new Quote(
        unitPrice.multiply(hoursDelta).setScale(2, RoundingMode.HALF_UP), unitPrice, basisLabel);
  }

  /** 学校策略：换课容量校验是否开启，默认开启。 */
  private boolean swapCapacityCheck(UUID school) {
    var row =
        sql.fetchOne(
            "select swap_capacity_check from teaching.schedule_policy where school_id=?", school);
    return row == null || row.get("swap_capacity_check", Boolean.class) == null
        ? true
        : row.get("swap_capacity_check", Boolean.class);
  }

  /** 当前账号是否可超额换入；超额换入需要专用动作，不能靠 TEACHING_MAINTAIN 一把梭。 */
  private boolean hasOverCapacity(Actor actor, UUID school) {
    if (actor == null) return false;
    try {
      return actors
          .requireActionInTransaction("TEACHING_SWAP_OVERCAPACITY")
          .schools()
          .contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  /** 班额与教室容量的较小值；两者都未配置视为不限。 */
  private static Integer capacity(Integer classCapacity, Integer roomCapacity) {
    if (classCapacity == null) return roomCapacity;
    if (roomCapacity == null) return classCapacity;
    return Math.min(classCapacity, roomCapacity);
  }

  /** 台账财务月取换出课次所在月：差额随之在原月追加或冲减。 */
  private static String period(Record source) {
    return source.get("lesson_date", LocalDate.class).toString().substring(0, 7);
  }

  private void requireSource(Record source) {
    if (!"CLOSED".equals(source.get("status", String.class))
        && !("CANCELLED".equals(source.get("status", String.class))
            && source.get("closed_at") != null))
      throw new TeachingConflict("MAKEUP_SOURCE_NOT_CLOSED");
    if (sql.fetchOne(
            "select 1 from teaching.lesson_makeup_assignment where target_lesson_id=? and enrollment_id is null",
            source.get("id", UUID.class))
        != null) throw new TeachingConflict("MAKEUP_USE_ORIGINAL_LESSON");
  }

  private Record lesson(Actor actor, UUID id) {
    var row =
        sql.fetchOne(
            "select l.*,c.name as class_name,c.status as class_status,c.school_id,c.class_type,"
                + "c.capacity,r.capacity as room_capacity from teaching.lesson l join teaching.class c on c.id=l.class_id"
                + " left join organization.room r on r.id=l.room_id where l.id=?",
            id);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("课次不存在或不可访问");
    return row;
  }

  /** 目标课次的容量结论。 */
  private record Slot(boolean overCapacity, Integer capacity, int rosterSize) {}

  /** 差价计算结果：金额、套用的单价与该单价的来源说明。 */
  private record Quote(BigDecimal amountDelta, BigDecimal unitPrice, String basisLabel) {}
}
