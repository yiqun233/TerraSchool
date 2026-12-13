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
import org.teraschool.identity.api.DisplayOptions;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/**
 * 管理员级界面与业务选项：按学校保存，可按角色覆盖。
 *
 * <p>读取端（{@link #effective}）供学员编号生成、跨校区报名校验、家长手机号展示与工作台渲染直接调用，不做设置权限校验；
 * 管理端（view/save/delete）要求设置读或设置维护动作、学校范围、request_id 幂等与 version 保护。
 */
@Service
public class DisplayOptionsService implements DisplayOptions {
  private static final String COLUMNS =
      "student_no_auto,cross_campus_enrollment,guardian_phone_visible,workbench_modules,"
          + "mobile_entry_enabled,version,request_id,request_hash";
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final JsonMapper json = JsonMapper.builder().build();

  public DisplayOptionsService(CurrentActor actors, TenantTransactions tx, DSLContext sql) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
  }

  @Override
  public Effective effective(UUID tenantId, UUID accountId, UUID schoolId) {
    if (tenantId == null) throw new IllegalArgumentException("缺少租户");
    if (schoolId == null || accountId == null)
      return new Effective(Choice.defaults(), 0, "DEFAULT");
    return tx.execute(tenantId, () -> effectiveInTx(tenantId, accountId, schoolId));
  }

  private Effective effectiveInTx(UUID tenantId, UUID accountId, UUID schoolId) {
    var overrides =
        sql.fetch(
            "select d.role_id,r.name as role_name,d.student_no_auto,d.cross_campus_enrollment,"
                + "d.guardian_phone_visible,d.workbench_modules,d.mobile_entry_enabled,d.version"
                + " from identity.display_option_role d"
                + " join identity.permission_role r on r.tenant_id=d.tenant_id and r.id=d.role_id"
                + " join identity.account_role ar on ar.tenant_id=d.tenant_id and ar.role_id=d.role_id"
                + " and ar.account_id=? and ar.school_id=d.school_id"
                + " where d.tenant_id=? and d.school_id=? and r.active order by r.name,d.role_id",
            accountId,
            tenantId,
            schoolId);
    if (!overrides.isEmpty()) {
      var choices = new ArrayList<Choice>();
      long version = 0;
      for (var row : overrides) {
        choices.add(choice(row));
        version = Math.max(version, row.get("version", Long.class));
      }
      return new Effective(strictest(choices), version, "ROLE");
    }
    var school = schoolRow(tenantId, schoolId, false);
    if (school != null)
      return new Effective(choice(school), school.get("version", Long.class), "SCHOOL");
    return new Effective(Choice.defaults(), 0, "DEFAULT");
  }

  @Override
  public View view(UUID schoolId) {
    var actor = actors.requireAction("SETTING_READ");
    requireSchool(actor, schoolId);
    var permissions = actors.permissions();
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var school = schoolRow(permissions.tenantId(), schoolId, false);
          var overrides = overrides(permissions.tenantId(), schoolId);
          var effective = effectiveInTx(permissions.tenantId(), permissions.accountId(), schoolId);
          return new View(
              schoolId,
              school == null ? Choice.defaults() : choice(school),
              school == null ? null : school.get("version", Long.class),
              effective.choice(),
              effective.source(),
              overrides,
              roles(permissions.tenantId()));
        });
  }

  @Override
  public View saveSchool(SaveSchool input) {
    if (input == null || input.schoolId() == null) throw new IllegalArgumentException("需要学校");
    if (input.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
    var choice = normalise(input.choice());
    var actor = actors.requireAction("SETTING_MAINTAIN");
    requireSchool(actor, input.schoolId());
    var tenantId = actor.tenantId();
    return tx.execute(
        tenantId,
        () -> {
          lock(tenantId, "display-option:" + input.schoolId());
          var current = schoolRow(tenantId, input.schoolId(), true);
          var expected = input.expectedVersion() == null ? 0 : input.expectedVersion();
          var hash = hash(choice);
          if (current != null && input.requestId().equals(current.get("request_id", UUID.class))) {
            if (!hash.equals(current.get("request_hash", String.class)))
              throw new AuthorizationConflict("请求标识已用于不同设置参数");
            return viewInTx(tenantId, actor.accountId(), input.schoolId());
          }
          var version = current == null ? 0 : current.get("version", Long.class);
          if (version != expected)
            throw new AuthorizationConflict("DISPLAY_OPTION_VERSION_CONFLICT");
          var modules = choice.workbenchModules().toArray(String[]::new);
          if (current == null) {
            sql.execute(
                "insert into identity.display_option(tenant_id,school_id,student_no_auto,"
                    + "cross_campus_enrollment,guardian_phone_visible,workbench_modules,mobile_entry_enabled,"
                    + "request_id,request_hash,version,updated_by)"
                    + " values (?,?,?,?,?,cast(? as text[]),?,?,?,1,?)",
                tenantId,
                input.schoolId(),
                choice.studentNoAuto(),
                choice.crossCampusEnrollment(),
                choice.guardianPhoneVisible(),
                modules,
                choice.mobileEntryEnabled(),
                input.requestId(),
                hash,
                actor.accountId());
          } else {
            var updated =
                sql.execute(
                    "update identity.display_option set student_no_auto=?,cross_campus_enrollment=?,"
                        + "guardian_phone_visible=?,workbench_modules=cast(? as text[]),"
                        + "mobile_entry_enabled=?,request_id=?,request_hash=?,version=version+1,"
                        + "updated_by=?,updated_at=CURRENT_TIMESTAMP"
                        + " where tenant_id=? and school_id=? and version=?",
                    choice.studentNoAuto(),
                    choice.crossCampusEnrollment(),
                    choice.guardianPhoneVisible(),
                    modules,
                    choice.mobileEntryEnabled(),
                    input.requestId(),
                    hash,
                    actor.accountId(),
                    tenantId,
                    input.schoolId(),
                    expected);
            if (updated != 1) throw new AuthorizationConflict("DISPLAY_OPTION_VERSION_CONFLICT");
          }
          audit(
              tenantId,
              input.schoolId(),
              actor.accountId(),
              "DISPLAY_OPTION_UPDATED",
              input.requestId(),
              choice,
              Map.of("schoolVersion", expected + 1));
          return viewInTx(tenantId, actor.accountId(), input.schoolId());
        });
  }

  @Override
  public View saveRole(SaveRole input) {
    if (input == null || input.schoolId() == null || input.roleId() == null)
      throw new IllegalArgumentException("需要学校与角色");
    if (input.requestId() == null) throw new IllegalArgumentException("缺少请求标识");
    var choice = normalise(input.choice());
    var actor = actors.requireAction("SETTING_MAINTAIN");
    requireSchool(actor, input.schoolId());
    var tenantId = actor.tenantId();
    return tx.execute(
        tenantId,
        () -> {
          lock(tenantId, "display-option-role:" + input.schoolId() + ":" + input.roleId());
          requireRole(tenantId, input.roleId());
          var current = roleRow(tenantId, input.schoolId(), input.roleId(), true);
          var expected = input.expectedVersion() == null ? 0 : input.expectedVersion();
          var hash = hash(choice);
          if (current != null && input.requestId().equals(current.get("request_id", UUID.class))) {
            if (!hash.equals(current.get("request_hash", String.class)))
              throw new AuthorizationConflict("请求标识已用于不同设置参数");
            return viewInTx(tenantId, actor.accountId(), input.schoolId());
          }
          var version = current == null ? 0 : current.get("version", Long.class);
          if (version != expected)
            throw new AuthorizationConflict("DISPLAY_OPTION_VERSION_CONFLICT");
          var modules = choice.workbenchModules().toArray(String[]::new);
          if (current == null) {
            sql.execute(
                "insert into identity.display_option_role(tenant_id,school_id,role_id,student_no_auto,"
                    + "cross_campus_enrollment,guardian_phone_visible,workbench_modules,mobile_entry_enabled,"
                    + "request_id,request_hash,version,updated_by)"
                    + " values (?,?,?,?,?,?,cast(? as text[]),?,?,?,1,?)",
                tenantId,
                input.schoolId(),
                input.roleId(),
                choice.studentNoAuto(),
                choice.crossCampusEnrollment(),
                choice.guardianPhoneVisible(),
                modules,
                choice.mobileEntryEnabled(),
                input.requestId(),
                hash,
                actor.accountId());
          } else {
            var updated =
                sql.execute(
                    "update identity.display_option_role set student_no_auto=?,cross_campus_enrollment=?,"
                        + "guardian_phone_visible=?,workbench_modules=cast(? as text[]),"
                        + "mobile_entry_enabled=?,request_id=?,request_hash=?,version=version+1,"
                        + "updated_by=?,updated_at=CURRENT_TIMESTAMP"
                        + " where tenant_id=? and school_id=? and role_id=? and version=?",
                    choice.studentNoAuto(),
                    choice.crossCampusEnrollment(),
                    choice.guardianPhoneVisible(),
                    modules,
                    choice.mobileEntryEnabled(),
                    input.requestId(),
                    hash,
                    actor.accountId(),
                    tenantId,
                    input.schoolId(),
                    input.roleId(),
                    expected);
            if (updated != 1) throw new AuthorizationConflict("DISPLAY_OPTION_VERSION_CONFLICT");
          }
          audit(
              tenantId,
              input.schoolId(),
              actor.accountId(),
              "DISPLAY_OPTION_ROLE_UPDATED",
              input.requestId(),
              choice,
              Map.of("roleId", input.roleId().toString(), "roleVersion", expected + 1));
          return viewInTx(tenantId, actor.accountId(), input.schoolId());
        });
  }

  @Override
  public View deleteRole(UUID schoolId, UUID roleId) {
    if (schoolId == null || roleId == null) throw new IllegalArgumentException("需要学校与角色");
    var actor = actors.requireAction("SETTING_MAINTAIN");
    requireSchool(actor, schoolId);
    var tenantId = actor.tenantId();
    return tx.execute(
        tenantId,
        () -> {
          lock(tenantId, "display-option-role:" + schoolId + ":" + roleId);
          var deleted =
              sql.execute(
                  "delete from identity.display_option_role where tenant_id=? and school_id=?"
                      + " and role_id=?",
                  tenantId,
                  schoolId,
                  roleId);
          if (deleted > 0)
            sql.execute(
                "insert into audit.setting_event(tenant_id,school_id,actor_id,action,role_ids,role_names)"
                    + " values (?,?,?,'DISPLAY_OPTION_ROLE_RESET',array[?]::uuid[],array[?]::text[])",
                tenantId,
                schoolId,
                actor.accountId(),
                roleId,
                roleName(tenantId, roleId));
          return viewInTx(tenantId, actor.accountId(), schoolId);
        });
  }

  private View viewInTx(UUID tenantId, UUID accountId, UUID schoolId) {
    var school = schoolRow(tenantId, schoolId, false);
    var effective = effectiveInTx(tenantId, accountId, schoolId);
    return new View(
        schoolId,
        school == null ? Choice.defaults() : choice(school),
        school == null ? null : school.get("version", Long.class),
        effective.choice(),
        effective.source(),
        overrides(tenantId, schoolId),
        roles(tenantId));
  }

  private List<RoleOverride> overrides(UUID tenantId, UUID schoolId) {
    var rows =
        sql.fetch(
            "select d.role_id,r.name as role_name,d.student_no_auto,d.cross_campus_enrollment,"
                + "d.guardian_phone_visible,d.workbench_modules,d.mobile_entry_enabled,d.version"
                + " from identity.display_option_role d"
                + " join identity.permission_role r on r.tenant_id=d.tenant_id and r.id=d.role_id"
                + " where d.tenant_id=? and d.school_id=? order by r.name,d.role_id",
            tenantId,
            schoolId);
    var result = new ArrayList<RoleOverride>();
    for (var row : rows)
      result.add(
          new RoleOverride(
              row.get("role_id", UUID.class),
              row.get("role_name", String.class),
              choice(row),
              row.get("version", Long.class)));
    return result;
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

  private Record schoolRow(UUID tenantId, UUID schoolId, boolean forUpdate) {
    return sql.fetchOne(
        "select "
            + COLUMNS
            + " from identity.display_option where tenant_id=? and school_id=?"
            + (forUpdate ? " for update" : ""),
        tenantId,
        schoolId);
  }

  private Record roleRow(UUID tenantId, UUID schoolId, UUID roleId, boolean forUpdate) {
    return sql.fetchOne(
        "select "
            + COLUMNS
            + " from identity.display_option_role where tenant_id=?"
            + " and school_id=? and role_id=?"
            + (forUpdate ? " for update" : ""),
        tenantId,
        schoolId,
        roleId);
  }

  private static Choice choice(Record row) {
    var modules = row.get("workbench_modules", String[].class);
    return new Choice(
        row.get("student_no_auto", Boolean.class),
        row.get("cross_campus_enrollment", Boolean.class),
        row.get("guardian_phone_visible", Boolean.class),
        modules == null ? MODULES : List.of(modules),
        row.get("mobile_entry_enabled", Boolean.class));
  }

  /** 多角色命中时取最严格的一组：布尔取与、模块取交集。 */
  private static Choice strictest(List<Choice> choices) {
    boolean studentNoAuto = true;
    boolean crossCampus = true;
    boolean guardianPhone = true;
    boolean mobileEntry = true;
    var modules = new LinkedHashSet<String>(MODULES);
    for (var choice : choices) {
      studentNoAuto &= choice.studentNoAuto();
      crossCampus &= choice.crossCampusEnrollment();
      guardianPhone &= choice.guardianPhoneVisible();
      mobileEntry &= choice.mobileEntryEnabled();
      modules.retainAll(choice.workbenchModules());
    }
    if (modules.isEmpty()) modules.addAll(MODULES);
    return new Choice(studentNoAuto, crossCampus, guardianPhone, List.copyOf(modules), mobileEntry);
  }

  private static Choice normalise(Choice choice) {
    if (choice == null) throw new IllegalArgumentException("缺少选项内容");
    var modules = new LinkedHashSet<String>();
    for (var module : choice.workbenchModules()) {
      if (module == null || !MODULES.contains(module))
        throw new IllegalArgumentException("工作台模块无效");
      if (!modules.add(module)) throw new IllegalArgumentException("工作台模块重复");
    }
    var ordered = MODULES.stream().filter(modules::contains).toList();
    return new Choice(
        choice.studentNoAuto(),
        choice.crossCampusEnrollment(),
        choice.guardianPhoneVisible(),
        ordered,
        choice.mobileEntryEnabled());
  }

  private static String hash(Choice choice) {
    var text =
        choice.studentNoAuto()
            + "|"
            + choice.crossCampusEnrollment()
            + "|"
            + choice.guardianPhoneVisible()
            + "|"
            + String.join(",", choice.workbenchModules())
            + "|"
            + choice.mobileEntryEnabled();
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

  private void audit(
      UUID tenantId,
      UUID schoolId,
      UUID actorId,
      String action,
      UUID requestId,
      Choice choice,
      Map<String, Object> extra) {
    var detail = new LinkedHashMap<String, Object>();
    detail.put("studentNoAuto", choice.studentNoAuto());
    detail.put("crossCampusEnrollment", choice.crossCampusEnrollment());
    detail.put("guardianPhoneVisible", choice.guardianPhoneVisible());
    detail.put("workbenchModules", choice.workbenchModules());
    detail.put("mobileEntryEnabled", choice.mobileEntryEnabled());
    detail.putAll(extra);
    sql.execute(
        "insert into audit.setting_event(tenant_id,school_id,actor_id,action,request_id,detail)"
            + " values (?,?,?,?,?,cast(? as jsonb))",
        tenantId,
        schoolId,
        actorId,
        action,
        requestId,
        json.writeValueAsString(detail));
  }

  private void requireRole(UUID tenantId, UUID roleId) {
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
      throw new AccessDeniedException("无该学校的设置权限");
  }
}
