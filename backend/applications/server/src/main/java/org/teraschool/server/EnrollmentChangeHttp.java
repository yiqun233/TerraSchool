package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.enrollment.api.*;

/**
 * 报名变更的 HTTP 适配：报名更正、退班、延期与自选课一次性报价。
 *
 * <p>授权、事实校验、幂等与审计都在应用服务内完成，这里只做参数绑定。
 */
@RestController
@RequestMapping(produces = "application/json")
class EnrollmentChangeHttp {

  private final EnrollmentCorrections corrections;
  private final ClassWithdrawals withdrawals;
  private final DeferralRequests deferrals;
  private final CustomQuotes customQuotes;
  private final SuspensionRequests suspensions;

  EnrollmentChangeHttp(
      EnrollmentCorrections corrections,
      ClassWithdrawals withdrawals,
      DeferralRequests deferrals,
      CustomQuotes customQuotes,
      SuspensionRequests suspensions) {
    this.corrections = corrections;
    this.withdrawals = withdrawals;
    this.deferrals = deferrals;
    this.customQuotes = customQuotes;
    this.suspensions = suspensions;
  }

  /** 报名更正：日期、顾问、校区、备注与未产生事实前的课程课时。 */
  @PutMapping(value = "/api/enrollment/enrollments/{id}/corrections", consumes = "application/json")
  EnrollmentCorrections.CorrectionView correct(
      @PathVariable UUID id, @RequestBody EnrollmentCorrections.CorrectEnrollment command) {
    return corrections.correct(id, command);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/corrections")
  List<EnrollmentCorrections.CorrectionView> corrections(@PathVariable UUID id) {
    return corrections.corrections(id);
  }

  /** 退班申请：按班结束成员关系，执行后按既有退课时口径给出建议退费。 */
  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/class-withdrawals",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ClassWithdrawals.WithdrawalView requestWithdrawal(
      @PathVariable UUID id, @RequestBody ClassWithdrawals.RequestWithdrawal command) {
    return withdrawals.request(id, command);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/class-withdrawals")
  List<ClassWithdrawals.WithdrawalView> withdrawals(@PathVariable UUID id) {
    return withdrawals.withdrawals(id);
  }

  @PostMapping(
      value = "/api/enrollment/class-withdrawals/{id}/execute",
      consumes = "application/json")
  ClassWithdrawals.WithdrawalView executeWithdrawal(
      @PathVariable UUID id, @RequestBody ClassWithdrawals.ExecuteWithdrawal command) {
    return withdrawals.execute(id, command);
  }

  /** 延期申请：从当前有效期顺延，应用时消耗延期审批。 */
  @PostMapping(value = "/api/enrollment/enrollments/{id}/deferrals", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  DeferralRequests.DeferralView requestDeferral(
      @PathVariable UUID id, @RequestBody DeferralRequests.RequestDeferral command) {
    return deferrals.request(id, command);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/deferrals")
  List<DeferralRequests.DeferralView> deferrals(@PathVariable UUID id) {
    return deferrals.deferrals(id);
  }

  @PostMapping(value = "/api/enrollment/deferrals/{id}/apply", consumes = "application/json")
  DeferralRequests.DeferralView applyDeferral(
      @PathVariable UUID id, @RequestBody DeferralRequests.ApplyDeferral command) {
    return deferrals.apply(id, command);
  }

  /** 停课登记：按报名登记停课窗口，审批通过后生效并顺延有效期。 */
  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/suspensions",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  SuspensionRequests.SuspensionView requestSuspension(
      @PathVariable UUID id, @RequestBody SuspensionRequests.RequestSuspension command) {
    return suspensions.request(id, command);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/suspensions")
  List<SuspensionRequests.SuspensionView> suspensions(@PathVariable UUID id) {
    return suspensions.suspensions(id);
  }

  @PostMapping(value = "/api/enrollment/suspensions/{id}/apply", consumes = "application/json")
  SuspensionRequests.SuspensionView applySuspension(
      @PathVariable UUID id, @RequestBody SuspensionRequests.ApplySuspension command) {
    return suspensions.apply(id, command);
  }

  @PostMapping(value = "/api/enrollment/suspensions/{id}/resume", consumes = "application/json")
  SuspensionRequests.SuspensionView resumeSuspension(
      @PathVariable UUID id, @RequestBody SuspensionRequests.ResumeSuspension command) {
    return suspensions.resume(id, command);
  }

  @PostMapping(value = "/api/enrollment/suspensions/{id}/cancel", consumes = "application/json")
  SuspensionRequests.SuspensionView cancelSuspension(
      @PathVariable UUID id, @RequestBody SuspensionRequests.CancelSuspension command) {
    return suspensions.cancel(id, command);
  }

  /** 自选课一次性报价：先建草稿，确认后才可用于报名。 */
  @PostMapping(value = "/api/enrollment/custom-quotes", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  CustomQuotes.CustomQuoteView createCustomQuote(
      @RequestBody CustomQuotes.CreateCustomQuote command) {
    return customQuotes.create(command);
  }

  @PostMapping(value = "/api/enrollment/custom-quotes/{id}/confirm", consumes = "application/json")
  CustomQuotes.CustomQuoteView confirmCustomQuote(
      @PathVariable UUID id, @RequestBody CustomQuotes.ConfirmCustomQuote command) {
    return customQuotes.confirm(id, command);
  }

  @GetMapping("/api/enrollment/custom-quotes")
  List<CustomQuotes.CustomQuoteView> customQuotes(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) UUID studentId) {
    return customQuotes.quotes(schoolId, studentId);
  }
}
