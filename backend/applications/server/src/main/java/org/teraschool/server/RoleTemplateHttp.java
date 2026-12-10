package org.teraschool.server;

import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.teraschool.identity.api.RoleCurriculumScopeManagement;
import org.teraschool.identity.api.RoleCurriculumScopeManagement.*;
import org.teraschool.identity.api.RoleTemplateManagement;
import org.teraschool.identity.api.RoleTemplateManagement.*;

@RestController
@RequestMapping(value = "/api/authorization/role-templates", produces = "application/json")
class RoleTemplateHttp {
  private final RoleTemplateManagement roles;
  private final RoleCurriculumScopeManagement curriculumScopes;

  RoleTemplateHttp(RoleTemplateManagement roles, RoleCurriculumScopeManagement curriculumScopes) {
    this.roles = roles;
    this.curriculumScopes = curriculumScopes;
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

  @PostMapping(value = "/{id}/replace", consumes = "application/json")
  RoleTemplate replace(@PathVariable UUID id, @RequestBody RoleChange input) {
    return roles.replaceRole(id, input);
  }
}
