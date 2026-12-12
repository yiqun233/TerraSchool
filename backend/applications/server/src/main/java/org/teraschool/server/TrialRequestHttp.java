package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.admissions.api.TrialBooking;
import org.teraschool.admissions.api.TrialRequest;
import org.teraschool.admissions.api.TrialRequestCommands;
import org.teraschool.admissions.api.TrialRequestQueries;

/** 试听申请接口：提交申请生成审批单、撤回、审批通过后转试听预约。 */
@RestController
@RequestMapping(value = "/api/admissions", produces = "application/json")
class TrialRequestHttp {
  private final TrialRequestCommands commands;
  private final TrialRequestQueries queries;

  TrialRequestHttp(TrialRequestCommands commands, TrialRequestQueries queries) {
    this.commands = commands;
    this.queries = queries;
  }

  @GetMapping("/trial-requests")
  ResponseEntity<List<TrialRequest>> requests(
      @RequestParam UUID schoolId, @RequestParam(required = false) String status) {
    return noStore(queries.list(schoolId, status));
  }

  @PostMapping(value = "/trial-requests", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  TrialRequest create(@RequestBody org.teraschool.admissions.api.CreateTrialRequest command) {
    return commands.create(command);
  }

  @GetMapping("/trial-requests/{id}")
  ResponseEntity<TrialRequest> detail(@PathVariable UUID id) {
    return noStore(queries.detail(id));
  }

  @PostMapping(value = "/trial-requests/{id}/cancel", consumes = "application/json")
  TrialRequest cancel(@PathVariable UUID id, @RequestBody CancelTrialRequest command) {
    if (command == null || command.expectedVersion() == null) {
      throw new IllegalArgumentException("需要申请版本号");
    }
    return commands.cancel(id, command.expectedVersion());
  }

  @PostMapping(value = "/trial-requests/{id}/convert", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  TrialBooking convert(
      @PathVariable UUID id, @RequestBody TrialRequestCommands.ConvertTrialRequest command) {
    return commands.convert(id, command);
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}

/** 撤回试听申请请求体。 */
record CancelTrialRequest(Long expectedVersion) {}
