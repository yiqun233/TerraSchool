package org.teraschool.server;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.organization.api.*;

/** 问卷下发：填写页读取、关闭、提交答卷、结果统计与 CSV 导出。 */
@RestController
@RequestMapping(value = "/api/organization/survey-publishes", produces = "application/json")
class SurveyPublishHttp {
  private final SurveyQueries queries;
  private final SurveyCommands commands;

  SurveyPublishHttp(SurveyQueries queries, SurveyCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping("/{id}")
  ResponseEntity<SurveyForm> form(@PathVariable UUID id) {
    return noStore(queries.form(id));
  }

  @GetMapping("/{id}/summary")
  ResponseEntity<SurveyResult> summary(@PathVariable UUID id) {
    return noStore(queries.summary(id));
  }

  @GetMapping("/{id}/recipients")
  ResponseEntity<SurveyPublishRecipient> recipients(@PathVariable UUID id) {
    return noStore(queries.recipients(id));
  }

  @GetMapping(value = "/{id}/summary/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> export(@PathVariable UUID id) {
    var export = queries.export(id);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(export.filename(), StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(export.content());
  }

  @PostMapping(value = "/{id}/close", consumes = "application/json")
  ResponseEntity<SurveyPublishView> close(
      @PathVariable UUID id, @RequestBody SurveyCommands.SurveyPublishClose command) {
    return noStore(commands.close(new SurveyCommands.SurveyPublishClose(command.requestId(), id)));
  }

  @PostMapping(value = "/{id}/responses", consumes = "application/json")
  ResponseEntity<SurveyCommands.SurveyResponseView> submit(
      @PathVariable UUID id, @RequestBody SurveyCommands.SurveyResponseSubmit command) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(
            commands.submit(
                new SurveyCommands.SurveyResponseSubmit(
                    command.requestId(), id, command.answers())));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
