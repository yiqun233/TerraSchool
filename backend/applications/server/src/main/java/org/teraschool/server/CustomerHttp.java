package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.admissions.api.*;

@RestController
@RequestMapping(value = "/api/admissions/customers", produces = "application/json")
class CustomerHttp {
  private final CustomerQueries queries;
  private final CustomerCommands commands;
  private final CustomerFollowupQueries followupQueries;
  private final CustomerFollowupCommands followupCommands;
  private final CustomerConversionService conversions;

  CustomerHttp(
      CustomerQueries queries,
      CustomerCommands commands,
      CustomerFollowupQueries followupQueries,
      CustomerFollowupCommands followupCommands,
      CustomerConversionService conversions) {
    this.queries = queries;
    this.commands = commands;
    this.followupQueries = followupQueries;
    this.followupCommands = followupCommands;
    this.conversions = conversions;
  }

  @GetMapping("/duplicate-reviews")
  ResponseEntity<java.util.List<CustomerCommands.DuplicateReviewView>> duplicateReviews(
      @RequestParam UUID schoolId) {
    return noStore(commands.duplicateReviews(schoolId));
  }

  @PostMapping(value = "/duplicate-reviews/{id}", consumes = "application/json")
  ResponseEntity<CustomerCommands.DuplicateReviewView> decideDuplicate(
      @PathVariable UUID id, @RequestBody CustomerCommands.DuplicateReviewDecision decision) {
    return noStore(commands.handleDuplicateReview(id, decision));
  }

  @GetMapping("/capabilities")
  ResponseEntity<CustomerQueries.CustomerCapabilities> capabilities() {
    return noStore(queries.capabilities());
  }

  @GetMapping("/recycle-policy")
  ResponseEntity<CustomerRecyclePolicy> recyclePolicy(@RequestParam UUID schoolId) {
    return noStore(queries.recyclePolicy(schoolId));
  }

  @PostMapping(value = "/recycle-policy/preview", consumes = "application/json")
  ResponseEntity<CustomerQueries.CustomerRecyclePreview> previewRecyclePolicy(
      @RequestParam UUID schoolId,
      @RequestBody CustomerQueries.RecyclePolicyPreviewCommand command) {
    return noStore(queries.previewRecyclePolicy(schoolId, command));
  }

  @PutMapping(value = "/recycle-policy", consumes = "application/json")
  ResponseEntity<CustomerRecyclePolicy> updateRecyclePolicy(
      @RequestParam UUID schoolId, @RequestBody UpdateCustomerRecyclePolicy command) {
    return noStore(commands.updateRecyclePolicy(schoolId, command));
  }

  @GetMapping("/consult-policy")
  ResponseEntity<CustomerConsultPolicy> consultPolicy(@RequestParam UUID schoolId) {
    return noStore(queries.consultPolicy(schoolId));
  }

  @PutMapping(value = "/consult-policy", consumes = "application/json")
  ResponseEntity<CustomerConsultPolicy> updateConsultPolicy(
      @RequestParam UUID schoolId, @RequestBody UpdateCustomerConsultPolicy command) {
    return noStore(commands.updateConsultPolicy(schoolId, command));
  }

  @GetMapping("/claim-policy")
  ResponseEntity<CustomerClaimPolicy> claimPolicy(@RequestParam UUID schoolId) {
    return noStore(queries.claimPolicy(schoolId));
  }

  @PutMapping(value = "/claim-policy", consumes = "application/json")
  ResponseEntity<CustomerClaimPolicy> updateClaimPolicy(
      @RequestParam UUID schoolId, @RequestBody UpdateCustomerClaimPolicy command) {
    return noStore(commands.updateClaimPolicy(schoolId, command));
  }

  @GetMapping("/conversion-policy")
  ResponseEntity<CustomerQueries.StudentConversionPolicy> studentConversionPolicy(
      @RequestParam UUID schoolId) {
    return noStore(queries.studentConversionPolicy(schoolId));
  }

  @PostMapping(value = "/conversion-policy", consumes = "application/json")
  ResponseEntity<CustomerQueries.StudentConversionPolicy> updateStudentConversionPolicy(
      @RequestParam UUID schoolId,
      @RequestBody CustomerCommands.UpdateStudentConversionPolicy command) {
    return noStore(commands.updateStudentConversionPolicy(schoolId, command));
  }

  @GetMapping
  ResponseEntity<CustomerQueries.CustomerPage> list(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size,
      @RequestParam(required = false) UUID channelId,
      @RequestParam(required = false) UUID sourceCategoryId,
      @RequestParam(required = false) Boolean effectiveConsult) {
    return noStore(
        queries.list(schoolId, page, size, channelId, sourceCategoryId, effectiveConsult));
  }

  @GetMapping("/pool")
  ResponseEntity<CustomerQueries.CustomerPage> pool(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size,
      @RequestParam(required = false) UUID channelId,
      @RequestParam(required = false) UUID sourceCategoryId) {
    return noStore(queries.pool(schoolId, page, size, channelId, sourceCategoryId));
  }

  @PostMapping(value = "/{id}/release-to-pool", consumes = "application/json")
  ResponseEntity<Customer> releaseToPool(
      @PathVariable UUID id, @RequestBody CustomerPoolCommand command) {
    return noStore(commands.releaseToPool(id, command.expectedVersion()));
  }

  @PostMapping(value = "/{id}/claim", consumes = "application/json")
  ResponseEntity<CustomerCommands.CustomerClaimResult> claim(
      @PathVariable UUID id, @RequestBody CustomerCommands.CustomerClaim command) {
    return noStore(commands.claim(id, command));
  }

  @GetMapping("/claim-requests")
  ResponseEntity<CustomerClaimRequest.CustomerClaimRequestPage> pendingClaims(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(queries.pendingClaims(schoolId, page, size));
  }

  @PostMapping(value = "/claim-requests/{id}/decision", consumes = "application/json")
  ResponseEntity<CustomerCommands.CustomerClaimResult> decideClaim(
      @PathVariable UUID id, @RequestBody CustomerCommands.CustomerClaimDecision command) {
    return noStore(commands.decideClaim(id, command));
  }

  @GetMapping("/assignable-employees")
  ResponseEntity<java.util.List<CustomerQueries.CustomerAssignee>> assignableEmployees(
      @RequestParam UUID schoolId) {
    return noStore(queries.assignableEmployees(schoolId));
  }

  @PostMapping(value = "/{id}/assign-owner", consumes = "application/json")
  ResponseEntity<Customer> assignOwner(
      @PathVariable UUID id, @RequestBody CustomerCommands.CustomerAssign command) {
    return noStore(commands.assignOwner(id, command));
  }

  @PutMapping(value = "/{id}/basics", consumes = "application/json")
  ResponseEntity<Customer> updateBasics(
      @PathVariable UUID id, @RequestBody CustomerCommands.BasicsUpdate command) {
    return noStore(commands.updateBasics(id, command));
  }

  @PutMapping(value = "/{id}/campaign", consumes = "application/json")
  ResponseEntity<Customer> updateCampaign(
      @PathVariable UUID id, @RequestBody CustomerCommands.CustomerCampaignUpdate command) {
    return noStore(commands.updateCampaign(id, command));
  }

  @PostMapping(value = "/batch-assign", consumes = "application/json")
  ResponseEntity<CustomerCommands.CustomerBatchAssignResult> assignOwners(
      @RequestBody CustomerCommands.CustomerBatchAssign command) {
    return noStore(commands.assignOwners(command));
  }

  @GetMapping("/{id}/merges")
  ResponseEntity<java.util.List<CustomerQueries.MergedCustomer>> mergedInto(@PathVariable UUID id) {
    return noStore(queries.mergedInto(id));
  }

  @PostMapping(value = "/{id}/merge", consumes = "application/json")
  ResponseEntity<CustomerMergeResult> merge(
      @PathVariable UUID id, @RequestBody CustomerMergeCommand command) {
    return noStore(
        commands.merge(
            id,
            command.primaryId(),
            command.expectedSourceVersion(),
            command.expectedPrimaryVersion()));
  }

  @PostMapping(value = "/{id}/merge/reverse", consumes = "application/json")
  ResponseEntity<CustomerMergeResult> reverseMerge(
      @PathVariable UUID id, @RequestBody CustomerPoolCommand command) {
    return noStore(commands.reverseMerge(id, command.expectedVersion()));
  }

  @GetMapping("/{id}/student-link")
  ResponseEntity<CustomerStudentLinkView> studentLink(@PathVariable UUID id) {
    return noStore(conversions.link(id));
  }

  @PostMapping(value = "/{id}/convert-to-student", consumes = "application/json")
  ResponseEntity<CustomerConversionResult> convertToStudent(
      @PathVariable UUID id, @RequestBody ConvertCustomerToStudent command) {
    return noStore(conversions.convert(id, command));
  }

  record CustomerPoolCommand(long expectedVersion) {}

  record CustomerMergeCommand(
      UUID primaryId, long expectedSourceVersion, long expectedPrimaryVersion) {}

  @PostMapping(consumes = "application/json")
  ResponseEntity<CustomerCommands.CustomerCreateResult> create(
      @RequestBody CustomerCommands.CustomerCreate command) {
    return noStore(commands.create(command));
  }

  @PostMapping(value = "/cancel", consumes = "application/json")
  ResponseEntity<CustomerCommands.CustomerCreateResult> cancel(
      @RequestBody CustomerCommands.CustomerCreate command) {
    return noStore(commands.cancel(command));
  }

  @PostMapping("/{id}/phone")
  ResponseEntity<CustomerCommands.CustomerPhone> phone(@PathVariable UUID id) {
    return noStore(commands.revealPhone(id));
  }

  @GetMapping("/{id}/followups")
  ResponseEntity<CustomerFollowupQueries.FollowupPage> followups(
      @PathVariable UUID id,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(followupQueries.list(id, page, size));
  }

  @GetMapping("/{id}/followup-plan")
  ResponseEntity<CustomerFollowupQueries.FollowupPlan> followupPlan(@PathVariable UUID id) {
    return noStore(followupQueries.plan(id));
  }

  @GetMapping("/followup-plans")
  ResponseEntity<CustomerFollowupQueries.FollowupPlanPage> followupPlans(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String dueBefore,
      @RequestParam(defaultValue = "true") boolean includeOverdue,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(followupQueries.plans(schoolId, dueBefore, includeOverdue, page, size));
  }

  @GetMapping("/reminders")
  ResponseEntity<CustomerFollowupQueries.ReminderPage> reminders(
      @RequestParam UUID schoolId,
      @RequestParam String throughOn,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return noStore(followupQueries.reminders(schoolId, throughOn, page, size));
  }

  @PostMapping(value = "/{id}/followups", consumes = "application/json")
  ResponseEntity<CustomerFollowupQueries.Followup> addFollowup(
      @PathVariable UUID id, @RequestBody CustomerFollowupCommands.FollowupCreate command) {
    return noStore(followupCommands.create(id, command));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
