package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.admissions.api.CustomerAccessRequest;
import org.teraschool.admissions.api.CustomerAccessRequestCommands;
import org.teraschool.admissions.api.CustomerAccessRequestQueries;

/** 公转私与共享申请；列表与审批各自返回统一视图。 */
@RestController
@RequestMapping(value = "/api/admissions/customers", produces = "application/json")
class CustomerAccessRequestHttp {
  private final CustomerAccessRequestQueries queries;
  private final CustomerAccessRequestCommands commands;

  CustomerAccessRequestHttp(
      CustomerAccessRequestQueries queries, CustomerAccessRequestCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping("/transfer-requests")
  ResponseEntity<CustomerAccessRequest.CustomerAccessRequestPage> transferRequests(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.transferRequests(schoolId, status, page, size));
  }

  @PostMapping(value = "/transfer-requests", consumes = "application/json")
  ResponseEntity<CustomerAccessRequest> createTransfer(
      @RequestBody CustomerAccessRequestCommands.TransferCreate command) {
    return noStore(commands.createTransfer(command));
  }

  @PostMapping(value = "/transfer-requests/{id}/decision", consumes = "application/json")
  ResponseEntity<CustomerAccessRequest> decideTransfer(
      @PathVariable UUID id, @RequestBody CustomerAccessRequestCommands.Decision command) {
    return noStore(commands.decideTransfer(id, command));
  }

  @PostMapping(value = "/transfer-requests/{id}/withdraw", consumes = "application/json")
  ResponseEntity<CustomerAccessRequest> withdrawTransfer(
      @PathVariable UUID id, @RequestBody CustomerAccessRequestCommands.Version command) {
    return noStore(commands.withdrawTransfer(id, command.expectedVersion()));
  }

  @GetMapping("/share-requests")
  ResponseEntity<CustomerAccessRequest.CustomerAccessRequestPage> shareRequests(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.shareRequests(schoolId, status, page, size));
  }

  @PostMapping(value = "/share-requests", consumes = "application/json")
  ResponseEntity<CustomerAccessRequest> createShare(
      @RequestBody CustomerAccessRequestCommands.ShareCreate command) {
    return noStore(commands.createShare(command));
  }

  @PostMapping(value = "/share-requests/{id}/decision", consumes = "application/json")
  ResponseEntity<CustomerAccessRequest> decideShare(
      @PathVariable UUID id, @RequestBody CustomerAccessRequestCommands.Decision command) {
    return noStore(commands.decideShare(id, command));
  }

  @PostMapping(value = "/share-requests/{id}/withdraw", consumes = "application/json")
  ResponseEntity<CustomerAccessRequest> withdrawShare(
      @PathVariable UUID id, @RequestBody CustomerAccessRequestCommands.Version command) {
    return noStore(commands.withdrawShare(id, command.expectedVersion()));
  }

  @GetMapping("/{id}/shares")
  ResponseEntity<List<CustomerAccessRequest.ShareGrant>> shares(@PathVariable UUID id) {
    return noStore(queries.shares(id));
  }

  @PostMapping("/{id}/shares/{employeeId}/revoke")
  ResponseEntity<Void> revokeShare(@PathVariable UUID id, @PathVariable UUID employeeId) {
    commands.revokeShare(id, employeeId);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
