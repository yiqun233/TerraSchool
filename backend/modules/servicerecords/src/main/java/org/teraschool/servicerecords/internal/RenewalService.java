package org.teraschool.servicerecords.internal;

import static org.teraschool.servicerecords.internal.ServiceRecordSupport.date;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.instant;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.iso;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.marks;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.optionalText;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.readable;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.requirePage;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.requireSchool;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.text;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.today;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerFollowupCommands;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.archive.api.StudentAudit;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessNotice;
import org.teraschool.platform.api.BusinessNotificationPublisher;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.servicerecords.api.RenewalCommands;
import org.teraschool.servicerecords.api.RenewalQueries;
import org.teraschool.servicerecords.api.RenewalReminderOperations;
import org.teraschool.servicerecords.api.ServiceRecordsConflict;

/** I08-01 续费意愿：登记与维护，一键转招生回访后冻结，并按预计时间发送校内提醒。 */
@Service
public class RenewalService implements RenewalCommands, RenewalQueries, RenewalReminderOperations {
  private static final Set<String> LEVELS = Set.of("STRONG", "MEDIUM", "WEAK");
  private static final Set<String> STATUSES = Set.of("OPEN", "CONVERTED");
  private static final Set<String> OUTCOMES = Set.of("CONTACTED", "NO_ANSWER", "NOTE_ONLY");
  private static final int REMINDER_WINDOW_DAYS = 7;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final StudentAccess students;
  private final StudentAudit audit;
  private final ServiceRecordSupport support;
  private final CustomerFollowupCommands followups;
  private final BusinessNotificationPublisher publisher;

  public RenewalService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      StudentAccess students,
      StudentAudit audit,
      ServiceRecordSupport support,
      CustomerFollowupCommands followups,
      BusinessNotificationPublisher publisher) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.students = students;
    this.audit = audit;
    this.support = support;
    this.followups = followups;
    this.publisher = publisher;
  }

  @Override
  public RenewalView create(Create command) {
    if (command == null
        || command.requestId() == null
        || command.schoolId() == null
        || command.studentId() == null) throw new IllegalArgumentException("需要学校、学员与请求身份");
    var level = level(command.level());
    var course = optionalText(command.intendedCourse(), "意向课程", 100);
    var expected = date(command.expectedRenewalOn(), "预计续费时间", false);
    var note = optionalText(command.note(), "备注", 1000);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("RENEWAL_INTENT_WRITE");
            var writable = readable(verified, action);
            requireSchool(writable, command.schoolId());
            var student = students.require(command.studentId());
            if (!command.schoolId().equals(student.schoolId()))
              throw new IllegalArgumentException("学员不属于所选学校");
            var fingerprint =
                ServiceRecordSupport.fingerprint(
                    "RENEWAL_INTENT",
                    command.schoolId().toString(),
                    command.studentId().toString(),
                    level,
                    course == null ? "" : course,
                    expected.toString(),
                    note == null ? "" : note);
            var prior =
                sql.fetchOne(
                    "select id,fingerprint from servicerecords.renewal_intent"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new ServiceRecordsConflict("IDEMPOTENCY_MISMATCH");
              return view(prior.get("id", UUID.class), writable);
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into servicerecords.renewal_intent(id,tenant_id,school_id,student_id,level,"
                    + "intended_course,expected_renewal_on,note,status,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,'OPEN',?,?,?)",
                id,
                verified.tenantId(),
                command.schoolId(),
                command.studentId(),
                level,
                course,
                expected,
                note,
                verified.accountId(),
                command.requestId(),
                fingerprint);
            audit.record("RENEWAL_INTENT_CREATED", id, command.schoolId(), "level=" + level);
            return view(id, writable);
          });
    }
  }

  @Override
  public RenewalView update(UUID intentId, Update command) {
    if (command == null) throw new IllegalArgumentException("需要更新内容");
    var level = level(command.level());
    var course = optionalText(command.intendedCourse(), "意向课程", 100);
    var expected = date(command.expectedRenewalOn(), "预计续费时间", false);
    var note = optionalText(command.note(), "备注", 1000);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("RENEWAL_INTENT_WRITE");
            var writable = readable(verified, action);
            var row = lock(intentId);
            var schoolId = row.get("school_id", UUID.class);
            requireSchool(writable, schoolId);
            if (!"OPEN".equals(row.get("status", String.class)))
              throw new ServiceRecordsConflict("RENEWAL_INTENT_NOT_EDITABLE");
            var updated =
                sql.fetchOne(
                    "update servicerecords.renewal_intent set level=?,intended_course=?,"
                        + "expected_renewal_on=?,note=?,updated_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status='OPEN' returning id",
                    level,
                    course,
                    expected,
                    note,
                    intentId,
                    command.expectedVersion());
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            audit.record("RENEWAL_INTENT_UPDATED", intentId, schoolId, "level=" + level);
            return view(intentId, writable);
          });
    }
  }

  @Override
  public RenewalView handoff(UUID intentId, Handoff command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求身份");
    var content = text(command.content(), "回访内容", 1000);
    var occurredOn = date(command.occurredOn(), "回访日期", true);
    if (occurredOn == null) occurredOn = today();
    var nextContactOn = date(command.nextContactOn(), "下次联系日期", true);
    var outcome = command.contactOutcome() == null ? "" : command.contactOutcome().strip();
    if (!OUTCOMES.contains(outcome)) throw new IllegalArgumentException("回访结果无效");
    if ("CONTACTED".equals(outcome)) {
      if (!validDuration(command.durationSeconds()))
        throw new IllegalArgumentException("已联系的回访须提供 0 到 86399 秒的通话时长");
    } else if (command.durationSeconds() != null) {
      throw new IllegalArgumentException("未接通或仅备注的回访不能填通话时长");
    }
    var nextFollowupAt = instant(command.nextFollowupAt(), "下次回访时间", true);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var pending =
          tx.execute(
              scope.tenantId(),
              () -> {
                schools.lockTenant(scope.tenantId());
                var verified = actors.requireResourceScopeInTransaction("STUDENT");
                var action = actors.requireActionInTransaction("RENEWAL_INTENT_WRITE");
                var writable = readable(verified, action);
                var row = lock(intentId);
                var schoolId = row.get("school_id", UUID.class);
                requireSchool(writable, schoolId);
                if ("CONVERTED".equals(row.get("status", String.class))) {
                  var existing = row.get("handoff_request_id", UUID.class);
                  if (command.requestId().equals(existing))
                    return new Pending(row.get("student_id", UUID.class), schoolId, true, writable);
                  throw new ServiceRecordsConflict("RENEWAL_ALREADY_CONVERTED");
                }
                if (row.get("version", Integer.class) != command.expectedVersion())
                  throw new ServiceRecordsConflict("VERSION_CONFLICT");
                return new Pending(row.get("student_id", UUID.class), schoolId, false, writable);
              });
      if (pending.done())
        return tx.execute(
            scope.tenantId(),
            () -> {
              actors.requireActionInTransaction("RENEWAL_INTENT_WRITE");
              return view(intentId, pending.writable());
            });
      var followup =
          followups.createForStudent(
              new CustomerFollowupCommands.StudentFollowupCreate(
                  command.requestId(),
                  pending.studentId(),
                  content,
                  occurredOn.toString(),
                  nextContactOn == null ? null : nextContactOn.toString(),
                  outcome,
                  command.durationSeconds(),
                  command.nextFollowupAt()));
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("RENEWAL_INTENT_WRITE");
            var writable = readable(verified, action);
            var updated =
                sql.fetchOne(
                    "update servicerecords.renewal_intent set status='CONVERTED',handoff_request_id=?,"
                        + "handoff_customer_id=?,handoff_followup_id=?,handoff_at=CURRENT_TIMESTAMP,"
                        + "updated_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status='OPEN' returning id",
                    command.requestId(),
                    followup.customerId(),
                    followup.id(),
                    intentId,
                    command.expectedVersion());
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            audit.record(
                "RENEWAL_INTENT_CONVERTED",
                intentId,
                pending.schoolId(),
                "followup=" + followup.id());
            return view(intentId, writable);
          });
    }
  }

  @Override
  public RenewalPage list(
      UUID schoolId,
      UUID studentId,
      String status,
      String level,
      String dueBefore,
      int page,
      int size) {
    requirePage(page, size);
    if (status != null && !STATUSES.contains(status))
      throw new IllegalArgumentException("续费意愿状态无效");
    if (level != null && !LEVELS.contains(level)) throw new IllegalArgumentException("续费意愿等级无效");
    var dueDate = date(dueBefore, "到期日期", true);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("RENEWAL_INTENT_READ");
            var readable = readable(verified, action);
            if (readable.isEmpty()) return new RenewalPage(List.of(), page, size, 0);
            var conditions = new ArrayList<String>();
            var args = new ArrayList<Object>();
            conditions.add("i.tenant_id=?");
            args.add(verified.tenantId());
            conditions.add("i.school_id in (" + marks(readable.size()) + ")");
            args.addAll(readable);
            if (schoolId != null) {
              conditions.add("i.school_id=?");
              args.add(schoolId);
            }
            if (studentId != null) {
              conditions.add("i.student_id=?");
              args.add(studentId);
            }
            if (status != null) {
              conditions.add("i.status=?");
              args.add(status);
            }
            if (level != null) {
              conditions.add("i.level=?");
              args.add(level);
            }
            if (dueDate != null) {
              conditions.add("i.expected_renewal_on<=?");
              args.add(dueDate);
            }
            var where = String.join(" and ", conditions);
            var total =
                sql.fetchOne(
                        "select count(*) as total from servicerecords.renewal_intent i where "
                            + where,
                        args.toArray())
                    .get("total", Long.class);
            var pageArgs = new ArrayList<>(args);
            pageArgs.add(size);
            pageArgs.add((long) page * size);
            var rows =
                sql.fetch(
                    "select i.*,s.name as student_name,s.student_no as student_no,"
                        + CREATOR_NAME
                        + " from servicerecords.renewal_intent i"
                        + " left join archive.student s on s.id=i.student_id and s.tenant_id=i.tenant_id"
                        + " left join identity.account ca on ca.id=i.created_by and ca.tenant_id=i.tenant_id"
                        + " left join organization.employee ce on ce.tenant_id=i.tenant_id and ce.account_id=i.created_by"
                        + " where "
                        + where
                        + " order by i.expected_renewal_on,i.created_at desc limit ? offset ?",
                    pageArgs.toArray());
            return new RenewalPage(rows.stream().map(this::toView).toList(), page, size, total);
          });
    }
  }

  @Override
  public RenewalView get(UUID intentId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("RENEWAL_INTENT_READ");
            return view(intentId, readable(verified, action));
          });
    }
  }

  @Override
  public int dispatchDue(UUID tenantId, LocalDate today) {
    if (tenantId == null || today == null) throw new IllegalArgumentException("需要租户与日期");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          tenantId,
          () -> {
            var rows =
                sql.fetch(
                    "select i.id,i.school_id,i.student_id,i.created_by,i.expected_renewal_on,"
                        + "s.name as student_name from servicerecords.renewal_intent i"
                        + " left join archive.student s on s.id=i.student_id and s.tenant_id=i.tenant_id"
                        + " where i.tenant_id=? and i.status='OPEN' and i.reminded_at is null"
                        + " and i.expected_renewal_on between ? and ?"
                        + " order by i.expected_renewal_on",
                    tenantId,
                    today,
                    today.plusDays(REMINDER_WINDOW_DAYS));
            var count = 0;
            for (var row : rows) {
              var intentId = row.get("id", UUID.class);
              var studentId = row.get("student_id", UUID.class);
              var recipients = new LinkedHashSet<UUID>();
              students.ownerAccount(studentId).ifPresent(recipients::add);
              var creator = row.get("created_by", UUID.class);
              if (creator != null) recipients.add(creator);
              if (!recipients.isEmpty())
                publisher.publishSystem(
                    new BusinessNotice(
                        tenantId,
                        row.get("school_id", UUID.class),
                        null,
                        "RENEWAL_INTENT_DUE_REMINDER",
                        "RENEWAL_INTENT_READ",
                        "RENEWAL_INTENT_DUE:" + intentId,
                        "续费意愿到期提醒",
                        remindBody(
                            row.get("student_name", String.class),
                            row.get("expected_renewal_on", LocalDate.class)),
                        "RENEWAL_INTENT",
                        intentId,
                        "/service-records/renewals?intentId=" + intentId,
                        null,
                        List.of(),
                        List.of(),
                        List.of(),
                        List.copyOf(recipients),
                        List.of(),
                        Map.of(
                            "expectedRenewalOn",
                            row.get("expected_renewal_on", LocalDate.class).toString())));
              sql.execute(
                  "update servicerecords.renewal_intent set reminded_at=CURRENT_TIMESTAMP"
                      + " where id=? and reminded_at is null",
                  intentId);
              audit.recordAs(
                  tenantId,
                  creator,
                  "RENEWAL_INTENT_REMINDED",
                  intentId,
                  row.get("school_id", UUID.class),
                  "expected=" + row.get("expected_renewal_on", LocalDate.class));
              count++;
            }
            return count;
          });
    }
  }

  private static final String CREATOR_NAME = "coalesce(ce.name,ca.login,'') as created_by_name";

  private static String remindBody(String studentName, LocalDate expected) {
    var name = studentName == null ? "学员" : studentName;
    if (name.length() > 40) name = name.substring(0, 40);
    return "学员 " + name + " 预计 " + expected + " 续费，请及时跟进。";
  }

  private static boolean validDuration(Integer seconds) {
    return seconds != null && seconds >= 0 && seconds <= 86399;
  }

  private static String level(String value) {
    var level = value == null ? "" : value.strip();
    if (!LEVELS.contains(level)) throw new IllegalArgumentException("续费意愿等级无效");
    return level;
  }

  private Record lock(UUID intentId) {
    if (intentId == null) throw new IllegalArgumentException("需要续费意愿");
    var row =
        sql.fetchOne("select * from servicerecords.renewal_intent where id=? for update", intentId);
    if (row == null) throw new AccessDeniedException("续费意愿不存在或不可访问");
    return row;
  }

  private RenewalView view(UUID intentId, Set<UUID> readable) {
    var row =
        sql.fetchOne(
            "select i.*,s.name as student_name,s.student_no as student_no,"
                + CREATOR_NAME
                + " from servicerecords.renewal_intent i"
                + " left join archive.student s on s.id=i.student_id and s.tenant_id=i.tenant_id"
                + " left join identity.account ca on ca.id=i.created_by and ca.tenant_id=i.tenant_id"
                + " left join organization.employee ce on ce.tenant_id=i.tenant_id and ce.account_id=i.created_by"
                + " where i.id=?",
            intentId);
    if (row == null || !readable.contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("续费意愿不存在或不可访问");
    return toView(row);
  }

  private RenewalView toView(Record row) {
    return new RenewalView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("student_id", UUID.class),
        row.get("student_no", String.class),
        row.get("student_name", String.class),
        row.get("level", String.class),
        row.get("intended_course", String.class),
        row.get("expected_renewal_on", LocalDate.class).toString(),
        row.get("note", String.class),
        row.get("status", String.class),
        row.get("created_by", UUID.class),
        row.get("created_by_name", String.class),
        iso(row.get("created_at", OffsetDateTime.class)),
        row.get("handoff_customer_id", UUID.class),
        row.get("handoff_followup_id", UUID.class),
        iso(row.get("handoff_at", OffsetDateTime.class)),
        row.get("version", Integer.class));
  }

  private record Pending(UUID studentId, UUID schoolId, boolean done, Set<UUID> writable) {}
}
