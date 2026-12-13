package org.teraschool.servicerecords.internal;

import static org.teraschool.servicerecords.internal.ServiceRecordSupport.BUSINESS_ZONE;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.date;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.instant;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.iso;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.marks;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.readable;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.requirePage;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.requireSchool;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.text;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.archive.api.StudentAudit;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.servicerecords.api.InterviewCommands;
import org.teraschool.servicerecords.api.InterviewQueries;
import org.teraschool.servicerecords.api.ServiceRecordsConflict;
import org.teraschool.teaching.api.TeachingAccess;

/** I04-01 访谈登记：草稿可改，提交冻结，主管修订逐次留痕。 */
@Service
public class InterviewService implements InterviewCommands, InterviewQueries {
  private static final Set<String> METHODS = Set.of("IN_PERSON", "PHONE", "WECHAT", "OTHER");
  private static final Set<String> STATUSES = Set.of("DRAFT", "SUBMITTED");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final StudentAccess students;
  private final StudentAudit audit;
  private final ServiceRecordSupport support;
  private final TeachingAccess teaching;

  public InterviewService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      StudentAccess students,
      StudentAudit audit,
      ServiceRecordSupport support,
      TeachingAccess teaching) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.students = students;
    this.audit = audit;
    this.support = support;
    this.teaching = teaching;
  }

  @Override
  public InterviewView create(Create command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要学校与请求身份");
    var method = method(command.method());
    var topic = text(command.topic(), "访谈主题", 100);
    var content = text(command.content(), "访谈内容", 4000);
    var next = instant(command.nextFollowUpAt(), "下次跟进时间", true);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("SERVICE_INTERVIEW_WRITE");
            var writable = readable(verified, action);
            requireSchool(writable, command.schoolId());
            requireActiveSchool(command.schoolId());
            var target =
                target(verified, command.schoolId(), command.studentId(), command.classId());
            var fingerprint =
                ServiceRecordSupport.fingerprint(
                    "INTERVIEW",
                    command.schoolId().toString(),
                    target.studentId() == null ? "" : target.studentId().toString(),
                    target.classId() == null ? "" : target.classId().toString(),
                    method,
                    topic,
                    content,
                    iso(next));
            var prior =
                sql.fetchOne(
                    "select id,fingerprint from servicerecords.interview where tenant_id=? and created_by=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new ServiceRecordsConflict("IDEMPOTENCY_MISMATCH");
              return view(
                  prior.get("id", UUID.class),
                  readable(verified, actors.requireActionInTransaction("SERVICE_INTERVIEW_READ")));
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into servicerecords.interview(id,tenant_id,school_id,target_type,student_id,class_id,"
                    + "method,topic,content,next_follow_up_at,status,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,?,?::timestamptz,'DRAFT',?,?,?)",
                id,
                verified.tenantId(),
                command.schoolId(),
                target.targetType(),
                target.studentId(),
                target.classId(),
                method,
                topic,
                content,
                next,
                verified.accountId(),
                command.requestId(),
                fingerprint);
            audit.record("INTERVIEW_CREATED", id, command.schoolId(), "method=" + method);
            return view(id, writable);
          });
    }
  }

  @Override
  public InterviewView update(UUID interviewId, Update command) {
    if (command == null) throw new IllegalArgumentException("需要更新内容");
    var method = method(command.method());
    var topic = text(command.topic(), "访谈主题", 100);
    var content = text(command.content(), "访谈内容", 4000);
    var next = instant(command.nextFollowUpAt(), "下次跟进时间", true);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("SERVICE_INTERVIEW_WRITE");
            var writable = readable(verified, action);
            var row = lock(interviewId);
            requireSchool(writable, row.get("school_id", UUID.class));
            requireActiveSchool(row.get("school_id", UUID.class));
            if (!"DRAFT".equals(row.get("status", String.class)))
              throw new ServiceRecordsConflict("INTERVIEW_NOT_EDITABLE");
            var target =
                target(
                    verified,
                    row.get("school_id", UUID.class),
                    command.studentId(),
                    command.classId());
            var updated =
                sql.fetchOne(
                    "update servicerecords.interview set target_type=?,student_id=?,class_id=?,method=?,"
                        + "topic=?,content=?,next_follow_up_at=?::timestamptz,updated_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status='DRAFT'"
                        + " returning id",
                    target.targetType(),
                    target.studentId(),
                    target.classId(),
                    method,
                    topic,
                    content,
                    next,
                    interviewId,
                    command.expectedVersion());
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            audit.record(
                "INTERVIEW_UPDATED",
                interviewId,
                row.get("school_id", UUID.class),
                "method=" + method);
            return view(interviewId, writable);
          });
    }
  }

  @Override
  public InterviewView submit(UUID interviewId, long expectedVersion) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("SERVICE_INTERVIEW_WRITE");
            var writable = readable(verified, action);
            var row = lock(interviewId);
            requireSchool(writable, row.get("school_id", UUID.class));
            var status = row.get("status", String.class);
            if ("SUBMITTED".equals(status))
              throw new ServiceRecordsConflict("INTERVIEW_ALREADY_SUBMITTED");
            var updated =
                sql.fetchOne(
                    "update servicerecords.interview set status='SUBMITTED',submitted_by=?,"
                        + "submitted_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status='DRAFT' returning id",
                    verified.accountId(),
                    interviewId,
                    expectedVersion);
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            audit.record("INTERVIEW_SUBMITTED", interviewId, row.get("school_id", UUID.class), "");
            return view(interviewId, writable);
          });
    }
  }

  @Override
  public InterviewView revise(UUID interviewId, Revise command) {
    if (command == null) throw new IllegalArgumentException("需要修订内容");
    var topic = text(command.topic(), "访谈主题", 100);
    var content = text(command.content(), "访谈内容", 4000);
    var next = instant(command.nextFollowUpAt(), "下次跟进时间", true);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("SERVICE_INTERVIEW_REVIEW");
            var writable = readable(verified, action);
            var row = lock(interviewId);
            requireSchool(writable, row.get("school_id", UUID.class));
            if (!"SUBMITTED".equals(row.get("status", String.class)))
              throw new ServiceRecordsConflict("INTERVIEW_NOT_SUBMITTED");
            var revision = row.get("revision_no", Integer.class) + 1;
            sql.execute(
                "insert into servicerecords.interview_revision(tenant_id,interview_id,school_id,revision_no,"
                    + "before_topic,after_topic,before_content,after_content,before_next_follow_up_at,"
                    + "after_next_follow_up_at,changed_by) values (?,?,?,?,?,?,?,?,?::timestamptz,?::timestamptz,?)",
                verified.tenantId(),
                interviewId,
                row.get("school_id", UUID.class),
                revision,
                row.get("topic", String.class),
                topic,
                row.get("content", String.class),
                content,
                row.get("next_follow_up_at", OffsetDateTime.class),
                next,
                verified.accountId());
            var updated =
                sql.fetchOne(
                    "update servicerecords.interview set topic=?,content=?,next_follow_up_at=?::timestamptz,"
                        + "last_revised_by=?,last_revised_at=CURRENT_TIMESTAMP,revision_no=?,"
                        + "updated_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status='SUBMITTED' returning id",
                    topic,
                    content,
                    next,
                    verified.accountId(),
                    revision,
                    interviewId,
                    command.expectedVersion());
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            audit.record(
                "INTERVIEW_REVISED",
                interviewId,
                row.get("school_id", UUID.class),
                "revision=" + revision);
            return view(interviewId, writable);
          });
    }
  }

  @Override
  public InterviewPage list(
      UUID schoolId,
      UUID studentId,
      UUID classId,
      String from,
      String to,
      UUID createdBy,
      String status,
      int page,
      int size) {
    requirePage(page, size);
    if (status != null && !STATUSES.contains(status)) throw new IllegalArgumentException("访谈状态无效");
    var fromDate = date(from, "开始日期", true);
    var toDate = date(to, "结束日期", true);
    if (fromDate != null && toDate != null && toDate.isBefore(fromDate))
      throw new IllegalArgumentException("结束日期不能早于开始日期");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("SERVICE_INTERVIEW_READ");
            var readable = readable(verified, action);
            if (readable.isEmpty()) return new InterviewPage(List.of(), page, size, 0);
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
            if (classId != null) {
              conditions.add("i.class_id=?");
              args.add(classId);
            }
            if (createdBy != null) {
              conditions.add("i.created_by=?");
              args.add(createdBy);
            }
            if (status != null) {
              conditions.add("i.status=?");
              args.add(status);
            }
            if (fromDate != null) {
              conditions.add("i.created_at>=?::timestamptz");
              args.add(fromDate.atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
            }
            if (toDate != null) {
              conditions.add("i.created_at<?::timestamptz");
              args.add(toDate.plusDays(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
            }
            var where = String.join(" and ", conditions);
            var total =
                sql.fetchOne(
                        "select count(*) as total from servicerecords.interview i where " + where,
                        args.toArray())
                    .get("total", Long.class);
            var pageArgs = new ArrayList<>(args);
            pageArgs.add(size);
            pageArgs.add((long) page * size);
            var rows =
                sql.fetch(
                    "select i.*,"
                        + STUDENT_NAME
                        + ","
                        + CREATOR_NAME
                        + " from servicerecords.interview i"
                        + " left join archive.student s on s.id=i.student_id and s.tenant_id=i.tenant_id"
                        + " left join identity.account ca on ca.id=i.created_by and ca.tenant_id=i.tenant_id"
                        + " left join organization.employee ce on ce.tenant_id=i.tenant_id and ce.account_id=i.created_by"
                        + " where "
                        + where
                        + " order by i.created_at desc,i.id desc limit ? offset ?",
                    pageArgs.toArray());
            var ids = new ArrayList<UUID>();
            for (var row : rows)
              if (row.get("class_id", UUID.class) != null) ids.add(row.get("class_id", UUID.class));
            var classes =
                ids.isEmpty()
                    ? java.util.Map.<UUID, TeachingAccess.ClassRef>of()
                    : teaching.classRefs(ids);
            return new InterviewPage(
                rows.stream().map(row -> toView(row, classes)).toList(), page, size, total);
          });
    }
  }

  @Override
  public InterviewView get(UUID interviewId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("SERVICE_INTERVIEW_READ");
            return view(interviewId, readable(verified, action));
          });
    }
  }

  @Override
  public List<InterviewRevisionView> revisions(UUID interviewId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("SERVICE_INTERVIEW_READ");
            var readable = readable(verified, action);
            var row =
                sql.fetchOne(
                    "select school_id from servicerecords.interview where id=?", interviewId);
            if (row == null || !readable.contains(row.get("school_id", UUID.class)))
              throw new AccessDeniedException("访谈不存在或不可访问");
            return sql.fetch(
                    "select r.*,coalesce(e.name,a.login,'') as changed_by_name"
                        + " from servicerecords.interview_revision r"
                        + " left join identity.account a on a.id=r.changed_by and a.tenant_id=r.tenant_id"
                        + " left join organization.employee e on e.tenant_id=r.tenant_id and e.account_id=r.changed_by"
                        + " where r.interview_id=? order by r.revision_no",
                    interviewId)
                .map(
                    revision ->
                        new InterviewRevisionView(
                            revision.get("revision_no", Integer.class),
                            revision.get("before_topic", String.class),
                            revision.get("after_topic", String.class),
                            revision.get("before_content", String.class),
                            revision.get("after_content", String.class),
                            iso(revision.get("before_next_follow_up_at", OffsetDateTime.class)),
                            iso(revision.get("after_next_follow_up_at", OffsetDateTime.class)),
                            revision.get("changed_by", UUID.class),
                            revision.get("changed_by_name", String.class),
                            iso(revision.get("changed_at", OffsetDateTime.class))));
          });
    }
  }

  private static final String STUDENT_NAME = "s.name as student_name,s.student_no as student_no";
  private static final String CREATOR_NAME = "coalesce(ce.name,ca.login,'') as created_by_name";

  private InterviewView view(UUID interviewId, Set<UUID> readable) {
    var row =
        sql.fetchOne(
            "select i.*,"
                + STUDENT_NAME
                + ","
                + CREATOR_NAME
                + " from servicerecords.interview i"
                + " left join archive.student s on s.id=i.student_id and s.tenant_id=i.tenant_id"
                + " left join identity.account ca on ca.id=i.created_by and ca.tenant_id=i.tenant_id"
                + " left join organization.employee ce on ce.tenant_id=i.tenant_id and ce.account_id=i.created_by"
                + " where i.id=?",
            interviewId);
    if (row == null || !readable.contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("访谈不存在或不可访问");
    var classId = row.get("class_id", UUID.class);
    var classes =
        classId == null
            ? java.util.Map.<UUID, TeachingAccess.ClassRef>of()
            : teaching.classRefs(List.of(classId));
    return toView(row, classes);
  }

  private InterviewView toView(Record row, java.util.Map<UUID, TeachingAccess.ClassRef> classes) {
    var classId = row.get("class_id", UUID.class);
    var classRef = classId == null ? null : classes.get(classId);
    return new InterviewView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("student_id", UUID.class),
        row.get("student_name", String.class),
        row.get("student_no", String.class),
        classId,
        classRef == null ? null : classRef.name(),
        row.get("target_type", String.class),
        row.get("method", String.class),
        row.get("topic", String.class),
        row.get("content", String.class),
        iso(row.get("next_follow_up_at", OffsetDateTime.class)),
        row.get("status", String.class),
        row.get("created_by", UUID.class),
        row.get("created_by_name", String.class),
        iso(row.get("created_at", OffsetDateTime.class)),
        iso(row.get("submitted_at", OffsetDateTime.class)),
        row.get("last_revised_by", UUID.class),
        iso(row.get("last_revised_at", OffsetDateTime.class)),
        row.get("version", Integer.class));
  }

  private Record lock(UUID interviewId) {
    if (interviewId == null) throw new IllegalArgumentException("需要访谈");
    var row =
        sql.fetchOne("select * from servicerecords.interview where id=? for update", interviewId);
    if (row == null) throw new AccessDeniedException("访谈不存在或不可访问");
    return row;
  }

  private void requireActiveSchool(UUID schoolId) {
    var school = schools.require(schoolId);
    if (!school.active()) throw new IllegalStateException("学校已停用");
  }

  private Target target(ResourceScope scope, UUID schoolId, UUID studentId, UUID classId) {
    if ((studentId == null) == (classId == null))
      throw new IllegalArgumentException("访谈对象须为一名学员或一个班级");
    if (studentId != null) {
      var student = students.require(studentId);
      if (!schoolId.equals(student.schoolId())) throw new IllegalArgumentException("学员不属于所选学校");
      return new Target("STUDENT", studentId, null);
    }
    var classRef = teaching.requireClass(classId);
    if (!schoolId.equals(classRef.schoolId())) throw new IllegalArgumentException("班级不属于所选学校");
    if (!classRef.status().equals("ACTIVE")) throw new IllegalArgumentException("只能登记在读班级的访谈");
    return new Target("CLASS", null, classId);
  }

  private static String method(String value) {
    var method = value == null ? "" : value.strip();
    if (!METHODS.contains(method)) throw new IllegalArgumentException("访谈方式无效");
    return method;
  }

  private record Target(String targetType, UUID studentId, UUID classId) {}
}
