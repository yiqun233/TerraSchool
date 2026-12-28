package org.teraschool.identity.api;

import java.util.List;
import java.util.UUID;

/** 账号授权集合的唯一公开入口；版本表示整套直接规则及角色分配。 */
public interface AuthorizationManagement {
  record Option(UUID id, String name) {}

  record AuthorizationCampusOption(UUID id, UUID schoolId, String name) {}

  record AuthorizationDepartmentOption(UUID id, UUID schoolId, UUID parentId, String name) {}

  record RoleOption(UUID id, String name, long version) {}

  enum RoleAssignmentOperation {
    ADD,
    REMOVE
  }

  record RoleAssignmentPreviewRequest(
      UUID roleId,
      UUID schoolId,
      RoleAssignmentOperation operation,
      Long expectedRoleVersion,
      List<UUID> accountIds) {
    public RoleAssignmentPreviewRequest {
      accountIds = accountIds == null ? List.of() : List.copyOf(accountIds);
    }
  }

  record RoleAssignmentTarget(
      UUID accountId,
      String login,
      boolean assigned,
      boolean willChange,
      long authorizationVersion) {}

  record RoleAssignmentImpact(
      UUID roleId,
      String roleName,
      long roleVersion,
      UUID schoolId,
      RoleAssignmentOperation operation,
      String impactToken,
      int changedCount,
      int unchangedCount,
      List<RoleAssignmentTarget> targets) {
    public RoleAssignmentImpact {
      targets = List.copyOf(targets);
    }
  }

  record RoleAssignmentBatchRequest(
      UUID requestId,
      UUID roleId,
      UUID schoolId,
      RoleAssignmentOperation operation,
      Long expectedRoleVersion,
      List<UUID> accountIds,
      String impactToken) {
    public RoleAssignmentBatchRequest {
      accountIds = accountIds == null ? List.of() : List.copyOf(accountIds);
    }
  }

  record RoleAssignmentChange(
      UUID accountId, String login, boolean changed, long authorizationVersion) {}

  record RoleAssignmentBatchResult(
      UUID roleId,
      UUID schoolId,
      RoleAssignmentOperation operation,
      int changedCount,
      int unchangedCount,
      List<RoleAssignmentChange> accounts) {
    public RoleAssignmentBatchResult {
      accounts = List.copyOf(accounts);
    }
  }

  record Rule(
      String action,
      UUID schoolId,
      String effect,
      java.time.OffsetDateTime expiresAt,
      String reason) {
    public Rule(String action, UUID schoolId, String effect) {
      this(action, schoolId, effect, null, null);
    }
  }

  record Assignment(UUID roleId, UUID schoolId, Long expectedRoleVersion) {}

  /** 授权来源：直接规则或某个角色在指定学校展开的动作。 */
  record AuthorizationSource(
      String type,
      String name,
      UUID roleId,
      String effect,
      boolean functionalOnly,
      List<Option> schools) {
    public AuthorizationSource {
      schools = List.copyOf(schools);
    }
  }

  /** 某动作按待保存规则合并后的权威结果及其来源。 */
  record ActionPreview(
      String action,
      String group,
      String label,
      String description,
      PermissionCatalog.Scope scope,
      boolean granted,
      boolean tenantAdminOverride,
      boolean functionalOnly,
      List<Option> schools,
      List<AuthorizationSource> sources) {
    public ActionPreview {
      schools = List.copyOf(schools);
      sources = List.copyOf(sources);
    }
  }

  record AuthorizationImpactPreview(
      long expectedVersion,
      boolean accountActive,
      boolean tenantAdmin,
      List<ActionPreview> actions) {
    public AuthorizationImpactPreview {
      actions = List.copyOf(actions);
    }
  }

  record StudentFieldRule(UUID schoolId, String fieldKey, String effect) {}

  record Replacement(
      Long expectedVersion,
      List<Rule> rules,
      List<Assignment> assignments,
      List<StudentFieldRule> studentFields) {
    public Replacement(Long expectedVersion, List<Rule> rules, List<Assignment> assignments) {
      this(expectedVersion, rules, assignments, null);
    }
  }

  record AccountAuthorization(
      UUID accountId,
      String login,
      boolean active,
      long version,
      List<Rule> rules,
      List<Assignment> assignments,
      CurrentPermissions effective,
      List<Option> schoolLabels,
      List<RoleOption> roleLabels,
      List<StudentFieldRule> studentFields) {}

  List<Option> accounts(String search);

  /** 仅返回当前操作者可管理范围内已选团队账号的显示名称。 */
  List<Option> accountsByIds(List<UUID> accountIds);

  List<Option> schools(String search);

  /** 仅返回当前操作者可管理范围内已选团队学校的显示名称。 */
  List<Option> schoolsByIds(List<UUID> schoolIds);

  /** 仅返回当前操作者可管理范围内指定学校的校区选项，含停用校区以保留历史范围。 */
  List<AuthorizationCampusOption> campuses(List<UUID> schoolIds);

  /** 仅返回当前操作者可管理学校内的部门，含停用项以保留已存范围。 */
  List<AuthorizationDepartmentOption> departments(List<UUID> schoolIds);

  List<RoleOption> roles(String search);

  AccountAuthorization get(UUID accountId);

  AuthorizationImpactPreview preview(UUID accountId, Replacement replacement);

  AccountAuthorization replace(UUID accountId, Replacement replacement);

  RoleAssignmentImpact previewRoleAssignments(RoleAssignmentPreviewRequest input);

  RoleAssignmentBatchResult batchRoleAssignments(RoleAssignmentBatchRequest input);
}
