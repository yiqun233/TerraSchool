package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.web.bind.annotation.*;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ExportColumns;
import org.teraschool.platform.api.TenantTransactions;

/** 导出列配置：按「导出类型 × 角色」维护可用列，重置即删除该角色在该类型上的限制。 */
@RestController
@RequestMapping(value = "/api/exports/column-rules", produces = "application/json")
class ExportColumnRulesHttp {
  private final ExportColumns columns;
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;

  ExportColumnRulesHttp(
      ExportColumns columns, CurrentActor actors, TenantTransactions tx, DSLContext sql) {
    this.columns = columns;
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
  }

  record TypeCatalog(String type, String label, List<ExportColumnCatalog.Column> columns) {}

  @GetMapping
  ExportColumns.View view(@RequestParam UUID schoolId) {
    return columns.view(schoolId);
  }

  /** 可配置学校清单：只返回账号持有导出列配置动作的学校。 */
  @GetMapping("/schools")
  List<SettingsHttp.SchoolOption> schools() {
    var actor = actors.requireAction("EXPORT_COLUMN_MAINTAIN");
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
                        new SettingsHttp.SchoolOption(
                            row.get("id", UUID.class), row.get("name", String.class))));
  }

  /** 类型与可选列目录：不涉及学校配置，按动作资格控制。 */
  @GetMapping("/catalog")
  List<TypeCatalog> catalog() {
    return ExportColumnCatalog.types().stream()
        .map(
            option ->
                new TypeCatalog(
                    option.type(), option.label(), ExportColumnCatalog.columns(option.type())))
        .toList();
  }

  @PutMapping(consumes = "application/json")
  ExportColumns.View save(@RequestBody ExportColumns.SaveRule input) {
    return columns.save(input);
  }

  @DeleteMapping("/{exportType}/roles/{roleId}")
  ExportColumns.View reset(
      @RequestParam UUID schoolId, @PathVariable String exportType, @PathVariable UUID roleId) {
    return columns.delete(schoolId, exportType, roleId);
  }
}
