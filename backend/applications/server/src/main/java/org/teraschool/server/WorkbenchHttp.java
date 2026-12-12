package org.teraschool.server;

import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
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
}
