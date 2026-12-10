package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.admissions.api.AdmissionSourceCommands;
import org.teraschool.admissions.api.AdmissionSourceQueries;

@RestController
@RequestMapping(value = "/api/admissions/sources", produces = "application/json")
class AdmissionSourceHttp {
  private final AdmissionSourceQueries queries;
  private final AdmissionSourceCommands commands;

  AdmissionSourceHttp(AdmissionSourceQueries queries, AdmissionSourceCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping
  AdmissionSourceQueries.AdmissionSourceTreeView tree(@RequestParam UUID schoolId) {
    return queries.tree(schoolId);
  }

  @GetMapping("/customer-options")
  List<AdmissionSourceQueries.CustomerSourceOption> customerOptions(@RequestParam UUID schoolId) {
    return queries.customerOptions(schoolId);
  }

  @GetMapping("/role-customer-options")
  List<AdmissionSourceQueries.CustomerSourceOption> roleCustomerOptions(
      @RequestParam UUID schoolId) {
    return queries.roleCustomerOptions(schoolId);
  }

  @GetMapping("/{id}/move-impact")
  AdmissionSourceQueries.CategoryMoveImpact moveImpact(
      @PathVariable UUID id, @RequestParam(required = false) UUID targetParentId) {
    return queries.previewMove(id, targetParentId);
  }

  @GetMapping("/{id}/customer-reassignment-impact")
  AdmissionSourceQueries.CustomerSourceReassignmentImpact customerReassignmentImpact(
      @PathVariable UUID id, @RequestParam UUID targetCategoryId) {
    return queries.previewCustomerReassignment(id, targetCategoryId);
  }

  @PostMapping(value = "/batch/preview", consumes = "application/json")
  AdmissionSourceQueries.SourceCategoryImportPreview previewImport(
      @RequestBody AdmissionSourceQueries.SourceCategoryImportPreviewRequest request) {
    return queries.previewImport(request);
  }

  @PostMapping(consumes = "application/json")
  AdmissionSourceQueries.AdmissionSourceCategoryView create(
      @RequestBody AdmissionSourceCommands.AdmissionSourceCategoryCreate command) {
    return commands.create(command);
  }

  @PostMapping(value = "/{id}/update", consumes = "application/json")
  AdmissionSourceQueries.AdmissionSourceCategoryView update(
      @PathVariable UUID id,
      @RequestBody AdmissionSourceCommands.AdmissionSourceCategoryUpdate command) {
    return commands.update(id, command);
  }

  @PostMapping(value = "/school-options", consumes = "application/json")
  long replaceSchoolOptions(
      @RequestBody AdmissionSourceCommands.AdmissionSourceOptionsReplace command) {
    return commands.replaceSchoolOptions(command);
  }

  @PostMapping(value = "/{id}/move", consumes = "application/json")
  AdmissionSourceQueries.AdmissionSourceCategoryView move(
      @PathVariable UUID id,
      @RequestBody AdmissionSourceCommands.AdmissionSourceCategoryMove command) {
    return commands.move(id, command);
  }

  @PostMapping(value = "/{id}/customer-reassignment", consumes = "application/json")
  AdmissionSourceQueries.CustomerSourceReassignmentResult reassignCustomers(
      @PathVariable UUID id,
      @RequestBody AdmissionSourceCommands.CustomerSourceReassignment command) {
    return commands.reassignCustomers(id, command);
  }

  @PostMapping(value = "/batch", consumes = "application/json")
  AdmissionSourceQueries.SourceCategoryImportResult importCategories(
      @RequestBody AdmissionSourceCommands.SourceCategoryImport command) {
    return commands.importCategories(command);
  }
}
