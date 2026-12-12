package org.teraschool.organization.internal;

import static org.teraschool.organization.api.TeacherSharing.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.TeacherShareReferenceCheck;
import org.teraschool.organization.api.TeacherSharing;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/** 跨校共享教师身份；归属、账号权限和人事资料不随共享改变。 */
@Service
public class TeacherSharingService implements TeacherSharing {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolWriteGuard schoolGuard;
  private final List<TeacherShareReferenceCheck> references;
  private final JsonMapper json = JsonMapper.builder().build();

  public TeacherSharingService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      List<TeacherShareReferenceCheck> references) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.references = List.copyOf(references);
  }

  @Override
  public List<TargetSchool> targetTeacherSchools(UUID ownerSchoolId) {
    var actor = actors.requireResource("TEACHER", true);
    requireAccess(actor, ownerSchoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          requireAccess(current, ownerSchoolId);
          return sql.fetch(
                  "select id,name,active from organization.unit where tenant_id=? and kind='SCHOOL' "
                      + "and deleted_at is null"
                      + " and id in ("
                      + markers(
                          current.schools().stream()
                              .filter(id -> !id.equals(ownerSchoolId))
                              .toList())
                      + ") order by name,id",
                  concat(
                      current.tenantId(),
                      current.schools().stream().filter(id -> !id.equals(ownerSchoolId)).toList()))
              .map(
                  row ->
                      new TargetSchool(
                          row.get("id", UUID.class),
                          row.get("name", String.class),
                          Boolean.TRUE.equals(row.get("active", Boolean.class))));
        });
  }

  @Override
  public Shares teacherShares(UUID teacherId) {
    if (teacherId == null) throw new IllegalArgumentException("需要教师");
    var actor = actors.requireResource("TEACHER", true);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          var teacher = teacher(teacherId, false);
          if (teacher == null) throw new AccessDeniedException("教师不可访问");
          UUID ownerSchoolId = teacher.get("school_id", UUID.class);
          requireAccess(current, ownerSchoolId);
          var rows =
              sql.fetch(
                  "select s.target_school_id,u.name,s.version from organization.teacher_school_share s"
                      + " join organization.unit u on u.tenant_id=s.tenant_id and u.id=s.target_school_id"
                      + " where s.tenant_id=? and s.teacher_id=? and s.target_school_id in ("
                      + markers(current.schools())
                      + ") order by u.name,s.target_school_id",
                  concat(current.tenantId(), teacherId, current.schools()));
          return new Shares(
              teacherId,
              ownerSchoolId,
              rows.map(
                  row ->
                      new SharedSchool(
                          row.get("target_school_id", UUID.class),
                          row.get("name", String.class),
                          row.get("version", Long.class))));
        });
  }

  @Override
  public Preview preview(
      UUID teacherId, UUID targetSchoolId, Operation operation, Long expectedVersion) {
    if (teacherId == null
        || targetSchoolId == null
        || operation == null
        || expectedVersion == null
        || expectedVersion < 0) throw new IllegalArgumentException("需要教师、目标学校、操作和有效版本");
    var actor = actors.requireResource("TEACHER", true);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          var row = teacher(teacherId, false);
          if (row == null) throw new AccessDeniedException("教师不可访问");
          UUID ownerSchoolId = row.get("school_id", UUID.class);
          requireAccess(current, ownerSchoolId);
          requireAccess(current, targetSchoolId);
          requireDifferentSchools(ownerSchoolId, targetSchoolId);
          requireSchool(targetSchoolId, current.tenantId(), operation == Operation.SHARE);
          verifyTeacherVersion(expectedVersion, row);
          boolean shared = isShared(teacherId, targetSchoolId);
          var blockers =
              operation == Operation.REVOKE && shared
                  ? blockers(teacherId, targetSchoolId)
                  : List.<TeacherShareBlocker>of();
          return new Preview(
              teacherId,
              ownerSchoolId,
              targetSchoolId,
              shared,
              row.get("version", Long.class),
              blockers);
        });
  }

  @Override
  public ChangeResult change(Change input) {
    if (input == null
        || input.requestId() == null
        || input.teacherId() == null
        || input.targetSchoolId() == null
        || input.operation() == null
        || input.expectedVersion() < 0)
      throw new IllegalArgumentException("需要请求身份、教师、目标学校、操作和有效版本");
    var actor = actors.requireResource("TEACHER", true);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          var initial = teacher(input.teacherId(), false);
          if (initial == null) throw new AccessDeniedException("教师不可访问");
          UUID ownerSchoolId = initial.get("school_id", UUID.class);
          requireAccess(current, ownerSchoolId);
          requireAccess(current, input.targetSchoolId());
          requireDifferentSchools(ownerSchoolId, input.targetSchoolId());
          String fingerprint = fingerprint(ownerSchoolId, input);
          sql.fetchOne(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              "teacher-share:"
                  + current.tenantId()
                  + ":"
                  + current.accountId()
                  + ":"
                  + input.requestId());
          var prior =
              sql.fetchOne(
                  "select fingerprint,result_json from organization.teacher_share_change_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  current.tenantId(),
                  current.accountId(),
                  input.requestId());
          if (prior != null) {
            if (!fingerprint.equals(prior.get("fingerprint", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            return json.readValue(prior.get("result_json").toString(), ChangeResult.class);
          }
          schoolGuard.lock(current.tenantId());
          current = actors.requireResourceInTransaction("TEACHER", true);
          requireAccess(current, ownerSchoolId);
          requireAccess(current, input.targetSchoolId());
          requireSchool(ownerSchoolId, current.tenantId(), input.operation() == Operation.SHARE);
          requireSchool(
              input.targetSchoolId(), current.tenantId(), input.operation() == Operation.SHARE);
          var row = teacher(input.teacherId(), true);
          if (row == null || !ownerSchoolId.equals(row.get("school_id", UUID.class)))
            throw new AccessDeniedException("教师不可访问");
          verifyTeacherVersion(input.expectedVersion(), row);
          if (input.operation() == Operation.SHARE
              && !Boolean.TRUE.equals(row.get("active", Boolean.class)))
            throw new OrganizationConflict("TEACHER_INACTIVE");
          if (input.operation() == Operation.REVOKE
              && isShared(input.teacherId(), input.targetSchoolId())
              && blockers(input.teacherId(), input.targetSchoolId()).stream()
                  .anyMatch(item -> item.count() > 0))
            throw new OrganizationConflict("TEACHER_SHARE_HAS_FUTURE_LESSONS");

          long version = 0;
          int changed;
          if (input.operation() == Operation.SHARE) {
            changed =
                sql.execute(
                    "insert into organization.teacher_school_share"
                        + "(tenant_id,owner_school_id,teacher_id,target_school_id,created_by) values (?,?,?,?,?)"
                        + " on conflict (tenant_id,teacher_id,target_school_id) do nothing",
                    current.tenantId(),
                    ownerSchoolId,
                    input.teacherId(),
                    input.targetSchoolId(),
                    current.accountId());
            version = shareVersion(input.teacherId(), input.targetSchoolId());
          } else {
            changed =
                sql.execute(
                    "delete from organization.teacher_school_share"
                        + " where tenant_id=? and owner_school_id=? and teacher_id=? and target_school_id=?",
                    current.tenantId(),
                    ownerSchoolId,
                    input.teacherId(),
                    input.targetSchoolId());
          }
          if (changed == 1)
            audit(
                current,
                ownerSchoolId,
                input.teacherId(),
                input.targetSchoolId(),
                input.operation().name(),
                input.operation() == Operation.REVOKE,
                input.operation() == Operation.SHARE);
          var result =
              new ChangeResult(
                  input.teacherId(),
                  ownerSchoolId,
                  input.targetSchoolId(),
                  input.operation(),
                  version);
          sql.execute(
              "insert into organization.teacher_share_change_request"
                  + "(tenant_id,actor_id,request_id,teacher_id,owner_school_id,target_school_id,operation,fingerprint,result_json)"
                  + " values (?,?,?,?,?,?,?,?,?::jsonb)",
              current.tenantId(),
              current.accountId(),
              input.requestId(),
              input.teacherId(),
              ownerSchoolId,
              input.targetSchoolId(),
              input.operation().name(),
              fingerprint,
              json.writeValueAsString(result));
          return result;
        });
  }

  @Override
  public Courses courses(UUID teacherId, UUID targetSchoolId) {
    if (teacherId == null || targetSchoolId == null)
      throw new IllegalArgumentException("需要教师和目标学校");
    var actor = actors.requireResource("TEACHER", true);
    requireAccess(actor, targetSchoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          requireAccess(current, targetSchoolId);
          var teacher = teacher(teacherId, false);
          if (teacher == null) throw new AccessDeniedException("教师不可访问");
          requireAccess(current, teacher.get("school_id", UUID.class));
          var share = share(teacherId, targetSchoolId, false);
          if (share == null) throw new AccessDeniedException("教师未共享到目标学校");
          var selected = selectedCourses(teacherId, targetSchoolId);
          var options = courseOptions(targetSchoolId, selected);
          boolean check =
              Boolean.TRUE.equals(
                  sql.fetchOne(
                          "select teacher_course_check from organization.unit where id=? and kind='SCHOOL' "
                              + "and deleted_at is null",
                          targetSchoolId)
                      .get(0, Boolean.class));
          return new Courses(
              teacherId,
              targetSchoolId,
              share.get("version", Long.class),
              check,
              selected,
              options);
        });
  }

  @Override
  public Courses updateCourses(UUID teacherId, UUID targetSchoolId, UpdateCourses input) {
    if (teacherId == null
        || targetSchoolId == null
        || input == null
        || input.expectedShareVersion() == null
        || input.expectedShareVersion() < 0) throw new IllegalArgumentException("需要教师、目标学校和共享版本");
    var selected = cleanCourses(input.curriculumIds());
    var actor = actors.requireResource("TEACHER", true);
    requireAccess(actor, targetSchoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("TEACHER", true);
          requireAccess(current, targetSchoolId);
          schoolGuard.requireActive(targetSchoolId);
          var teacher = teacher(teacherId, true);
          if (teacher == null) throw new AccessDeniedException("教师不可访问");
          requireAccess(current, teacher.get("school_id", UUID.class));
          var share = share(teacherId, targetSchoolId, true);
          if (share == null) throw new AccessDeniedException("教师未共享到目标学校");
          long version = share.get("version", Long.class);
          var previous = selectedCourses(teacherId, targetSchoolId);
          if (new HashSet<>(previous).equals(new HashSet<>(selected)))
            return new Courses(
                teacherId,
                targetSchoolId,
                version,
                courseCheck(targetSchoolId),
                previous,
                courseOptions(targetSchoolId, previous));
          if (input.expectedShareVersion() != version)
            throw new OrganizationConflict("VERSION_CONFLICT");
          validateTargetCourses(targetSchoolId, previous, selected);
          if (courseCheck(targetSchoolId)) {
            var removed = previous.stream().filter(id -> !selected.contains(id)).toList();
            for (UUID course : removed) {
              long count =
                  references.stream()
                      .mapToLong(
                          check ->
                              check.futureUnqualifiedLessons(teacherId, targetSchoolId, course))
                      .sum();
              if (count > 0)
                throw new OrganizationConflict("TEACHER_SHARED_COURSE_HAS_FUTURE_LESSONS");
            }
          }
          sql.execute(
              "delete from organization.teacher_school_curriculum"
                  + " where tenant_id=? and teacher_id=? and target_school_id=?",
              current.tenantId(),
              teacherId,
              targetSchoolId);
          for (UUID curriculum : selected)
            sql.execute(
                "insert into organization.teacher_school_curriculum"
                    + "(tenant_id,teacher_id,target_school_id,curriculum_id) values (?,?,?,?)",
                current.tenantId(),
                teacherId,
                targetSchoolId,
                curriculum);
          sql.execute(
              "update organization.teacher_school_share set version=version+1"
                  + " where tenant_id=? and teacher_id=? and target_school_id=?",
              current.tenantId(),
              teacherId,
              targetSchoolId);
          audit(
              current,
              teacher.get("school_id", UUID.class),
              teacherId,
              targetSchoolId,
              "COURSES_UPDATED",
              true,
              true);
          return new Courses(
              teacherId,
              targetSchoolId,
              version + 1,
              courseCheck(targetSchoolId),
              selected,
              courseOptions(targetSchoolId, selected));
        });
  }

  private List<TeacherShareBlocker> blockers(UUID teacherId, UUID targetSchoolId) {
    long count =
        references.stream()
            .mapToLong(check -> check.futureAssignedLessons(teacherId, targetSchoolId))
            .sum();
    return count == 0
        ? List.of()
        : List.of(new TeacherShareBlocker("FUTURE_LESSONS", "目标校仍有未来草稿或已发布课次，需先调整课次", count));
  }

  private Record teacher(UUID id, boolean lock) {
    return sql.fetchOne(
        "select id,tenant_id,school_id,name,active,version from organization.teacher where id=?"
            + (lock ? " for update" : ""),
        id);
  }

  private Record share(UUID teacherId, UUID targetSchoolId, boolean lock) {
    return sql.fetchOne(
        "select version from organization.teacher_school_share"
            + " where teacher_id=? and target_school_id=?"
            + (lock ? " for update" : ""),
        teacherId,
        targetSchoolId);
  }

  private long shareVersion(UUID teacherId, UUID targetSchoolId) {
    return Optional.ofNullable(share(teacherId, targetSchoolId, false))
        .map(row -> row.get("version", Long.class))
        .orElse(0L);
  }

  private boolean isShared(UUID teacherId, UUID targetSchoolId) {
    return sql.fetchExists(
        sql.selectOne()
            .from("organization.teacher_school_share")
            .where("teacher_id=? and target_school_id=?", teacherId, targetSchoolId));
  }

  private void requireSchool(UUID id, UUID tenantId, boolean active) {
    var row =
        sql.fetchOne(
            "select active from organization.unit where tenant_id=? and id=? and kind='SCHOOL' "
                + "and deleted_at is null",
            tenantId,
            id);
    if (row == null) throw new AccessDeniedException("学校不可访问");
    if (active && !Boolean.TRUE.equals(row.get("active", Boolean.class)))
      throw new OrganizationConflict("SCHOOL_INACTIVE");
  }

  private boolean courseCheck(UUID schoolId) {
    return Boolean.TRUE.equals(
        sql.fetchOne(
                "select teacher_course_check from organization.unit where id=? and kind='SCHOOL' "
                    + "and deleted_at is null",
                schoolId)
            .get(0, Boolean.class));
  }

  private List<UUID> selectedCourses(UUID teacherId, UUID targetSchoolId) {
    return sql.fetch(
            "select curriculum_id from organization.teacher_school_curriculum"
                + " where teacher_id=? and target_school_id=? order by curriculum_id",
            teacherId,
            targetSchoolId)
        .map(row -> row.get("curriculum_id", UUID.class));
  }

  private List<CourseOption> courseOptions(UUID targetSchoolId, List<UUID> selected) {
    return sql.fetch(
            "select id,name,active from product.curriculum where school_id=?"
                + " and (active or id=any(cast(? as uuid[]))) order by name,id",
            targetSchoolId,
            (Object) selected.toArray(UUID[]::new))
        .map(
            row ->
                new CourseOption(
                    row.get("id", UUID.class),
                    row.get("name", String.class),
                    Boolean.TRUE.equals(row.get("active", Boolean.class))));
  }

  private void validateTargetCourses(UUID schoolId, List<UUID> previous, List<UUID> selected) {
    if (selected.isEmpty()) return;
    var allowed =
        sql.fetch(
            "select id from product.curriculum where school_id=?"
                + " and id=any(cast(? as uuid[])) and (active or id=any(cast(? as uuid[])))",
            schoolId,
            (Object) selected.toArray(UUID[]::new),
            (Object) previous.toArray(UUID[]::new));
    if (allowed.size() != selected.size()) throw new IllegalArgumentException("课程须为目标学校启用课程或已保留课程");
  }

  private void audit(
      Actor actor,
      UUID ownerSchoolId,
      UUID teacherId,
      UUID targetSchoolId,
      String action,
      boolean sharedBefore,
      boolean sharedAfter) {
    sql.execute(
        "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id)"
            + " values (?,?,?,?,'TEACHER',?,?::jsonb,?::jsonb,?)",
        actor.tenantId(),
        actor.accountId(),
        ownerSchoolId,
        teacherId,
        action,
        json.writeValueAsString(Map.of("targetSchoolId", targetSchoolId, "shared", sharedBefore)),
        json.writeValueAsString(Map.of("targetSchoolId", targetSchoolId, "shared", sharedAfter)),
        RequestTrace.id());
  }

  private static void verifyTeacherVersion(long expected, Record row) {
    if (expected != row.get("version", Long.class))
      throw new OrganizationConflict("VERSION_CONFLICT");
  }

  private static List<UUID> cleanCourses(List<UUID> input) {
    if (input == null) return List.of();
    if (input.size() > 500
        || input.stream().anyMatch(Objects::isNull)
        || new HashSet<>(input).size() != input.size())
      throw new IllegalArgumentException("目标校可授课程须为不重复的有效课程");
    return List.copyOf(input);
  }

  private static void requireDifferentSchools(UUID owner, UUID target) {
    if (owner.equals(target)) throw new IllegalArgumentException("目标学校需不同于教师归属学校");
  }

  private static void requireAccess(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("教师学校不可维护");
  }

  private static String fingerprint(UUID ownerSchoolId, Change input) {
    try {
      String value =
          ownerSchoolId
              + "|"
              + input.teacherId()
              + "|"
              + input.targetSchoolId()
              + "|"
              + input.operation()
              + "|"
              + input.expectedVersion();
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static String markers(Collection<?> values) {
    return values.isEmpty() ? "NULL" : String.join(",", Collections.nCopies(values.size(), "?"));
  }

  private static Object[] concat(Object... prefix) {
    var values = new ArrayList<Object>();
    Collections.addAll(values, prefix);
    Object last = values.remove(values.size() - 1);
    if (last instanceof Collection<?> collection) values.addAll(collection);
    return values.toArray();
  }
}
