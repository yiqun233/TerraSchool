package org.teraschool.server;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;
import org.teraschool.enrollment.api.*;
import org.teraschool.teaching.api.OneOnOneClass;
import org.teraschool.teaching.api.TeachingCommands;

/** 报名与应收的 HTTP 适配：授权、快照、幂等与审核规则都在应用服务内。 */
@RestController
@RequestMapping(produces = "application/json")
class EnrollmentHttp {
  private static final Logger log = LoggerFactory.getLogger(EnrollmentHttp.class);

  private final EnrollmentQueries queries;
  private final EnrollmentCommands commands;
  private final TeachingCommands teaching;
  private final SettlementQueries settlement;
  private final GroupTrainingQueries groupQueries;
  private final GroupTrainingCommands groupCommands;

  EnrollmentHttp(
      EnrollmentQueries queries,
      EnrollmentCommands commands,
      TeachingCommands teaching,
      SettlementQueries settlement,
      GroupTrainingQueries groupQueries,
      GroupTrainingCommands groupCommands) {
    this.queries = queries;
    this.commands = commands;
    this.teaching = teaching;
    this.settlement = settlement;
    this.groupQueries = groupQueries;
    this.groupCommands = groupCommands;
  }

  @GetMapping("/api/enrollment/capabilities")
  EnrollmentCapabilities capabilities() {
    return queries.capabilities();
  }

  @GetMapping("/api/enrollment/enrollments")
  EnrollmentPage list(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return queries.list(schoolId, status, page, size);
  }

  @GetMapping("/api/enrollment/reports/consultant-performance")
  java.util.List<EnrollmentQueries.ConsultantPerformance> consultantPerformance(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to) {
    return queries.consultantPerformance(schoolId, from, to);
  }

  @GetMapping("/api/enrollment/schools/{schoolId}/campuses")
  java.util.List<EnrollmentQueries.CampusOption> campuses(@PathVariable UUID schoolId) {
    return queries.campuses(schoolId);
  }

  @GetMapping("/api/enrollment/schools/{schoolId}/consultants")
  java.util.List<EnrollmentQueries.ConsultantOption> consultants(@PathVariable UUID schoolId) {
    return queries.consultants(schoolId);
  }

  @GetMapping("/api/enrollment/enrollments/{id}")
  EnrollmentView detail(@PathVariable UUID id) {
    return queries.detail(id);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/service-fee-items")
  java.util.List<ServiceFeeItemView> serviceFeeItems(@PathVariable UUID id) {
    return queries.serviceFeeItems(id);
  }

  /** 报名只提交学员与价格版本；单价与课时由服务端从价格快照读取。 */
  @PostMapping(value = "/api/enrollment/enrollments", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  EnrollmentView create(@RequestBody CreateEnrollment command) {
    return commands.create(command);
  }

  /** 多产品报名在一个事务内全部创建或全部回滚。 */
  @PostMapping(value = "/api/enrollment/enrollments/batch", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  EnrollmentBatch createBatch(@RequestBody CreateEnrollmentBatch command) {
    return commands.createBatch(command);
  }

  /** 登记一次性减免：只写金额与原因，不承担优惠券/阶梯折扣等规则计算。 */
  @PostMapping(value = "/api/enrollment/enrollments/{id}/discounts", consumes = "application/json")
  EnrollmentView discount(@PathVariable UUID id, @RequestBody ApplyDiscount command) {
    return commands.applyDiscount(id, command);
  }

  /** 经审批的报名金额或服务费减款；原收款、消费和退款事实保持只追加。 */
  @PostMapping(value = "/api/enrollment/enrollments/{id}/reductions", consumes = "application/json")
  EnrollmentView reduce(@PathVariable UUID id, @RequestBody ApplyReduction command) {
    return commands.applyReduction(id, command);
  }

  /** 经批准后将报名期限延至申请单中明确的日期。 */
  @PostMapping(value = "/api/enrollment/enrollments/{id}/defer", consumes = "application/json")
  EnrollmentView defer(@PathVariable UUID id, @RequestBody DeferEnrollment command) {
    return commands.defer(id, command);
  }

  /** 报名 CSV 导出：按学校，导出写审计。 */
  @GetMapping(value = "/api/enrollment/enrollments/export", produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> export(@RequestParam UUID schoolId) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"enrollments.csv\"")
        .body(queries.exportCsv(schoolId));
  }

  /** 审核是独立动作与独立权限，不能靠修改接口设置状态。 */
  @PostMapping(value = "/api/enrollment/enrollments/{id}/approve", consumes = "application/json")
  EnrollmentView approve(@PathVariable UUID id, @RequestBody EnrollmentVersion command) {
    var view = commands.approve(id, command);
    // 一对一产品：审核通过后自动建班并进班。建班失败不阻塞审核，报名仍可在报到处一键重试。
    if (view.oneOnOne()) {
      try {
        teaching.createOneOnOneClass(view.id(), new OneOnOneClass(UUID.randomUUID(), null, null));
      } catch (RuntimeException error) {
        log.warn("auto one-on-one class failed for enrollment {}", id, error);
      }
    }
    return view;
  }

  /** 结算试算：只读预览模式 4/5 的实际单价、实际费用、剩余应收与尾差，不落任何账。 */
  @GetMapping("/api/enrollment/enrollments/{id}/settlement-preview")
  SettlementPreview settlementPreview(
      @PathVariable UUID id, @RequestParam(defaultValue = "4") String mode) {
    return settlement.settlementPreview(id, mode);
  }

  /** 退课时后留下的结算调整流水：一次退款一条，用于追溯调整前后金额与尾差。 */
  @GetMapping("/api/enrollment/enrollments/{id}/settlement-adjustments")
  java.util.List<SettlementAdjustmentView> settlementAdjustments(@PathVariable UUID id) {
    return settlement.settlementAdjustments(id);
  }

  /** 团培付款单列表：默认不带分摊明细，避免班级页一次拉全量。 */
  @GetMapping("/api/enrollment/classes/{id}/group-payments")
  java.util.List<GroupPaymentView> groupPayments(@PathVariable UUID id) {
    return groupQueries.groupPayments(id);
  }

  /** 登记团体付款：金额必须大于零，可选关联收款单；分摊按人数或课时立即生成。 */
  @PostMapping(value = "/api/enrollment/classes/{id}/group-payments", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  GroupPaymentView recordGroupPayment(
      @PathVariable UUID id, @RequestBody RecordGroupPayment command) {
    return groupCommands.recordGroupPayment(id, command);
  }

  /** 成员变动后手工重算分摊：整体替换旧明细，不自动改账。 */
  @PostMapping(
      value = "/api/enrollment/group-payments/{paymentId}/reallocate",
      consumes = "application/json")
  GroupPaymentView reallocateGroupPayment(
      @PathVariable UUID paymentId, @RequestBody ReallocateGroupPayment command) {
    return groupCommands.reallocateGroupPayment(paymentId, command);
  }

  @GetMapping("/api/enrollment/group-payments/{paymentId}/allocations")
  java.util.List<GroupAllocationView> groupAllocations(@PathVariable UUID paymentId) {
    return groupQueries.groupAllocations(paymentId);
  }

  /** 影响预览：只看重算后每人多少，不写库；成员退出或转入时先看再决定。 */
  @GetMapping("/api/enrollment/group-payments/{paymentId}/impact")
  GroupImpactPreview groupImpact(
      @PathVariable UUID paymentId, @RequestParam(defaultValue = "HEADCOUNT") String method) {
    return groupQueries.groupImpact(paymentId, method);
  }

  /** 反审核：仅未产生资金占用、预占、进班与课次消费的报名可回退到待审核。 */
  @PostMapping(value = "/api/enrollment/enrollments/{id}/unapprove", consumes = "application/json")
  EnrollmentView unapprove(@PathVariable UUID id, @RequestBody UnapproveEnrollment command) {
    return commands.unapprove(id, command);
  }
}
