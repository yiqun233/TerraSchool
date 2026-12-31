package org.teraschool.archive.internal;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.PortalRecipients;

/**
 * 学员与家长的门户账号解析。
 *
 * <p>只读有效绑定：学员账号取 archive.student_account 中 ACTIVE 行，家长账号取 archive.guardian 中 ACTIVE
 * 且已绑定账号的行。连接上的租户 RLS 保证不跨租户读取。
 */
@Service
public class PortalRecipientDirectory implements PortalRecipients {
  private final DSLContext sql;

  public PortalRecipientDirectory(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public List<ReminderBinding> reminderBindings(UUID tenantId, UUID accountId) {
    return sql.fetch(
            """
        select s.school_id,s.id as student_id,b.guardian_id
        from archive.student s
        join (
          select sa.tenant_id,sa.student_id,null::uuid as guardian_id
          from archive.student_account sa
          where sa.tenant_id=? and sa.account_id=? and sa.status='ACTIVE'
          union all
          select g.tenant_id,gs.student_id,g.id
          from archive.guardian g
          join archive.guardian_student gs on gs.tenant_id=g.tenant_id and gs.guardian_id=g.id
          where g.tenant_id=? and g.account_id=? and g.status='ACTIVE' and gs.unbound_at is null
        ) b on b.tenant_id=s.tenant_id and b.student_id=s.id
        where s.status='ACTIVE' and s.merged_into_id is null
        """,
            tenantId,
            accountId,
            tenantId,
            accountId)
        .map(
            r ->
                new ReminderBinding(
                    r.get("school_id", UUID.class),
                    r.get("student_id", UUID.class),
                    r.get("guardian_id", UUID.class)));
  }

  @Override
  public List<StudentAccount> studentAccounts(UUID tenantId, Collection<UUID> studentIds) {
    if (studentIds == null || studentIds.isEmpty()) return List.of();
    return sql
        .fetch(
            "select b.student_id,b.account_id,b.login from archive.student_account b"
                + " join archive.student s on s.tenant_id=b.tenant_id and s.id=b.student_id"
                + " where b.tenant_id=? and b.status='ACTIVE'"
                + " and s.status='ACTIVE' and s.merged_into_id is null"
                + " and b.student_id = any(cast(? as uuid[]))"
                + " order by b.student_id",
            tenantId,
            (Object) studentIds.toArray(UUID[]::new))
        .stream()
        .map(
            row ->
                new StudentAccount(
                    row.get("student_id", UUID.class),
                    row.get("account_id", UUID.class),
                    row.get("login", String.class)))
        .toList();
  }

  @Override
  public Map<UUID, UUID> guardianAccounts(UUID tenantId, Collection<UUID> guardianIds) {
    var result = new LinkedHashMap<UUID, UUID>();
    if (guardianIds == null || guardianIds.isEmpty()) return result;
    sql.fetch(
            "select id,account_id from archive.guardian"
                + " where tenant_id=? and status='ACTIVE' and account_id is not null"
                + " and id = any(cast(? as uuid[]))",
            tenantId,
            (Object) guardianIds.toArray(UUID[]::new))
        .forEach(row -> result.put(row.get("id", UUID.class), row.get("account_id", UUID.class)));
    return result;
  }

  @Override
  public java.util.Set<UUID> guardiansOf(UUID tenantId, UUID studentId) {
    var result = new java.util.LinkedHashSet<UUID>();
    sql.fetch(
            "select gs.guardian_id from archive.guardian_student gs"
                + " join archive.guardian g on g.tenant_id=gs.tenant_id and g.id=gs.guardian_id"
                + " where gs.tenant_id=? and gs.student_id=? and gs.unbound_at is null"
                + " and g.status='ACTIVE'",
            tenantId,
            studentId)
        .forEach(row -> result.add(row.get("guardian_id", UUID.class)));
    return result;
  }

  @Override
  public Map<UUID, String> guardianNames(UUID tenantId, Collection<UUID> guardianIds) {
    var result = new LinkedHashMap<UUID, String>();
    if (guardianIds == null || guardianIds.isEmpty()) return result;
    sql.fetch(
            "select id,name from archive.guardian where tenant_id=? and id = any(cast(? as uuid[]))",
            tenantId,
            (Object) guardianIds.toArray(UUID[]::new))
        .forEach(row -> result.put(row.get("id", UUID.class), row.get("name", String.class)));
    return result;
  }
}
