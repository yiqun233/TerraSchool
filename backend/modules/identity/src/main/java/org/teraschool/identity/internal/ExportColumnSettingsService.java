package org.teraschool.identity.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuthorizationConflict;
import org.teraschool.identity.api.AuthorizationManagement;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ExportColumns;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 导出列配置：按「导出类型 × 角色」保存可用列，并在导出时按账号角色裁剪所选列。
 *
 * <p>裁剪只做减法：请求列 ∩ 角色允许列；交集为空时回退角色允许列，保证导出仍然可用。 发生裁剪且已创建导出任务时，写
 * audit.setting_event（EXPORT_COLUMNS_TRIMMED）记录角色与列清单。
 */
@Service
public class ExportColumnSettingsService implements ExportColumns {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;

  public ExportColumnSettingsService(CurrentActor actors, TenantTransactions tx, DSLContext sql) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
  }

  @Override
  public Applied apply(
      UUID tenantId,
      UUID accountId,
      UUID schoolId,
      String exportType,
      List<String> requested,
      UUID exportTaskId) {
    var columns = requested == null ? List.<String>of() : List.copyOf(requested);
    if (tenantId == null || accountId == null || schoolId == null || exportType == null)
      return new Applied(columns, List.of(), List.of());
    return tx.execute(
        tenantId,
        () -> applyInTx(tenantId, accountId, schoolId, exportType, columns, exportTaskId));
  }

  private Applied applyInTx(
      UUID tenantId,
      UUID accountId,
      UUID schoolId,
      String exportType,
      List<String> requested,
      UUID exportTaskId) {
    var rows =
        sql.fetch(
            "select d.role_id,r.name as role_name,d.columns,d.version"
                + " from identity.export_column_role_config d"
                + " join identity.permission_role r on r.tenant_id=d.tenant_id and r.id=d.role_id"
                + " join identity.account_role ar on ar.tenant_id=d.tenant_id and ar.role_id=d.role_id"
                + " and ar.account_id=? and ar.school_id=d.school_id"
                + " where d.tenant_id=? and d.school_id=? and d.export_type=? and r.active"
                + " order by r.name,d.role_id",
            accountId,
            tenantId,
            schoolId,
            exportType);
    if (rows.isEmpty()) return new Applied(requested, List.of(), List.of());
    var allowed = new LinkedHashSet<String>();
    var rules = new ArrayList<ColumnRule>();
    for (var row : rows) {
      var columns = row.get("columns", String[].class);
      var list = columns == null ? List.<String>of() : List.of(columns);
      allowed.addAll(list);
      rules.add(
          new ColumnRule(
              exportType,
              row.get("role_id", UUID.class),
              row.get("role_name", String.class),
              list,
              row.get("version", Long.class)));
    }
    var kept = requested.stream().filter(allowed::contains).toList();
    var removed = requested.stream().filter(column -> !allowed.contains(column)).toList();
    var exported = kept.isEmpty() ? List.copyOf(allowed) : kept;
    if (!removed.isEmpty() && exportTaskId != null) {
      sql.execute(
          "insert into audit.setting_event(tenant_id,school_id,actor_id,action,export_type,"
              + "export_task_id,role_ids,role_names,requested_columns,exported_columns,removed_columns)"
              + " values (?,?,?,'EXPORT_COLUMNS_TRIMMED',?,?,cast(? as uuid[]),cast(? as text[]),"
              + "cast(? as text[]),cast(? as text[]),cast(? as text[]))",
          tenantId,
          schoolId,
          accountId,
          exportType,
          exportTaskId,
          rules.stream().map(ColumnRule::roleId).toArray(UUID[]::new),
          rules.stream().map(ColumnRule::roleName).toArray(String[]::new),
          requested.toArray(String[]::new),
          exported.toArray(String[]::new),
          removed.toArray(String[]::new));
    }
    return new Applied(exported, removed, rules);
  }

  @Override
  public View view(UUID schoolId) {
    var actor = actors.requireAction("EXPORT_COLUMN_MAINTAIN");
    requireSchool(actor, schoolId);
    var tenantId = actor.tenantId();
    return tx.execute(
        tenantId, () -> new View(schoolId, rules(tenantId, schoolId), roles(tenantId)));
  }

  @Override
  public View save(SaveRule input) {
    if (input == null || input.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (input.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
    var exportType = normaliseType(input.exportType());
    var columns = normaliseColumns(input.columns());
    var actor = actors.requireAction("EXPORT_COLUMN_MAINTAIN");
    requireSchool(actor, input.schoolId());
    var tenantId = actor.tenantId();
    return tx.execute(
        tenantId,
        () -> {
          lock(
              tenantId,
              "export-column-rule:" + input.schoolId() + ":" + exportType + ":" + input.roleId());
          requireRole(tenantId, input.roleId());
          var current = ruleRow(tenantId, input.schoolId(), exportType, input.roleId(), true);
          var expected = input.expectedVersion() == null ? 0 : input.expectedVersion();
          var hash = hash(exportType, columns);
          if (current != null && input.requestId().equals(current.get("request_id", UUID.class))) {
            if (!hash.equals(current.get("request_hash", String.class)))
              throw new AuthorizationConflict("请求标识已用于不同设置参数");
            return viewInTx(tenantId, input.schoolId());
          }
          var version = current == null ? 0 : current.get("version", Long.class);
          if (version != expected)
            throw new AuthorizationConflict("EXPORT_COLUMN_RULE_VERSION_CONFLICT");
          if (current == null) {
            sql.execute(
                "insert into identity.export_column_role_config(tenant_id,school_id,export_type,role_id,"
                    + "columns,request_id,request_hash,version,updated_by)"
                    + " values (?,?,?,?,cast(? as text[]),?,?,1,?)",
                tenantId,
                input.schoolId(),
                exportType,
                input.roleId(),
                columns.toArray(String[]::new),
                input.requestId(),
                hash,
                actor.accountId());
          } else {
            var updated =
                sql.execute(
                    "update identity.export_column_role_config set columns=cast(? as text[]),"
                        + "request_id=?,request_hash=?,version=version+1,updated_by=?,"
                        + "updated_at=CURRENT_TIMESTAMP"
                        + " where tenant_id=? and school_id=? and export_type=? and role_id=? and version=?",
                    columns.toArray(String[]::new),
                    input.requestId(),
                    hash,
                    actor.accountId(),
                    tenantId,
                    input.schoolId(),
                    exportType,
                    input.roleId(),
                    expected);
            if (updated != 1)
              throw new AuthorizationConflict("EXPORT_COLUMN_RULE_VERSION_CONFLICT");
          }
          sql.execute(
              "insert into audit.setting_event(tenant_id,school_id,actor_id,action,export_type,"
                  + "role_ids,role_names,exported_columns,request_id)"
                  + " values (?,?,?,'EXPORT_COLUMN_RULE_UPDATED',?,cast(? as uuid[]),"
                  + "cast(? as text[]),cast(? as text[]),?)",
              tenantId,
              input.schoolId(),
              actor.accountId(),
              exportType,
              new UUID[] {input.roleId()},
              new String[] {roleName(tenantId, input.roleId())},
              columns.toArray(String[]::new),
              input.requestId());
          return viewInTx(tenantId, input.schoolId());
        });
  }

  @Override
  public View delete(UUID schoolId, String exportType, UUID roleId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var type = normaliseType(exportType);
    var actor = actors.requireAction("EXPORT_COLUMN_MAINTAIN");
    requireSchool(actor, schoolId);
    var tenantId = actor.tenantId();
    return tx.execute(
        tenantId,
        () -> {
          lock(tenantId, "export-column-rule:" + schoolId + ":" + type + ":" + roleId);
          var deleted =
              sql.execute(
                  "delete from identity.export_column_role_config where tenant_id=? and school_id=?"
                      + " and export_type=? and role_id=?",
                  tenantId,
                  schoolId,
                  type,
                  roleId);
          if (deleted > 0)
            sql.execute(
                "insert into audit.setting_event(tenant_id,school_id,actor_id,action,export_type,"
                    + "role_ids,role_names) values (?,?,?,'EXPORT_COLUMN_RULE_RESET',?,"
                    + "cast(? as uuid[]),cast(? as text[]))",
                tenantId,
                schoolId,
                actor.accountId(),
                type,
                new UUID[] {roleId},
                new String[] {roleName(tenantId, roleId)});
          return viewInTx(tenantId, schoolId);
        });
  }

  private View viewInTx(UUID tenantId, UUID schoolId) {
    return new View(schoolId, rules(tenantId, schoolId), roles(tenantId));
  }

  private List<ColumnRule> rules(UUID tenantId, UUID schoolId) {
    return sql.fetch(
            "select d.export_type,d.role_id,r.name as role_name,d.columns,d.version"
                + " from identity.export_column_role_config d"
                + " join identity.permission_role r on r.tenant_id=d.tenant_id and r.id=d.role_id"
                + " where d.tenant_id=? and d.school_id=? order by d.export_type,r.name,d.role_id",
            tenantId,
            schoolId)
        .map(
            row ->
                new ColumnRule(
                    row.get("export_type", String.class),
                    row.get("role_id", UUID.class),
                    row.get("role_name", String.class),
                    List.of(row.get("columns", String[].class)),
                    row.get("version", Long.class)));
  }

  private List<AuthorizationManagement.RoleOption> roles(UUID tenantId) {
    return sql.fetch(
            "select id,name,version from identity.permission_role where tenant_id=? and active"
                + " order by name,id",
            tenantId)
        .map(
            row ->
                new AuthorizationManagement.RoleOption(
                    row.get("id", UUID.class),
                    row.get("name", String.class),
                    row.get("version", Long.class)));
  }

  private Record ruleRow(
      UUID tenantId, UUID schoolId, String exportType, UUID roleId, boolean forUpdate) {
    return sql.fetchOne(
        "select request_id,request_hash,version from identity.export_column_role_config"
            + " where tenant_id=? and school_id=? and export_type=? and role_id=?"
            + (forUpdate ? " for update" : ""),
        tenantId,
        schoolId,
        exportType,
        roleId);
  }

  private static String normaliseType(String exportType) {
    if (exportType == null) throw new IllegalArgumentException("需要导出类型");
    var type = exportType.strip().toUpperCase(Locale.ROOT);
    if (!type.matches("[A-Z_]{1,24}")) throw new IllegalArgumentException("导出类型无效");
    return type;
  }

  private static List<String> normaliseColumns(List<String> columns) {
    if (columns == null || columns.isEmpty()) throw new IllegalArgumentException("至少保留一列");
    var seen = new LinkedHashSet<String>();
    for (var column : columns) {
      if (column == null || column.isBlank() || column.length() > 64)
        throw new IllegalArgumentException("导出列无效");
      if (!seen.add(column.strip())) throw new IllegalArgumentException("导出列不能重复");
    }
    return List.copyOf(seen);
  }

  private static String hash(String exportType, List<String> columns) {
    var text = exportType + "|" + String.join(",", columns);
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      var bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
      var hex = new StringBuilder();
      for (byte b : bytes) hex.append(String.format("%02x", b));
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private void requireRole(UUID tenantId, UUID roleId) {
    if (roleId == null) throw new IllegalArgumentException("需要角色");
    var row =
        sql.fetchOne(
            "select id from identity.permission_role where tenant_id=? and id=? and active",
            tenantId,
            roleId);
    if (row == null) throw new IllegalArgumentException("角色不存在或已停用");
  }

  private String roleName(UUID tenantId, UUID roleId) {
    var row =
        sql.fetchOne(
            "select name from identity.permission_role where tenant_id=? and id=?",
            tenantId,
            roleId);
    return row == null ? "" : row.get("name", String.class);
  }

  private void lock(UUID tenantId, String key) {
    sql.fetch(
        "select pg_advisory_xact_lock(hashtextextended(cast(? as text),0))", tenantId + ":" + key);
  }

  private static void requireSchool(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的导出列配置权限");
  }
}
