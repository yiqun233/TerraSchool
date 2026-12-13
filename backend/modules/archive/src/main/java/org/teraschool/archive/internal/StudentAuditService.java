package org.teraschool.archive.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAudit;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.RequestTrace;

/** 学员审计的对外适配；事件结构沿用 audit.student_event，不新建审计表。 */
@Service
public class StudentAuditService implements StudentAudit {
  private final CurrentActor actors;
  private final DSLContext sql;

  public StudentAuditService(CurrentActor actors, DSLContext sql) {
    this.actors = actors;
    this.sql = sql;
  }

  @Override
  public void record(String action, UUID resourceId, UUID schoolId, String fields) {
    if (action == null || resourceId == null) throw new IllegalArgumentException("需要审计动作与资源");
    var actor = actors.requireIdentityInTransaction();
    insert(actor.tenantId(), actor.accountId(), action, resourceId, schoolId, fields);
  }

  @Override
  public void recordAs(
      UUID tenantId, UUID actorId, String action, UUID resourceId, UUID schoolId, String fields) {
    if (tenantId == null || actorId == null) throw new IllegalArgumentException("需要租户与审计账号");
    if (action == null || resourceId == null) throw new IllegalArgumentException("需要审计动作与资源");
    insert(tenantId, actorId, action, resourceId, schoolId, fields);
  }

  private void insert(
      UUID tenantId, UUID actorId, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.student_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        tenantId,
        actorId,
        action,
        resourceId,
        schoolId,
        fields,
        RequestTrace.id());
  }
}
