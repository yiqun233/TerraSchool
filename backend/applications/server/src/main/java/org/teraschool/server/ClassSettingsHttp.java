package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.teaching.api.ClassAdvisorOperations;
import org.teraschool.teaching.api.ClassSettingsOperations;

/** 班级设置的 HTTP 适配：基本信息、续期、名册统计、成员历史、课程计划、教师候选与重新开班。 */
@RestController
@RequestMapping(produces = "application/json")
class ClassSettingsHttp {
  private final ClassSettingsOperations settings;
  private final ClassAdvisorOperations advisors;

  ClassSettingsHttp(ClassSettingsOperations settings, ClassAdvisorOperations advisors) {
    this.settings = settings;
    this.advisors = advisors;
  }

  @PostMapping(value = "/api/teaching/classes/{id}/advisor", consumes = "application/json")
  ClassAdvisorOperations.ClassAdvisorView assignAdvisor(
      @PathVariable UUID id, @RequestBody ClassAdvisorOperations.AssignClassAdvisor command) {
    return advisors.assignAdvisor(id, command);
  }

  @GetMapping("/api/teaching/classes/{id}/settings")
  ClassSettingsOperations.ClassSettingsView classSettings(@PathVariable UUID id) {
    return settings.classSettings(id);
  }

  @PutMapping(value = "/api/teaching/classes/{id}/settings", consumes = "application/json")
  ClassSettingsOperations.ClassSettingsView updateClassSettings(
      @PathVariable UUID id, @RequestBody ClassSettingsOperations.UpdateClassSettings command) {
    return settings.updateClassSettings(id, command);
  }

  @GetMapping("/api/teaching/classes/{id}/owner-options")
  List<ClassSettingsOperations.OwnerOption> ownerOptions(@PathVariable UUID id) {
    return settings.ownerOptions(id);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/extend-plan", consumes = "application/json")
  ClassSettingsOperations.ClassSettingsView extendPlan(
      @PathVariable UUID id, @RequestBody ClassSettingsOperations.ExtendClassPlan command) {
    return settings.extendClassPlan(id, command);
  }

  @PostMapping(value = "/api/teaching/classes/{id}/reopen", consumes = "application/json")
  ClassSettingsOperations.ClassSettingsView reopen(
      @PathVariable UUID id, @RequestBody ClassSettingsOperations.ReopenClass command) {
    return settings.reopenClass(id, command);
  }

  @GetMapping("/api/teaching/classes/{id}/roster-stats")
  ClassSettingsOperations.RosterStats rosterStats(@PathVariable UUID id) {
    return settings.rosterStats(id);
  }

  @GetMapping("/api/teaching/classes/{id}/member-history")
  ClassSettingsOperations.MemberHistoryPage memberHistory(
      @PathVariable UUID id,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return settings.memberHistory(id, page, size);
  }

  @GetMapping("/api/teaching/classes/{id}/cancel-impact")
  ClassSettingsOperations.CancelImpact cancelImpact(@PathVariable UUID id) {
    return settings.cancelImpact(id);
  }

  @GetMapping("/api/teaching/classes/{id}/curriculum-plan")
  List<ClassSettingsOperations.CurriculumPlanRow> curriculumPlan(@PathVariable UUID id) {
    return settings.curriculumPlan(id);
  }

  @PutMapping(value = "/api/teaching/classes/{id}/curriculum-plan", consumes = "application/json")
  List<ClassSettingsOperations.CurriculumPlanRow> saveCurriculumPlan(
      @PathVariable UUID id, @RequestBody ClassSettingsOperations.SaveCurriculumPlan command) {
    return settings.saveCurriculumPlan(id, command);
  }

  @GetMapping("/api/teaching/classes/{id}/teacher-candidates")
  List<ClassSettingsOperations.TeacherCandidate> teacherCandidates(@PathVariable UUID id) {
    return settings.teacherCandidates(id);
  }

  @PutMapping(
      value = "/api/teaching/classes/{id}/teacher-candidates",
      consumes = "application/json")
  List<ClassSettingsOperations.TeacherCandidate> saveTeacherCandidates(
      @PathVariable UUID id, @RequestBody ClassSettingsOperations.SaveTeacherCandidates command) {
    return settings.saveTeacherCandidates(id, command);
  }
}
