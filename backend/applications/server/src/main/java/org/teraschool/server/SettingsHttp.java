package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.*;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.DisplayOptions;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 管理员级界面显示与业务选项：学校级保存、角色级覆盖，另有业务页面读取生效值的只读入口。
 *
 * <p>生效值读取不要求设置权限，但仍限制在账号已有数据范围的学校内；学校清单只返回账号可设置的学校。
 */
@RestController
@RequestMapping(value = "/api/settings", produces = "application/json")
class SettingsHttp {
  private final DisplayOptions options;
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;

  SettingsHttp(DisplayOptions options, CurrentActor actors, TenantTransactions tx, DSLContext sql) {
    this.options = options;
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
  }

  record SchoolOption(UUID id, String name) {}

  @GetMapping("/display-options")
  DisplayOptions.View view(@RequestParam UUID schoolId) {
    return options.view(schoolId);
  }

  @GetMapping("/display-options/schools")
  List<SchoolOption> schools() {
    var actor = actors.requireAction("SETTING_READ");
    var ids = actor.schools();
    if (ids.isEmpty()) return List.of();
    return tx.execute(
        actor.tenantId(),
        () ->
            sql.fetch(
                    "select id,name from organization.unit where kind='SCHOOL'"
                        + " and id = any(cast(? as uuid[])) order by name,id",
                    ids.toArray(UUID[]::new))
                .map(
                    row ->
                        new SchoolOption(
                            row.get("id", UUID.class), row.get("name", String.class))));
  }

  @GetMapping("/effective")
  DisplayOptions.Effective effective(@RequestParam UUID schoolId) {
    if (!canReadSchool(schoolId)) throw new AccessDeniedException("无该学校的界面设置读取权限");
    var permissions = actors.permissions();
    return options.effective(permissions.tenantId(), permissions.accountId(), schoolId);
  }

  @PutMapping(value = "/display-options", consumes = "application/json")
  DisplayOptions.View saveSchool(@RequestBody DisplayOptions.SaveSchool input) {
    return options.saveSchool(input);
  }

  @PutMapping(value = "/display-options/roles/{roleId}", consumes = "application/json")
  DisplayOptions.View saveRole(
      @PathVariable UUID roleId, @RequestBody DisplayOptions.SaveRole input) {
    if (input.roleId() != null && !roleId.equals(input.roleId()))
      throw new IllegalArgumentException("角色与请求路径不一致");
    return options.saveRole(
        new DisplayOptions.SaveRole(
            input.schoolId(), roleId, input.requestId(), input.expectedVersion(), input.choice()));
  }

  @DeleteMapping("/display-options/roles/{roleId}")
  DisplayOptions.View deleteRole(@RequestParam UUID schoolId, @PathVariable UUID roleId) {
    return options.deleteRole(schoolId, roleId);
  }

  /** 生效值供学员建档、报名、工作台等页面读取，允许任一业务动作覆盖该学校的岗位读取。 */
  private boolean canReadSchool(UUID schoolId) {
    if (schoolId == null) return false;
    var permissions = actors.permissions();
    if (permissions.tenantAdmin()
        || permissions.readableSchoolIds().contains(schoolId)
        || permissions.maintainableSchoolIds().contains(schoolId)
        || permissions.manageableSchoolIds().contains(schoolId)) return true;
    return actors.actionGrants().stream().anyMatch(grant -> grant.schoolIds().contains(schoolId));
  }
}
