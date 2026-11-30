package org.teraschool.teaching.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.identity.api.Actor;
import org.teraschool.platform.api.RequestTrace;

/** 沿用学校站内通知，按同一事务记录排课变动。 */
@Component
class TeachingNotices {
  private final DSLContext sql;

  TeachingNotices(DSLContext sql) {
    this.sql = sql;
  }

  void send(Actor actor, UUID school, String kind, String title, String body, UUID lesson) {
    sql.execute(
        "insert into teaching.notification(id,tenant_id,school_id,kind,title,body,ref_type,ref_id)"
            + " values (?,?,?,?,?,?,'LESSON',?)",
        UUID.randomUUID(),
        actor.tenantId(),
        school,
        kind,
        title,
        body,
        lesson);
    sql.execute(
        "insert into audit.teaching_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,'NOTIFICATION_CREATED',?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        lesson,
        school,
        kind,
        RequestTrace.id());
  }
}
