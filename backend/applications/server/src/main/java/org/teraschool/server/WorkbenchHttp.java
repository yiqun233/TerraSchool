package org.teraschool.server;

import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 统一工作台：岗位待办与批量办理入口，汇总口径由 WorkbenchService 统一决定。 */
@RestController
@RequestMapping(produces = "application/json")
class WorkbenchHttp {
  private final WorkbenchService workbench;

  WorkbenchHttp(WorkbenchService workbench) {
    this.workbench = workbench;
  }

  @GetMapping("/api/workbench")
  WorkbenchService.WorkbenchView view(@RequestParam UUID schoolId) {
    return workbench.view(schoolId);
  }

  /** 学习顾问工作台可选学校（学习顾问不一定有组织读取权限）。 */
  @GetMapping("/api/workbench/advisor/schools")
  java.util.List<WorkbenchService.AdvisorSchoolOption> advisorSchools() {
    return workbench.advisorSchools();
  }

  /** 分派候选人：本校在职且已绑定账号的员工。 */
  @GetMapping("/api/workbench/advisor/assignees")
  java.util.List<WorkbenchService.AdvisorAssignee> advisorAssignees(@RequestParam UUID schoolId) {
    return workbench.advisorAssignees(schoolId);
  }

  /** 学习顾问工作台：我的班级、专属学员与到期待办。 */
  @GetMapping("/api/workbench/advisor")
  WorkbenchService.AdvisorWorkbenchView advisor(@RequestParam UUID schoolId) {
    return workbench.advisor(schoolId);
  }

  /** 直属主管看板：本人与下属团队的待办、完成率与续费意愿。 */
  @GetMapping("/api/workbench/team")
  WorkbenchService.AdvisorTeamBoard team(@RequestParam UUID schoolId) {
    return workbench.team(schoolId);
  }

  /** 工作台分派：把学员或班级指派给学习顾问，幂等且写审计。 */
  @PostMapping(value = "/api/workbench/dispatch", consumes = "application/json")
  WorkbenchService.DispatchResult dispatch(@RequestBody WorkbenchService.DispatchRequest command) {
    return workbench.dispatch(command);
  }
}
