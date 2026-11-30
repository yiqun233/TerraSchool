package org.teraschool.organization.internal;

import java.util.HashSet;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.TeacherQualifications.*;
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

  public TeacherQualificationService(
      CurrentActor actors,
      TenantTransactions transactions,
      DSLContext sql,
      SchoolWriteGuard schoolGuard) {
    this.actors = actors;
    this.transactions = transactions;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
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
            var selected = new HashSet<>(input.curriculumIds());
            if (selected.contains(null)
                || selected.size() != input.curriculumIds().size()
                || selected.size() > 500) throw new IllegalArgumentException("可授课程应为不重复的有效课程");
            var valid =
                courseOptions(id, schoolId).stream()
                    .filter(CourseOption::active)
                    .map(CourseOption::id)
                    .toList();
            if (!valid.containsAll(selected)) throw new IllegalArgumentException("可授课程须为本学校启用的课程");
            sql.execute("delete from organization.teacher_curriculum where teacher_id=?", id);
            for (var course : selected)
              sql.execute(
                  "insert into organization.teacher_curriculum(tenant_id,teacher_id,curriculum_id) values (?,?,?)",
                  actor.tenantId(),
                  id,
                  course);
            if (!selected.isEmpty())
              sql.execute(
                  "update organization.unit set teacher_course_check=true where id=? and not teacher_course_check",
                  schoolId);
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
