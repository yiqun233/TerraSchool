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
  private final GoodsOrders goodsOrders;
  private final GoodsOrderQueries goodsQueries;
  private final PriceCorrections priceCorrections;
  private final ClassEnrollmentBatches classBatches;
  private final ClassBatchCollections classCollections;
  private final EnrollmentInsights insights;

  EnrollmentHttp(
      EnrollmentQueries queries,
      EnrollmentCommands commands,
      TeachingCommands teaching,
      SettlementQueries settlement,
      GroupTrainingQueries groupQueries,
      GroupTrainingCommands groupCommands,
      GoodsOrders goodsOrders,
      GoodsOrderQueries goodsQueries,
      PriceCorrections priceCorrections,
      ClassEnrollmentBatches classBatches,
      ClassBatchCollections classCollections,
      EnrollmentInsights insights) {
    this.queries = queries;
    this.commands = commands;
    this.teaching = teaching;
    this.settlement = settlement;
    this.groupQueries = groupQueries;
    this.groupCommands = groupCommands;
    this.goodsOrders = goodsOrders;
    this.goodsQueries = goodsQueries;
    this.priceCorrections = priceCorrections;
    this.classBatches = classBatches;
    this.classCollections = classCollections;
    this.insights = insights;
  }

  /** 一次选多个班：逐班建立独立报名，后续逐班收款与进班。 */
  @PostMapping(value = "/api/enrollment/class-batches", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ClassEnrollmentBatches.ClassBatchView createClassBatch(
      @RequestBody ClassEnrollmentBatches.CreateClassBatch command) {
    return classBatches.create(command);
  }

  @GetMapping("/api/enrollment/class-batches")
  ClassEnrollmentBatches.ClassBatchPage classBatchList(
      @RequestParam UUID schoolId,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return classBatches.list(schoolId, from, to, page, size);
  }

  @GetMapping("/api/enrollment/class-batches/{batchId}")
  ClassEnrollmentBatches.ClassBatchView classBatchDetail(@PathVariable UUID batchId) {
    return classBatches.detail(batchId);
  }

  /** 逐班收费：为批次内每条独立报名分别登记收款并分配。 */
  @PostMapping(
      value = "/api/enrollment/class-batches/{batchId}/collections",
      consumes = "application/json")
  java.util.List<ClassBatchCollections.CollectResult> collectClassBatch(
      @PathVariable UUID batchId, @RequestBody ClassBatchCollections.CollectClassBatch command) {
    return classCollections.collect(batchId, command);
  }

  /** 报名费用与课程明细分列视图：课程、服务费、附加费、优惠、已收与余额。 */
  @GetMapping("/api/enrollment/enrollments/{id}/fee-breakdown")
  EnrollmentInsights.FeeBreakdown feeBreakdown(@PathVariable UUID id) {
    return insights.feeBreakdown(id);
  }

  @GetMapping(value = "/api/enrollment/fee-breakdown/export", produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> exportFeeBreakdown(@RequestParam UUID schoolId) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"enrollment-fee-breakdown.csv\"")
        .body(insights.feeBreakdownCsv(schoolId));
  }

  /** 报名轨迹时间线：创建、审核、改价、收款、分配、退款、转班、反审核、合同与优惠核销。 */
  @GetMapping("/api/enrollment/enrollments/{id}/trace")
  EnrollmentInsights.EnrollmentTrace trace(
      @PathVariable UUID id,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to) {
    return insights.trace(id, from, to);
  }

  @GetMapping(
      value = "/api/enrollment/enrollments/{id}/trace/export",
      produces = "text/csv; charset=UTF-8")
  org.springframework.http.ResponseEntity<String> exportTrace(
      @PathVariable UUID id,
      @RequestParam(defaultValue = "") String from,
      @RequestParam(defaultValue = "") String to) {
    return org.springframework.http.ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=\"enrollment-trace.csv\"")
        .body(insights.traceCsv(id, from, to));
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
  @PostMapping(
      value = "/api/enrollment/group-payments/{paymentId}/return-limit",
      consumes = "application/json")
  java.util.Map<String, Boolean> confirmGroupLimit(
      @PathVariable UUID paymentId,
      @RequestBody org.teraschool.enrollment.api.GroupTrainingCommands.GroupReturnLimit command) {
    groupCommands.confirmReturnLimit(paymentId, command);
    return java.util.Map.of("confirmed", true);
  }

  @GetMapping("/api/enrollment/classes/{classId}/group-return-preview")
  java.util.List<org.teraschool.enrollment.api.GroupTrainingQueries.GroupReturnSource>
      groupReturnPreview(
          @PathVariable UUID classId,
          @RequestParam UUID enrollmentId,
          @RequestParam String amount) {
    return groupQueries.groupReturnPreview(classId, enrollmentId, amount);
  }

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

  // ------------------------------------------------------------ 报名商品明细

  /** 报名商品明细：加购时冻结名称与单价，金额不并入报名净应收与服务费。 */
  @GetMapping("/api/enrollment/enrollments/{id}/goods-items")
  java.util.List<GoodsOrders.GoodsItemView> goodsItems(@PathVariable UUID id) {
    return goodsQueries.items(id);
  }

  /** 商品消费登记与审核流水。 */
  @GetMapping("/api/enrollment/enrollments/{id}/goods-consumptions")
  java.util.List<GoodsOrders.GoodsConsumptionView> goodsConsumptions(@PathVariable UUID id) {
    return goodsQueries.consumptions(id);
  }

  /** 加购商品：只写商品明细，不动报名应收；后续按项目收款与退款。 */
  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/goods-items",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  GoodsOrders.GoodsItemView addGoodsItem(
      @PathVariable UUID id, @RequestBody GoodsOrders.AddGoodsItem command) {
    return goodsOrders.addItem(id, command);
  }

  /** 按项目收款：只累加该项目已收金额。 */
  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/goods-payments",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  GoodsOrders.GoodsItemView recordGoodsPayment(
      @PathVariable UUID id, @RequestBody GoodsOrders.RecordGoodsPayment command) {
    return goodsOrders.recordPayment(id, command);
  }

  /** 按项目退款：仅可退项目且不超已收未退，受财务锁月约束。 */
  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/goods-refunds",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  GoodsOrders.GoodsItemView refundGoodsItem(
      @PathVariable UUID id, @RequestBody GoodsOrders.RefundGoodsItem command) {
    return goodsOrders.refundItem(id, command);
  }

  /** 商品消费登记：待审状态，审核通过才计入已消费。 */
  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/goods-consumptions",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  GoodsOrders.GoodsConsumptionView registerGoodsConsumption(
      @PathVariable UUID id, @RequestBody GoodsOrders.GoodsConsumptionRegister command) {
    return goodsOrders.registerConsumption(id, command);
  }

  /** 商品消费审核：登记人不能审核自己提交的消费。 */
  @PostMapping(
      value = "/api/enrollment/goods-consumptions/{id}/review",
      consumes = "application/json")
  GoodsOrders.GoodsConsumptionView reviewGoodsConsumption(
      @PathVariable UUID id, @RequestBody GoodsOrders.GoodsConsumptionReview command) {
    return goodsOrders.reviewConsumption(id, command);
  }

  // ------------------------------------------------------------ 原售价纠错

  /** 原售价纠错历史：留操作人、原因与前后值。 */
  @GetMapping("/api/enrollment/enrollments/{id}/price-corrections")
  java.util.List<PriceCorrections.PriceCorrectionView> priceCorrections(@PathVariable UUID id) {
    return priceCorrections.corrections(id);
  }

  /** 更正课程行原价与整单优惠：差额回记原报名月，跨期锁月直接拒绝。 */
  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/price-corrections",
      consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  PriceCorrections.PriceCorrectionView correctPrice(
      @PathVariable UUID id, @RequestBody PriceCorrections.CorrectEnrollmentPrice command) {
    return priceCorrections.correct(id, command);
  }
}
