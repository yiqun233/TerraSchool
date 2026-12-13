package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.LessonReminderOperations;
import org.teraschool.teaching.api.LessonReminderOperations.ReminderRunResult;
import org.teraschool.teaching.api.LessonReminders;
import org.teraschool.teaching.api.LessonReminders.*;

/** 逐人上课提醒的配置与手工补发端点（EX10-01）。 */
@RestController
@RequestMapping(value = "/api/teaching/lesson-reminders", produces = "application/json")
class LessonReminderHttp {
  private final LessonReminders settings;
  private final LessonReminderOperations operations;

  LessonReminderHttp(LessonReminders settings, LessonReminderOperations operations) {
    this.settings = settings;
    this.operations = operations;
  }

  /** 本校全部提醒配置，按学员与家长排列。 */
  @GetMapping
  List<ReminderSettingView> settings(@RequestParam UUID schoolId) {
    return settings.settings(schoolId);
  }

  /** 选家长配置时的候选监护人，只含与该学员仍有有效监护关系的家长。 */
  @GetMapping("/guardians")
  List<GuardianOption> guardians(@RequestParam UUID schoolId, @RequestParam UUID studentId) {
    return settings.guardians(schoolId, studentId);
  }

  /** 新增一条学员或家庭维度的提醒配置；同一对象重复新增返回 409。 */
  @PostMapping(consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  ReminderSettingView save(@RequestBody SaveReminderSetting command) {
    return settings.save(command);
  }

  /** 调整提前量或开关；须带期望版本，版本落后返回 409。 */
  @PutMapping(value = "/{id}", consumes = "application/json")
  ReminderSettingView update(@PathVariable UUID id, @RequestBody UpdateReminderSetting command) {
    return settings.update(id, command);
  }

  /** 手工补发一次：只补已到提醒时点且尚未生成的提醒，重复调用不重复发。 */
  @PostMapping("/run")
  @ResponseStatus(HttpStatus.CREATED)
  ReminderRunResult run(@RequestParam UUID schoolId, @RequestParam UUID requestId) {
    return operations.run(schoolId, requestId);
  }
}
