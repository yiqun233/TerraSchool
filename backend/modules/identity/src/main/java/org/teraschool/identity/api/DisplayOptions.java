package org.teraschool.identity.api;

import java.util.List;
import java.util.UUID;

/**
 * 管理员级界面显示与业务选项。
 *
 * <p>五个开关按学校保存（{@code identity.display_option}），可按角色覆盖（{@code identity.display_option_role}），
 * 角色级优先于学校级；一个账号命中多个角色时取最严格的一组（布尔取与、模块取交集）。读取端返回对账号实际生效的取值，
 * 业务代码必须在真正生效处调用本端口：学员编号生成、跨校区报名校验、家长手机号展示、工作台模块渲染与移动端入口。
 */
public interface DisplayOptions {
  String TO_AUDIT = "TO_AUDIT";
  String TO_COLLECT = "TO_COLLECT";
  String TO_ASSIGN = "TO_ASSIGN";
  String TO_FOLLOW_UP = "TO_FOLLOW_UP";
  String BATCH_ENTRIES = "BATCH_ENTRIES";

  /** 工作台可显隐的模块键，与 WorkbenchView.sections 的 kind 及批量入口组一一对应。 */
  List<String> MODULES = List.of(TO_AUDIT, TO_COLLECT, TO_ASSIGN, TO_FOLLOW_UP, BATCH_ENTRIES);

  /** 单所学校的一套选项；缺省为全开。 */
  record Choice(
      boolean studentNoAuto,
      boolean crossCampusEnrollment,
      boolean guardianPhoneVisible,
      List<String> workbenchModules,
      boolean mobileEntryEnabled) {
    public Choice {
      if (workbenchModules == null || workbenchModules.isEmpty()) workbenchModules = MODULES;
      else workbenchModules = List.copyOf(workbenchModules);
      for (var module : workbenchModules)
        if (!MODULES.contains(module)) throw new IllegalArgumentException("工作台模块无效");
    }

    public static Choice defaults() {
      return new Choice(true, true, true, MODULES, true);
    }

    public boolean shows(String module) {
      return workbenchModules.contains(module);
    }
  }

  /**
   * 对账号生效的取值。
   *
   * <p>{@code source} 说明取值来源：SCHOOL 学校级、ROLE 角色级覆盖、DEFAULT 未配置时全开。
   */
  record Effective(Choice choice, long version, String source) {}

  /** 某角色的覆盖配置；未配置的角色不出现在列表中。 */
  record RoleOverride(UUID roleId, String roleName, Choice choice, long version) {}

  record View(
      UUID schoolId,
      Choice school,
      Long schoolVersion,
      Choice effective,
      String effectiveSource,
      List<RoleOverride> overrides,
      List<AuthorizationManagement.RoleOption> roles) {
    public View {
      overrides = overrides == null ? List.of() : List.copyOf(overrides);
      roles = roles == null ? List.of() : List.copyOf(roles);
    }
  }

  record SaveSchool(UUID schoolId, UUID requestId, Long expectedVersion, Choice choice) {}

  record SaveRole(
      UUID schoolId, UUID roleId, UUID requestId, Long expectedVersion, Choice choice) {}

  /** 读取对账号在该校实际生效的选项；业务路径直接调用，不做设置权限校验。 */
  Effective effective(UUID tenantId, UUID accountId, UUID schoolId);

  View view(UUID schoolId);

  View saveSchool(SaveSchool input);

  View saveRole(SaveRole input);

  /** 删除角色覆盖，回到学校级设置。 */
  View deleteRole(UUID schoolId, UUID roleId);
}
