package org.teraschool.teaching.internal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.teaching.api.TeachingAccess;

/** 班级事实的对外适配；只读取本模块表，租户隔离由连接上的强制 RLS 承担。 */
@Service
public class TeachingAccessView implements TeachingAccess {
  private final CurrentActor actors;
  private final DSLContext sql;
  private final StudentAccess students;

  public TeachingAccessView(CurrentActor actors, DSLContext sql, StudentAccess students) {
    this.actors = actors;
    this.sql = sql;
    this.students = students;
  }

  @Override
  public ClassRef requireClass(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    actors.requireIdentityInTransaction();
    var row =
        sql.fetchOne("select id,school_id,name,status from teaching.class where id=?", classId);
    if (row == null) throw new AccessDeniedException("班级不存在或不可访问");
    return new ClassRef(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("status", String.class));
  }

  @Override
  public Map<UUID, ClassRef> classRefs(Collection<UUID> classIds) {
    if (classIds == null || classIds.isEmpty()) return Map.of();
    actors.requireIdentityInTransaction();
    var result = new HashMap<UUID, ClassRef>();
    var marks = String.join(",", java.util.Collections.nCopies(classIds.size(), "?"));
    for (var row :
        sql.fetch(
            "select id,school_id,name,status from teaching.class where id in (" + marks + ")",
            classIds.toArray()))
      result.put(
          row.get("id", UUID.class),
          new ClassRef(
              row.get("id", UUID.class),
              row.get("school_id", UUID.class),
              row.get("name", String.class),
              row.get("status", String.class)));
    return result;
  }

  @Override
  public List<ClassRef> classes(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    actors.requireIdentityInTransaction();
    return sql.fetch(
            "select id,school_id,name,status from teaching.class where school_id=?"
                + " order by status,name,id",
            schoolId)
        .map(
            row ->
                new ClassRef(
                    row.get("id", UUID.class),
                    row.get("school_id", UUID.class),
                    row.get("name", String.class),
                    row.get("status", String.class)));
  }

  @Override
  public List<ClassStudent> activeStudents(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    actors.requireIdentityInTransaction();
    var rows =
        sql.fetch(
            "select e.student_id,ec.enrollment_id from teaching.enrollment_class ec"
                + " join enrollment.enrollment e on e.id=ec.enrollment_id"
                + " where ec.class_id=? and ec.active order by e.student_id",
            classId);
    var ids = new ArrayList<UUID>();
    for (var row : rows) ids.add(row.get("student_id", UUID.class));
    var names = students.names(ids);
    return rows.stream()
        .map(
            row -> {
              var studentId = row.get("student_id", UUID.class);
              return new ClassStudent(
                  studentId,
                  row.get("enrollment_id", UUID.class),
                  names.getOrDefault(studentId, ""),
                  true);
            })
        .toList();
  }
}
