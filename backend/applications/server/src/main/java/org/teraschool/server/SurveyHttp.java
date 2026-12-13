package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.organization.api.*;

/** 问卷模板：列表、草稿编辑、版本、下发与归档，权限由问卷服务按 SURVEY_READ/SURVEY_MAINTAIN 校验。 */
@RestController
@RequestMapping(value = "/api/organization/surveys", produces = "application/json")
class SurveyHttp {
  private final SurveyQueries queries;
  private final SurveyCommands commands;

  SurveyHttp(SurveyQueries queries, SurveyCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping
  ResponseEntity<SurveyPage> list(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String keyword,
      @RequestParam(required = false) String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.list(schoolId, keyword, status, page, size));
  }

  @GetMapping("/capabilities")
  ResponseEntity<SurveyCapabilities> capabilities() {
    return noStore(queries.capabilities());
  }

  @GetMapping("/{id}")
  ResponseEntity<Survey> detail(@PathVariable UUID id) {
    return noStore(queries.detail(id));
  }

  @GetMapping("/{id}/publishes")
  ResponseEntity<java.util.List<SurveyPublishView>> publishes(@PathVariable UUID id) {
    return noStore(queries.publishes(id));
  }

  @PostMapping(consumes = "application/json")
  ResponseEntity<Survey> create(@RequestBody SurveyCommands.SurveyCreate command) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(commands.create(command));
  }

  @PutMapping(value = "/{id}", consumes = "application/json")
  ResponseEntity<Survey> update(
      @PathVariable UUID id, @RequestBody SurveyCommands.SurveyUpdate command) {
    return noStore(commands.update(withId(command, id)));
  }

  @PostMapping(value = "/{id}/versions", consumes = "application/json")
  ResponseEntity<Survey> createVersion(
      @PathVariable UUID id, @RequestBody SurveyCommands.SurveyVersionCreate command) {
    return noStore(
        commands.createVersion(new SurveyCommands.SurveyVersionCreate(command.requestId(), id)));
  }

  @PostMapping(
      value = {"/{id}/publish", "/{id}/publishes"},
      consumes = "application/json")
  ResponseEntity<SurveyPublishView> publish(
      @PathVariable UUID id, @RequestBody SurveyCommands.SurveyPublishCreate command) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(commands.publish(withSurvey(command, id)));
  }

  @PostMapping(value = "/{id}/archive", consumes = "application/json")
  ResponseEntity<Survey> archive(
      @PathVariable UUID id, @RequestBody SurveyCommands.SurveyArchive command) {
    return noStore(commands.archive(new SurveyCommands.SurveyArchive(command.requestId(), id)));
  }

  private static SurveyCommands.SurveyUpdate withId(SurveyCommands.SurveyUpdate command, UUID id) {
    return new SurveyCommands.SurveyUpdate(
        command.requestId(),
        id,
        command.expectedRevision(),
        command.name(),
        command.description(),
        command.questions());
  }

  private static SurveyCommands.SurveyPublishCreate withSurvey(
      SurveyCommands.SurveyPublishCreate command, UUID id) {
    return new SurveyCommands.SurveyPublishCreate(
        command.requestId(),
        id,
        command.targetType(),
        command.classId(),
        command.opensAt(),
        command.closesAt(),
        command.anonymous(),
        command.studentIds());
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
