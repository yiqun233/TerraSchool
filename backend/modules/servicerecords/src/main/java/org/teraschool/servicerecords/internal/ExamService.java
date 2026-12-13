package org.teraschool.servicerecords.internal;

import static org.teraschool.servicerecords.internal.ServiceRecordSupport.BUSINESS_ZONE;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.date;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.ids;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.instant;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.iso;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.marks;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.optionalText;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.readable;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.requirePage;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.requireSchool;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.score;
import static org.teraschool.servicerecords.internal.ServiceRecordSupport.text;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.archive.api.StudentAudit;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.servicerecords.api.ExamCommands;
import org.teraschool.servicerecords.api.ExamQueries;
import org.teraschool.servicerecords.api.ServiceRecordsConflict;
import org.teraschool.teaching.api.TeachingAccess;

/** I06-01 考试组织与成绩：创建时快照名单，成绩逐条幂等录入，结果发布后开放查询。 */
@Service
public class ExamService implements ExamCommands, ExamQueries {
  private static final Set<String> STATUSES = Set.of("DRAFT", "PUBLISHED");
  private static final Set<String> RESULT_STATUSES = Set.of("RECORDED", "ABSENT");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final StudentAccess students;
  private final StudentAudit audit;
  private final ServiceRecordSupport support;
  private final TeachingAccess teaching;

  public ExamService(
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
  public ExamView create(Create command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要学校与请求身份");
    var name = text(command.name(), "考试名称", 100);
    var subject = text(command.subject(), "科目", 50);
    var fullScore = score(command.fullScore(), "满分", null);
    var passScore = score(command.passScore(), "及格线", fullScore);
    var examAt = instant(command.examAt(), "考试时间", false);
    var classIds = ServiceRecordSupport.distinct(command.classIds());
    var studentIds = ServiceRecordSupport.distinct(command.studentIds());
    if (classIds.isEmpty() && studentIds.isEmpty())
      throw new IllegalArgumentException("至少选择参与班级或学员");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("EXAM_MAINTAIN");
            var writable = readable(verified, action);
            requireSchool(writable, command.schoolId());
            var school = schools.require(command.schoolId());
            if (!school.active()) throw new IllegalStateException("学校已停用");
            validateClasses(classIds, command.schoolId());
            validateStudents(studentIds, command.schoolId());
            var fingerprint =
                ServiceRecordSupport.fingerprint(
                    "EXAM",
                    command.schoolId().toString(),
                    name,
                    subject,
                    fullScore.toPlainString(),
                    passScore.toPlainString(),
                    iso(examAt),
                    ids(classIds),
                    ids(studentIds));
            var prior =
                sql.fetchOne(
                    "select id,fingerprint from servicerecords.exam where tenant_id=? and created_by=? and request_id=?",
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
                "insert into servicerecords.exam(id,tenant_id,school_id,name,subject,full_score,"
                    + "pass_score,exam_at,status,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?::timestamptz,'DRAFT',?,?,?)",
                id,
                verified.tenantId(),
                command.schoolId(),
                name,
                subject,
                fullScore,
                passScore,
                examAt,
                verified.accountId(),
                command.requestId(),
                fingerprint);
            writeTargets(id, verified.tenantId(), command.schoolId(), classIds, studentIds);
            audit.record("EXAM_CREATED", id, command.schoolId(), "subject=" + subject);
            return view(id, writable);
          });
    }
  }

  @Override
  public ExamView update(UUID examId, Update command) {
    if (command == null) throw new IllegalArgumentException("需要更新内容");
    var name = text(command.name(), "考试名称", 100);
    var subject = text(command.subject(), "科目", 50);
    var fullScore = score(command.fullScore(), "满分", null);
    var passScore = score(command.passScore(), "及格线", fullScore);
    var examAt = instant(command.examAt(), "考试时间", false);
    var classIds = ServiceRecordSupport.distinct(command.classIds());
    var studentIds = ServiceRecordSupport.distinct(command.studentIds());
    if (classIds.isEmpty() && studentIds.isEmpty())
      throw new IllegalArgumentException("至少选择参与班级或学员");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("EXAM_MAINTAIN");
            var writable = readable(verified, action);
            var row = lock(examId);
            var schoolId = row.get("school_id", UUID.class);
            requireSchool(writable, schoolId);
            if (!"DRAFT".equals(row.get("status", String.class)))
              throw new ServiceRecordsConflict("EXAM_NOT_EDITABLE");
            var recorded =
                sql.fetchOne(
                        "select count(*) as total from servicerecords.exam_participant"
                            + " where exam_id=? and status<>'PENDING'",
                        examId)
                    .get("total", Long.class);
            if (recorded != null && recorded > 0)
              throw new ServiceRecordsConflict("EXAM_HAS_RESULTS");
            validateClasses(classIds, schoolId);
            validateStudents(studentIds, schoolId);
            var updated =
                sql.fetchOne(
                    "update servicerecords.exam set name=?,subject=?,full_score=?,pass_score=?,"
                        + "exam_at=?::timestamptz,updated_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status='DRAFT' returning id",
                    name,
                    subject,
                    fullScore,
                    passScore,
                    examAt,
                    examId,
                    command.expectedVersion());
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            sql.execute("delete from servicerecords.exam_class where exam_id=?", examId);
            sql.execute("delete from servicerecords.exam_participant where exam_id=?", examId);
            writeTargets(examId, verified.tenantId(), schoolId, classIds, studentIds);
            audit.record("EXAM_UPDATED", examId, schoolId, "subject=" + subject);
            return view(examId, writable);
          });
    }
  }

  @Override
  public ExamView publish(UUID examId, long expectedVersion) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("EXAM_MAINTAIN");
            var writable = readable(verified, action);
            var row = lock(examId);
            var schoolId = row.get("school_id", UUID.class);
            requireSchool(writable, schoolId);
            if ("PUBLISHED".equals(row.get("status", String.class)))
              throw new ServiceRecordsConflict("EXAM_ALREADY_PUBLISHED");
            var updated =
                sql.fetchOne(
                    "update servicerecords.exam set status='PUBLISHED',published_by=?,"
                        + "published_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where id=? and version=? and status='DRAFT' returning id",
                    verified.accountId(),
                    examId,
                    expectedVersion);
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            audit.record("EXAM_PUBLISHED", examId, schoolId, "");
            return view(examId, writable);
          });
    }
  }

  @Override
  public ExamParticipantView recordResult(UUID examId, ResultInput input) {
    if (input == null || input.requestId() == null || input.studentId() == null)
      throw new IllegalArgumentException("需要学员与请求身份");
    var status = input.status() == null ? "" : input.status().strip();
    if (!RESULT_STATUSES.contains(status)) throw new IllegalArgumentException("成绩状态无效");
    var comment = optionalText(input.comment(), "评语", 500);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("EXAM_MAINTAIN");
            var writable = readable(verified, action);
            var exam = lock(examId);
            var schoolId = exam.get("school_id", UUID.class);
            requireSchool(writable, schoolId);
            if (!"PUBLISHED".equals(exam.get("status", String.class)))
              throw new ServiceRecordsConflict("EXAM_NOT_PUBLISHED");
            if (exam.get("results_published_at", OffsetDateTime.class) != null)
              throw new ServiceRecordsConflict("EXAM_RESULTS_PUBLISHED");
            var fullScore = exam.get("full_score", BigDecimal.class);
            var value = "RECORDED".equals(status) ? score(input.score(), "得分", fullScore) : null;
            var fingerprint =
                ServiceRecordSupport.fingerprint(
                    "EXAM_RESULT",
                    examId.toString(),
                    input.studentId().toString(),
                    status,
                    value == null ? "" : value.toPlainString(),
                    comment == null ? "" : comment);
            var prior =
                sql.fetchOne(
                    "select fingerprint from servicerecords.exam_result_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    verified.tenantId(),
                    verified.accountId(),
                    input.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new ServiceRecordsConflict("IDEMPOTENCY_MISMATCH");
              return participant(examId, input.studentId());
            }
            var participant =
                sql.fetchOne(
                    "select * from servicerecords.exam_participant"
                        + " where exam_id=? and student_id=? for update",
                    examId,
                    input.studentId());
            if (participant == null) throw new ServiceRecordsConflict("EXAM_PARTICIPANT_REQUIRED");
            var updated =
                sql.fetchOne(
                    "update servicerecords.exam_participant set status=?,score=?,comment=?,"
                        + "recorded_by=?,recorded_at=CURRENT_TIMESTAMP,version=version+1"
                        + " where exam_id=? and student_id=? and version=? returning student_id",
                    status,
                    value,
                    comment,
                    verified.accountId(),
                    examId,
                    input.studentId(),
                    input.expectedVersion());
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into servicerecords.exam_result_request(tenant_id,actor_id,request_id,"
                    + "exam_id,student_id,fingerprint) values (?,?,?,?,?,?)",
                verified.tenantId(),
                verified.accountId(),
                input.requestId(),
                examId,
                input.studentId(),
                fingerprint);
            audit.record(
                "EXAM_RESULT_RECORDED",
                examId,
                schoolId,
                "student=" + input.studentId() + ",status=" + status);
            return participant(examId, input.studentId());
          });
    }
  }

  @Override
  public ExamView publishResults(UUID examId, long expectedVersion) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("EXAM_RESULT_PUBLISH");
            var writable = readable(verified, action);
            var row = lock(examId);
            var schoolId = row.get("school_id", UUID.class);
            requireSchool(writable, schoolId);
            if (!"PUBLISHED".equals(row.get("status", String.class)))
              throw new ServiceRecordsConflict("EXAM_NOT_PUBLISHED");
            if (row.get("results_published_at", OffsetDateTime.class) != null)
              throw new ServiceRecordsConflict("EXAM_RESULTS_ALREADY_PUBLISHED");
            var updated =
                sql.fetchOne(
                    "update servicerecords.exam set results_published_by=?,"
                        + "results_published_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,"
                        + "version=version+1 where id=? and version=? and results_published_at is null"
                        + " returning id",
                    verified.accountId(),
                    examId,
                    expectedVersion);
            if (updated == null) throw new ServiceRecordsConflict("VERSION_CONFLICT");
            audit.record("EXAM_RESULTS_PUBLISHED", examId, schoolId, "");
            return view(examId, writable);
          });
    }
  }

  @Override
  public ExamPage list(UUID schoolId, String status, String from, String to, int page, int size) {
    requirePage(page, size);
    if (status != null && !STATUSES.contains(status)) throw new IllegalArgumentException("考试状态无效");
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
            var action = actors.requireActionInTransaction("EXAM_READ");
            var readable = readable(verified, action);
            if (readable.isEmpty()) return new ExamPage(List.of(), page, size, 0);
            var conditions = new ArrayList<String>();
            var args = new ArrayList<Object>();
            conditions.add("e.tenant_id=?");
            args.add(verified.tenantId());
            conditions.add("e.school_id in (" + marks(readable.size()) + ")");
            args.addAll(readable);
            if (schoolId != null) {
              conditions.add("e.school_id=?");
              args.add(schoolId);
            }
            if (status != null) {
              conditions.add("e.status=?");
              args.add(status);
            }
            if (fromDate != null) {
              conditions.add("e.exam_at>=?::timestamptz");
              args.add(fromDate.atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
            }
            if (toDate != null) {
              conditions.add("e.exam_at<?::timestamptz");
              args.add(toDate.plusDays(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
            }
            var where = String.join(" and ", conditions);
            var total =
                sql.fetchOne(
                        "select count(*) as total from servicerecords.exam e where " + where,
                        args.toArray())
                    .get("total", Long.class);
            var pageArgs = new ArrayList<>(args);
            pageArgs.add(size);
            pageArgs.add((long) page * size);
            var rows =
                sql.fetch(
                    "select e.*,"
                        + CREATOR_NAME
                        + " from servicerecords.exam e"
                        + " left join identity.account ca on ca.id=e.created_by and ca.tenant_id=e.tenant_id"
                        + " left join organization.employee ce on ce.tenant_id=e.tenant_id and ce.account_id=e.created_by"
                        + " where "
                        + where
                        + " order by e.exam_at desc,e.id desc limit ? offset ?",
                    pageArgs.toArray());
            var classes = classesOf(rows.stream().map(r -> r.get("id", UUID.class)).toList());
            return new ExamPage(
                rows.stream().map(r -> toView(r, classes)).toList(), page, size, total);
          });
    }
  }

  @Override
  public ExamDetail detail(UUID examId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("EXAM_READ");
            var readable = readable(verified, action);
            var exam = view(examId, readable);
            // 成绩发布后，只有 EXAM_READ 的教师也能查成绩；未发布时仅维护者可看名单与统计。
            if (!canMaintain(exam.schoolId()) && exam.resultsPublishedAt() == null)
              return new ExamDetail(exam, List.of(), null);
            return new ExamDetail(exam, participants(examId), statsInternal(examId));
          });
    }
  }

  @Override
  public ExamStats stats(UUID examId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var action = actors.requireActionInTransaction("EXAM_READ");
            var readable = readable(verified, action);
            var row =
                ServiceRecordSupport.requireRow(
                    sql.fetchOne(
                        "select school_id,results_published_at from servicerecords.exam where id=?",
                        examId),
                    "考试不存在或不可访问");
            if (!readable.contains(row.get("school_id", UUID.class)))
              throw new AccessDeniedException("考试不存在或不可访问");
            var schoolId = row.get("school_id", UUID.class);
            if (row.get("results_published_at", OffsetDateTime.class) == null
                && !canMaintain(schoolId))
              throw new ServiceRecordsConflict("EXAM_RESULTS_NOT_PUBLISHED");
            return statsInternal(examId);
          });
    }
  }

  private boolean canMaintain(UUID schoolId) {
    try {
      return actors.requireActionInTransaction("EXAM_MAINTAIN").schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private static final String CREATOR_NAME = "coalesce(ce.name,ca.login,'') as created_by_name";

  private void validateClasses(List<UUID> classIds, UUID schoolId) {
    for (var classId : classIds) {
      var classRef = teaching.requireClass(classId);
      if (!schoolId.equals(classRef.schoolId())) throw new IllegalArgumentException("班级不属于所选学校");
    }
  }

  private void validateStudents(List<UUID> studentIds, UUID schoolId) {
    for (var studentId : studentIds) {
      var student = students.require(studentId);
      if (!schoolId.equals(student.schoolId())) throw new IllegalArgumentException("学员不属于所选学校");
    }
  }

  private void writeTargets(
      UUID examId, UUID tenantId, UUID schoolId, List<UUID> classIds, List<UUID> studentIds) {
    for (var classId : classIds)
      sql.execute(
          "insert into servicerecords.exam_class(tenant_id,exam_id,school_id,class_id) values (?,?,?,?)",
          tenantId,
          examId,
          schoolId,
          classId);
    var roster = new LinkedHashMap<UUID, UUID>();
    for (var classId : classIds)
      for (var member : teaching.activeStudents(classId))
        roster.putIfAbsent(member.studentId(), classId);
    for (var studentId : studentIds) roster.putIfAbsent(studentId, null);
    for (var entry : roster.entrySet())
      sql.execute(
          "insert into servicerecords.exam_participant(tenant_id,exam_id,student_id,school_id,class_id)"
              + " values (?,?,?,?,?)",
          tenantId,
          examId,
          entry.getKey(),
          schoolId,
          entry.getValue());
  }

  private Record lock(UUID examId) {
    if (examId == null) throw new IllegalArgumentException("需要考试");
    var row = sql.fetchOne("select * from servicerecords.exam where id=? for update", examId);
    if (row == null) throw new AccessDeniedException("考试不存在或不可访问");
    return row;
  }

  private ExamView view(UUID examId, Set<UUID> readable) {
    var row =
        sql.fetchOne(
            "select e.*,"
                + CREATOR_NAME
                + " from servicerecords.exam e"
                + " left join identity.account ca on ca.id=e.created_by and ca.tenant_id=e.tenant_id"
                + " left join organization.employee ce on ce.tenant_id=e.tenant_id and ce.account_id=e.created_by"
                + " where e.id=?",
            examId);
    if (row == null || !readable.contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("考试不存在或不可访问");
    var classes = classesOf(List.of(examId));
    return toView(row, classes);
  }

  private ExamView toView(Record row, Map<UUID, List<UUID>> classes) {
    return new ExamView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("subject", String.class),
        row.get("full_score", BigDecimal.class),
        row.get("pass_score", BigDecimal.class),
        iso(row.get("exam_at", OffsetDateTime.class)),
        row.get("status", String.class),
        row.get("created_by", UUID.class),
        row.get("created_by_name", String.class),
        iso(row.get("created_at", OffsetDateTime.class)),
        iso(row.get("published_at", OffsetDateTime.class)),
        iso(row.get("results_published_at", OffsetDateTime.class)),
        row.get("version", Integer.class),
        classes.getOrDefault(row.get("id", UUID.class), List.of()));
  }

  private Map<UUID, List<UUID>> classesOf(List<UUID> examIds) {
    var result = new HashMap<UUID, List<UUID>>();
    if (examIds.isEmpty()) return result;
    var args = new ArrayList<Object>(examIds);
    var rows =
        sql.fetch(
            "select exam_id,class_id from servicerecords.exam_class where exam_id in ("
                + marks(examIds.size())
                + ")",
            args.toArray());
    for (var row : rows)
      result
          .computeIfAbsent(row.get("exam_id", UUID.class), k -> new ArrayList<>())
          .add(row.get("class_id", UUID.class));
    return result;
  }

  private List<ExamParticipantView> participants(UUID examId) {
    var rows =
        sql.fetch(
            "select p.*,s.student_no as student_no,s.name as student_name"
                + " from servicerecords.exam_participant p"
                + " left join archive.student s on s.id=p.student_id and s.tenant_id=p.tenant_id"
                + " where p.exam_id=? order by s.student_no,p.student_id",
            examId);
    var classIds = new LinkedHashSet<UUID>();
    for (var row : rows)
      if (row.get("class_id", UUID.class) != null) classIds.add(row.get("class_id", UUID.class));
    var classes =
        classIds.isEmpty() ? Map.<UUID, TeachingAccess.ClassRef>of() : teaching.classRefs(classIds);
    return rows.stream()
        .map(
            row -> {
              var classId = row.get("class_id", UUID.class);
              var classRef = classId == null ? null : classes.get(classId);
              return new ExamParticipantView(
                  row.get("student_id", UUID.class),
                  row.get("student_no", String.class),
                  row.get("student_name", String.class),
                  classId,
                  classRef == null ? null : classRef.name(),
                  row.get("status", String.class),
                  row.get("score", BigDecimal.class),
                  row.get("comment", String.class),
                  row.get("recorded_by", UUID.class),
                  iso(row.get("recorded_at", OffsetDateTime.class)),
                  row.get("version", Integer.class));
            })
        .toList();
  }

  private ExamParticipantView participant(UUID examId, UUID studentId) {
    return participants(examId).stream()
        .filter(item -> item.studentId().equals(studentId))
        .findFirst()
        .orElseThrow(() -> new ServiceRecordsConflict("EXAM_PARTICIPANT_REQUIRED"));
  }

  private ExamStats statsInternal(UUID examId) {
    var row =
        sql.fetchOne(
            "select count(*) as participants,"
                + " count(*) filter (where p.status='RECORDED') as recorded,"
                + " count(*) filter (where p.status='ABSENT') as absent,"
                + " count(*) filter (where p.status='PENDING') as pending,"
                + " avg(p.score) filter (where p.status='RECORDED') as average,"
                + " max(p.score) filter (where p.status='RECORDED') as highest,"
                + " min(p.score) filter (where p.status='RECORDED') as lowest,"
                + " count(*) filter (where p.status='RECORDED' and p.score>=e.pass_score) as passed"
                + " from servicerecords.exam_participant p join servicerecords.exam e on e.id=p.exam_id"
                + " where p.exam_id=?",
            examId);
    var recorded = row.get("recorded", Integer.class);
    var passed = row.get("passed", Integer.class);
    var average = row.get("average", BigDecimal.class);
    BigDecimal passRate = null;
    if (recorded != null && recorded > 0)
      passRate =
          BigDecimal.valueOf(passed == null ? 0 : passed)
              .multiply(BigDecimal.valueOf(100))
              .divide(BigDecimal.valueOf(recorded), 2, RoundingMode.HALF_UP);
    return new ExamStats(
        row.get("participants", Integer.class),
        recorded,
        row.get("absent", Integer.class),
        row.get("pending", Integer.class),
        average == null ? null : average.setScale(2, RoundingMode.HALF_UP),
        row.get("highest", BigDecimal.class),
        row.get("lowest", BigDecimal.class),
        passRate);
  }
}
