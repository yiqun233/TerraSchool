package org.teraschool.server;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.servicerecords.api.*;

/** 学员服务记录的 HTTP 适配：访谈、考试与成绩、续费意愿，授权与校验在应用服务内。 */
@RestController
@RequestMapping(produces = "application/json")
class ServiceRecordsHttp {
  private final InterviewQueries interviews;
  private final InterviewCommands interviewCommands;
  private final ExamQueries exams;
  private final ExamCommands examCommands;
  private final RenewalQueries renewals;
  private final RenewalCommands renewalCommands;
  private final ServiceRecordDirectory directory;

  ServiceRecordsHttp(
      InterviewQueries interviews,
      InterviewCommands interviewCommands,
      ExamQueries exams,
      ExamCommands examCommands,
      RenewalQueries renewals,
      RenewalCommands renewalCommands,
      ServiceRecordDirectory directory) {
    this.interviews = interviews;
    this.interviewCommands = interviewCommands;
    this.exams = exams;
    this.examCommands = examCommands;
    this.renewals = renewals;
    this.renewalCommands = renewalCommands;
    this.directory = directory;
  }

  @GetMapping("/api/service-records/classes")
  java.util.List<ServiceRecordDirectory.ClassOption> classes(@RequestParam UUID schoolId) {
    return directory.classes(schoolId);
  }

  @GetMapping("/api/service-records/interviews")
  InterviewQueries.InterviewPage interviews(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) UUID studentId,
      @RequestParam(required = false) UUID classId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(required = false) UUID createdBy,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return interviews.list(
        schoolId, studentId, classId, blank(from), blank(to), createdBy, blank(status), page, size);
  }

  @PostMapping(value = "/api/service-records/interviews", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  InterviewQueries.InterviewView createInterview(@RequestBody InterviewCommands.Create command) {
    return interviewCommands.create(command);
  }

  @GetMapping("/api/service-records/interviews/{id}")
  InterviewQueries.InterviewView interview(@PathVariable UUID id) {
    return interviews.get(id);
  }

  @PutMapping(value = "/api/service-records/interviews/{id}", consumes = "application/json")
  InterviewQueries.InterviewView updateInterview(
      @PathVariable UUID id, @RequestBody InterviewCommands.Update command) {
    return interviewCommands.update(id, command);
  }

  @PostMapping(value = "/api/service-records/interviews/{id}/submit", consumes = "application/json")
  InterviewQueries.InterviewView submitInterview(
      @PathVariable UUID id, @RequestBody VersionInput input) {
    return interviewCommands.submit(id, version(input));
  }

  @PostMapping(value = "/api/service-records/interviews/{id}/revise", consumes = "application/json")
  InterviewQueries.InterviewView reviseInterview(
      @PathVariable UUID id, @RequestBody InterviewCommands.Revise command) {
    return interviewCommands.revise(id, command);
  }

  @GetMapping("/api/service-records/interviews/{id}/revisions")
  java.util.List<InterviewQueries.InterviewRevisionView> interviewRevisions(@PathVariable UUID id) {
    return interviews.revisions(id);
  }

  @GetMapping("/api/service-records/exams")
  ExamQueries.ExamPage exams(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return exams.list(schoolId, blank(status), blank(from), blank(to), page, size);
  }

  @PostMapping(value = "/api/service-records/exams", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ExamQueries.ExamView createExam(@RequestBody ExamCommands.Create command) {
    return examCommands.create(command);
  }

  @GetMapping("/api/service-records/exams/{id}")
  ExamQueries.ExamDetail exam(@PathVariable UUID id) {
    return exams.detail(id);
  }

  @PutMapping(value = "/api/service-records/exams/{id}", consumes = "application/json")
  ExamQueries.ExamView updateExam(@PathVariable UUID id, @RequestBody ExamCommands.Update command) {
    return examCommands.update(id, command);
  }

  @PostMapping(value = "/api/service-records/exams/{id}/publish", consumes = "application/json")
  ExamQueries.ExamView publishExam(@PathVariable UUID id, @RequestBody VersionInput input) {
    return examCommands.publish(id, version(input));
  }

  @PostMapping(value = "/api/service-records/exams/{id}/results", consumes = "application/json")
  ExamQueries.ExamParticipantView recordResult(
      @PathVariable UUID id, @RequestBody ExamCommands.ResultInput input) {
    return examCommands.recordResult(id, input);
  }

  @PostMapping(
      value = "/api/service-records/exams/{id}/results/publish",
      consumes = "application/json")
  ExamQueries.ExamView publishResults(@PathVariable UUID id, @RequestBody VersionInput input) {
    return examCommands.publishResults(id, version(input));
  }

  @GetMapping("/api/service-records/exams/{id}/stats")
  ExamQueries.ExamStats examStats(@PathVariable UUID id) {
    return exams.stats(id);
  }

  @GetMapping("/api/service-records/renewals")
  RenewalQueries.RenewalPage renewals(
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) UUID studentId,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "") String level,
      @RequestParam(defaultValue = "") String dueBefore,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return renewals.list(
        schoolId, studentId, blank(status), blank(level), blank(dueBefore), page, size);
  }

  @PostMapping(value = "/api/service-records/renewals", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  RenewalQueries.RenewalView createRenewal(@RequestBody RenewalCommands.Create command) {
    return renewalCommands.create(command);
  }

  @GetMapping("/api/service-records/renewals/{id}")
  RenewalQueries.RenewalView renewal(@PathVariable UUID id) {
    return renewals.get(id);
  }

  @PutMapping(value = "/api/service-records/renewals/{id}", consumes = "application/json")
  RenewalQueries.RenewalView updateRenewal(
      @PathVariable UUID id, @RequestBody RenewalCommands.Update command) {
    return renewalCommands.update(id, command);
  }

  @PostMapping(value = "/api/service-records/renewals/{id}/handoff", consumes = "application/json")
  RenewalQueries.RenewalView handoffRenewal(
      @PathVariable UUID id, @RequestBody RenewalCommands.Handoff command) {
    return renewalCommands.handoff(id, command);
  }

  private static String blank(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static long version(VersionInput input) {
    if (input == null || input.expectedVersion() == null)
      throw new IllegalArgumentException("需要版本号");
    return input.expectedVersion();
  }

  record VersionInput(Long expectedVersion) {}
}
