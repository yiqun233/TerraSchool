package org.teraschool.identity.internal;

import java.util.*;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.AuthorizationConflict;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.CurrentPermissions;
import org.teraschool.identity.api.ListViewPreferences;
import org.teraschool.identity.api.RoleTemplateManagement;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/** 核心列表偏好：租户隔离、版本保护、角色默认与账号个人覆盖分开存储。 */
@Service
public class ListViewPreferencesService implements ListViewPreferences {
  private static final String STUDENTS = "archive.students";
  private static final List<ColumnDefinition> STUDENT_COLUMNS =
      List.of(
          new ColumnDefinition("student", "学员", true, 220),
          new ColumnDefinition("sex", "性别", true, 70),
          new ColumnDefinition("phone", "电话", true, 150),
          new ColumnDefinition("school", "归属学校", true, 150),
          new ColumnDefinition("owner", "负责人", true, 120),
          new ColumnDefinition("contacts", "联系人", true, 90),
          new ColumnDefinition("status", "状态", true, 100));
  private static final Map<String, List<ColumnDefinition>> VIEW_COLUMNS =
      Map.of(
          STUDENTS,
          STUDENT_COLUMNS,
          "export.STUDENT",
          List.of(
              new ColumnDefinition("studentNo", "学员号", true, 150),
              new ColumnDefinition("name", "姓名", true, 150),
              new ColumnDefinition("sex", "性别", true, 80),
              new ColumnDefinition("birthday", "出生日期", true, 130),
              new ColumnDefinition("certCode", "证件号", true, 190),
              new ColumnDefinition("phone", "电话", true, 150),
              new ColumnDefinition("email", "邮箱", true, 220)),
          "export.ENROLLMENT",
          List.of(
              new ColumnDefinition("enrollmentNo", "报名号", true, 160),
              new ColumnDefinition("studentNo", "学员号", true, 150),
              new ColumnDefinition("studentName", "学员姓名", true, 150),
              new ColumnDefinition("product", "产品", true, 180),
              new ColumnDefinition("curriculum", "课程", true, 180),
              new ColumnDefinition("price", "价格", true, 120),
              new ColumnDefinition("hours", "课时", true, 100),
              new ColumnDefinition("netAmount", "净应收", true, 120),
              new ColumnDefinition("status", "状态", true, 100),
              new ColumnDefinition("createdAt", "报名时间", true, 180)),
          "export.RECEIPTS",
          List.of(
              new ColumnDefinition("studentNo", "学员号", true, 150),
              new ColumnDefinition("studentName", "学员姓名", true, 150),
              new ColumnDefinition("amount", "金额", true, 120),
              new ColumnDefinition("method", "方式", true, 130),
              new ColumnDefinition("occurredOn", "收款日期", true, 140),
              new ColumnDefinition("status", "状态", true, 100)),
          "export.LESSONS",
          List.of(
              new ColumnDefinition("className", "班级", true, 180),
              new ColumnDefinition("date", "日期", true, 130),
              new ColumnDefinition("start", "开始", true, 100),
              new ColumnDefinition("end", "结束", true, 100),
              new ColumnDefinition("teacher", "教师", true, 150),
              new ColumnDefinition("room", "教室", true, 150),
              new ColumnDefinition("hours", "课时", true, 100),
              new ColumnDefinition("status", "状态", true, 110)));
  private static final Set<String> STUDENT_SORTS = Set.of("studentNo", "name", "status");
  private static final Set<String> STUDENT_FILTERS = Set.of("status", "schoolId");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final RoleTemplateManagement roleTemplates;
  private final AccountAuthorizations authorization;
  private final JsonMapper json = JsonMapper.builder().build();

  public ListViewPreferencesService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      RoleTemplateManagement roleTemplates,
      AccountAuthorizations authorization) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.roleTemplates = roleTemplates;
    this.authorization = authorization;
  }

  private void requireView(String viewKey) {
    if (!VIEW_COLUMNS.containsKey(viewKey)) throw new IllegalArgumentException("页面偏好不受支持");
  }

  private Preference defaults(String viewKey) {
    var columns = new ArrayList<Column>();
    var definitions = VIEW_COLUMNS.get(viewKey);
    for (int i = 0; i < definitions.size(); i++) {
      var column = definitions.get(i);
      columns.add(new Column(column.key(), column.defaultVisible(), i, column.defaultWidth()));
    }
    return new Preference(
        columns,
        new Sort("studentNo", "ASC"),
        STUDENTS.equals(viewKey) ? Map.of("status", "", "schoolId", "") : Map.of());
  }

  private Preference normalize(String viewKey, Preference value) {
    if (value == null || value.columns().size() > VIEW_COLUMNS.get(viewKey).size())
      throw new IllegalArgumentException("页面偏好不完整");
    var allowed = new LinkedHashMap<String, ColumnDefinition>();
    VIEW_COLUMNS.get(viewKey).forEach(column -> allowed.put(column.key(), column));
    var seen = new HashSet<String>();
    var columns = new ArrayList<Column>();
    for (var column : value.columns()) {
      if (column == null
          || !allowed.containsKey(column.key())
          || !seen.add(column.key())
          || column.width() < 60
          || column.width() > 1200
          || column.order() < 0) throw new IllegalArgumentException("列表列设置无效");
      columns.add(column);
    }
    columns.sort(Comparator.comparingInt(Column::order));
    if (columns.stream().noneMatch(Column::visible)) throw new IllegalArgumentException("至少显示一列");
    for (var definition : VIEW_COLUMNS.get(viewKey)) {
      if (seen.add(definition.key()))
        columns.add(
            new Column(
                definition.key(),
                definition.defaultVisible(),
                columns.size(),
                definition.defaultWidth()));
    }
    var normalizedColumns = new ArrayList<Column>();
    for (int i = 0; i < columns.size(); i++) {
      var column = columns.get(i);
      normalizedColumns.add(new Column(column.key(), column.visible(), i, column.width()));
    }
    if (value.sort() == null
        || !STUDENT_SORTS.contains(value.sort().field())
        || !Set.of("ASC", "DESC").contains(value.sort().direction()))
      throw new IllegalArgumentException("列表排序设置无效");
    var filters = new LinkedHashMap<String, String>();
    for (var entry : value.filters().entrySet()) {
      if (!STUDENTS.equals(viewKey)
          || !STUDENT_FILTERS.contains(entry.getKey())
          || entry.getValue() == null) throw new IllegalArgumentException("列表筛选设置无效");
      var filter = entry.getValue().strip();
      if (entry.getKey().equals("status") && !Set.of("", "ACTIVE", "INACTIVE").contains(filter))
        throw new IllegalArgumentException("学员状态筛选无效");
      if (entry.getKey().equals("schoolId") && !filter.isEmpty()) {
        try {
          UUID.fromString(filter);
        } catch (IllegalArgumentException invalid) {
          throw new IllegalArgumentException("学校筛选无效");
        }
      }
      filters.put(entry.getKey(), filter);
    }
    if (STUDENTS.equals(viewKey)) {
      filters.putIfAbsent("status", "");
      filters.putIfAbsent("schoolId", "");
    }
    return new Preference(
        normalizedColumns, new Sort(value.sort().field(), value.sort().direction()), filters);
  }

  private Preference decode(JSONB value, String viewKey) {
    if (value == null) return null;
    try {
      return normalize(viewKey, json.readValue(value.data(), Preference.class));
    } catch (RuntimeException invalid) {
      return null;
    }
  }

  private List<RoleOption> assignedRoles(UUID accountId, String viewKey) {
    return sql.fetch(
            "select distinct r.id,r.name,r.version,d.preference,d.version as preference_version"
                + " from identity.account_role ar"
                + " join identity.permission_role r on r.tenant_id=ar.tenant_id and r.id=ar.role_id"
                + " left join identity.list_view_role_default d on d.tenant_id=r.tenant_id"
                + " and d.role_id=r.id and d.view_key=?"
                + " where ar.account_id=? and r.active order by r.name,r.id",
            viewKey,
            accountId)
        .map(
            row ->
                new RoleOption(
                    row.get("id", UUID.class),
                    row.get("name", String.class),
                    row.get("version", Long.class),
                    Objects.requireNonNullElse(row.get("preference_version", Long.class), 0L),
                    decode(row.get("preference", JSONB.class), viewKey)));
  }

  private List<RoleOption> manageableRoleOptions(
      UUID tenantId, List<RoleTemplateManagement.RoleSummary> roles, String viewKey) {
    if (roles.isEmpty()) return List.of();
    var args = new ArrayList<Object>();
    args.add(tenantId);
    args.add(viewKey);
    args.addAll(roles.stream().map(RoleTemplateManagement.RoleSummary::id).toList());
    var marks = String.join(",", Collections.nCopies(roles.size(), "?"));
    var defaults =
        sql.fetch(
                "select role_id,preference,version from identity.list_view_role_default"
                    + " where tenant_id=? and view_key=? and role_id in ("
                    + marks
                    + ")",
                args.toArray())
            .intoMap(
                row -> row.get("role_id", UUID.class),
                row ->
                    new RoleOption(
                        row.get("role_id", UUID.class),
                        "",
                        0,
                        row.get("version", Long.class),
                        decode(row.get("preference", JSONB.class), viewKey)));
    return roles.stream()
        .map(
            role -> {
              var saved = defaults.get(role.id());
              return new RoleOption(
                  role.id(),
                  role.name(),
                  role.version(),
                  saved == null ? 0 : saved.preferenceVersion(),
                  saved == null ? null : saved.preference());
            })
        .toList();
  }

  private long version(String table, String scopeColumn, Object scopeId, String viewKey) {
    var row =
        sql.fetchOne(
            "select version from "
                + table
                + " where tenant_id=? and "
                + scopeColumn
                + "=? and view_key=?",
            actors.requireIdentityInTransaction().tenantId(),
            scopeId,
            viewKey);
    return row == null ? 0 : row.get("version", Long.class);
  }

  private View view(String viewKey, UUID selectedRoleId) {
    var actor = actors.requireIdentityInTransaction();
    var defaults = defaults(viewKey);
    var assigned = assignedRoles(actor.accountId(), viewKey);
    var personalRow =
        sql.fetchOne(
            "select selected_role_id,preference,personal_enabled,version from identity.list_view_user_preference where tenant_id=? and account_id=? and view_key=?",
            actor.tenantId(),
            actor.accountId(),
            viewKey);
    var storedRole = personalRow == null ? null : personalRow.get("selected_role_id", UUID.class);
    var candidateRoleId = selectedRoleId != null ? selectedRoleId : storedRole;
    var effectiveRole =
        candidateRoleId != null
                && assigned.stream().anyMatch(role -> role.id().equals(candidateRoleId))
            ? candidateRoleId
            : null;
    if (effectiveRole == null && assigned.size() == 1) effectiveRole = assigned.getFirst().id();
    var selectedRoleIdForLookup = effectiveRole;
    var personal =
        personalRow == null ? null : decode(personalRow.get("preference", JSONB.class), viewKey);
    boolean personalEnabled =
        personalRow != null
            && Boolean.TRUE.equals(personalRow.get("personal_enabled", Boolean.class));
    var personalVersion = personalRow == null ? 0 : personalRow.get("version", Long.class);
    var selectedRole =
        effectiveRole == null
            ? null
            : assigned.stream()
                .filter(role -> role.id().equals(selectedRoleIdForLookup))
                .findFirst()
                .orElse(null);
    var roleDefault = selectedRole == null ? null : selectedRole.preference();
    var roleVersion = selectedRole == null ? 0 : selectedRole.preferenceVersion();
    var effective =
        personalEnabled && personal != null
            ? personal
            : roleDefault != null ? roleDefault : defaults;
    var permissions = actors.permissions();
    boolean canManageRoles =
        permissions.canManageAuthorizations()
            && (!permissions.manageableSchoolIds().isEmpty() || permissions.tenantAdmin());
    var manageableRoles =
        canManageRoles
            ? manageableRoleOptions(actor.tenantId(), roleTemplates.listRoles("", false), viewKey)
            : List.<RoleOption>of();
    return new View(
        viewKey,
        defaults,
        effective,
        personal,
        personalEnabled && personal != null,
        personalVersion,
        effectiveRole,
        roleDefault,
        roleVersion,
        VIEW_COLUMNS.get(viewKey),
        assigned,
        manageableRoles,
        canManageRoles);
  }

  @Override
  public View get(String viewKey) {
    requireView(viewKey);
    var permissions = actors.permissions();
    return tx.execute(permissions.tenantId(), () -> view(viewKey, null));
  }

  private void checkVersion(
      String table, String scopeColumn, Object scopeId, String viewKey, long expected) {
    if (expected < 0 || version(table, scopeColumn, scopeId, viewKey) != expected)
      throw new AuthorizationConflict("LIST_VIEW_VERSION_CONFLICT");
  }

  private long upsert(
      String table,
      String scopeColumn,
      Object scopeId,
      String viewKey,
      UUID selectedRoleId,
      Preference preference,
      boolean personalEnabled,
      UUID actorId,
      long expectedVersion) {
    var tenant = actors.requireIdentityInTransaction().tenantId();
    var payload = preference == null ? null : JSONB.jsonb(json.writeValueAsString(preference));
    String columns =
        scopeColumn.equals("account_id")
            ? "tenant_id,account_id,view_key,selected_role_id,preference,personal_enabled,version,updated_by"
            : "tenant_id,role_id,view_key,preference,version,updated_by";
    String values =
        scopeColumn.equals("account_id") ? "?,?,?, ?,?::jsonb,?,1,?" : "?,?,?,?::jsonb,1,?";
    String update =
        scopeColumn.equals("account_id")
            ? "selected_role_id=excluded.selected_role_id,preference=excluded.preference,personal_enabled=excluded.personal_enabled,version=target.version+1,updated_by=excluded.updated_by,updated_at=current_timestamp"
            : "preference=excluded.preference,version=target.version+1,updated_by=excluded.updated_by,updated_at=current_timestamp";
    var args = new ArrayList<Object>();
    if (scopeColumn.equals("account_id")) {
      args.add(tenant);
      args.add(scopeId);
      args.add(viewKey);
      args.add(selectedRoleId);
      args.add(payload);
      args.add(personalEnabled);
      args.add(actorId);
    } else {
      args.add(tenant);
      args.add(scopeId);
      args.add(viewKey);
      args.add(payload);
      args.add(actorId);
    }
    args.add(expectedVersion);
    var result =
        sql.fetchOne(
            "insert into "
                + table
                + " as target("
                + columns
                + ") values ("
                + values
                + ")"
                + " on conflict(tenant_id,"
                + scopeColumn
                + ",view_key) do update set "
                + update
                + " where target.version=? returning version",
            args.toArray());
    if (result == null) throw new AuthorizationConflict("LIST_VIEW_VERSION_CONFLICT");
    return result.get("version", Long.class);
  }

  private View savePersonalInternal(String viewKey, SavePersonal input, boolean reset) {
    requireView(viewKey);
    if (input == null || input.expectedVersion() < 0)
      throw new IllegalArgumentException("缺少列表偏好版本");
    var permissions = actors.permissions();
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var actor = actors.requireIdentityInTransaction();
          var assigned = assignedRoles(actor.accountId(), viewKey);
          if (input.selectedRoleId() != null
              && assigned.stream().noneMatch(role -> role.id().equals(input.selectedRoleId())))
            throw new AuthorizationConflict("LIST_VIEW_ROLE_NOT_ASSIGNED");
          checkVersion(
              "identity.list_view_user_preference",
              "account_id",
              actor.accountId(),
              viewKey,
              input.expectedVersion());
          var existingPersonal =
              sql.fetchOne(
                  "select preference from identity.list_view_user_preference where tenant_id=? and account_id=? and view_key=?",
                  actor.tenantId(),
                  actor.accountId(),
                  viewKey);
          var personalPreference =
              reset
                  ? existingPersonal == null
                      ? null
                      : decode(existingPersonal.get("preference", JSONB.class), viewKey)
                  : normalize(viewKey, input.preference());
          upsert(
              "identity.list_view_user_preference",
              "account_id",
              actor.accountId(),
              viewKey,
              input.selectedRoleId(),
              personalPreference,
              !reset,
              actor.accountId(),
              input.expectedVersion());
          return view(viewKey, input.selectedRoleId());
        });
  }

  @Override
  public View savePersonal(String viewKey, SavePersonal input) {
    return savePersonalInternal(viewKey, input, false);
  }

  @Override
  public View resetPersonal(String viewKey, ResetPersonal input) {
    if (input == null) throw new IllegalArgumentException("缺少列表偏好版本");
    return savePersonalInternal(
        viewKey, new SavePersonal(input.expectedVersion(), input.selectedRoleId(), null), true);
  }

  @Override
  public View saveRoleDefault(String viewKey, UUID roleId, SaveRoleDefault input) {
    requireView(viewKey);
    if (roleId == null || input == null || input.expectedVersion() < 0)
      throw new IllegalArgumentException("缺少岗位默认偏好版本");
    return authorization.managed(
        actor -> {
          requireRoleBoundary(roleId, actor);
          var role =
              sql.fetchOne(
                  "select active from identity.permission_role where tenant_id=? and id=?",
                  actor.tenantId(),
                  roleId);
          if (role == null || !role.get("active", Boolean.class))
            throw new AccessDeniedException("角色不可管理");
          checkVersion(
              "identity.list_view_role_default",
              "role_id",
              roleId,
              viewKey,
              input.expectedVersion());
          upsert(
              "identity.list_view_role_default",
              "role_id",
              roleId,
              viewKey,
              null,
              normalize(viewKey, input.preference()),
              true,
              actor.accountId(),
              input.expectedVersion());
          return view(viewKey, null);
        });
  }

  private String slots(Set<UUID> ids) {
    return ids.isEmpty()
        ? "select null::uuid where false"
        : String.join(",", Collections.nCopies(ids.size(), "?"));
  }

  private void requireRoleBoundary(UUID roleId, CurrentPermissions actor) {
    var args = new ArrayList<Object>();
    args.add(roleId);
    if (!actor.tenantAdmin()) args.addAll(actor.manageableSchoolIds());
    var outside =
        actor.tenantAdmin()
            ? "false"
            : "exists(select 1 from identity.account_role affected where affected.role_id=? and (affected.school_id not in ("
                + slots(actor.manageableSchoolIds())
                + ") or exists(select 1 from identity.account_permission p where p.account_id=affected.account_id and p.school_id is not null and p.school_id not in ("
                + slots(actor.manageableSchoolIds())
                + "))))";
    if (actor.tenantAdmin()) args.clear();
    else args.addAll(actor.manageableSchoolIds());
    var forbidden =
        sql.fetchOne("select " + outside + " as forbidden", args.toArray())
            .get("forbidden", Boolean.class);
    if (forbidden) throw new AccessDeniedException("角色影响范围超出授权管理范围");
  }
}
