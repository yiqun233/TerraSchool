package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.admissions.api.*;

/** 市场活动与活动成本：列表、创建、更新与转化成本摘要，权限由活动服务按 CAMPAIGN_READ/MAINTAIN 校验。 */
@RestController
@RequestMapping(value = "/api/admissions/campaigns", produces = "application/json")
class CampaignHttp {
  private final CampaignQueries queries;
  private final CampaignCommands commands;

  CampaignHttp(CampaignQueries queries, CampaignCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping
  ResponseEntity<List<Campaign>> list(
      @RequestParam UUID schoolId, @RequestParam(required = false) String status) {
    return noStore(queries.list(schoolId, status));
  }

  @GetMapping("/{id}/summary")
  ResponseEntity<CampaignSummary> summary(@PathVariable UUID id) {
    return noStore(queries.summary(id));
  }

  @PostMapping(consumes = "application/json")
  ResponseEntity<Campaign> create(@RequestBody CampaignCommands.CampaignCreate command) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(commands.create(command));
  }

  @PutMapping(value = "/{id}", consumes = "application/json")
  ResponseEntity<Campaign> update(
      @PathVariable UUID id, @RequestBody CampaignCommands.CampaignUpdate command) {
    return noStore(commands.update(id, command));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
