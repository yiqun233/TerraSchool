package org.teraschool.archive.internal;

import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.PortalStudents;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 门户账号可见的学员：学员账号看本人，家长账号看未解除监护关系的学员，员工账号看不到任何行。
 *
 * <p>这里刻意不要求 STUDENT 资源权限：门户用户本来就没有档案权限，“能看到谁”完全由绑定关系决定。 读到的学员仍会再次用于教学域的课表过滤，避免用家长账号越权看其他学员的课次。
 */
@Service
public class PortalStudentDirectory implements PortalStudents {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;

  public PortalStudentDirectory(CurrentActor actors, TenantTransactions tx, DSLContext sql) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
  }

  @Override
  public List<PortalStudentRef> visible() {
    var context = actors.sessionContext();
    var kind = context.accountKind();
    if (!"STUDENT".equals(kind) && !"GUARDIAN".equals(kind)) return List.of();
    return tx.execute(
        context.tenantId(),
        () ->
            "GUARDIAN".equals(kind)
                ? guardianStudents(context.tenantId(), context.accountId())
                : ownStudent(context.tenantId(), context.accountId()));
  }

  private List<PortalStudentRef> ownStudent(UUID tenantId, UUID accountId) {
    return sql
        .fetch(
            "select s.id,s.school_id,s.student_no,s.name from archive.student_account b"
                + " join archive.student s on s.tenant_id=b.tenant_id and s.id=b.student_id"
                + " where b.tenant_id=? and b.account_id=? and b.status='ACTIVE'"
                + " and s.status='ACTIVE' and s.merged_into_id is null"
                + " order by s.student_no",
            tenantId,
            accountId)
        .stream()
        .map(PortalStudentDirectory::student)
        .toList();
  }

  private List<PortalStudentRef> guardianStudents(UUID tenantId, UUID accountId) {
    return sql
        .fetch(
            "select s.id,s.school_id,s.student_no,s.name from archive.guardian gd"
                + " join archive.guardian_student gs on gs.tenant_id=gd.tenant_id"
                + " and gs.guardian_id=gd.id and gs.unbound_at is null"
                + " join archive.student s on s.tenant_id=gs.tenant_id and s.id=gs.student_id"
                + " where gd.tenant_id=? and gd.account_id=? and gd.status='ACTIVE'"
                + " and s.status='ACTIVE' and s.merged_into_id is null"
                + " order by s.student_no",
            tenantId,
            accountId)
        .stream()
        .map(PortalStudentDirectory::student)
        .toList();
  }

  private static PortalStudentRef student(Record row) {
    UUID id = row.get("id", UUID.class);
    return new PortalStudentRef(
        id,
        row.get("school_id", UUID.class),
        row.get("student_no", String.class),
        row.get("name", String.class));
  }
}
