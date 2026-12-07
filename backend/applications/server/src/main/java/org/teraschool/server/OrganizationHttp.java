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

  OrganizationHttp(
      OrganizationQueries queries,
      CurrentActor actors,
      OrganizationCommands commands,
      DataDictionaries dictionaries) {
    this.queries = queries;
    this.actors = actors;
    this.commands = commands;
    this.dictionaries = dictionaries;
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
        base.tenantAdmin(),
        base.passwordChangeRequired());
  }

  @GetMapping("/api/session/permissions")
  CurrentPermissions permissions() {
    return actors.permissions();
  }

  public record OrganizationCapabilities(java.util.Set<java.util.UUID> editableSchoolIds) {}

  @GetMapping("/api/organization/capabilities")
  OrganizationCapabilities capabilities() {
    return new OrganizationCapabilities(actors.requireOrganizationMaintainer().schools());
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

  /** 一所学校的校区大区分组；默认只返回启用中的。 */
  @GetMapping("/api/organization/schools/{schoolId}/area-groups")
  java.util.List<AreaGroups.AreaGroup> areaGroups(
      @PathVariable java.util.UUID schoolId,
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    return queries.areaGroups(schoolId, includeInactive);
  }

  @PostMapping(value = "/api/organization/area-groups", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  AreaGroups.AreaGroup createAreaGroup(@RequestBody AreaGroups.CreateAreaGroup command) {
    return commands.createAreaGroup(command);
  }

  @PostMapping(
      value = "/api/organization/area-groups/{id}/rename",
      consumes = "application/json")
  AreaGroups.AreaGroup renameAreaGroup(
      @PathVariable java.util.UUID id, @RequestBody AreaGroups.RenameAreaGroup command) {
    return commands.renameAreaGroup(id, command);
  }

  @GetMapping("/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items")
  java.util.List<DataDictionaries.Item> dictionaryItems(
      @PathVariable java.util.UUID schoolId,
      @PathVariable String dictionaryCode,
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    return dictionaries.list(schoolId, dictionaryCode, includeInactive);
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
      value = "/api/organization/dictionary-items/{id}/update",
      consumes = "application/json")
  DataDictionaries.Item updateDictionaryItem(
      @PathVariable java.util.UUID id, @RequestBody DataDictionaries.UpdateItem command) {
    return dictionaries.update(id, command);
  }
}
