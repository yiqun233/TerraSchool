package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.AuditSubject;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.TeacherQualificationProjection;
import org.teraschool.organization.api.TeacherQualificationProjection.FutureLessons;
import org.teraschool.organization.api.TeacherQualifications.*;
import org.teraschool.platform.api.FailureAudit;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

@Service
public class TeacherQualificationService {
  private final CurrentActor actors;
  private final TenantTransactions transactions;
  private final DSLContext sql;
  private final JsonMapper json = JsonMapper.builder().build();
  private final SchoolWriteGuard schoolGuard;
  private final List<TeacherQualificationProjection> qualificationProjections;
  private final FailureAudit failures;

  public TeacherQualificationService(
      CurrentActor actors,
      TenantTransactions transactions,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      List<TeacherQualificationProjection> qualificationProjections,
      FailureAudit failures) {
    this.actors = actors;
    this.transactions = transactions;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.qualificationProjections = qualificationProjections;
    this.failures = failures;
  }

  private DSLContext privateSql() {
    var settings = (org.jooq.conf.Settings) sql.settings().clone();
    return org.jooq.impl.DSL.using(sql.configuration().derive(settings.withExecuteLogging(false)));
  }

  public QualificationView get(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要教师身份");
    var actor = actors.requireResource("TEACHER", false);
    return transactions.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", false);
          var row =
              privateSql()
                  .fetchOne(
                      "select school_id,qualification,version from organization.teacher where id=?",
                      id);
          if (row == null || !current.schools().contains(row.get("school_id", UUID.class)))
            throw new AccessDeniedException("教师不可访问");
          return view(
              id,
              row.get("school_id", UUID.class),
              row.get("qualification", String.class),
              row.get("version", Long.class));
        });
  }

  public QualificationPreview preview(UUID id, QualificationPreviewRequest input) {
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0) throw new IllegalArgumentException("需要教师身份和有效版本");
    var selected = selectedCourses(input.curriculumIds());
    var actor = actors.requireResource("TEACHER", true);
    return transactions.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          var row =
              privateSql()
                  .fetchOne("select school_id,version from organization.teacher where id=?", id);
          if (row == null || !current.schools().contains(row.get("school_id", UUID.class)))
            throw new AccessDeniedException("教师不可维护");
          UUID schoolId = row.get("school_id", UUID.class);
          long version = row.get("version", Long.class);
          if (version != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          var currentCourses =
              sql.fetch(
                      "select curriculum_id from organization.teacher_curriculum where teacher_id=?",
                      id)
                  .map(result -> result.get("curriculum_id", UUID.class));
          validateCourses(id, schoolId, selected);
          var removed =
              currentCourses.stream().filter(course -> !selected.contains(course)).toList();
          var impact =
              removed.isEmpty()
                  ? emptyLessons()
                  : futureUnqualifiedAfterRemoval(schoolId, id, removed);
          boolean courseCheck = schoolCourseCheck(schoolId);
          boolean detailsVisible = canReadTeaching(schoolId);
          return new QualificationPreview(
              id,
              schoolId,
              version,
              courseCheck,
              impact.total() > 0,
              detailsVisible ? impact.total() : null,
              detailsVisible,
              detailsVisible && impact.total() > impact.items().size(),
              detailsVisible ? impact.items() : List.of());
        });
  }

  public QualificationView update(UUID id, UpdateQualification input) {
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.qualification() == null
        || input.qualification().length() > 10000)
      throw new IllegalArgumentException("需要有效版本和不超过10000字的资质简介");
    var actor = actors.requireResource("TEACHER", true);
    return transactions.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("TEACHER", true);
          var row =
              privateSql()
                  .fetchOne(
                      "select school_id,qualification,version from organization.teacher where id=? for update",
                      id);
          if (row == null || !current.schools().contains(row.get("school_id", UUID.class)))
            throw new AccessDeniedException("教师不可维护");
          schoolGuard.requireActive(row.get("school_id", UUID.class));
          long previous = row.get("version", Long.class);
          if (previous != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          var schoolId = row.get("school_id", UUID.class);
          if (input.curriculumIds() != null) {
            var selected = selectedCourses(input.curriculumIds());
            validateCourses(id, schoolId, selected);
            var currentlySelected =
                sql.fetch(
                        "select curriculum_id from organization.teacher_curriculum where teacher_id=?",
                        id)
                    .map(result -> result.get("curriculum_id", UUID.class));
            var removed =
                currentlySelected.stream().filter(course -> !selected.contains(course)).toList();
            boolean courseCheck =
                Boolean.TRUE.equals(
                    sql.fetchOne(
                            "select teacher_course_check from organization.unit where id=? and kind='SCHOOL' "
                                + "and deleted_at is null",
                            schoolId)
                        .get(0, Boolean.class));
            if (courseCheck && !removed.isEmpty()) {
              var impact = futureUnqualifiedAfterRemoval(schoolId, id, removed);
              if (impact.total() > 0)
                throw new OrganizationConflict("TEACHER_COURSE_HAS_FUTURE_LESSONS");
            }
            sql.execute("delete from organization.teacher_curriculum where teacher_id=?", id);
            for (var course : selected)
              sql.execute(
                  "insert into organization.teacher_curriculum(tenant_id,teacher_id,curriculum_id) values (?,?,?)",
                  actor.tenantId(),
                  id,
                  course);
          }
          privateSql()
              .execute(
                  "update organization.teacher set qualification=?,version=version+1 where id=? and version=?",
                  input.qualification(),
                  id,
                  previous);
          // 审计只记录字段变更与版本，不把自由文本复制到日志或审计。
          var before = json.writeValueAsString(java.util.Map.of("version", previous));
          var after =
              json.writeValueAsString(
                  java.util.Map.of(
                      "version",
                      previous + 1,
                      "field",
                      input.curriculumIds() == null
                          ? "qualification"
                          : "qualification,curriculumIds"));
          sql.execute(
              "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,'TEACHER','UPDATE',?::jsonb,?::jsonb,?)",
              current.tenantId(),
              current.accountId(),
              row.get("school_id", UUID.class),
              id,
              before,
              after,
              RequestTrace.id());
          return view(id, schoolId, input.qualification(), previous + 1);
        });
  }

  private List<UUID> selectedCourses(List<UUID> input) {
    if (input == null) return List.of();
    var selected = new HashSet<>(input);
    if (selected.contains(null) || selected.size() != input.size() || selected.size() > 500)
      throw new IllegalArgumentException("可授课程应为不重复的有效课程");
    return List.copyOf(input);
  }

  private void validateCourses(UUID teacherId, UUID schoolId, List<UUID> selected) {
    var valid = courseOptions(teacherId, schoolId).stream().map(CourseOption::id).toList();
    if (!valid.containsAll(selected)) throw new IllegalArgumentException("可授课程须为本学校启用的课程或教师已保留课程");
  }

  private boolean schoolCourseCheck(UUID schoolId) {
    return Boolean.TRUE.equals(
        sql.fetchOne(
                "select teacher_course_check from organization.unit where id=? and kind='SCHOOL' "
                    + "and deleted_at is null",
                schoolId)
            .get(0, Boolean.class));
  }

  public SchoolCourseCheckView getCourseCheck(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireResource("TEACHER", false);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("学校不可访问");
    return transactions.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", false);
          if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可访问");
          var row = schoolCheckRow(schoolId, false);
          return new SchoolCourseCheckView(
              schoolId,
              Boolean.TRUE.equals(row.get("teacher_course_check", Boolean.class)),
              row.get("version", Long.class));
        });
  }

  public CourseCheckPreview previewCourseCheck(UUID schoolId, boolean enabled) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireResource("TEACHER", true);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
    return transactions.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
          var row = schoolCheckRow(schoolId, false);
          boolean currentEnabled =
              Boolean.TRUE.equals(row.get("teacher_course_check", Boolean.class));
          var impact =
              !currentEnabled && enabled ? futureUnqualifiedInSchool(schoolId) : emptyLessons();
          boolean detailsVisible = canReadTeaching(schoolId);
          return courseCheckPreview(
              schoolId,
              currentEnabled,
              enabled,
              row.get("version", Long.class),
              impact,
              detailsVisible);
        });
  }

  public SchoolCourseCheckView updateCourseCheck(UUID schoolId, UpdateCourseCheck input) {
    if (schoolId == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.enabled() == null
        || input.impactToken() == null
        || input.impactToken().isBlank()) throw new IllegalArgumentException("需要学校、版本、目标开关和影响预览");
    var actor = actors.requireResource("TEACHER", true);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
    return transactions.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("TEACHER", true);
          if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
          schoolGuard.requireActive(schoolId);
          var row = schoolCheckRow(schoolId, true);
          long version = row.get("version", Long.class);
          if (version != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          boolean wasEnabled = Boolean.TRUE.equals(row.get("teacher_course_check", Boolean.class));
          // 先锁定本校与共享到本校的教师，再计算影响；共享教师排课也持有同一教师行 KEY SHARE，
          // 防止开启校验的同时新增不合格课次。
          privateSql()
              .fetch(
                  "select t.id from organization.teacher t where t.school_id=? or exists"
                      + " (select 1 from organization.teacher_school_share s"
                      + " where s.teacher_id=t.id and s.target_school_id=?) order by t.id for update",
                  schoolId,
                  schoolId);
          var impact =
              !wasEnabled && input.enabled() ? futureUnqualifiedInSchool(schoolId) : emptyLessons();
          var expectedToken =
              courseCheckToken(schoolId, wasEnabled, input.enabled(), version, impact);
          if (!expectedToken.equals(input.impactToken()))
            throw new OrganizationConflict("COURSE_CHECK_IMPACT_CHANGED");
          if (!wasEnabled && input.enabled() && impact.total() > 0)
            throw new OrganizationConflict("COURSE_CHECK_HAS_UNQUALIFIED_FUTURE_LESSONS");
          if (wasEnabled == input.enabled())
            return new SchoolCourseCheckView(schoolId, wasEnabled, version);
          privateSql()
              .execute(
                  "update organization.unit set teacher_course_check=?,version=version+1"
                      + " where id=? and kind='SCHOOL' and version=? and deleted_at is null",
                  input.enabled(),
                  schoolId,
                  version);
          var before =
              json.writeValueAsString(
                  java.util.Map.of("teacherCourseCheck", wasEnabled, "version", version));
          var after =
              json.writeValueAsString(
                  java.util.Map.of("teacherCourseCheck", input.enabled(), "version", version + 1));
          sql.execute(
              "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,'SCHOOL','TEACHER_COURSE_CHECK',?::jsonb,?::jsonb,?)",
              current.tenantId(),
              current.accountId(),
              schoolId,
              schoolId,
              before,
              after,
              RequestTrace.id());
          return new SchoolCourseCheckView(schoolId, input.enabled(), version + 1);
        });
  }

  public List<CourseOption> courseOptions(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireResource("TEACHER", true);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
    return transactions.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
          return sql.fetch(
                  "select c.id,c.name,c.active from product.curriculum c where c.school_id=?"
                      + " and (c.active or exists (select 1 from organization.teacher_curriculum tc"
                      + " join organization.teacher t on t.id=tc.teacher_id"
                      + " where t.school_id=c.school_id and tc.curriculum_id=c.id))"
                      + " order by c.name,c.id",
                  schoolId)
              .map(
                  row ->
                      new CourseOption(
                          row.get("id", UUID.class),
                          row.get("name", String.class),
                          row.get("active", Boolean.class)));
        });
  }

  public CourseBatchResult batchUpdateCourses(UUID schoolId, CourseBatchRequest input) {
    validateCourseBatch(schoolId, input);
    var actor = actors.requireResource("TEACHER", true);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
    String fingerprint = courseBatchFingerprint(schoolId, input);
    var state =
        transactions.execute(
            actor.tenantId(),
            () -> beginCourseBatch(actor.tenantId(), schoolId, input, fingerprint));
    var items = new ArrayList<CourseBatchItem>();
    for (int index = 0; index < state.teacherIds().size(); index++) {
      UUID teacherId = state.teacherIds().get(index);
      long expectedVersion = state.expectedVersions().get(index);
      var completed = state.completed().get(teacherId);
      if (completed != null) {
        items.add(completed);
        continue;
      }
      try {
        items.add(
            transactions.execute(
                actor.tenantId(),
                () ->
                    updateCourseBatchItem(
                        actor.tenantId(), state, input.requestId(), teacherId, expectedVersion)));
      } catch (AccessDeniedException denied) {
        items.add(failedCourseItem(teacherId, "ACCESS_DENIED"));
        recordCourseBatchFailure("ACCESS_DENIED", null);
      } catch (OrganizationConflict conflict) {
        CourseBatchItem stored;
        try {
          stored =
              storedCourseItemAfterReauthorization(actor, input.requestId(), teacherId, schoolId);
        } catch (AccessDeniedException denied) {
          items.add(failedCourseItem(teacherId, "ACCESS_DENIED"));
          recordCourseBatchFailure("ACCESS_DENIED", null);
          continue;
        }
        if (stored != null) {
          items.add(stored);
        } else {
          items.add(failedCourseItem(teacherId, conflict.code()));
          recordCourseBatchFailure(conflict.code(), teacherId);
        }
      } catch (IllegalArgumentException invalid) {
        items.add(failedCourseItem(teacherId, "INVALID_INPUT"));
        recordCourseBatchFailure("INVALID_INPUT", teacherId);
      }
    }
    int succeeded = (int) items.stream().filter(CourseBatchItem::ok).count();
    return new CourseBatchResult(
        state.teacherIds().size(), succeeded, items.size() - succeeded, items);
  }

  private void validateCourseBatch(UUID schoolId, CourseBatchRequest input) {
    if (schoolId == null
        || input == null
        || input.requestId() == null
        || input.teachers() == null
        || input.operation() == null
        || input.curriculumIds() == null
        || input.expectedCount() == null)
      throw new IllegalArgumentException("需要请求身份、学校、操作、课程和确认人数");
    if (input.teachers().isEmpty() || input.teachers().size() > 100)
      throw new IllegalArgumentException("请选择 1–100 名教师");
    if (input.expectedCount() != input.teachers().size())
      throw new IllegalArgumentException("确认人数与所选教师不一致");
    if (input.curriculumIds().isEmpty() || input.curriculumIds().size() > 100)
      throw new IllegalArgumentException("请选择 1–100 门课程");
    var courses = new HashSet<>(input.curriculumIds());
    if (courses.contains(null) || courses.size() != input.curriculumIds().size())
      throw new IllegalArgumentException("课程不能重复或为空");
    var teachers = new HashSet<UUID>();
    for (var member : input.teachers()) {
      if (member == null
          || member.teacherId() == null
          || member.expectedVersion() == null
          || member.expectedVersion() < 0) throw new IllegalArgumentException("每名教师都需要身份和非负版本");
      if (!teachers.add(member.teacherId())) throw new IllegalArgumentException("教师不能重复");
    }
  }

  private CourseBatchState beginCourseBatch(
      UUID tenantId, UUID schoolId, CourseBatchRequest input, String fingerprint) {
    schoolGuard.lock(tenantId);
    var current = actors.requireResourceInTransaction("TEACHER", true);
    if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
    sql.fetch(
        "select pg_advisory_xact_lock(hashtextextended(?,0))",
        "teacher-course-batch:"
            + current.tenantId()
            + ":"
            + current.accountId()
            + ":"
            + input.requestId());
    var previous =
        sql.fetchOne(
            "select school_id,operation,curriculum_ids,teacher_ids,expected_versions,fingerprint"
                + " from organization.teacher_course_batch_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            current.tenantId(),
            current.accountId(),
            input.requestId());
    if (previous != null) {
      if (!fingerprint.equals(previous.get("fingerprint", String.class)))
        throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
      UUID previousSchool = previous.get("school_id", UUID.class);
      if (!schoolId.equals(previousSchool)) throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
      if (!current.schools().contains(previousSchool)) throw new AccessDeniedException("学校不可维护");
      return new CourseBatchState(
          previousSchool,
          CourseBatchOperation.valueOf(previous.get("operation", String.class)),
          readUuidArray(previous, "curriculum_ids"),
          readUuidArray(previous, "teacher_ids"),
          readLongArray(previous, "expected_versions"),
          completedCourseItems(current, input.requestId(), previousSchool));
    }
    schoolGuard.requireActive(schoolId);
    requireBatchCourses(schoolId, input.operation(), input.curriculumIds());
    var teacherIds = input.teachers().stream().map(CourseBatchMember::teacherId).toList();
    requireTeachersInSchool(schoolId, teacherIds);
    var versions = input.teachers().stream().map(CourseBatchMember::expectedVersion).toList();
    sql.execute(
        "insert into organization.teacher_course_batch_request"
            + "(tenant_id,actor_id,request_id,school_id,operation,curriculum_ids,teacher_ids,expected_versions,fingerprint)"
            + " values (?,?,?,?,?,?::uuid[],?::uuid[],?::bigint[],?)",
        current.tenantId(),
        current.accountId(),
        input.requestId(),
        schoolId,
        input.operation().name(),
        uuidArray(input.curriculumIds()),
        uuidArray(teacherIds),
        longArray(versions),
        fingerprint);
    return new CourseBatchState(
        schoolId,
        input.operation(),
        List.copyOf(input.curriculumIds()),
        teacherIds,
        versions,
        Map.of());
  }

  private void requireBatchCourses(
      UUID schoolId, CourseBatchOperation operation, List<UUID> courses) {
    var args = new ArrayList<Object>(courses);
    args.add(schoolId);
    String predicate = operation == CourseBatchOperation.ADD ? " and active" : "";
    int found =
        sql.fetch(
                "select id from product.curriculum where id in ("
                    + String.join(",", java.util.Collections.nCopies(courses.size(), "?"))
                    + ") and school_id=?"
                    + predicate,
                args.toArray())
            .size();
    if (found != courses.size()) throw new IllegalArgumentException("课程须属于本校且新增课程须处于启用状态");
  }

  private void requireTeachersInSchool(UUID schoolId, List<UUID> teacherIds) {
    var args = new ArrayList<Object>(teacherIds);
    args.add(schoolId);
    int found =
        sql.fetch(
                "select id from organization.teacher where id in ("
                    + String.join(",", java.util.Collections.nCopies(teacherIds.size(), "?"))
                    + ") and school_id=?",
                args.toArray())
            .size();
    if (found != teacherIds.size()) throw new AccessDeniedException("教师不可访问");
  }

  private CourseBatchItem updateCourseBatchItem(
      UUID tenantId, CourseBatchState state, UUID requestId, UUID teacherId, long expectedVersion) {
    schoolGuard.lock(tenantId);
    var current = actors.requireResourceInTransaction("TEACHER", true);
    if (!current.schools().contains(state.schoolId())) throw new AccessDeniedException("学校不可维护");
    var stored = storedCourseItem(current, requestId, teacherId, state.schoolId());
    if (stored != null) return stored;
    schoolGuard.requireActive(state.schoolId());
    var row =
        privateSql()
            .fetchOne(
                "select version,qualification from organization.teacher where id=? and school_id=? for update",
                teacherId,
                state.schoolId());
    if (row == null) throw new AccessDeniedException("教师不可访问");
    long previousVersion = row.get("version", Long.class);
    if (previousVersion != expectedVersion) throw new OrganizationConflict("VERSION_CONFLICT");
    var previousCourses =
        sql.fetch(
                "select curriculum_id from organization.teacher_curriculum where teacher_id=? order by curriculum_id",
                teacherId)
            .map(course -> course.get("curriculum_id", UUID.class));
    var nextSet = new java.util.TreeSet<>(previousCourses);
    if (state.operation() == CourseBatchOperation.ADD) nextSet.addAll(state.curriculumIds());
    else nextSet.removeAll(state.curriculumIds());
    var nextCourses = List.copyOf(nextSet);
    var removed = previousCourses.stream().filter(course -> !nextSet.contains(course)).toList();
    if (schoolCourseCheck(state.schoolId()) && !removed.isEmpty()) {
      var impact = futureUnqualifiedAfterRemoval(state.schoolId(), teacherId, removed);
      if (impact.total() > 0) throw new OrganizationConflict("TEACHER_COURSE_HAS_FUTURE_LESSONS");
    }
    boolean changed = !nextCourses.equals(previousCourses);
    long nextVersion = previousVersion;
    if (changed) {
      validateCourses(teacherId, state.schoolId(), nextCourses);
      int updated =
          privateSql()
              .execute(
                  "update organization.teacher set version=version+1 where id=? and school_id=? and version=?",
                  teacherId,
                  state.schoolId(),
                  previousVersion);
      if (updated != 1) throw new OrganizationConflict("VERSION_CONFLICT");
      sql.execute("delete from organization.teacher_curriculum where teacher_id=?", teacherId);
      for (UUID course : nextCourses)
        sql.execute(
            "insert into organization.teacher_curriculum(tenant_id,teacher_id,curriculum_id) values (?,?,?)",
            current.tenantId(),
            teacherId,
            course);
      nextVersion++;
      var before =
          json.writeValueAsString(
              Map.of("version", previousVersion, "curriculumIds", previousCourses));
      var after =
          json.writeValueAsString(Map.of("version", nextVersion, "curriculumIds", nextCourses));
      sql.execute(
          "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,'TEACHER','UPDATE',?::jsonb,?::jsonb,?)",
          current.tenantId(),
          current.accountId(),
          state.schoolId(),
          teacherId,
          before,
          after,
          RequestTrace.id());
    }
    sql.execute(
        "insert into organization.teacher_course_batch_item"
            + "(tenant_id,actor_id,request_id,teacher_id,school_id,version,curriculum_ids)"
            + " values (?,?,?,?,?,?,?::uuid[])",
        current.tenantId(),
        current.accountId(),
        requestId,
        teacherId,
        state.schoolId(),
        nextVersion,
        uuidArray(nextCourses));
    return new CourseBatchItem(teacherId, true, null, nextVersion, nextCourses);
  }

  private Map<UUID, CourseBatchItem> completedCourseItems(
      org.teraschool.identity.api.Actor current, UUID requestId, UUID schoolId) {
    var rows =
        sql.fetch(
            "select teacher_id,school_id,version,curriculum_ids from organization.teacher_course_batch_item"
                + " where tenant_id=? and actor_id=? and request_id=?",
            current.tenantId(),
            current.accountId(),
            requestId);
    var completed = new LinkedHashMap<UUID, CourseBatchItem>();
    for (var row : rows) {
      UUID teacherId = row.get("teacher_id", UUID.class);
      if (!schoolId.equals(row.get("school_id", UUID.class)))
        throw new AccessDeniedException("教师不可访问");
      completed.put(
          teacherId,
          new CourseBatchItem(
              teacherId,
              true,
              null,
              row.get("version", Long.class),
              readUuidArray(row, "curriculum_ids")));
    }
    return completed;
  }

  private CourseBatchItem storedCourseItem(
      org.teraschool.identity.api.Actor current, UUID requestId, UUID teacherId, UUID schoolId) {
    var row =
        sql.fetchOne(
            "select school_id,version,curriculum_ids from organization.teacher_course_batch_item"
                + " where tenant_id=? and actor_id=? and request_id=? and teacher_id=?",
            current.tenantId(),
            current.accountId(),
            requestId,
            teacherId);
    if (row == null) return null;
    if (!schoolId.equals(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("教师不可访问");
    return new CourseBatchItem(
        teacherId,
        true,
        null,
        row.get("version", Long.class),
        readUuidArray(row, "curriculum_ids"));
  }

  private CourseBatchItem storedCourseItemAfterReauthorization(
      org.teraschool.identity.api.Actor actor, UUID requestId, UUID teacherId, UUID schoolId) {
    return transactions.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("TEACHER", true);
          if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
          return storedCourseItem(current, requestId, teacherId, schoolId);
        });
  }

  private void recordCourseBatchFailure(String code, UUID resource) {
    AuditSubject subject = null;
    try {
      subject = actors.auditSubject().orElse(null);
    } catch (RuntimeException unavailable) {
      /* 身份库故障时只记未知主体，不凭输入补全。 */
    }
    var trace = RequestTrace.id();
    failures.append(
        new FailureAudit.Entry(
            UUID.randomUUID(),
            trace == null ? UUID.randomUUID() : trace,
            subject == null ? null : subject.tenantId(),
            subject == null ? null : subject.accountId(),
            FailureAudit.Action.ORGANIZATION_TEACHER_COURSE_BATCH,
            RequestTrace.source() == null ? RequestTrace.Source.APPLICATION : RequestTrace.source(),
            FailureAudit.Result.REJECTED,
            code,
            resource));
  }

  private static CourseBatchItem failedCourseItem(UUID teacherId, String code) {
    return new CourseBatchItem(teacherId, false, code, null, List.of());
  }

  private static String courseBatchFingerprint(UUID schoolId, CourseBatchRequest input) {
    String canonical =
        "schoolId="
            + schoolId
            + "\noperation="
            + input.operation()
            + "\ncourses="
            + input.curriculumIds().stream().sorted().toList()
            + "\nexpectedCount="
            + input.expectedCount()
            + "\nteachers="
            + input.teachers().stream()
                .sorted(java.util.Comparator.comparing(CourseBatchMember::teacherId))
                .map(member -> member.teacherId() + ":" + member.expectedVersion())
                .toList();
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  private static String uuidArray(List<UUID> values) {
    return values.stream()
        .map(UUID::toString)
        .collect(java.util.stream.Collectors.joining(",", "{", "}"));
  }

  private static String longArray(List<Long> values) {
    return values.stream()
        .map(String::valueOf)
        .collect(java.util.stream.Collectors.joining(",", "{", "}"));
  }

  private static List<UUID> readUuidArray(org.jooq.Record row, String column) {
    Object value = row.get(column);
    if (value instanceof UUID[] array) return List.of(array);
    if (value instanceof java.sql.Array array) {
      try {
        Object raw = array.getArray();
        if (raw instanceof UUID[] ids) return List.of(ids);
      } catch (java.sql.SQLException error) {
        throw new IllegalStateException("无法读取教师批量课程请求", error);
      }
    }
    String text = Objects.toString(value, "").strip();
    if (text.startsWith("{") && text.endsWith("}")) {
      text = text.substring(1, text.length() - 1);
      if (text.isBlank()) return List.of();
      return java.util.Arrays.stream(text.split(",")).map(UUID::fromString).toList();
    }
    throw new IllegalStateException("教师批量课程数组格式无效");
  }

  private static List<Long> readLongArray(org.jooq.Record row, String column) {
    Object value = row.get(column);
    if (value instanceof Long[] array) return List.of(array);
    if (value instanceof long[] array) return java.util.Arrays.stream(array).boxed().toList();
    if (value instanceof java.sql.Array array) {
      try {
        Object raw = array.getArray();
        if (raw instanceof Long[] values) return List.of(values);
      } catch (java.sql.SQLException error) {
        throw new IllegalStateException("无法读取教师批量版本", error);
      }
    }
    String text = Objects.toString(value, "").strip();
    if (text.startsWith("{") && text.endsWith("}")) {
      text = text.substring(1, text.length() - 1);
      if (text.isBlank()) return List.of();
      return java.util.Arrays.stream(text.split(",")).map(Long::valueOf).toList();
    }
    throw new IllegalStateException("教师批量版本数组格式无效");
  }

  private record CourseBatchState(
      UUID schoolId,
      CourseBatchOperation operation,
      List<UUID> curriculumIds,
      List<UUID> teacherIds,
      List<Long> expectedVersions,
      Map<UUID, CourseBatchItem> completed) {}

  private org.jooq.Record schoolCheckRow(UUID schoolId, boolean forUpdate) {
    var row =
        privateSql()
            .fetchOne(
                "select teacher_course_check,version,active from organization.unit"
                    + " where id=? and kind='SCHOOL' and deleted_at is null"
                    + (forUpdate ? " for update" : ""),
                schoolId);
    if (row == null) throw new AccessDeniedException("学校不可访问");
    return row;
  }

  private boolean canReadTeaching(UUID schoolId) {
    try {
      return actors.requireResourceInTransaction("TEACHING", false).schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private FutureLessons futureUnqualifiedAfterRemoval(
      UUID schoolId, UUID teacherId, List<UUID> removed) {
    if (qualificationProjections.isEmpty()) throw new IllegalStateException("缺少教师资质未来课次投影");
    return qualificationProjections
        .getFirst()
        .futureUnqualifiedAfterRemoval(schoolId, teacherId, removed);
  }

  private FutureLessons futureUnqualifiedInSchool(UUID schoolId) {
    if (qualificationProjections.isEmpty()) throw new IllegalStateException("缺少教师资质未来课次投影");
    return qualificationProjections.getFirst().futureUnqualifiedInSchool(schoolId);
  }

  private static FutureLessons emptyLessons() {
    return new FutureLessons(List.of(), 0, null);
  }

  private CourseCheckPreview courseCheckPreview(
      UUID schoolId,
      boolean currentEnabled,
      boolean targetEnabled,
      long version,
      FutureLessons impact,
      boolean detailsVisible) {
    String token = courseCheckToken(schoolId, currentEnabled, targetEnabled, version, impact);
    return new CourseCheckPreview(
        schoolId,
        currentEnabled,
        targetEnabled,
        version,
        detailsVisible ? impact.total() : null,
        detailsVisible,
        detailsVisible && impact.total() > impact.items().size(),
        detailsVisible ? impact.items() : List.of(),
        token);
  }

  private static String courseCheckToken(
      UUID schoolId,
      boolean currentEnabled,
      boolean targetEnabled,
      long version,
      FutureLessons impact) {
    String canonical =
        schoolId
            + "\ncurrent="
            + currentEnabled
            + "\ntarget="
            + targetEnabled
            + "\nversion="
            + version
            + "\ntotal="
            + impact.total()
            + "\ndigest="
            + java.util.Objects.toString(impact.digest(), "");
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  private QualificationView view(
      UUID teacherId, UUID schoolId, String qualification, long version) {
    var selected =
        sql.fetch(
                "select curriculum_id from organization.teacher_curriculum where teacher_id=? order by curriculum_id",
                teacherId)
            .map(row -> row.get("curriculum_id", UUID.class));
    var checking =
        sql.fetchOne("select teacher_course_check from organization.unit where id=?", schoolId)
            .get(0, Boolean.class);
    return new QualificationView(
        teacherId,
        schoolId,
        qualification,
        version,
        selected,
        courseOptions(teacherId, schoolId),
        checking);
  }

  private java.util.List<CourseOption> courseOptions(UUID teacherId, UUID schoolId) {
    return sql.fetch(
            "select c.id,c.name,c.active from product.curriculum c where c.school_id=? and (c.active"
                + " or exists (select 1 from organization.teacher_curriculum t where t.teacher_id=? and t.curriculum_id=c.id))"
                + " order by c.name,c.id",
            schoolId,
            teacherId)
        .map(
            row ->
                new CourseOption(
                    row.get("id", UUID.class),
                    row.get("name", String.class),
                    row.get("active", Boolean.class)));
  }
}
