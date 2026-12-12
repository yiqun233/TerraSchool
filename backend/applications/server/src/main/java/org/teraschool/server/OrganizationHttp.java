package org.teraschool.server;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.teraschool.identity.api.*;
import org.teraschool.organization.api.*;

@RestController
@RequestMapping(produces = "application/json")
class OrganizationHttp {
  private final OrganizationQueries queries;
  private final CurrentActor actors;
  private final OrganizationCommands commands;
  private final DataDictionaries dictionaries;
  private final BusinessNumbering businessNumbering;
  private final SchoolAccess schoolAccess;
  private final org.teraschool.platform.api.TenantTransactions tx;
  private final CampusGroups campusGroupCommands;
  private final DepartmentManagement departmentCommands;

  OrganizationHttp(
      OrganizationQueries queries,
      CurrentActor actors,
      OrganizationCommands commands,
      DataDictionaries dictionaries,
      BusinessNumbering businessNumbering,
      SchoolAccess schoolAccess,
      org.teraschool.platform.api.TenantTransactions tx,
      CampusGroups campusGroupCommands,
      DepartmentManagement departmentCommands) {
    this.queries = queries;
    this.actors = actors;
    this.commands = commands;
    this.dictionaries = dictionaries;
    this.businessNumbering = businessNumbering;
    this.schoolAccess = schoolAccess;
    this.tx = tx;
    this.campusGroupCommands = campusGroupCommands;
    this.departmentCommands = departmentCommands;
  }

  public record CsrfView(String token, String headerName, String parameterName) {}

  @GetMapping("/api/session/csrf")
  CsrfView csrf(@io.swagger.v3.oas.annotations.Parameter(hidden = true) CsrfToken token) {
    return new CsrfView(token.getToken(), token.getHeaderName(), token.getParameterName());
  }

  @GetMapping("/api/session/me")
  Actor me() {
    return actors.requireOrganizationReader();
  }

  @GetMapping("/api/session/context")
  SessionContext context() {
    var base = actors.sessionContext();
    var employeeName = queries.employeeDisplayName(base.accountId());
    return new SessionContext(
        base.accountId(),
        base.tenantId(),
        base.tenantName(),
        base.login(),
        employeeName == null ? base.displayName() : employeeName,
        base.accountKind(),
        base.tenantAdmin(),
        base.passwordChangeRequired());
  }

  @GetMapping("/api/session/permissions")
  CurrentPermissions permissions() {
    return actors.permissions();
  }

  public record OrganizationCapabilities(
      java.util.Set<java.util.UUID> editableSchoolIds, boolean canManageTenantDefaults) {}

  public record RuleVersionInput(Long expectedVersion) {}

  @GetMapping("/api/organization/capabilities")
  OrganizationCapabilities capabilities() {
    var actor = actors.requireOrganizationMaintainer();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireOrganizationMaintainerInTransaction();
          return new OrganizationCapabilities(
              verified.schools(), verified.schools().containsAll(schoolAccess.allSchoolIds()));
        });
  }

  @GetMapping("/api/organization/school-options")
  java.util.List<OrganizationUnit> schoolOptions(@RequestParam(defaultValue = "") String search) {
    return queries.schoolOptions(search);
  }

  @PostMapping(value = "/api/organization/units", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  OrganizationUnit create(@RequestBody CreateOrganizationUnit command) {
    return commands.createChild(command);
  }

  @PostMapping(value = "/api/organization/units/{id}/rename", consumes = "application/json")
  OrganizationUnit rename(
      @PathVariable java.util.UUID id, @RequestBody RenameOrganizationUnit command) {
    return commands.rename(id, command);
  }

  @GetMapping("/api/organization/units")
  OrganizationPage list(
      @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
    return queries.list(page, size);
  }

  /** 组织总览：学校连同直属校区、部门与资源计数，供左树与学校页一次取全。 */
  @GetMapping("/api/organization/overview")
  OrganizationQueries.OrganizationOverview overview() {
    return queries.overview();
  }

  /**
   * 组织目录检索：按名称、学校、类型和启停状态筛选，总数与条目都在服务端授权范围内计算。
   *
   * <p>不传筛选条件时返回全部可读节点的第一页；学校 id 不在可读范围返回 403，不泄露存在性。
   */
  @GetMapping("/api/organization/directory/search")
  OrganizationQueries.OrganizationDirectory directory(
      @RequestParam(defaultValue = "") String search,
      @RequestParam(required = false) java.util.UUID schoolId,
      @RequestParam(required = false) String kind,
      @RequestParam(required = false) Boolean active,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return queries.directory(search, schoolId, kind, active, page, size);
  }

  /** 某校区到同校其他校区的通勤分钟数；未配置返回 0。 */
  @GetMapping("/api/organization/campuses/{campusId}/distances")
  java.util.List<CampusDistance> campusDistances(@PathVariable java.util.UUID campusId) {
    return queries.campusDistances(campusId);
  }

  /** 一所学校的通勤距离矩阵；只返回已配置的格子，未配置视为不校验。 */
  @GetMapping("/api/organization/schools/{schoolId}/campus-distances")
  CampusDistanceMatrix campusDistanceMatrix(@PathVariable java.util.UUID schoolId) {
    return queries.campusDistanceMatrix(schoolId);
  }

  /** 保存一对校区之间的通勤分钟数；分钟 0 删除该条。 */
  @PostMapping(value = "/api/organization/campus-distances", consumes = "application/json")
  CampusDistance saveCampusDistance(@RequestBody SaveCampusDistance command) {
    return commands.saveCampusDistance(command);
  }

  /** 覆盖式保存校区通勤分钟数；分钟 0 删除该条。 */
  @PostMapping(
      value = "/api/organization/campuses/{campusId}/distances",
      consumes = "application/json")
  java.util.List<CampusDistance> saveCampusDistances(
      @PathVariable java.util.UUID campusId, @RequestBody SaveCampusDistances command) {
    return commands.saveCampusDistances(campusId, command);
  }

  /** 学校内的校区分组；默认只返回可用分组，管理页可包含停用分组。 */
  @GetMapping("/api/organization/schools/{schoolId}/campus-groups")
  java.util.List<CampusGroups.CampusGroupView> campusGroups(
      @PathVariable java.util.UUID schoolId,
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    return campusGroupCommands.list(schoolId, includeInactive);
  }

  /** 新建校区分组；同一 requestId 和参数重放返回最初创建结果。 */
  @PostMapping(
      value = "/api/organization/schools/{schoolId}/campus-groups",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  CampusGroups.CampusGroupView createCampusGroup(
      @PathVariable java.util.UUID schoolId, @RequestBody CampusGroups.CampusGroupCreate input) {
    return campusGroupCommands.create(schoolId, input);
  }

  /** 分组改名；不改变学校、成员或历史价格关联。 */
  @PostMapping(value = "/api/organization/campus-groups/{id}/update", consumes = "application/json")
  CampusGroups.CampusGroupView updateCampusGroup(
      @PathVariable java.util.UUID id, @RequestBody CampusGroups.CampusGroupUpdate input) {
    return campusGroupCommands.rename(id, input);
  }

  /** 停用/恢复分组；停用不改变校区自身状态和成员关系。 */
  @PostMapping(value = "/api/organization/campus-groups/{id}/status", consumes = "application/json")
  CampusGroups.CampusGroupView updateCampusGroupStatus(
      @PathVariable java.util.UUID id, @RequestBody CampusGroups.CampusGroupStatus input) {
    return campusGroupCommands.changeStatus(id, input);
  }

  /** 勾选校区批量加入/调整/移出分组；逐项返回成功或失败。 */
  @PostMapping(
      value = "/api/organization/schools/{schoolId}/campus-groups/assign",
      consumes = "application/json")
  CampusGroups.CampusGroupAssignmentResult assignCampusGroup(
      @PathVariable java.util.UUID schoolId,
      @RequestBody CampusGroups.CampusGroupAssignment input) {
    return campusGroupCommands.assign(schoolId, input);
  }

  /**
   * 部门查询：按学校、名称/编码、上级和启停状态筛选；总数与条目都在同一授权与筛选条件下计算。
   *
   * <p>parentId 与 rootOnly 互斥；学校不在可读范围统一拒绝，不泄露是否存在。
   */
  @GetMapping("/api/organization/departments")
  OrganizationQueries.DepartmentPage departments(
      @RequestParam java.util.UUID schoolId,
      @RequestParam(defaultValue = "") String search,
      @RequestParam(required = false) java.util.UUID parentId,
      @RequestParam(defaultValue = "false") boolean rootOnly,
      @RequestParam(required = false) Boolean active,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "200") int size) {
    return queries.departments(schoolId, search, parentId, rootOnly, active, page, size);
  }

  /** 新建部门；同一 requestId 和参数重放返回首次创建结果。 */
  @PostMapping(value = "/api/organization/departments", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  DepartmentView createDepartment(@RequestBody DepartmentManagement.CreateDepartment input) {
    return departmentCommands.create(input);
  }

  /** 修改部门编码、名称、备注和负责人；不改变上级，版本冲突 409。 */
  @PostMapping(value = "/api/organization/departments/{id}/update", consumes = "application/json")
  DepartmentView updateDepartment(
      @PathVariable java.util.UUID id, @RequestBody DepartmentManagement.UpdateDepartment input) {
    return departmentCommands.update(id, input);
  }

  /** 调整部门上级；parentId 为空表示移回学校直属，拒绝自指、循环、非部门、停用和跨校父级。 */
  @PostMapping(value = "/api/organization/departments/{id}/parent", consumes = "application/json")
  DepartmentView moveDepartment(
      @PathVariable java.util.UUID id, @RequestBody DepartmentManagement.MoveDepartment input) {
    return departmentCommands.move(id, input);
  }

  /** 停用/恢复部门；停用前在同一机构锁内复检活跃下级和在职成员。 */
  @PostMapping(value = "/api/organization/departments/{id}/status", consumes = "application/json")
  DepartmentView updateDepartmentStatus(
      @PathVariable java.util.UUID id,
      @RequestBody DepartmentManagement.UpdateDepartmentStatus input) {
    return departmentCommands.changeStatus(id, input);
  }

  /** 停用预览：可定位的活跃下级/在职成员，以及尚未接入的检查来源。 */
  @GetMapping("/api/organization/departments/{id}/blockers")
  DepartmentManagement.DepartmentBlockers departmentBlockers(@PathVariable java.util.UUID id) {
    return departmentCommands.departmentBlockers(id);
  }

  /** 删除预览：仍挡住删除的下级、员工归属和角色部门范围。 */
  @GetMapping("/api/organization/departments/{id}/delete-blockers")
  DepartmentManagement.DepartmentBlockers departmentDeleteBlockers(
      @PathVariable java.util.UUID id) {
    return departmentCommands.deletionBlockers(id);
  }

  /** 删除部门：只在无下级、无员工归属、无角色范围引用时软删；原因必填。 */
  @PostMapping(value = "/api/organization/departments/{id}/delete", consumes = "application/json")
  DepartmentView deleteDepartment(
      @PathVariable java.util.UUID id, @RequestBody DepartmentManagement.DeleteDepartment input) {
    return departmentCommands.delete(id, input);
  }

  /** 批量调整上级；逐项返回成功、冲突或阻断，不把整批合并成一个事务。 */
  @PostMapping(value = "/api/organization/departments/batch-parent", consumes = "application/json")
  DepartmentManagement.DepartmentBatchResult batchDepartmentParent(
      @RequestBody DepartmentManagement.BatchDepartmentParent input) {
    return departmentCommands.batchParent(input);
  }

  /** 批量停用/恢复；每项独立复查版本和阻断，已有成功项不回滚。 */
  @PostMapping(value = "/api/organization/departments/batch-status", consumes = "application/json")
  DepartmentManagement.DepartmentBatchResult batchDepartmentStatus(
      @RequestBody DepartmentManagement.BatchDepartmentStatus input) {
    return departmentCommands.batchStatus(input);
  }

  @GetMapping("/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items")
  java.util.List<DataDictionaries.Item> dictionaryItems(
      @PathVariable java.util.UUID schoolId,
      @PathVariable String dictionaryCode,
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    return dictionaries.list(schoolId, dictionaryCode, includeInactive);
  }

  @GetMapping("/api/organization/tenant/dictionary-capabilities")
  DataDictionaries.TenantCapabilities tenantDictionaryCapabilities() {
    return dictionaries.tenantCapabilities();
  }

  @GetMapping("/api/organization/tenant/dictionaries/{dictionaryCode}/items")
  java.util.List<DataDictionaries.Item> tenantDictionaryItems(
      @PathVariable String dictionaryCode,
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    return dictionaries.tenantItems(dictionaryCode, includeInactive);
  }

  @PostMapping(
      value = "/api/organization/tenant/dictionaries/{dictionaryCode}/items",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  DataDictionaries.Item createTenantDictionaryItem(
      @PathVariable String dictionaryCode, @RequestBody DataDictionaries.CreateItem command) {
    return dictionaries.createTenant(dictionaryCode, command);
  }

  @PostMapping(
      value = "/api/organization/tenant/dictionaries/{dictionaryCode}/items/import",
      consumes = "application/json")
  DataDictionaries.ImportResult importTenantDictionaryItems(
      @PathVariable String dictionaryCode, @RequestBody DataDictionaries.ImportRequest command) {
    return dictionaries.importTenant(dictionaryCode, command);
  }

  @PostMapping(
      value = "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  DataDictionaries.Item createDictionaryItem(
      @PathVariable java.util.UUID schoolId,
      @PathVariable String dictionaryCode,
      @RequestBody DataDictionaries.CreateItem command) {
    return dictionaries.create(schoolId, dictionaryCode, command);
  }

  @PostMapping(
      value = "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items/import",
      consumes = "application/json")
  DataDictionaries.ImportResult importDictionaryItems(
      @PathVariable java.util.UUID schoolId,
      @PathVariable String dictionaryCode,
      @RequestBody DataDictionaries.ImportRequest command) {
    return dictionaries.importItems(schoolId, dictionaryCode, command);
  }

  @PostMapping(
      value = "/api/organization/dictionary-items/{id}/update",
      consumes = "application/json")
  DataDictionaries.Item updateDictionaryItem(
      @PathVariable java.util.UUID id, @RequestBody DataDictionaries.UpdateItem command) {
    return dictionaries.update(id, command);
  }

  @GetMapping("/api/organization/business-number-rules")
  java.util.List<BusinessNumbering.RuleView> businessNumberRules(
      @RequestParam(required = false) java.util.UUID schoolId) {
    return businessNumbering.rules(schoolId);
  }

  @PostMapping(
      value = "/api/organization/business-number-rules/{kind}/impact-preview",
      consumes = "application/json")
  BusinessNumbering.RuleImpact previewBusinessNumberRule(
      @PathVariable String kind,
      @RequestParam(required = false) java.util.UUID schoolId,
      @RequestBody BusinessNumbering.RuleChange command) {
    return businessNumbering.preview(schoolId, kind, command);
  }

  @PostMapping(
      value = "/api/organization/business-number-rules/{kind}",
      consumes = "application/json")
  BusinessNumbering.RuleView updateBusinessNumberRule(
      @PathVariable String kind,
      @RequestParam(required = false) java.util.UUID schoolId,
      @RequestBody BusinessNumbering.RuleChange command) {
    return businessNumbering.update(schoolId, kind, command);
  }

  @PostMapping(
      value = "/api/organization/business-number-rules/{kind}/inherit",
      consumes = "application/json")
  BusinessNumbering.RuleView inheritBusinessNumberRule(
      @PathVariable String kind,
      @RequestParam java.util.UUID schoolId,
      @RequestBody RuleVersionInput command) {
    return businessNumbering.inherit(schoolId, kind, command.expectedVersion());
  }

  @GetMapping("/api/organization/business-number-rules/{kind}/history")
  java.util.List<BusinessNumbering.RuleHistory> businessNumberRuleHistory(
      @PathVariable String kind, @RequestParam(required = false) java.util.UUID schoolId) {
    return businessNumbering.history(schoolId, kind);
  }

  @PostMapping(
      value = "/api/organization/business-number-rules/{kind}/history/{historyId}/restore",
      consumes = "application/json")
  BusinessNumbering.RuleView restoreBusinessNumberRule(
      @PathVariable String kind,
      @PathVariable java.util.UUID historyId,
      @RequestParam(required = false) java.util.UUID schoolId,
      @RequestBody RuleVersionInput command) {
    return businessNumbering.restore(schoolId, kind, historyId, command.expectedVersion());
  }

  @GetMapping("/api/organization/business-number-legacy-conflicts")
  BusinessNumbering.LegacyConflictReport businessNumberLegacyConflicts() {
    return businessNumbering.legacyConflicts();
  }
}
