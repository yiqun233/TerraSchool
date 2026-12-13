package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.organization.api.Supervision;

/** 员工直属主管与团队查询；写入动作由服务层复核 EMPLOYEE_SUPERVISOR_MAINTAIN。 */
@RestController
@RequestMapping(produces = "application/json")
class SupervisionHttp {
  private final Supervision supervision;

  SupervisionHttp(Supervision supervision) {
    this.supervision = supervision;
  }

  @GetMapping("/api/organization/employees/{id}/supervisor")
  Supervision.SupervisorView supervisorOf(@PathVariable UUID id) {
    return supervision.supervisorOf(id);
  }

  @PostMapping(value = "/api/organization/employees/{id}/supervisor", consumes = "application/json")
  Supervision.SupervisorView setSupervisor(
      @PathVariable UUID id, @RequestBody Supervision.SetSupervisor input) {
    return supervision.setSupervisor(id, input);
  }

  @GetMapping("/api/organization/supervision/team")
  List<Supervision.TeamMemberView> team(
      @RequestParam UUID schoolId,
      @RequestParam UUID employeeId,
      @RequestParam(defaultValue = "true") boolean includeIndirect) {
    return supervision.teamOf(schoolId, employeeId, includeIndirect);
  }

  @GetMapping("/api/organization/supervision/team-member-ids")
  List<UUID> teamMemberIds(
      @RequestParam UUID schoolId,
      @RequestParam UUID accountId,
      @RequestParam(defaultValue = "true") boolean includeIndirect) {
    return supervision.teamMemberIds(schoolId, accountId, includeIndirect);
  }
}
