package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.TeacherQualificationProjection;
import org.teraschool.organization.api.TeacherQualificationProjection.FutureLesson;
import org.teraschool.organization.api.TeacherQualificationProjection.FutureLessons;

/** 教务只读投影；不在 organization 中读取教学表，也不修改课次。 */
@Component
public class TeachingTeacherQualificationProjection implements TeacherQualificationProjection {
  private static final int LIMIT = 200;
  private static final String COLUMNS =
      "l.id,l.teacher_id,coalesce(t.name,l.teacher_name) as teacher_name,l.class_id,c.name as class_name,"
          + "l.curriculum_id,cu.name as curriculum_name,l.lesson_date,l.starts_at,l.ends_at,l.status,l.version";
  private static final String FUTURE =
      "l.status in ('DRAFT','PUBLISHED') and (l.lesson_date>? or (l.lesson_date=? and l.ends_at>?))";
  private static final String QUERY_PREFIX =
      "with matched as materialized (select "
          + COLUMNS
          + " from teaching.lesson l join teaching.class c on c.tenant_id=l.tenant_id and c.id=l.class_id"
          + " left join organization.teacher t on t.id=l.teacher_id"
          + " join product.curriculum cu on cu.tenant_id=l.tenant_id and cu.id=l.curriculum_id ";
  private static final String QUERY_SUFFIX =
      "), summary as (select count(*) as total,"
          + " md5(string_agg(md5(jsonb_build_array(id,teacher_id,teacher_name,class_id,class_name,curriculum_id,"
          + "curriculum_name,lesson_date,starts_at,ends_at,status,version)::text), E'\\n' order by id)) as digest"
          + " from matched) select s.total,s.digest,m.id,m.teacher_id,m.teacher_name,m.class_id,m.class_name,"
          + "m.curriculum_id,m.curriculum_name,m.lesson_date,m.starts_at,m.ends_at,m.status,m.version"
          + " from summary s left join lateral (select * from matched order by lesson_date,starts_at,id limit ?) m on true"
          + " order by m.lesson_date,m.starts_at,m.id";

  private final DSLContext sql;
  private final TeachingClock clock;

  public TeachingTeacherQualificationProjection(DSLContext sql, TeachingClock clock) {
    this.sql = sql;
    this.clock = clock;
  }

  @Override
  public String source() {
    return "teaching.lesson";
  }

  @Override
  public FutureLessons futureUnqualifiedAfterRemoval(
      UUID schoolId, UUID teacherId, List<UUID> removedCurriculumIds) {
    if (schoolId == null
        || teacherId == null
        || removedCurriculumIds == null
        || removedCurriculumIds.isEmpty()) return empty();
    LocalDateTime now = clock.now();
    LocalDate today = now.toLocalDate();
    var rows =
        sql.fetch(
            QUERY_PREFIX
                + "left join organization.teacher_curriculum tc"
                + " on tc.teacher_id=l.teacher_id and tc.curriculum_id=l.curriculum_id"
                + " where c.school_id=? and l.teacher_id=? and l.curriculum_id=any(cast(? as uuid[]))"
                + " and tc.teacher_id is not null and "
                + FUTURE
                + QUERY_SUFFIX,
            schoolId,
            teacherId,
            (Object) removedCurriculumIds.toArray(UUID[]::new),
            today,
            today,
            now.toLocalTime(),
            LIMIT);
    return map(rows);
  }

  @Override
  public FutureLessons futureUnqualifiedInSchool(UUID schoolId) {
    if (schoolId == null) return empty();
    LocalDateTime now = clock.now();
    LocalDate today = now.toLocalDate();
    var rows =
        sql.fetch(
            QUERY_PREFIX
                + "left join organization.teacher_curriculum tc"
                + " on tc.teacher_id=l.teacher_id and tc.curriculum_id=l.curriculum_id"
                + " left join organization.teacher_school_curriculum stc"
                + " on stc.teacher_id=l.teacher_id and stc.target_school_id=c.school_id"
                + " and stc.curriculum_id=l.curriculum_id"
                + " where c.school_id=? and l.teacher_id is not null"
                + " and (t.id is null or t.active=false or (tc.teacher_id is null and stc.teacher_id is null)) and "
                + FUTURE
                + QUERY_SUFFIX,
            schoolId,
            today,
            today,
            now.toLocalTime(),
            LIMIT);
    return map(rows);
  }

  @Override
  public FutureLessons futureAssignedToTeacher(UUID schoolId, UUID teacherId) {
    if (schoolId == null || teacherId == null) return empty();
    LocalDateTime now = clock.now();
    LocalDate today = now.toLocalDate();
    var rows =
        sql.fetch(
            QUERY_PREFIX + "where c.school_id=? and l.teacher_id=? and " + FUTURE + QUERY_SUFFIX,
            schoolId,
            teacherId,
            today,
            today,
            now.toLocalTime(),
            LIMIT);
    return map(rows);
  }

  private static FutureLessons map(org.jooq.Result<org.jooq.Record> rows) {
    if (rows.isEmpty()) return empty();
    long total = rows.getFirst().get("total", Long.class);
    String digest = rows.getFirst().get("digest", String.class);
    if (total == 0) return empty();
    var items =
        rows.stream()
            .filter(row -> row.get("id", UUID.class) != null)
            .map(
                row ->
                    new FutureLesson(
                        row.get("id", UUID.class),
                        row.get("teacher_id", UUID.class),
                        row.get("teacher_name", String.class),
                        row.get("class_id", UUID.class),
                        row.get("class_name", String.class),
                        row.get("curriculum_id", UUID.class),
                        row.get("curriculum_name", String.class),
                        row.get("lesson_date", LocalDate.class),
                        row.get("starts_at", java.time.LocalTime.class),
                        row.get("ends_at", java.time.LocalTime.class),
                        row.get("status", String.class),
                        row.get("version", Long.class)))
            .toList();
    return new FutureLessons(items, total, digest);
  }

  private static FutureLessons empty() {
    return new FutureLessons(List.of(), 0, null);
  }
}
