package org.teraschool.teaching.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.TeacherLeaveOperations;
import org.teraschool.teaching.api.TeacherSelfUnavailableException;
import org.teraschool.teaching.api.TeachingConflict;

/**
 * 教师休假审批与活动酬劳（F16-01/F16-02）。
 *
 * <p>休假申请先落 PENDING；审批通过时按天写入 {@code teaching.resource_block}，自动排课即按“教师不可用”
 * 阻断或告警，审批撤销时把这些占用逐条软撤销，状态与占用始终同进同退。额度按教师+年度+类型维护， 未维护额度时不校验余额。活动与非教务课时登记时同样形成占用，并按小时或固定额计算酬劳与有效课时。
 *
 * <p>教务读用 TEACHING_READ 的学校范围，写用 TEACHING_MAINTAIN，先取机构锁再复核。教师本人只持 TEACHING_SELF_READ
 * 时，可以登记和查看自己的休假与余额：teacherId 省略即取当前账号关联的教师档案， 显式指定别的教师必须另有 TEACHING_MAINTAIN；账号没有关联教师时直接
 * 403。审批与额度维护仍只对教务开放。
 *
 * <p>所有写入按“请求号 + 完整指纹”幂等：原样重试返回首次结果，同一请求号换了事实直接报 IDEMPOTENCY_MISMATCH。
 */
@Service
class TeacherLeaveService implements TeacherLeaveOperations {
  private static final List<String> LEAVE_TYPES = List.of("PERSONAL", "SICK", "ANNUAL", "OTHER");
  private static final Map<String, String> LEAVE_LABELS =
      Map.of("PERSONAL", "事假", "SICK", "病假", "ANNUAL", "年假", "OTHER", "其他");
  private static final List<String> ACTIVITY_TYPES =
      List.of("TRAINING", "MEETING", "DUTY", "OTHER");
  private static final Map<String, String> ACTIVITY_LABELS =
      Map.of("TRAINING", "培训", "MEETING", "会议", "DUTY", "值勤", "OTHER", "其他");
  private static final List<String> LEAVE_STATUSES =
      List.of("PENDING", "APPROVED", "REJECTED", "CANCELLED");
  private static final int MAX_RANGE_DAYS = 366;
  private static final int MAX_LIST = 500;
  private static final int MAX_REASON = 200;
  private static final int MAX_TITLE = 100;
  private static final BigDecimal THIRTY_MINUTES = new BigDecimal("0.5");
  private static final LocalTime DAY_START = LocalTime.MIDNIGHT;
  private static final LocalTime DAY_END = LocalTime.of(23, 59);
  private static final String MAINTAIN = "TEACHING_MAINTAIN";
  private static final String READ = "TEACHING_READ";
  private static final String SELF = "TEACHING_SELF_READ";
  private static final String RESOURCE = "TEACHING";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final TeachingClock clock;

  TeacherLeaveService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      TeachingClock clock) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.clock = clock;
  }

  @Override
  public List<TeacherLeaveView> leaves(
      UUID schoolId, String fromText, String toText, String statusText, UUID teacherId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (schoolWideRead()) {
        var scope = actors.requireResourceScope(RESOURCE);
        return tx.execute(
            scope.tenantId(),
            () -> {
              requireReadable(actors.requireResourceScopeInTransaction(RESOURCE), schoolId);
              return leavesOf(scope.tenantId(), schoolId, teacherId, fromText, toText, statusText);
            });
      }
      // 只有 TEACHING_SELF_READ 的教师本人：只能看自己的休假，teacherId 省略即本人。
      var self = actors.requireAction(SELF);
      return tx.execute(
          self.tenantId(),
          () -> {
            var own = selfTeacherId(actors.requireActionInTransaction(SELF), schoolId, teacherId);
            return leavesOf(self.tenantId(), schoolId, own, fromText, toText, statusText);
          });
    }
  }

  /** 按教师过滤的休假列表；学校范围由调用方先校验。 */
  private List<TeacherLeaveView> leavesOf(
      UUID tenantId,
      UUID schoolId,
      UUID teacherId,
      String fromText,
      String toText,
      String statusText) {
    var from = fromText == null || fromText.isBlank() ? clock.today() : date(fromText, "开始日期");
    var to = toText == null || toText.isBlank() ? from.plusDays(60) : date(toText, "结束日期");
    requireRange(from, to);
    var status =
        statusText == null || statusText.isBlank()
            ? null
            : statusText.strip().toUpperCase(Locale.ROOT);
    if (status != null && !LEAVE_STATUSES.contains(status))
      throw new IllegalArgumentException("休假状态无效");
    var sqlText =
        new StringBuilder(
                "select l.id,l.school_id,l.teacher_id,t.name as teacher_name,l.leave_type,")
            .append("l.starts_on,l.ends_on,l.starts_at,l.ends_at,l.reason,l.status,")
            .append("l.decided_by,l.decided_at,l.decision_note,l.occupancy_block_ids,")
            .append("l.created_at,l.version from teaching.teacher_leave_request l")
            .append(" join organization.teacher t on t.id=l.teacher_id")
            .append(" where l.tenant_id=? and l.school_id=? and l.ends_on>=? and l.starts_on<=?");
    var params = new ArrayList<Object>();
    params.add(tenantId);
    params.add(schoolId);
    params.add(from);
    params.add(to);
    if (status != null) {
      sqlText.append(" and l.status=?");
      params.add(status);
    }
    if (teacherId != null) {
      sqlText.append(" and l.teacher_id=?");
      params.add(teacherId);
    }
    sqlText.append(" order by l.starts_on desc,l.created_at desc,l.id limit ?");
    params.add(MAX_LIST);
    var out = new ArrayList<TeacherLeaveView>();
    for (var row : sql.fetch(sqlText.toString(), params.toArray())) out.add(leaveView(row));
    return List.copyOf(out);
  }

  @Override
  public TeacherLeaveView submitLeave(CreateTeacherLeave command) {
    if (command == null) throw new IllegalArgumentException("需要休假申请");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var leaveType = leaveType(command.leaveType());
    var startsOn = date(command.startsOn(), "开始日期");
    var endsOn =
        command.endsOn() == null || command.endsOn().isBlank()
            ? startsOn
            : date(command.endsOn(), "结束日期");
    if (endsOn.isBefore(startsOn)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(startsOn, endsOn) > MAX_RANGE_DAYS)
      throw new IllegalArgumentException("单次休假最多 " + MAX_RANGE_DAYS + " 天");
    var halfDay = command.startsAt() != null || command.endsAt() != null;
    if (halfDay && !startsOn.equals(endsOn)) throw new IllegalArgumentException("跨天休假必须整日，不能指定时间");
    var leaveStartsAt = halfDay ? time(command.startsAt(), "开始时间") : null;
    var leaveEndsAt = halfDay ? time(command.endsAt(), "结束时间") : null;
    if (halfDay && !leaveEndsAt.isAfter(leaveStartsAt))
      throw new IllegalArgumentException("结束时间必须晚于开始时间");
    var reason = requiredTrim(command.reason(), MAX_REASON, "休假原因");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      // teacherId 省略时取当前账号关联的教师；显式指定别人必须另有教务维护权限。
      var maintainer = actors.permissions().grantedActions().contains(MAINTAIN);
      var scope = maintainer ? actors.requireAction(MAINTAIN) : actors.requireAction(SELF);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified =
                maintainer
                    ? actors.requireActionInTransaction(MAINTAIN)
                    : actors.requireActionInTransaction(SELF);
            final UUID teacherId;
            if (maintainer) {
              requireWritableSchool(verified, command.schoolId());
              teacherId =
                  command.teacherId() == null
                      ? selfTeacherId(verified, command.schoolId(), null)
                      : command.teacherId();
            } else {
              teacherId = selfTeacherId(verified, command.schoolId(), command.teacherId());
              if (!schools.require(command.schoolId()).active())
                throw new AccessDeniedException("学校已停用，不能登记本人休假");
            }
            requireTeacherInSchool(command.schoolId(), teacherId);
            var fingerprint =
                fingerprint(
                    "teacher-leave",
                    command.schoolId(),
                    teacherId,
                    leaveType,
                    startsOn,
                    endsOn,
                    leaveStartsAt,
                    leaveEndsAt,
                    reason);
            var replayed =
                sql.fetchOne(
                    "select id,fingerprint from teaching.teacher_leave_request"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (replayed != null) {
              if (!fingerprint.equals(replayed.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return leaveView(leaveRow(replayed.get("id", UUID.class)));
            }
            requireNoLeaveOverlap(verified.tenantId(), teacherId, startsOn, endsOn);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.teacher_leave_request"
                    + "(id,tenant_id,school_id,teacher_id,leave_type,starts_on,ends_on,starts_at,ends_at,reason,"
                    + "status,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,?,?,'PENDING',?,?,?)",
                id,
                verified.tenantId(),
                command.schoolId(),
                teacherId,
                leaveType,
                startsOn,
                endsOn,
                leaveStartsAt == null ? null : Time.valueOf(leaveStartsAt),
                leaveEndsAt == null ? null : Time.valueOf(leaveEndsAt),
                reason,
                verified.accountId(),
                command.requestId(),
                fingerprint);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_LEAVE_REQUESTED",
                id,
                command.schoolId(),
                "type=" + leaveType + ";days=" + leaveDays(startsOn, endsOn, leaveStartsAt));
            return leaveView(leaveRow(id));
          });
    }
  }

  @Override
  public TeacherLeaveView decideLeave(UUID id, DecideTeacherLeave command) {
    if (id == null) throw new IllegalArgumentException("需要休假申请编号");
    if (command == null) throw new IllegalArgumentException("需要审批决定");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var decision = decision(command.decision());
    var note = trim(command.note(), MAX_REASON);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            var row = lockedLeave(verified.tenantId(), id);
            requireWritableSchool(verified, row.get("school_id", UUID.class));
            var fingerprint = fingerprint("teacher-leave-decision", id, decision, note);
            if (command.requestId().equals(row.get("decision_request_id", UUID.class))) {
              if (!fingerprint.equals(row.get("decision_fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return leaveView(leaveRow(id));
            }
            var status = row.get("status", String.class);
            List<UUID> blocks = uuidArray(row, "occupancy_block_ids");
            if ("PENDING".equals(status)) {
              if ("APPROVED".equals(decision)) {
                requireLeaveQuota(verified, row);
                blocks = createLeaveOccupancy(verified, row);
              }
            } else if ("APPROVED".equals(status) && "CANCELLED".equals(decision)) {
              revokeBlocks(verified, blocks);
              blocks = List.of();
            } else {
              throw new TeachingConflict("TEACHER_LEAVE_NOT_PENDING");
            }
            sql.execute(
                "update teaching.teacher_leave_request set status=?,decided_by=?,decided_at=CURRENT_TIMESTAMP,"
                    + "decision_note=?,decision_request_id=?,decision_fingerprint=?,"
                    + "occupancy_block_ids=cast(? as uuid[]),"
                    + "updated_at=CURRENT_TIMESTAMP,version=version+1 where tenant_id=? and id=?",
                decision,
                verified.accountId(),
                note,
                command.requestId(),
                fingerprint,
                uuidArrayText(blocks),
                verified.tenantId(),
                id);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_LEAVE_" + decision,
                id,
                row.get("school_id", UUID.class),
                "decision=" + decision + ";blocks=" + blocks.size());
            return leaveView(leaveRow(id));
          });
    }
  }

  @Override
  public LeaveBalanceView leaveBalance(UUID schoolId, UUID teacherId, Integer leaveYear) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (schoolWideRead()) {
        var scope = actors.requireResourceScope(RESOURCE);
        return tx.execute(
            scope.tenantId(),
            () -> {
              var verified = actors.requireResourceScopeInTransaction(RESOURCE);
              requireReadable(verified, schoolId);
              if (teacherId == null) throw new IllegalArgumentException("需要教师");
              return balanceOf(scope.tenantId(), schoolId, teacherId, leaveYear);
            });
      }
      // 教师本人：teacherId 省略即本人，指定别人必须另有教务维护权限。
      var self = actors.requireAction(SELF);
      return tx.execute(
          self.tenantId(),
          () -> {
            var own = selfTeacherId(actors.requireActionInTransaction(SELF), schoolId, teacherId);
            return balanceOf(self.tenantId(), schoolId, own, leaveYear);
          });
    }
  }

  /** 某教师某年度的额度与已批、待批、结余；学校范围由调用方先校验。 */
  private LeaveBalanceView balanceOf(
      UUID tenantId, UUID schoolId, UUID teacherId, Integer leaveYear) {
    var teacher = requireTeacherInSchool(schoolId, teacherId);
    var year = yearOf(leaveYear);
    var yearStart = LocalDate.of(year, 1, 1);
    var yearEnd = yearStart.plusYears(1).minusDays(1);
    var allotted = new HashMap<String, BigDecimal>();
    for (var row :
        sql.fetch(
            "select leave_type,allotted_days from teaching.teacher_leave_entitlement"
                + " where tenant_id=? and school_id=? and teacher_id=? and leave_year=?",
            tenantId,
            schoolId,
            teacherId,
            year))
      allotted.put(row.get("leave_type", String.class), row.get("allotted_days", BigDecimal.class));
    var approved = new HashMap<String, BigDecimal>();
    var pending = new HashMap<String, BigDecimal>();
    for (var row :
        sql.fetch(
            "select leave_type,starts_on,ends_on,starts_at,status from teaching.teacher_leave_request"
                + " where tenant_id=? and school_id=? and teacher_id=? and status in ('APPROVED','PENDING')"
                + " and starts_on<=? and ends_on>=?",
            tenantId,
            schoolId,
            teacherId,
            yearEnd,
            yearStart)) {
      var days = clippedLeaveDays(row, yearStart, yearEnd);
      if (days.signum() <= 0) continue;
      if ("APPROVED".equals(row.get("status", String.class)))
        approved.merge(row.get("leave_type", String.class), days, BigDecimal::add);
      else pending.merge(row.get("leave_type", String.class), days, BigDecimal::add);
    }
    var rows = new ArrayList<LeaveBalanceRow>(LEAVE_TYPES.size());
    for (var type : LEAVE_TYPES) {
      var quota = allotted.get(type);
      var used = approved.getOrDefault(type, BigDecimal.ZERO);
      var waiting = pending.getOrDefault(type, BigDecimal.ZERO);
      rows.add(
          new LeaveBalanceRow(
              type,
              quota != null,
              quota == null ? null : quota.setScale(1, RoundingMode.HALF_UP),
              used.setScale(1, RoundingMode.HALF_UP),
              waiting.setScale(1, RoundingMode.HALF_UP),
              quota == null
                  ? null
                  : quota.subtract(used).subtract(waiting).setScale(1, RoundingMode.HALF_UP)));
    }
    return new LeaveBalanceView(
        teacherId, teacher.get("name", String.class), year, List.copyOf(rows));
  }

  @Override
  public List<LeaveEntitlementView> entitlements(UUID schoolId, Integer leaveYear, UUID teacherId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope(RESOURCE);
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction(RESOURCE);
            requireReadable(verified, schoolId);
            var year = leaveYear == null ? null : yearOf(leaveYear);
            var sqlText =
                new StringBuilder(
                        "select e.id,e.school_id,e.teacher_id,t.name as teacher_name,e.leave_year,e.leave_type,")
                    .append(
                        "e.allotted_days,e.note,e.version from teaching.teacher_leave_entitlement e")
                    .append(" join organization.teacher t on t.id=e.teacher_id")
                    .append(" where e.tenant_id=? and e.school_id=?");
            var params = new ArrayList<Object>();
            params.add(verified.tenantId());
            params.add(schoolId);
            if (year != null) {
              sqlText.append(" and e.leave_year=?");
              params.add(year);
            }
            if (teacherId != null) {
              sqlText.append(" and e.teacher_id=?");
              params.add(teacherId);
            }
            sqlText.append(" order by e.leave_year desc,t.name,e.leave_type limit ?");
            params.add(MAX_LIST);
            var out = new ArrayList<LeaveEntitlementView>();
            for (var row : sql.fetch(sqlText.toString(), params.toArray()))
              out.add(entitlementView(row));
            return List.copyOf(out);
          });
    }
  }

  @Override
  public LeaveEntitlementView setEntitlement(SetLeaveEntitlement command) {
    if (command == null) throw new IllegalArgumentException("需要额度设置");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.teacherId() == null) throw new IllegalArgumentException("需要教师");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var leaveType = leaveType(command.leaveType());
    var year = yearOf(command.leaveYear());
    var allotted = command.allottedDays();
    if (allotted == null) throw new IllegalArgumentException("需要额度天数");
    allotted = allotted.setScale(1, RoundingMode.HALF_UP);
    if (allotted.signum() < 0 || allotted.compareTo(new BigDecimal("366")) > 0)
      throw new IllegalArgumentException("额度天数需在 0 到 366 之间");
    var note = trim(command.note(), MAX_REASON);
    var requested = allotted;
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            requireWritableSchool(verified, command.schoolId());
            requireTeacherInSchool(command.schoolId(), command.teacherId());
            var fingerprint =
                fingerprint(
                    "teacher-leave-entitlement",
                    command.schoolId(),
                    command.teacherId(),
                    leaveType,
                    year,
                    requested,
                    note);
            var ledger =
                sql.fetchOne(
                    "select entitlement_id,fingerprint from teaching.teacher_leave_entitlement_change"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (ledger != null) {
              if (!fingerprint.equals(ledger.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return entitlementView(entitlementRow(ledger.get("entitlement_id", UUID.class)));
            }
            var existing =
                sql.fetchOne(
                    "select id from teaching.teacher_leave_entitlement"
                        + " where tenant_id=? and school_id=? and teacher_id=? and leave_year=? and leave_type=?"
                        + " for update",
                    verified.tenantId(),
                    command.schoolId(),
                    command.teacherId(),
                    year,
                    leaveType);
            UUID id;
            if (existing == null) {
              id = UUID.randomUUID();
              sql.execute(
                  "insert into teaching.teacher_leave_entitlement"
                      + "(id,tenant_id,school_id,teacher_id,leave_year,leave_type,allotted_days,note,"
                      + "created_by,request_id,fingerprint) values (?,?,?,?,?,?,?,?,?,?,?)",
                  id,
                  verified.tenantId(),
                  command.schoolId(),
                  command.teacherId(),
                  year,
                  leaveType,
                  requested,
                  note,
                  verified.accountId(),
                  command.requestId(),
                  fingerprint);
            } else {
              id = existing.get("id", UUID.class);
              sql.execute(
                  "update teaching.teacher_leave_entitlement set allotted_days=?,note=?,"
                      + "request_id=?,fingerprint=?,updated_at=CURRENT_TIMESTAMP,version=version+1"
                      + " where tenant_id=? and id=?",
                  requested,
                  note,
                  command.requestId(),
                  fingerprint,
                  verified.tenantId(),
                  id);
            }
            sql.execute(
                "insert into teaching.teacher_leave_entitlement_change"
                    + "(tenant_id,actor_id,request_id,fingerprint,entitlement_id,allotted_days)"
                    + " values (?,?,?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                command.requestId(),
                fingerprint,
                id,
                requested);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_LEAVE_ENTITLEMENT_SET",
                id,
                command.schoolId(),
                "type=" + leaveType + ";year=" + year + ";days=" + requested);
            return entitlementView(entitlementRow(id));
          });
    }
  }

  @Override
  public List<TeacherActivityView> activities(
      UUID schoolId, String fromText, String toText, UUID teacherId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope(RESOURCE);
      return tx.execute(
          scope.tenantId(),
          () -> {
            requireReadable(actors.requireResourceScopeInTransaction(RESOURCE), schoolId);
            var from =
                fromText == null || fromText.isBlank() ? clock.today() : date(fromText, "开始日期");
            var to = toText == null || toText.isBlank() ? from.plusDays(60) : date(toText, "结束日期");
            requireRange(from, to);
            var sqlText =
                new StringBuilder(
                        "select a.id,a.school_id,a.teacher_id,t.name as teacher_name,a.activity_type,a.title,")
                    .append(
                        "a.activity_date,a.starts_at,a.ends_at,a.counts_as_teaching,a.pay_mode,")
                    .append(
                        "a.hourly_rate,a.flat_amount,a.pay_amount,a.note,a.status,a.occupancy_block_id,")
                    .append("a.created_at,a.version from teaching.teacher_activity a")
                    .append(" join organization.teacher t on t.id=a.teacher_id")
                    .append(
                        " where a.tenant_id=? and a.school_id=? and a.activity_date>=? and a.activity_date<=?");
            var params = new ArrayList<Object>();
            params.add(scope.tenantId());
            params.add(schoolId);
            params.add(from);
            params.add(to);
            if (teacherId != null) {
              sqlText.append(" and a.teacher_id=?");
              params.add(teacherId);
            }
            sqlText.append(" order by a.activity_date desc,a.starts_at desc,a.id limit ?");
            params.add(MAX_LIST);
            var out = new ArrayList<TeacherActivityView>();
            for (var row : sql.fetch(sqlText.toString(), params.toArray()))
              out.add(activityView(row));
            return List.copyOf(out);
          });
    }
  }

  @Override
  public TeacherActivityView recordActivity(CreateTeacherActivity command) {
    if (command == null) throw new IllegalArgumentException("需要活动登记");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (command.teacherId() == null) throw new IllegalArgumentException("需要教师");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var activityType = activityType(command.activityType());
    var title = requiredTrim(command.title(), MAX_TITLE, "活动名称");
    var activityDate = date(command.activityDate(), "活动日期");
    var startsAt = time(command.startsAt(), "开始时间");
    var endsAt = time(command.endsAt(), "结束时间");
    if (!endsAt.isAfter(startsAt)) throw new IllegalArgumentException("结束时间必须晚于开始时间");
    var countsAsTeaching = Boolean.TRUE.equals(command.countsAsTeaching());
    var payMode = payMode(command.payMode());
    var hourlyRate = "HOURLY".equals(payMode) ? money(command.hourlyRate(), "小时酬劳") : null;
    var flatAmount = "HOURLY".equals(payMode) ? null : money(command.flatAmount(), "固定酬劳");
    var hours = hours(startsAt, endsAt);
    var payAmount =
        "HOURLY".equals(payMode)
            ? hours.multiply(hourlyRate).setScale(2, RoundingMode.HALF_UP)
            : flatAmount;
    var note = trim(command.note(), MAX_REASON);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            requireWritableSchool(verified, command.schoolId());
            requireTeacherInSchool(command.schoolId(), command.teacherId());
            var fingerprint =
                fingerprint(
                    "teacher-activity",
                    command.schoolId(),
                    command.teacherId(),
                    activityType,
                    title,
                    activityDate,
                    startsAt,
                    endsAt,
                    countsAsTeaching,
                    payMode,
                    hourlyRate,
                    flatAmount,
                    note);
            var replayed =
                sql.fetchOne(
                    "select id,fingerprint from teaching.teacher_activity"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (replayed != null) {
              if (!fingerprint.equals(replayed.get("fingerprint", String.class)))
                throw new TeachingConflict("IDEMPOTENCY_MISMATCH");
              return activityView(activityRow(replayed.get("id", UUID.class)));
            }
            // 已有授课事实不能被活动覆盖；草稿、已发布课次遵守学校教师不可用策略。
            if (sql.fetchOne(
                    "select l.id from teaching.occupied_lesson l"
                        + " left join teaching.schedule_policy p on p.school_id=?"
                        + " where l.teacher_id=? and l.lesson_date=? and l.starts_at<? and l.ends_at>?"
                        + " and (l.status in ('CONFIRMED','CLOSED') or coalesce(p.block_teacher_unavailable,true)) limit 1",
                    command.schoolId(),
                    command.teacherId(),
                    activityDate,
                    endsAt,
                    startsAt)
                != null) throw new TeachingConflict("TEACHER_ACTIVITY_LESSON_CONFLICT");
            requireOccupancyFree(
                command.teacherId(), activityDate, startsAt, endsAt, "TEACHER_ACTIVITY_OCCUPIED");
            var blockId =
                insertBlock(
                    verified,
                    command.schoolId(),
                    command.teacherId(),
                    activityDate,
                    startsAt,
                    endsAt,
                    "教师活动：" + title);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into teaching.teacher_activity"
                    + "(id,tenant_id,school_id,teacher_id,activity_type,title,activity_date,starts_at,ends_at,"
                    + "counts_as_teaching,pay_mode,hourly_rate,flat_amount,pay_amount,note,status,"
                    + "occupancy_block_id,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'RECORDED',?,?,?,?)",
                id,
                verified.tenantId(),
                command.schoolId(),
                command.teacherId(),
                activityType,
                title,
                activityDate,
                Time.valueOf(startsAt),
                Time.valueOf(endsAt),
                countsAsTeaching,
                payMode,
                hourlyRate,
                flatAmount,
                payAmount,
                note,
                blockId,
                verified.accountId(),
                command.requestId(),
                fingerprint);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_ACTIVITY_RECORDED",
                id,
                command.schoolId(),
                "type=" + activityType + ";hours=" + hours + ";pay=" + payAmount);
            return activityView(activityRow(id));
          });
    }
  }

  @Override
  public void cancelActivity(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要活动编号");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction(MAINTAIN);
      tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction(MAINTAIN);
            var row =
                sql.fetchOne(
                    "select id,school_id,status,occupancy_block_id,version from teaching.teacher_activity"
                        + " where tenant_id=? and id=? for update",
                    verified.tenantId(),
                    id);
            if (row == null) throw new TeachingConflict("TEACHER_ACTIVITY_NOT_FOUND");
            requireWritableSchool(verified, row.get("school_id", UUID.class));
            if (!"RECORDED".equals(row.get("status", String.class))) return null;
            var blockId = row.get("occupancy_block_id", UUID.class);
            if (blockId != null) revokeBlocks(verified, List.of(blockId));
            sql.execute(
                "update teaching.teacher_activity set status='CANCELLED',updated_at=CURRENT_TIMESTAMP,"
                    + "version=version+1 where tenant_id=? and id=?",
                verified.tenantId(),
                id);
            audit(
                verified.tenantId(),
                verified.accountId(),
                "TEACHER_ACTIVITY_CANCELLED",
                id,
                row.get("school_id", UUID.class),
                "status=RECORDED->CANCELLED");
            return null;
          });
    }
  }

  @Override
  public PayrollReport payroll(UUID schoolId, String fromText, String toText) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope(RESOURCE);
      return tx.execute(
          scope.tenantId(),
          () -> {
            requireReadable(actors.requireResourceScopeInTransaction(RESOURCE), schoolId);
            var today = clock.today();
            var from =
                fromText == null || fromText.isBlank()
                    ? today.withDayOfMonth(1)
                    : date(fromText, "开始日期");
            var to = toText == null || toText.isBlank() ? today : date(toText, "结束日期");
            requireRange(from, to);
            var names = new LinkedHashMap<UUID, String>();
            for (var row :
                sql.fetch(
                    "select id,name from organization.teacher where tenant_id=? and school_id=?",
                    scope.tenantId(),
                    schoolId)) names.put(row.get("id", UUID.class), row.get("name", String.class));
            var accs = new LinkedHashMap<UUID, Acc>();
            for (var row :
                sql.fetch(
                    "select teacher_id,counts_as_teaching,starts_at,ends_at,pay_amount"
                        + " from teaching.teacher_activity"
                        + " where tenant_id=? and school_id=? and status='RECORDED' and activity_date>=? and activity_date<=?",
                    scope.tenantId(),
                    schoolId,
                    from,
                    to)) {
              var acc = accs.computeIfAbsent(row.get("teacher_id", UUID.class), key -> new Acc());
              acc.activityCount++;
              acc.pay = acc.pay.add(row.get("pay_amount", BigDecimal.class));
              if (Boolean.TRUE.equals(row.get("counts_as_teaching", Boolean.class)))
                acc.hours =
                    acc.hours.add(
                        hours(
                            row.get("starts_at", LocalTime.class),
                            row.get("ends_at", LocalTime.class)));
            }
            for (var row :
                sql.fetch(
                    "select teacher_id,starts_on,ends_on,starts_at from teaching.teacher_leave_request"
                        + " where tenant_id=? and school_id=? and status='APPROVED'"
                        + " and starts_on<=? and ends_on>=?",
                    scope.tenantId(),
                    schoolId,
                    to,
                    from)) {
              var days = clippedLeaveDays(row, from, to);
              if (days.signum() <= 0) continue;
              var acc = accs.computeIfAbsent(row.get("teacher_id", UUID.class), key -> new Acc());
              acc.leaveDays = acc.leaveDays.add(days);
            }
            var rows = new ArrayList<PayrollRow>(accs.size());
            var totalPay = BigDecimal.ZERO;
            var totalHours = BigDecimal.ZERO;
            for (var entry : accs.entrySet()) {
              var acc = entry.getValue();
              var pay = acc.pay.setScale(2, RoundingMode.HALF_UP);
              var teachingHours = acc.hours.setScale(2, RoundingMode.HALF_UP);
              totalPay = totalPay.add(pay);
              totalHours = totalHours.add(teachingHours);
              rows.add(
                  new PayrollRow(
                      entry.getKey(),
                      names.getOrDefault(entry.getKey(), ""),
                      acc.activityCount,
                      pay,
                      teachingHours,
                      acc.leaveDays.setScale(1, RoundingMode.HALF_UP)));
            }
            rows.sort(
                Comparator.comparing(PayrollRow::teacherName)
                    .thenComparing(row -> row.teacherId().toString()));
            return new PayrollReport(
                schoolId, from.toString(), to.toString(), List.copyOf(rows), totalPay, totalHours);
          });
    }
  }

  /** 维护了年度额度就校验：该年度已批准天数加上本次不超额度；未维护额度不受限。 */
  private void requireLeaveQuota(Actor verified, Record leave) {
    var startsOn = leave.get("starts_on", LocalDate.class);
    var year = startsOn.getYear();
    var entitlement =
        sql.fetchOne(
            "select allotted_days from teaching.teacher_leave_entitlement"
                + " where tenant_id=? and school_id=? and teacher_id=? and leave_year=? and leave_type=?",
            verified.tenantId(),
            leave.get("school_id", UUID.class),
            leave.get("teacher_id", UUID.class),
            year,
            leave.get("leave_type", String.class));
    if (entitlement == null) return;
    var allotted = entitlement.get("allotted_days", BigDecimal.class);
    if (allotted == null) return;
    var yearStart = LocalDate.of(year, 1, 1);
    var yearEnd = yearStart.plusYears(1).minusDays(1);
    var used = BigDecimal.ZERO;
    for (var row :
        sql.fetch(
            "select starts_on,ends_on,starts_at from teaching.teacher_leave_request"
                + " where tenant_id=? and school_id=? and teacher_id=? and leave_type=? and status='APPROVED'"
                + " and starts_on<=? and ends_on>=?",
            verified.tenantId(),
            leave.get("school_id", UUID.class),
            leave.get("teacher_id", UUID.class),
            leave.get("leave_type", String.class),
            yearEnd,
            yearStart)) used = used.add(clippedLeaveDays(row, yearStart, yearEnd));
    var requested = clippedLeaveDays(leave, yearStart, yearEnd);
    if (used.add(requested).compareTo(allotted) > 0)
      throw new TeachingConflict("TEACHER_LEAVE_QUOTA_EXCEEDED");
  }

  /** 审批通过时按天写入资源占用；任何一天已有未撤销占用都拒绝批准。 */
  private List<UUID> createLeaveOccupancy(Actor verified, Record leave) {
    var teacherId = leave.get("teacher_id", UUID.class);
    var startsOn = leave.get("starts_on", LocalDate.class);
    var endsOn = leave.get("ends_on", LocalDate.class);
    var startsAt = leave.get("starts_at", LocalTime.class);
    var endsAt = leave.get("ends_at", LocalTime.class);
    var blocks = new ArrayList<UUID>();
    var label = LEAVE_LABELS.getOrDefault(leave.get("leave_type", String.class), "休假");
    for (var day = startsOn; !day.isAfter(endsOn); day = day.plusDays(1)) {
      var windowStart = startsAt == null ? DAY_START : startsAt;
      var windowEnd = endsAt == null ? DAY_END : endsAt;
      requireOccupancyFree(teacherId, day, windowStart, windowEnd, "TEACHER_LEAVE_OCCUPIED");
      blocks.add(
          insertBlock(
              verified,
              leave.get("school_id", UUID.class),
              teacherId,
              day,
              windowStart,
              windowEnd,
              "教师休假：" + label));
    }
    return blocks;
  }

  private void requireOccupancyFree(
      UUID teacherId, LocalDate day, LocalTime startsAt, LocalTime endsAt, String conflictCode) {
    var occupied =
        sql.fetchOne(
            "select id from teaching.resource_block where teacher_id=? and block_date=?"
                + " and revoked_at is null and starts_at<? and ends_at>? limit 1",
            teacherId,
            day,
            Time.valueOf(endsAt),
            Time.valueOf(startsAt));
    if (occupied != null) throw new TeachingConflict(conflictCode);
  }

  private UUID insertBlock(
      Actor verified,
      UUID schoolId,
      UUID teacherId,
      LocalDate day,
      LocalTime startsAt,
      LocalTime endsAt,
      String reason) {
    var id = UUID.randomUUID();
    var text = reason.length() > 100 ? reason.substring(0, 100) : reason;
    sql.execute(
        "insert into teaching.resource_block"
            + "(id,tenant_id,school_id,teacher_id,room_id,block_date,starts_at,ends_at,reason,created_by)"
            + " values (?,?,?,?,null,?,?,?,?,?)",
        id,
        verified.tenantId(),
        schoolId,
        teacherId,
        day,
        Time.valueOf(startsAt),
        Time.valueOf(endsAt),
        text,
        verified.accountId());
    return id;
  }

  private void revokeBlocks(Actor verified, List<UUID> blockIds) {
    if (blockIds == null || blockIds.isEmpty()) return;
    for (var blockId : blockIds) {
      sql.execute(
          "update teaching.resource_block set revoked_at=CURRENT_TIMESTAMP,revoked_by=?,"
              + "version=version+1 where tenant_id=? and id=? and revoked_at is null",
          verified.accountId(),
          verified.tenantId(),
          blockId);
    }
  }

  /** 同一教师的待审批或已批准休假按自然日重叠即拒绝，避免两次审批各自写占用。 */
  private void requireNoLeaveOverlap(
      UUID tenantId, UUID teacherId, LocalDate startsOn, LocalDate endsOn) {
    var overlap =
        sql.fetchOne(
            "select id from teaching.teacher_leave_request"
                + " where tenant_id=? and teacher_id=? and status in ('PENDING','APPROVED')"
                + " and starts_on<=? and ends_on>=? limit 1",
            tenantId,
            teacherId,
            endsOn,
            startsOn);
    if (overlap != null) throw new TeachingConflict("TEACHER_LEAVE_OVERLAP");
  }

  private Record leaveRow(UUID id) {
    var row =
        sql.fetchOne(
            "select l.id,l.school_id,l.teacher_id,t.name as teacher_name,l.leave_type,l.starts_on,"
                + "l.ends_on,l.starts_at,l.ends_at,l.reason,l.status,l.decided_by,l.decided_at,"
                + "l.decision_note,l.occupancy_block_ids,l.created_at,l.version,l.decision_request_id,"
                + "l.decision_fingerprint from teaching.teacher_leave_request l"
                + " join organization.teacher t on t.id=l.teacher_id where l.id=?",
            id);
    if (row == null) throw new TeachingConflict("TEACHER_LEAVE_NOT_FOUND");
    return row;
  }

  private Record lockedLeave(UUID tenantId, UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,teacher_id,leave_type,starts_on,ends_on,starts_at,ends_at,status,"
                + "occupancy_block_ids,decision_request_id,decision_fingerprint from teaching.teacher_leave_request"
                + " where tenant_id=? and id=? for update",
            tenantId,
            id);
    if (row == null) throw new TeachingConflict("TEACHER_LEAVE_NOT_FOUND");
    return row;
  }

  private Record activityRow(UUID id) {
    var row =
        sql.fetchOne(
            "select a.id,a.school_id,a.teacher_id,t.name as teacher_name,a.activity_type,a.title,"
                + "a.activity_date,a.starts_at,a.ends_at,a.counts_as_teaching,a.pay_mode,a.hourly_rate,"
                + "a.flat_amount,a.pay_amount,a.note,a.status,a.occupancy_block_id,a.created_at,a.version"
                + " from teaching.teacher_activity a join organization.teacher t on t.id=a.teacher_id"
                + " where a.id=?",
            id);
    if (row == null) throw new TeachingConflict("TEACHER_ACTIVITY_NOT_FOUND");
    return row;
  }

  private Record entitlementRow(UUID id) {
    var row =
        sql.fetchOne(
            "select e.id,e.school_id,e.teacher_id,t.name as teacher_name,e.leave_year,e.leave_type,"
                + "e.allotted_days,e.note,e.version from teaching.teacher_leave_entitlement e"
                + " join organization.teacher t on t.id=e.teacher_id where e.id=?",
            id);
    if (row == null) throw new TeachingConflict("TEACHER_LEAVE_NOT_FOUND");
    return row;
  }

  private static TeacherLeaveView leaveView(Record row) {
    var startsAt = row.get("starts_at", LocalTime.class);
    var endsAt = row.get("ends_at", LocalTime.class);
    var decidedBy = row.get("decided_by", UUID.class);
    var decidedAt = row.get("decided_at", OffsetDateTime.class);
    return new TeacherLeaveView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("leave_type", String.class),
        row.get("starts_on", LocalDate.class).toString(),
        row.get("ends_on", LocalDate.class).toString(),
        startsAt == null ? null : startsAt.toString(),
        endsAt == null ? null : endsAt.toString(),
        row.get("reason", String.class),
        row.get("status", String.class),
        decidedBy == null ? null : decidedBy.toString(),
        decidedAt == null ? null : decidedAt.toString(),
        row.get("decision_note", String.class),
        uuidArray(row, "occupancy_block_ids"),
        row.get("created_at", OffsetDateTime.class).toString(),
        row.get("version", Long.class));
  }

  private static TeacherActivityView activityView(Record row) {
    return new TeacherActivityView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("activity_type", String.class),
        row.get("title", String.class),
        row.get("activity_date", LocalDate.class).toString(),
        row.get("starts_at", LocalTime.class).toString(),
        row.get("ends_at", LocalTime.class).toString(),
        Boolean.TRUE.equals(row.get("counts_as_teaching", Boolean.class)),
        row.get("pay_mode", String.class),
        row.get("hourly_rate", BigDecimal.class),
        row.get("flat_amount", BigDecimal.class),
        row.get("pay_amount", BigDecimal.class),
        hours(row.get("starts_at", LocalTime.class), row.get("ends_at", LocalTime.class)),
        row.get("note", String.class),
        row.get("status", String.class),
        row.get("occupancy_block_id", UUID.class),
        row.get("created_at", OffsetDateTime.class).toString(),
        row.get("version", Long.class));
  }

  private static LeaveEntitlementView entitlementView(Record row) {
    return new LeaveEntitlementView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("teacher_id", UUID.class),
        row.get("teacher_name", String.class),
        row.get("leave_year", Integer.class),
        row.get("leave_type", String.class),
        row.get("allotted_days", BigDecimal.class),
        row.get("note", String.class),
        row.get("version", Long.class));
  }

  /** 统计某段自然日内某条休假的天数：整天按日期跨度，半天记 0.5。 */
  private static BigDecimal clippedLeaveDays(Record row, LocalDate from, LocalDate to) {
    var startsOn = row.get("starts_on", LocalDate.class);
    var endsOn = row.get("ends_on", LocalDate.class);
    var startsAt = row.get("starts_at", LocalTime.class);
    if (startsAt != null) {
      if (startsOn.isBefore(from) || startsOn.isAfter(to) || !startsOn.equals(endsOn))
        return BigDecimal.ZERO;
      return THIRTY_MINUTES;
    }
    var clippedStart = startsOn.isBefore(from) ? from : startsOn;
    var clippedEnd = endsOn.isAfter(to) ? to : endsOn;
    if (clippedEnd.isBefore(clippedStart)) return BigDecimal.ZERO;
    return BigDecimal.valueOf(ChronoUnit.DAYS.between(clippedStart, clippedEnd) + 1);
  }

  private static BigDecimal leaveDays(LocalDate startsOn, LocalDate endsOn, LocalTime startsAt) {
    if (startsAt != null) return THIRTY_MINUTES;
    return BigDecimal.valueOf(ChronoUnit.DAYS.between(startsOn, endsOn) + 1);
  }

  private static BigDecimal hours(LocalTime startsAt, LocalTime endsAt) {
    var minutes = ChronoUnit.MINUTES.between(startsAt, endsAt);
    if (minutes <= 0) return BigDecimal.ZERO;
    return BigDecimal.valueOf(minutes).divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
  }

  /** 当前账号是否具备教务读取功能；具备则按学校范围查看全校教师休假。 */
  private boolean schoolWideRead() {
    return actors.permissions().grantedActions().contains(READ);
  }

  /**
   * 解析「本人」教师档案：仅允许教师账号查看或登记自己的休假。
   *
   * <p>账号与教师的关联走 organization.employee.account_id；账号未关联该学校在用教师档案时按无权限处理，
   * 显式指定其他教师同样拒绝（代其他教师登记需要教务维护权限）。
   */
  private UUID selfTeacherId(Actor verified, UUID schoolId, UUID requestedTeacherId) {
    if (schoolId == null || !verified.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务权限");
    var row =
        sql.fetchOne(
            "select t.id from organization.teacher t"
                + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                + " where t.tenant_id=? and t.school_id=? and e.account_id=? and t.active",
            verified.tenantId(),
            schoolId,
            actors.permissions().accountId());
    if (row == null)
      throw new TeacherSelfUnavailableException(
          "TEACHER_SELF_NOT_LINKED", "当前账号未关联该学校的教师档案，不能登记或查看本人休假");
    var own = row.get("id", UUID.class);
    if (requestedTeacherId != null && !requestedTeacherId.equals(own))
      throw new TeacherSelfUnavailableException("TEACHER_SELF_ONLY", "只能登记或查看本人休假；代其他教师登记需要教务维护权限");
    return own;
  }

  private Record requireTeacherInSchool(UUID schoolId, UUID teacherId) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,active from organization.teacher where id=? and school_id=?",
            teacherId,
            schoolId);
    if (row == null) throw new TeachingConflict("TEACHER_NOT_FOUND");
    if (!Boolean.TRUE.equals(row.get("active", Boolean.class)))
      throw new TeachingConflict("TEACHER_INACTIVE");
    return row;
  }

  private void requireReadable(ResourceScope scope, UUID schoolId) {
    if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务读取权限");
  }

  private void requireWritableSchool(Actor verified, UUID schoolId) {
    if (schoolId == null || !verified.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的教务维护权限");
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能维护教师休假");
  }

  private static void requireRange(LocalDate from, LocalDate to) {
    if (to.isBefore(from)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(from, to) > MAX_RANGE_DAYS)
      throw new IllegalArgumentException("查询区间最多 " + MAX_RANGE_DAYS + " 天");
  }

  private static String decision(String value) {
    var text = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    if (!List.of("APPROVED", "REJECTED", "CANCELLED").contains(text))
      throw new IllegalArgumentException("审批决定只能是 APPROVED、REJECTED 或 CANCELLED");
    return text;
  }

  private static String leaveType(String value) {
    var text = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    if (!LEAVE_TYPES.contains(text)) throw new TeachingConflict("TEACHER_LEAVE_TYPE_INVALID");
    return text;
  }

  private static String activityType(String value) {
    var text = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    if (!ACTIVITY_TYPES.contains(text)) throw new TeachingConflict("TEACHER_ACTIVITY_TYPE_INVALID");
    return text;
  }

  private static String payMode(String value) {
    var text = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    if (!List.of("HOURLY", "FLAT").contains(text))
      throw new IllegalArgumentException("酬劳方式只能是 HOURLY 或 FLAT");
    return text;
  }

  private int yearOf(Integer value) {
    var result = value == null ? clock.today().getYear() : value;
    if (result < 2000 || result > 2100) throw new IllegalArgumentException("年度需在 2000 到 2100 之间");
    return result;
  }

  private static BigDecimal money(BigDecimal value, String label) {
    if (value == null) throw new IllegalArgumentException("需要" + label);
    if (value.signum() < 0) throw new IllegalArgumentException(label + "不能为负");
    if (value.compareTo(new BigDecimal("99999999")) > 0)
      throw new IllegalArgumentException(label + "超出范围");
    return value.setScale(2, RoundingMode.HALF_UP);
  }

  /** 读取 uuid[] 列：jOOQ 可能给出 UUID[]、java.sql.Array 或文本数组，三种都接受。 */
  private static List<UUID> uuidArray(Record row, String column) {
    Object value = row.get(column);
    if (value instanceof UUID[] array) return List.of(array);
    if (value instanceof java.sql.Array array) {
      try {
        Object raw = array.getArray();
        if (raw instanceof UUID[] ids) return List.of(ids);
      } catch (SQLException error) {
        throw new IllegalStateException("无法读取休假占用编号", error);
      }
    }
    var text = Objects.toString(value, "").strip();
    if (text.startsWith("{") && text.endsWith("}")) {
      var inner = text.substring(1, text.length() - 1).strip();
      if (inner.isEmpty()) return List.of();
      var out = new ArrayList<UUID>();
      for (var part : inner.split(",")) out.add(UUID.fromString(part.strip().replace("\"", "")));
      return List.copyOf(out);
    }
    return List.of();
  }

  /** 写 uuid[] 参数用的文本数组字面量，配合 cast(? as uuid[]) 绑定。 */
  private static String uuidArrayText(List<UUID> values) {
    var builder = new StringBuilder("{");
    for (var index = 0; index < values.size(); index++) {
      if (index > 0) builder.append(',');
      builder.append(values.get(index));
    }
    return builder.append('}').toString();
  }

  private void audit(
      UUID tenantId, UUID accountId, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.teaching_event"
            + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        tenantId,
        accountId,
        action,
        resourceId,
        schoolId,
        fields.length() > 400 ? fields.substring(0, 400) : fields,
        RequestTrace.id());
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  private static LocalTime time(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      var text = value.strip();
      return text.length() == 5 ? LocalTime.parse(text + ":00") : LocalTime.parse(text);
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  private static String trim(String value, int max) {
    if (value == null) return null;
    var text = value.strip();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException("说明最多 " + max + " 字");
    return text;
  }

  private static String requiredTrim(String value, int max, String label) {
    var text = trim(value, max);
    if (text == null) throw new IllegalArgumentException("需要" + label);
    return text;
  }

  private static String fingerprint(Object... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var builder = new StringBuilder();
      for (var part : parts) builder.append(Objects.toString(part, "")).append('\n');
      return HexFormat.of()
          .formatHex(digest.digest(builder.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  private static boolean uniqueViolation(Throwable error) {
    for (var cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    }
    return false;
  }

  /** 报表聚合用的可变累加器。 */
  private static final class Acc {
    private long activityCount;
    private BigDecimal pay = BigDecimal.ZERO;
    private BigDecimal hours = BigDecimal.ZERO;
    private BigDecimal leaveDays = BigDecimal.ZERO;
  }
}
