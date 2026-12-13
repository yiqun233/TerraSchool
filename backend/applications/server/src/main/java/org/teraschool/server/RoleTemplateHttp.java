package org.teraschool.server;

import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.teraschool.identity.api.RoleCurriculumScopeManagement;
import org.teraschool.identity.api.RoleCurriculumScopeManagement.*;
import org.teraschool.identity.api.RoleSupervisionScopeManagement;
import org.teraschool.identity.api.RoleSupervisionScopeManagement.*;
import org.teraschool.identity.api.RoleTemplateManagement;
import org.teraschool.identity.api.RoleTemplateManagement.*;

@RestController
@RequestMapping(value = "/api/authorization/role-templates", produces = "application/json")
class RoleTemplateHttp {
  private final RoleTemplateManagement roles;
  private final RoleCurriculumScopeManagement curriculumScopes;
  private final RoleSupervisionScopeManagement supervisionScopes;

  RoleTemplateHttp(
      RoleTemplateManagement roles,
      RoleCurriculumScopeManagement curriculumScopes,
      RoleSupervisionScopeManagement supervisionScopes) {
    this.roles = roles;
    this.curriculumScopes = curriculumScopes;
    this.supervisionScopes = supervisionScopes;
  }

  @GetMapping
  List<RoleSummary> list(
      @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    return roles.listRoles(search, includeInactive);
  }

  @GetMapping("/starting")
  List<StartingTemplate> starting() {
    return roles.startingTemplates();
  }

  @GetMapping("/{id}")
  RoleTemplate get(@PathVariable UUID id) {
    return roles.getRole(id);
  }

  @PostMapping(consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  RoleTemplate create(@RequestBody CreateRole input) {
    return roles.createRole(input);
  }

  @PostMapping(value = "/from-template", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  RoleTemplate fromTemplate(@RequestBody GenerateFromTemplate input) {
    return roles.generateFromTemplate(input);
  }

  @PostMapping(value = "/{id}/preview", consumes = "application/json")
  RoleImpactPreview preview(@PathVariable UUID id, @RequestBody RoleChange input) {
    return roles.previewRoleChange(id, input);
  }

  @GetMapping("/{id}/curriculum-scopes")
  List<CurriculumScope> curriculumScopes(@PathVariable UUID id) {
    return curriculumScopes.curriculumScopes(id);
  }

  @PostMapping(value = "/{id}/curriculum-scopes/preview", consumes = "application/json")
  CurriculumScopePreview previewCurriculumScopes(
      @PathVariable UUID id, @RequestBody CurriculumScopeChange input) {
    return curriculumScopes.previewCurriculumScopes(id, input);
  }

  @PostMapping(value = "/{id}/curriculum-scopes/replace", consumes = "application/json")
  List<CurriculumScope> replaceCurriculumScopes(
      @PathVariable UUID id, @RequestBody CurriculumScopeChange input) {
    return curriculumScopes.replaceCurriculumScopes(id, input);
  }

  @GetMapping("/{id}/supervision-scopes")
  List<SupervisionScope> supervisionScopes(@PathVariable UUID id) {
    return supervisionScopes.supervisionScopes(id);
  }

  @PostMapping(value = "/{id}/supervision-scopes/preview", consumes = "application/json")
  SupervisionScopePreview previewSupervisionScopes(
      @PathVariable UUID id, @RequestBody SupervisionScopeChange input) {
    return supervisionScopes.previewSupervisionScopes(id, input);
  }

  @PostMapping(value = "/{id}/supervision-scopes/replace", consumes = "application/json")
  List<SupervisionScope> replaceSupervisionScopes(
      @PathVariable UUID id, @RequestBody SupervisionScopeChange input) {
    return supervisionScopes.replaceSupervisionScopes(id, input);
  }

  @PostMapping(value = "/{id}/replace", consumes = "application/json")
  RoleTemplate replace(@PathVariable UUID id, @RequestBody RoleChange input) {
    return roles.replaceRole(id, input);
  }
}
