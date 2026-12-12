package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.enrollment.api.ExtraConsumptions;
import org.teraschool.enrollment.api.ServiceFeeConsumptions;
import org.teraschool.finance.api.DifferenceCommands;
import org.teraschool.finance.api.DifferenceQueries;
import org.teraschool.finance.api.DifferenceView;

/** 结算工作台 HTTP 适配：服务费消费、额外消费与差额台账，金额均为十进制字符串。 */
@RestController
@RequestMapping(produces = "application/json")
class SettlementHttp {
  private final ServiceFeeConsumptions serviceFees;
  private final ExtraConsumptions extras;
  private final DifferenceQueries differenceQueries;
  private final DifferenceCommands differenceCommands;

  SettlementHttp(
      ServiceFeeConsumptions serviceFees,
      ExtraConsumptions extras,
      DifferenceQueries differenceQueries,
      DifferenceCommands differenceCommands) {
    this.serviceFees = serviceFees;
    this.extras = extras;
    this.differenceQueries = differenceQueries;
    this.differenceCommands = differenceCommands;
  }

  @GetMapping("/api/funds/service-fee-consumptions")
  List<ServiceFeeConsumptions.Entry> serviceFeeConsumptions(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to) {
    return serviceFees.list(schoolId, status, from, to);
  }

  @PostMapping(value = "/api/funds/enrollments/{id}/service-fee-consumptions", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ServiceFeeConsumptions.Entry registerServiceFeeConsumption(
      @PathVariable UUID id, @RequestBody ServiceFeeConsumptions.Register command) {
    return serviceFees.register(id, command);
  }

  @PostMapping(value = "/api/funds/service-fee-consumptions/{id}/review", consumes = "application/json")
  ServiceFeeConsumptions.Entry reviewServiceFeeConsumption(
      @PathVariable UUID id, @RequestBody ServiceFeeConsumptions.Review command) {
    return serviceFees.review(id, command);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/service-fee-consumptions")
  List<ServiceFeeConsumptions.Entry> enrollmentServiceFeeConsumptions(@PathVariable UUID id) {
    return serviceFees.byEnrollment(id);
  }

  @GetMapping("/api/funds/extra-consumptions")
  List<ExtraConsumptions.Entry> extraConsumptions(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to) {
    return extras.listExtra(schoolId, status, from, to);
  }

  @PostMapping(value = "/api/funds/enrollments/{id}/extra-consumptions", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ExtraConsumptions.Entry registerExtraConsumption(
      @PathVariable UUID id, @RequestBody ExtraConsumptions.Register command) {
    return extras.registerExtra(id, command);
  }

  @PostMapping(value = "/api/funds/extra-consumptions/{id}/review", consumes = "application/json")
  ExtraConsumptions.Entry reviewExtraConsumption(
      @PathVariable UUID id, @RequestBody ExtraConsumptions.Review command) {
    return extras.reviewExtra(id, command);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/extra-consumptions")
  List<ExtraConsumptions.Entry> enrollmentExtraConsumptions(@PathVariable UUID id) {
    return extras.byEnrollmentExtra(id);
  }

  @GetMapping("/api/finance/differences")
  List<DifferenceView> differences(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "") String sourceType) {
    return differenceQueries.list(schoolId, status, from, to, sourceType);
  }

  @GetMapping(value = "/api/finance/differences/export.csv", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportDifferences(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "") String sourceType) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"differences.csv\"")
        .body(differenceQueries.exportCsv(schoolId, status, from, to, sourceType));
  }

  @PostMapping(value = "/api/finance/differences/{id}/review", consumes = "application/json")
  DifferenceView reviewDifference(
      @PathVariable UUID id, @RequestBody DifferenceCommands.ReviewDifference command) {
    return differenceCommands.review(id, command);
  }
}
