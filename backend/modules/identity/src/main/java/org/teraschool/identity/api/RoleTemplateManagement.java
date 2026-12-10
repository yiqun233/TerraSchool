package org.teraschool.identity.api;

import java.util.List;
import java.util.UUID;

/** 模板定义维护和账号分配共享授权保护；模板code创建后固定。 */
public interface RoleTemplateManagement {
  record RoleAction(String action, String effect) {}

  record RoleSummary(UUID id, String code, String name, boolean active, long version) {}

  /** 某角色在一所学校、某类资源上明确关联的只读/可维护团队成员；成员可留空，表示仅本人。 */
  record TeamScope(
      String resourceKind,
      UUID schoolId,
      List<UUID> readAccountIds,
      List<UUID> maintainAccountIds) {
    public TeamScope {
      readAccountIds = readAccountIds == null ? List.of() : List.copyOf(readAccountIds);
      maintainAccountIds = maintainAccountIds == null ? List.of() : List.copyOf(maintainAccountIds);
    }
  }

  /** 学员档案可按学校内校区限制；ALL_CURRENT 为保存时快照，ALL_CURRENT_AND_FUTURE 为动态范围。 */
  record CampusScope(
      String resourceKind,
      UUID schoolId,
      String readMode,
      List<UUID> readCampusIds,
      String maintainMode,
      List<UUID> maintainCampusIds) {
    public CampusScope {
      readCampusIds = readCampusIds == null ? List.of() : List.copyOf(readCampusIds);
      maintainCampusIds = maintainCampusIds == null ? List.of() : List.copyOf(maintainCampusIds);
    }
  }

  /** 员工、学员负责人及客户负责人的部门范围；指定范围可选择下级，当前/未来模式由服务端解析。 */
  record DepartmentScope(
      String resourceKind,
      UUID schoolId,
      String readMode,
      List<UUID> readDepartmentIds,
      boolean readIncludeSubdepartments,
      String maintainMode,
      List<UUID> maintainDepartmentIds,
      boolean maintainIncludeSubdepartments) {
    public DepartmentScope {
      readDepartmentIds = readDepartmentIds == null ? List.of() : List.copyOf(readDepartmentIds);
      maintainDepartmentIds =
          maintainDepartmentIds == null ? List.of() : List.copyOf(maintainDepartmentIds);
    }
  }

  /** 客户来源分类范围；所选范围默认不包括未归类客户。 */
  record CustomerSourceScope(
      UUID schoolId,
      String readMode,
      List<UUID> readCategoryIds,
      boolean readIncludeUncategorized,
      String maintainMode,
      List<UUID> maintainCategoryIds,
      boolean maintainIncludeUncategorized) {
    public CustomerSourceScope {
      readCategoryIds = readCategoryIds == null ? List.of() : List.copyOf(readCategoryIds);
      maintainCategoryIds =
          maintainCategoryIds == null ? List.of() : List.copyOf(maintainCategoryIds);
    }
  }

  /** 收款金额类型范围使用稳定的 AMOUNT_TYPE 代码；未配置时保持既有学校访问口径。 */
  record AmountTypeScope(
      UUID schoolId,
      String readMode,
      List<String> readItemCodes,
      String maintainMode,
      List<String> maintainItemCodes) {
    public AmountTypeScope {
      readItemCodes = readItemCodes == null ? List.of() : List.copyOf(readItemCodes);
      maintainItemCodes = maintainItemCodes == null ? List.of() : List.copyOf(maintainItemCodes);
    }
  }

  /** 学校内招生渠道实体范围；未配置的角色沿用原学校级渠道访问口径。 */
  record ChannelEntityScope(
      UUID schoolId,
      String readMode,
      List<UUID> readChannelIds,
      String maintainMode,
      List<UUID> maintainChannelIds) {
    public ChannelEntityScope {
      readChannelIds = readChannelIds == null ? List.of() : List.copyOf(readChannelIds);
      maintainChannelIds = maintainChannelIds == null ? List.of() : List.copyOf(maintainChannelIds);
    }
  }

  record RoleTemplate(
      UUID id,
      String code,
      String name,
      boolean active,
      long version,
      List<RoleAction> actions,
      int assignedAccounts,
      List<TeamScope> teamScopes,
      List<CampusScope> campusScopes,
      List<DepartmentScope> departmentScopes,
      List<CustomerSourceScope> customerSourceScopes,
      List<AmountTypeScope> amountTypeScopes,
      List<ChannelEntityScope> channelEntityScopes) {
    public RoleTemplate {
      actions = actions == null ? List.of() : List.copyOf(actions);
      teamScopes = teamScopes == null ? List.of() : List.copyOf(teamScopes);
      campusScopes = campusScopes == null ? List.of() : List.copyOf(campusScopes);
      departmentScopes = departmentScopes == null ? List.of() : List.copyOf(departmentScopes);
      customerSourceScopes =
          customerSourceScopes == null ? List.of() : List.copyOf(customerSourceScopes);
      amountTypeScopes = amountTypeScopes == null ? List.of() : List.copyOf(amountTypeScopes);
      channelEntityScopes =
          channelEntityScopes == null ? List.of() : List.copyOf(channelEntityScopes);
    }

    public RoleTemplate(
        UUID id,
        String code,
        String name,
        boolean active,
        long version,
        List<RoleAction> actions,
        int assignedAccounts,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes,
        List<CustomerSourceScope> customerSourceScopes,
        List<AmountTypeScope> amountTypeScopes) {
      this(
          id,
          code,
          name,
          active,
          version,
          actions,
          assignedAccounts,
          teamScopes,
          campusScopes,
          departmentScopes,
          customerSourceScopes,
          amountTypeScopes,
          List.of());
    }

    public RoleTemplate(
        UUID id,
        String code,
        String name,
        boolean active,
        long version,
        List<RoleAction> actions,
        int assignedAccounts,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes,
        List<CustomerSourceScope> customerSourceScopes) {
      this(
          id,
          code,
          name,
          active,
          version,
          actions,
          assignedAccounts,
          teamScopes,
          campusScopes,
          departmentScopes,
          customerSourceScopes,
          List.of());
    }

    public RoleTemplate(
        UUID id,
        String code,
        String name,
        boolean active,
        long version,
        List<RoleAction> actions,
        int assignedAccounts,
        List<TeamScope> teamScopes) {
      this(
          id,
          code,
          name,
          active,
          version,
          actions,
          assignedAccounts,
          teamScopes,
          List.of(),
          List.of(),
          List.of());
    }

    public RoleTemplate(
        UUID id,
        String code,
        String name,
        boolean active,
        long version,
        List<RoleAction> actions,
        int assignedAccounts,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes) {
      this(
          id,
          code,
          name,
          active,
          version,
          actions,
          assignedAccounts,
          teamScopes,
          campusScopes,
          List.of(),
          List.of());
    }

    public RoleTemplate(
        UUID id,
        String code,
        String name,
        boolean active,
        long version,
        List<RoleAction> actions,
        int assignedAccounts) {
      this(
          id,
          code,
          name,
          active,
          version,
          actions,
          assignedAccounts,
          List.of(),
          List.of(),
          List.of(),
          List.of());
    }

    public RoleTemplate(
        UUID id,
        String code,
        String name,
        boolean active,
        long version,
        List<RoleAction> actions,
        int assignedAccounts,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes) {
      this(
          id,
          code,
          name,
          active,
          version,
          actions,
          assignedAccounts,
          teamScopes,
          campusScopes,
          departmentScopes,
          List.of());
    }
  }

  record CreateRole(
      UUID requestId,
      String code,
      String name,
      List<RoleAction> actions,
      List<TeamScope> teamScopes,
      List<CampusScope> campusScopes,
      List<DepartmentScope> departmentScopes,
      List<CustomerSourceScope> customerSourceScopes,
      List<AmountTypeScope> amountTypeScopes,
      List<ChannelEntityScope> channelEntityScopes) {
    public CreateRole {
      teamScopes = teamScopes == null ? List.of() : List.copyOf(teamScopes);
      campusScopes = campusScopes == null ? List.of() : List.copyOf(campusScopes);
      departmentScopes = departmentScopes == null ? List.of() : List.copyOf(departmentScopes);
      customerSourceScopes =
          customerSourceScopes == null ? List.of() : List.copyOf(customerSourceScopes);
      amountTypeScopes = amountTypeScopes == null ? List.of() : List.copyOf(amountTypeScopes);
      channelEntityScopes =
          channelEntityScopes == null ? List.of() : List.copyOf(channelEntityScopes);
    }

    public CreateRole(
        UUID requestId,
        String code,
        String name,
        List<RoleAction> actions,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes,
        List<CustomerSourceScope> customerSourceScopes,
        List<AmountTypeScope> amountTypeScopes) {
      this(
          requestId,
          code,
          name,
          actions,
          teamScopes,
          campusScopes,
          departmentScopes,
          customerSourceScopes,
          amountTypeScopes,
          List.of());
    }

    public CreateRole(
        UUID requestId,
        String code,
        String name,
        List<RoleAction> actions,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes,
        List<CustomerSourceScope> customerSourceScopes) {
      this(
          requestId,
          code,
          name,
          actions,
          teamScopes,
          campusScopes,
          departmentScopes,
          customerSourceScopes,
          List.of());
    }

    public CreateRole(
        UUID requestId,
        String code,
        String name,
        List<RoleAction> actions,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes) {
      this(requestId, code, name, actions, teamScopes, campusScopes, List.of(), List.of());
    }

    public CreateRole(
        UUID requestId,
        String code,
        String name,
        List<RoleAction> actions,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes) {
      this(requestId, code, name, actions, teamScopes, campusScopes, departmentScopes, List.of());
    }

    public CreateRole(
        UUID requestId,
        String code,
        String name,
        List<RoleAction> actions,
        List<TeamScope> teamScopes) {
      this(requestId, code, name, actions, teamScopes, List.of(), List.of(), List.of());
    }

    public CreateRole(UUID requestId, String code, String name, List<RoleAction> actions) {
      this(requestId, code, name, actions, List.of(), List.of(), List.of(), List.of());
    }
  }

  /** 预设模板预览：动作集合只读，供“从模板生成”页面展示。 */
  record StartingTemplate(
      String code, String name, String purpose, int actionCount, List<String> actions) {
    public StartingTemplate {
      actions = List.copyOf(actions);
    }
  }

  /** 从预设模板生成角色；name/code 为空时使用模板默认值。 */
  record GenerateFromTemplate(UUID requestId, String templateCode, String name, String code) {}

  record RoleChange(
      Long expectedVersion,
      String name,
      Boolean active,
      List<RoleAction> actions,
      String impactToken,
      List<TeamScope> teamScopes,
      List<CampusScope> campusScopes,
      List<DepartmentScope> departmentScopes,
      List<CustomerSourceScope> customerSourceScopes,
      List<AmountTypeScope> amountTypeScopes,
      List<ChannelEntityScope> channelEntityScopes) {
    public RoleChange {
      teamScopes = teamScopes == null ? null : List.copyOf(teamScopes);
      campusScopes = campusScopes == null ? null : List.copyOf(campusScopes);
      departmentScopes = departmentScopes == null ? null : List.copyOf(departmentScopes);
      customerSourceScopes =
          customerSourceScopes == null ? null : List.copyOf(customerSourceScopes);
      amountTypeScopes = amountTypeScopes == null ? null : List.copyOf(amountTypeScopes);
      channelEntityScopes = channelEntityScopes == null ? null : List.copyOf(channelEntityScopes);
    }

    public RoleChange(
        Long expectedVersion,
        String name,
        Boolean active,
        List<RoleAction> actions,
        String impactToken,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes,
        List<CustomerSourceScope> customerSourceScopes,
        List<AmountTypeScope> amountTypeScopes) {
      this(
          expectedVersion,
          name,
          active,
          actions,
          impactToken,
          teamScopes,
          campusScopes,
          departmentScopes,
          customerSourceScopes,
          amountTypeScopes,
          null);
    }

    public RoleChange(
        Long expectedVersion,
        String name,
        Boolean active,
        List<RoleAction> actions,
        String impactToken,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes,
        List<CustomerSourceScope> customerSourceScopes) {
      this(
          expectedVersion,
          name,
          active,
          actions,
          impactToken,
          teamScopes,
          campusScopes,
          departmentScopes,
          customerSourceScopes,
          null);
    }

    public RoleChange(
        Long expectedVersion,
        String name,
        Boolean active,
        List<RoleAction> actions,
        String impactToken,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes) {
      this(
          expectedVersion,
          name,
          active,
          actions,
          impactToken,
          teamScopes,
          campusScopes,
          null,
          null);
    }

    public RoleChange(
        Long expectedVersion,
        String name,
        Boolean active,
        List<RoleAction> actions,
        String impactToken,
        List<TeamScope> teamScopes,
        List<CampusScope> campusScopes,
        List<DepartmentScope> departmentScopes) {
      this(
          expectedVersion,
          name,
          active,
          actions,
          impactToken,
          teamScopes,
          campusScopes,
          departmentScopes,
          null);
    }

    public RoleChange(Long expectedVersion, String name, Boolean active, List<RoleAction> actions) {
      this(expectedVersion, name, active, actions, null, null, null, null, null);
    }

    public RoleChange(
        Long expectedVersion,
        String name,
        Boolean active,
        List<RoleAction> actions,
        String impactToken) {
      this(expectedVersion, name, active, actions, impactToken, null, null, null, null);
    }

    public RoleChange(
        Long expectedVersion,
        String name,
        Boolean active,
        List<RoleAction> actions,
        String impactToken,
        List<TeamScope> teamScopes) {
      this(expectedVersion, name, active, actions, impactToken, teamScopes, null, null, null);
    }
  }

  record RoleImpactPreview(
      String impactToken,
      long version,
      boolean activeBefore,
      boolean activeAfter,
      int affectedAccounts,
      List<RoleAction> actionsAdded,
      List<RoleAction> actionsRemoved,
      List<TeamScope> teamScopesBefore,
      List<TeamScope> teamScopesAfter,
      List<CampusScope> campusScopesBefore,
      List<CampusScope> campusScopesAfter,
      List<DepartmentScope> departmentScopesBefore,
      List<DepartmentScope> departmentScopesAfter,
      List<CustomerSourceScope> customerSourceScopesBefore,
      List<CustomerSourceScope> customerSourceScopesAfter,
      List<AmountTypeScope> amountTypeScopesBefore,
      List<AmountTypeScope> amountTypeScopesAfter,
      List<ChannelEntityScope> channelEntityScopesBefore,
      List<ChannelEntityScope> channelEntityScopesAfter) {
    public RoleImpactPreview {
      actionsAdded = List.copyOf(actionsAdded);
      actionsRemoved = List.copyOf(actionsRemoved);
      teamScopesBefore = List.copyOf(teamScopesBefore);
      teamScopesAfter = List.copyOf(teamScopesAfter);
      campusScopesBefore = List.copyOf(campusScopesBefore);
      campusScopesAfter = List.copyOf(campusScopesAfter);
      departmentScopesBefore = List.copyOf(departmentScopesBefore);
      departmentScopesAfter = List.copyOf(departmentScopesAfter);
      customerSourceScopesBefore = List.copyOf(customerSourceScopesBefore);
      customerSourceScopesAfter = List.copyOf(customerSourceScopesAfter);
      amountTypeScopesBefore = List.copyOf(amountTypeScopesBefore);
      amountTypeScopesAfter = List.copyOf(amountTypeScopesAfter);
      channelEntityScopesBefore = List.copyOf(channelEntityScopesBefore);
      channelEntityScopesAfter = List.copyOf(channelEntityScopesAfter);
    }

    public RoleImpactPreview(
        String impactToken,
        long version,
        boolean activeBefore,
        boolean activeAfter,
        int affectedAccounts,
        List<RoleAction> actionsAdded,
        List<RoleAction> actionsRemoved,
        List<TeamScope> teamScopesBefore,
        List<TeamScope> teamScopesAfter,
        List<CampusScope> campusScopesBefore,
        List<CampusScope> campusScopesAfter,
        List<DepartmentScope> departmentScopesBefore,
        List<DepartmentScope> departmentScopesAfter,
        List<CustomerSourceScope> customerSourceScopesBefore,
        List<CustomerSourceScope> customerSourceScopesAfter,
        List<AmountTypeScope> amountTypeScopesBefore,
        List<AmountTypeScope> amountTypeScopesAfter) {
      this(
          impactToken,
          version,
          activeBefore,
          activeAfter,
          affectedAccounts,
          actionsAdded,
          actionsRemoved,
          teamScopesBefore,
          teamScopesAfter,
          campusScopesBefore,
          campusScopesAfter,
          departmentScopesBefore,
          departmentScopesAfter,
          customerSourceScopesBefore,
          customerSourceScopesAfter,
          amountTypeScopesBefore,
          amountTypeScopesAfter,
          List.of(),
          List.of());
    }

    public RoleImpactPreview(
        String impactToken,
        long version,
        boolean activeBefore,
        boolean activeAfter,
        int affectedAccounts,
        List<RoleAction> actionsAdded,
        List<RoleAction> actionsRemoved,
        List<TeamScope> teamScopesBefore,
        List<TeamScope> teamScopesAfter,
        List<CampusScope> campusScopesBefore,
        List<CampusScope> campusScopesAfter,
        List<DepartmentScope> departmentScopesBefore,
        List<DepartmentScope> departmentScopesAfter,
        List<CustomerSourceScope> customerSourceScopesBefore,
        List<CustomerSourceScope> customerSourceScopesAfter) {
      this(
          impactToken,
          version,
          activeBefore,
          activeAfter,
          affectedAccounts,
          actionsAdded,
          actionsRemoved,
          teamScopesBefore,
          teamScopesAfter,
          campusScopesBefore,
          campusScopesAfter,
          departmentScopesBefore,
          departmentScopesAfter,
          customerSourceScopesBefore,
          customerSourceScopesAfter,
          List.of(),
          List.of());
    }

    public RoleImpactPreview(
        String impactToken,
        long version,
        boolean activeBefore,
        boolean activeAfter,
        int affectedAccounts,
        List<RoleAction> actionsAdded,
        List<RoleAction> actionsRemoved,
        List<TeamScope> teamScopesBefore,
        List<TeamScope> teamScopesAfter,
        List<CampusScope> campusScopesBefore,
        List<CampusScope> campusScopesAfter) {
      this(
          impactToken,
          version,
          activeBefore,
          activeAfter,
          affectedAccounts,
          actionsAdded,
          actionsRemoved,
          teamScopesBefore,
          teamScopesAfter,
          campusScopesBefore,
          campusScopesAfter,
          List.of(),
          List.of(),
          List.of(),
          List.of());
    }

    public RoleImpactPreview(
        String impactToken,
        long version,
        boolean activeBefore,
        boolean activeAfter,
        int affectedAccounts,
        List<RoleAction> actionsAdded,
        List<RoleAction> actionsRemoved,
        List<TeamScope> teamScopesBefore,
        List<TeamScope> teamScopesAfter) {
      this(
          impactToken,
          version,
          activeBefore,
          activeAfter,
          affectedAccounts,
          actionsAdded,
          actionsRemoved,
          teamScopesBefore,
          teamScopesAfter,
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          List.of());
    }
  }

  List<RoleSummary> listRoles(String search, boolean includeInactive);

  RoleTemplate getRole(UUID id);

  RoleTemplate createRole(CreateRole input);

  List<StartingTemplate> startingTemplates();

  RoleTemplate generateFromTemplate(GenerateFromTemplate input);

  RoleImpactPreview previewRoleChange(UUID id, RoleChange input);

  RoleTemplate replaceRole(UUID id, RoleChange input);
}
