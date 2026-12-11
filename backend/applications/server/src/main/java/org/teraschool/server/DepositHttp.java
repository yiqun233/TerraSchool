package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.enrollment.api.*;

/** 独立定金单的 HTTP 适配：金额、幂等、版本与状态迁移都在应用服务内。 */
@RestController
@RequestMapping(value = "/api/enrollment/deposits", produces = "application/json")
class DepositHttp {
  private final DepositQueries queries;
  private final DepositCommands commands;

  DepositHttp(DepositQueries queries, DepositCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping
  ResponseEntity<DepositQueries.DepositPage> list(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String expiringBefore,
      @RequestParam(required = false) UUID customerId,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.list(schoolId, status, expiringBefore, customerId, page, size));
  }

  @PostMapping(consumes = "application/json")
  ResponseEntity<DepositView> create(@RequestBody DepositCommands.DepositCreate command) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(commands.create(command));
  }

  @PostMapping("/{id}/apply")
  ResponseEntity<DepositView> apply(
      @PathVariable UUID id, @RequestBody DepositCommands.DepositApply command) {
    return noStore(commands.apply(id, command));
  }

  @PostMapping("/{id}/refund")
  ResponseEntity<DepositView> refund(
      @PathVariable UUID id, @RequestBody DepositCommands.DepositRefund command) {
    return noStore(commands.refund(id, command));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
