package org.teraschool.admissions.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.TrialConflict;
import org.teraschool.admissions.api.TrialCourse;
import org.teraschool.admissions.api.TrialCourseCommands;
import org.teraschool.admissions.api.TrialCourseQueries;
import org.teraschool.admissions.api.TrialFingerprints;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 试听课程维护：课程隶属单个校区，跨校不可见。
 *
 * <p>新建按请求号幂等；修改按版本号乐观锁。课程容量下调不得低于该课程未来的有效预约数。
 */
@Service
class TrialCourseService implements TrialCourseCommands, TrialCourseQueries {

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  TrialCourseService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<TrialCourse> list(UUID schoolId) {
    requireSchoolId(schoolId);
    var scope = actors.requireAction("TRIAL_READ");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("TRIAL_READ");
          requireReadable(verified, schoolId);
          var rows =
              sql.fetch(
                  "select id,school_id,name,subject,duration_minutes,capacity,status,version"
                      + " from admissions.trial_course where school_id=?"
                      + " order by case when status='ACTIVE' then 0 else 1 end,name,id",
                  schoolId);
          return rows.stream().map(this::view).toList();
        });
  }

  @Override
  public TrialCourse create(CreateTrialCourse command) {
    if (command == null) throw new IllegalArgumentException("缺少课程内容");
    requireRequestId(command.requestId());
    requireSchoolId(command.schoolId());
    var name = requireName(command.name());
    var subject = normalizeSubject(command.subject());
    var duration = requireDuration(command.durationMinutes());
    var capacity = requireCapacity(command.capacity());
    var fingerprint = TrialFingerprints.of(command.schoolId(), name, subject, duration, capacity);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            requireMaintainable(verified, command.schoolId());
            var prior =
                sql.fetchOne(
                    "select id,school_id,name,subject,duration_minutes,capacity,status,version,fingerprint"
                        + " from admissions.trial_course where created_by=? and request_id=?",
                    verified.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class))) {
                throw new TrialConflict("IDEMPOTENCY_MISMATCH");
              }
              return view(prior);
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into admissions.trial_course"
                    + "(id,tenant_id,school_id,name,subject,duration_minutes,capacity,status,version,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,'ACTIVE',0,?,?,?)",
                id,
                verified.tenantId(),
                command.schoolId(),
                name,
                subject,
                duration,
                capacity,
                verified.accountId(),
                command.requestId(),
                fingerprint);
            audit(
                verified,
                command.schoolId(),
                id,
                "COURSE_CREATED",
                "name,subject,durationMinutes,capacity",
                null,
                command.requestId());
            return new TrialCourse(
                id, command.schoolId(), name, subject, duration, capacity, "ACTIVE", 0L);
          });
    }
  }

  @Override
  public TrialCourse update(UUID id, UpdateTrialCourse command) {
    if (id == null) throw new IllegalArgumentException("缺少课程标识");
    if (command == null || command.expectedVersion() == null) {
      throw new IllegalArgumentException("需要课程版本号");
    }
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("TRIAL_MAINTAIN");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireActionInTransaction("TRIAL_MAINTAIN");
            var row = lockCourse(id);
            var schoolId = row.get("school_id", UUID.class);
            requireMaintainable(verified, schoolId);
            if (row.get("version", Long.class) != command.expectedVersion()) {
              throw new TrialConflict("VERSION_CONFLICT");
            }
            var currentName = row.get("name", String.class);
            var currentCapacity = row.get("capacity", Integer.class);
            var currentStatus = row.get("status", String.class);
            var name = command.name() == null ? currentName : requireName(command.name());
            var capacity =
                command.capacity() == null
                    ? currentCapacity
                    : Integer.valueOf(requireCapacity(command.capacity()));
            var status = command.status() == null ? currentStatus : requireStatus(command.status());
            var changed = new ArrayList<String>();
            if (!name.equals(currentName)) changed.add("name");
            if (!capacity.equals(currentCapacity)) changed.add("capacity");
            if (!status.equals(currentStatus)) changed.add("status");
            if (changed.isEmpty()) return view(row);
            if (capacity < currentCapacity) {
              var booked =
                  sql.fetchOne(
                          "select count(*) from admissions.trial_booking"
                              + " where trial_course_id=? and status in ('BOOKED','ATTENDED')"
                              + " and scheduled_at>=CURRENT_TIMESTAMP",
                          id)
                      .get(0, Long.class);
              if (booked != null && booked > capacity) {
                throw new TrialConflict("TRIAL_CAPACITY_BELOW_BOOKED");
              }
            }
            var updated =
                sql.execute(
                    "update admissions.trial_course"
                        + " set name=?,capacity=?,status=?,version=version+1,updated_at=CURRENT_TIMESTAMP"
                        + " where id=? and version=?",
                    name,
                    capacity,
                    status,
                    id,
                    command.expectedVersion());
            if (updated != 1) throw new TrialConflict("VERSION_CONFLICT");
            audit(verified, schoolId, id, "COURSE_UPDATED", String.join(",", changed), null, null);
            return new TrialCourse(
                id,
                schoolId,
                name,
                row.get("subject", String.class),
                row.get("duration_minutes", Integer.class),
                capacity,
                status,
                command.expectedVersion() + 1);
          });
    }
  }

  private Record lockCourse(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,subject,duration_minutes,capacity,status,version"
                + " from admissions.trial_course where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("试听课程不存在或不可访问");
    return row;
  }

  private TrialCourse view(Record row) {
    return new TrialCourse(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("subject", String.class),
        row.get("duration_minutes", Integer.class),
        row.get("capacity", Integer.class),
        row.get("status", String.class),
        row.get("version", Long.class));
  }

  private void audit(
      Actor actor,
      UUID schoolId,
      UUID courseId,
      String action,
      String changedFields,
      String detail,
      UUID requestId) {
    sql.execute(
        "insert into audit.trial_event"
            + "(tenant_id,actor_id,school_id,trial_course_id,action,changed_fields,detail,request_id,trace_id)"
            + " values (?,?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        schoolId,
        courseId,
        action,
        truncate(changedFields, 200),
        truncate(detail, 500),
        requestId,
        RequestTrace.id());
  }

  static String truncate(String value, int limit) {
    if (value == null) return null;
    return value.length() <= limit ? value : value.substring(0, limit);
  }

  private static void requireRequestId(UUID requestId) {
    if (requestId == null) throw new IllegalArgumentException("缺少请求标识");
  }

  private static void requireSchoolId(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("缺少校区标识");
  }

  private void requireReadable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无权查看该校区试听课程");
    }
  }

  private void requireMaintainable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) {
      throw new AccessDeniedException("无权维护该校区试听课程");
    }
    if (!schools.require(schoolId).active()) {
      throw new IllegalArgumentException("校区已停用");
    }
  }

  static String requireName(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("课程名称不能为空");
    var name = value.strip();
    if (name.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("课程名称包含非法字符");
    }
    if (name.length() > 120) throw new IllegalArgumentException("课程名称不能超过 120 个字符");
    return name;
  }

  static String normalizeSubject(String value) {
    if (value == null || value.isBlank()) return null;
    var subject = value.strip();
    if (subject.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("课程科目包含非法字符");
    }
    if (subject.length() > 60) throw new IllegalArgumentException("课程科目不能超过 60 个字符");
    return subject;
  }

  static int requireDuration(Integer value) {
    if (value == null) throw new IllegalArgumentException("缺少课程时长");
    if (value < 15 || value > 480) throw new IllegalArgumentException("课程时长应在 15 到 480 分钟之间");
    return value;
  }

  static int requireCapacity(Integer value) {
    if (value == null) throw new IllegalArgumentException("缺少课程容量");
    if (value < 1 || value > 500) throw new IllegalArgumentException("课程容量应在 1 到 500 之间");
    return value;
  }

  static String requireStatus(String value) {
    var status = value == null ? "" : value.strip().toUpperCase(java.util.Locale.ROOT);
    if (!status.equals("ACTIVE") && !status.equals("INACTIVE")) {
      throw new IllegalArgumentException("课程状态只能是 ACTIVE 或 INACTIVE");
    }
    return status;
  }
}
