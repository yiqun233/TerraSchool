package org.teraschool.server;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.approval.api.*;

/** 审批策略、审批单、工作台与审计查询的 HTTP 适配；授权与校验都在应用服务内完成。 */
@RestController
@RequestMapping(produces = "application/json")
class ApprovalHttp {
  private final ApprovalQueries queries;
  private final ApprovalCommands commands;
  private final ApprovalWorkbenchQueries workbenchQueries;
  private final ApprovalWorkbenchCommands workbenchCommands;

  ApprovalHttp(
      ApprovalQueries queries,
      ApprovalCommands commands,
      ApprovalWorkbenchQueries workbenchQueries,
      ApprovalWorkbenchCommands workbenchCommands) {
    this.queries = queries;
    this.commands = commands;
    this.workbenchQueries = workbenchQueries;
    this.workbenchCommands = workbenchCommands;
  }

  @GetMapping("/api/approval/capabilities")
  ApprovalCapabilities capabilities() {
    return queries.capabilities();
  }

  /** 审批类型配置能力：查看/维护/预览分别授权，学校清单取并集。 */
  @GetMapping("/api/approval/config-capabilities")
  ApprovalConfigCapabilities configCapabilities() {
    return queries.configCapabilities();
  }

  @GetMapping("/api/approval/policies")
  List<ApprovalPolicyView> policies(@RequestParam UUID schoolId) {
    return queries.policies(schoolId);
  }

  @GetMapping("/api/approval/approvers")
  List<ApprovalApproverOption> approvers(
      @RequestParam UUID schoolId, @RequestParam(defaultValue = "") String search) {
    return queries.approvers(schoolId, search);
  }

  /** 审批类型目录：内置动作 + 显示名/说明/业务域/启停。 */
  @GetMapping("/api/approval/types")
  List<ApprovalTypeView> types(@RequestParam UUID schoolId) {
    return queries.types(schoolId);
  }

  /** 审批类型维护：显示名、说明、业务域与启停，带版本号与幂等号。 */
  @PostMapping(value = "/api/approval/types", consumes = "application/json")
  ApprovalTypeView upsertType(@RequestBody UpsertApprovalType command) {
    return commands.upsertType(command);
  }

  /** 路径预览：按金额与部门判断这类单子会命中哪些节点。 */
  @GetMapping("/api/approval/preview")
  ApprovalPathPreview preview(
      @RequestParam UUID schoolId,
      @RequestParam String action,
      @RequestParam(required = false) String amount,
      @RequestParam(required = false) UUID departmentId,
      @RequestParam(required = false) String total,
      @RequestParam(required = false) String hours,
      @RequestParam(required = false) String days,
      @RequestParam(required = false) String rate) {
    var risk = new java.util.HashMap<String, java.math.BigDecimal>();
    risk.put("TOTAL", money(total, "累计金额"));
    risk.put("HOURS", money(hours, "累计课时"));
    risk.put("DAYS", money(days, "天数"));
    risk.put("RATE", money(rate, "折后比例"));
    risk.values().removeIf(java.util.Objects::isNull);
    return queries.previewPath(schoolId, action, money(amount, "金额"), departmentId, risk);
  }

  /** 影响预览：该类型当前在途审批单数、涉及金额与学校清单。 */
  @GetMapping("/api/approval/impact")
  ApprovalImpact impact(@RequestParam String action) {
    return queries.impact(action);
  }

  /** 节点部门范围候选：同校启用中的部门。 */
  @GetMapping("/api/approval/departments")
  List<ApprovalDepartmentOption> departments(@RequestParam UUID schoolId) {
    return queries.departments(schoolId);
  }

  @GetMapping("/api/approval/requests")
  List<ApprovalRequestView> requests(
      @RequestParam UUID schoolId, @RequestParam(defaultValue = "") String status) {
    return queries.requests(schoolId, status);
  }

  /** 我的申请 / 待我审批 / 我已审批 / 全量，统一筛选。 */
  @GetMapping("/api/approval/workbench")
  ApprovalWorkbenchPage workbench(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "MINE") String box,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String applicant,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int offset,
      @RequestParam(defaultValue = "50") int limit) {
    return workbenchQueries.workbench(
        new ApprovalWorkbenchFilter(
            schoolId,
            box,
            action,
            status,
            applicant,
            date(from, "起始日期"),
            date(to, "结束日期"),
            offset,
            limit));
  }

  /** 单张审批单的时间线：提交、各节点（含耗时与转交）、通过/驳回与审计动作。 */
  @GetMapping("/api/approval/requests/{id}/timeline")
  ApprovalTimeline timeline(@PathVariable UUID id) {
    return workbenchQueries.timeline(id);
  }

  /** 待我审批且未读的数量，用于导航角标。 */
  @GetMapping("/api/approval/coverage-warnings")
  List<String> coverageWarnings(@RequestParam UUID schoolId) {
    return workbenchQueries.coverageWarnings(schoolId);
  }

  @GetMapping("/api/approval/unread")
  ApprovalUnread unread() {
    return workbenchQueries.unread();
  }

  @PostMapping("/api/approval/requests/{id}/read")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void markRead(@PathVariable UUID id) {
    workbenchCommands.markRead(id);
  }

  @GetMapping("/api/approval/events")
  ApprovalEventPage events(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) UUID requestId,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(defaultValue = "0") int offset,
      @RequestParam(defaultValue = "50") int limit) {
    return workbenchQueries.events(
        new ApprovalEventFilter(
            schoolId, requestId, action, date(from, "起始日期"), date(to, "结束日期"), offset, limit));
  }

  @GetMapping(value = "/api/approval/requests/export.csv", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportRequests(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "ALL") String box,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String applicant,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(
        "approval-requests.csv",
        workbenchQueries.exportRequests(
            new ApprovalWorkbenchFilter(
                schoolId,
                box,
                action,
                status,
                applicant,
                date(from, "起始日期"),
                date(to, "结束日期"),
                0,
                0)));
  }

  @GetMapping(value = "/api/approval/events/export.csv", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportEvents(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) UUID requestId,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    return csv(
        "approval-events.csv",
        workbenchQueries.exportEvents(
            new ApprovalEventFilter(
                schoolId, requestId, action, date(from, "起始日期"), date(to, "结束日期"), 0, 0)));
  }

  @GetMapping("/api/approval/promotion-rule")
  PromotionApprovalRuleView promotionRule(@RequestParam UUID schoolId) {
    return workbenchQueries.promotionRule(schoolId);
  }

  /** 优惠核销审批阈值：优惠额达到阈值、或要求券/活动时，先审批后核销。 */
  @PostMapping(value = "/api/approval/promotion-rule", consumes = "application/json")
  PromotionApprovalRuleView upsertPromotionRule(@RequestBody UpsertPromotionApprovalRule command) {
    return workbenchCommands.upsertPromotionRule(command);
  }

  @GetMapping("/api/approval/policy-revisions")
  List<PolicyRevision> revisions(@RequestParam UUID schoolId) {
    return commands.revisions(schoolId);
  }

  @PostMapping("/api/approval/policy-revisions/{id}/publish")
  void publishRevision(@PathVariable UUID id) {
    commands.publishRevision(id);
  }

  @PostMapping(value = "/api/approval/policy-revisions/{id}/review", consumes = "application/json")
  void reviewPolicy(@PathVariable UUID id, @RequestBody PolicyRevision.Decision decision) {
    commands.reviewPolicy(id, decision);
  }

  /** 维护某学校某动作的审批策略；金额低于 freeBelow 免审批。 */
  @PostMapping(value = "/api/approval/policies", consumes = "application/json")
  ApprovalPolicyView upsertPolicy(@RequestBody UpsertPolicy command) {
    return commands.upsertPolicy(command);
  }

  @PostMapping(value = "/api/approval/requests", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  ApprovalRequestView request(@RequestBody CreateApprovalRequest command) {
    return commands.request(command);
  }

  /** 审批决定：申请人不能审批自己的单据。 */
  @PostMapping(value = "/api/approval/requests/{id}/decide", consumes = "application/json")
  ApprovalRequestView decide(@PathVariable UUID id, @RequestBody DecideApproval command) {
    return commands.decide(id, command);
  }

  /** 申请人可撤回仍待审且版本匹配的审批单。 */
  @PostMapping(value = "/api/approval/requests/{id}/withdraw", consumes = "application/json")
  ApprovalRequestView withdraw(@PathVariable UUID id, @RequestBody WithdrawApproval command) {
    return commands.withdraw(id, command.expectedVersion());
  }

  record WithdrawApproval(long expectedVersion) {}

  @PostMapping(value = "/api/approval/requests/{id}/expire", consumes = "application/json")
  ApprovalRequestView expire(@PathVariable UUID id, @RequestBody ExpireApproval command) {
    return commands.expire(id, command.expectedVersion(), command.reason());
  }

  record ExpireApproval(long expectedVersion, String reason) {}

  @PostMapping(value = "/api/approval/requests/{id}/reassign-stage", consumes = "application/json")
  ApprovalRequestView reassignStage(
      @PathVariable UUID id, @RequestBody ReassignApprovalStage command) {
    return commands.reassignStage(id, command);
  }

  private static ResponseEntity<String> csv(String filename, String body) {
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
        .body(body);
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) return null;
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException(label + "格式应为 yyyy-MM-dd");
    }
  }

  private static java.math.BigDecimal money(String value, String label) {
    if (value == null || value.isBlank()) return null;
    try {
      return new java.math.BigDecimal(value.trim());
    } catch (NumberFormatException error) {
      throw new IllegalArgumentException(label + "格式无效");
    }
  }

  @GetMapping("/api/approval/discount-roles")
  List<DiscountTerms.DiscountRole> discountRoles(@RequestParam UUID schoolId) {
    return queries.discountRoles(schoolId);
  }
}
