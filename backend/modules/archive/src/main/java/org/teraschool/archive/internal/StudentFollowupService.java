package org.teraschool.archive.internal;

import static org.teraschool.archive.api.StudentFollowups.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentConflict;
import org.teraschool.archive.api.StudentFollowups;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 学习跟进回访（I02-01）。
 *
 * <p>回访只追加：一条记录代表一次真实发生的沟通，不允许改写；到期待办取每个学员最近一次登记的 nextFollowUpOn，因此“上次说好下次哪天回访”永远来自最新一条记录。
 */
@Service
public class StudentFollowupService implements StudentFollowups {
  private static final Set<String> KINDS = Set.of("PHONE", "VISIT", "ONLINE", "OTHER");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final PortalAccess access;

  public StudentFollowupService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      PortalAccess access) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.access = access;
  }

  @Override
  public StudentFollowupView create(UUID studentId, CreateStudentFollowup command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var kind = kind(command.kind());
    var summary = text(command.summary(), 400, "跟进内容");
    var followedOn = command.followedOn() == null ? LocalDate.now() : command.followedOn();
    var next = command.nextFollowUpOn();
    if (next != null && next.isBefore(followedOn))
      throw new IllegalArgumentException("下次回访日期不能早于本次回访日期");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var grant = access.intersect(scope, actors.requireAction("STUDENT_FOLLOWUP_MAINTAIN"));
      var fingerprint =
          access.fingerprint(
              String.valueOf(studentId),
              kind,
              summary,
              followedOn.toString(),
              String.valueOf(next));
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var inTx =
                access.intersect(
                    verified, actors.requireActionInTransaction("STUDENT_FOLLOWUP_MAINTAIN"));
            var student = access.requireStudent(verified, inTx, studentId);
            sql.fetch(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                scope.tenantId() + ":" + scope.accountId() + ":" + command.requestId());
            var previous =
                sql.fetchOne(
                    "select id,fingerprint from archive.student_followup"
                        + " where tenant_id=? and created_by=? and request_id=?",
                    scope.tenantId(),
                    scope.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              return view(scope.tenantId(), previous.get("id", UUID.class));
            }
            var id =
                sql.fetchOne(
                        "insert into archive.student_followup(tenant_id,student_id,school_id,kind,summary,followed_on,next_follow_up_on,created_by,request_id,fingerprint)"
                            + " values (?,?,?,?,?,?,?,?,?,?) returning id",
                        scope.tenantId(),
                        studentId,
                        student.get("school_id", UUID.class),
                        kind,
                        summary,
                        followedOn,
                        next,
                        verified.accountId(),
                        command.requestId(),
                        fingerprint)
                    .get(0, UUID.class);
            access.audit(
                verified,
                "STUDENT_FOLLOWUP_CREATED",
                studentId,
                student.get("school_id", UUID.class),
                "kind=" + kind);
            return view(scope.tenantId(), id);
          });
    }
  }

  @Override
  public List<StudentFollowupView> list(UUID studentId, int limit) {
    var scope = actors.requireResourceScope("STUDENT");
    var grant = access.intersect(scope, actors.requireAction("STUDENT_FOLLOWUP_READ"));
    return tx.execute(
        scope.tenantId(),
        () -> {
          access.requireStudent(scope, grant, studentId);
          return sql.fetch(
                  "select id,student_id,school_id,kind,summary,followed_on,next_follow_up_on,created_at"
                      + " from archive.student_followup where tenant_id=? and student_id=?"
                      + " order by followed_on desc,id desc limit ?",
                  scope.tenantId(),
                  studentId,
                  clamp(limit))
              .map(StudentFollowupService::followup);
        });
  }

  @Override
  public List<DueFollowupView> due(UUID schoolId, LocalDate until, int limit) {
    var scope = actors.requireResourceScope("STUDENT");
    var grant = access.intersect(scope, actors.requireAction("STUDENT_FOLLOWUP_READ"));
    if (schoolId != null) access.requireSchool(scope, grant, schoolId);
    var schoolsToRead = schoolId == null ? grant : Set.of(schoolId);
    var deadline = until == null ? LocalDate.now() : until;
    if (schoolsToRead.isEmpty()) return List.of();
    var args = new ArrayList<Object>();
    args.add(scope.tenantId());
    args.addAll(schoolsToRead);
    args.add(deadline);

    return tx.execute(
        scope.tenantId(),
        () -> {
          var visibility = access.visibility(scope, args);
          args.add(clamp(limit));
          return sql.fetch(
                  "select s.id,s.student_no,s.name,s.school_id,f.next_follow_up_on,f.summary"
                      + " from archive.student_followup f"
                      + " join archive.student s on s.tenant_id=f.tenant_id and s.id=f.student_id"
                      + " where f.tenant_id=? and s.status='ACTIVE' and s.merged_into_id is null"
                      + " and f.school_id in ("
                      + PortalAccess.marks(schoolsToRead.size())
                      + ")"
                      + " and f.next_follow_up_on is not null and f.next_follow_up_on<=?"
                      + " and f.id=(select f2.id from archive.student_followup f2"
                      + "   where f2.tenant_id=f.tenant_id and f2.student_id=f.student_id"
                      + "   and f2.next_follow_up_on is not null"
                      + "   order by f2.followed_on desc,f2.id desc limit 1)"
                      + visibility
                      + " order by f.next_follow_up_on,s.student_no limit ?",
                  args.toArray())
              .map(
                  row ->
                      new DueFollowupView(
                          row.get("id", UUID.class),
                          row.get("student_no", String.class),
                          row.get("name", String.class),
                          row.get("school_id", UUID.class),
                          row.get("next_follow_up_on", LocalDate.class),
                          row.get("summary", String.class)));
        });
  }

  private StudentFollowupView view(UUID tenantId, UUID id) {
    var row =
        sql.fetchOne(
            "select id,student_id,school_id,kind,summary,followed_on,next_follow_up_on,created_at"
                + " from archive.student_followup where tenant_id=? and id=?",
            tenantId,
            id);
    if (row == null) throw new StudentConflict("FOLLOWUP_NOT_FOUND");
    return followup(row);
  }

  private static StudentFollowupView followup(org.jooq.Record row) {
    var createdAt = row.get("created_at", java.time.OffsetDateTime.class);
    return new StudentFollowupView(
        row.get("id", UUID.class),
        row.get("student_id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("kind", String.class),
        row.get("summary", String.class),
        row.get("followed_on", LocalDate.class),
        row.get("next_follow_up_on", LocalDate.class),
        createdAt == null ? null : createdAt.toInstant());
  }

  private static int clamp(int limit) {
    if (limit <= 0) return 50;
    return Math.min(limit, 200);
  }

  private String kind(String value) {
    var kind = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    if (!KINDS.contains(kind))
      throw new IllegalArgumentException("跟进方式须为 PHONE/VISIT/ONLINE/OTHER");
    return kind;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    var text = value.strip();
    if (text.length() > max) throw new IllegalArgumentException(label + "不超过" + max + "字符");
    return text;
  }
}
