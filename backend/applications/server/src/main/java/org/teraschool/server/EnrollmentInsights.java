package org.teraschool.server;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.funds.api.FundsQueries;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 报名费用明细与报名轨迹：只读报表模型。
 *
 * <p>两者都要同时读报名、资金、教务与审计事实，放在应用层组合，避免报名模块为了报表把可读域扩张到资金与审计表； 权限沿用 ENROLLMENT_READ，导出留痕写报名审计。
 */
@Service
class EnrollmentInsights {
  private static final String ACTION = "ENROLLMENT_READ";

  record CourseRow(
      String courseName,
      String hours,
      String amount,
      String cancelledHours,
      String cancelledAmount) {}

  record ServiceFeeRow(String name, String amount) {}

  record FeeBreakdown(
      UUID enrollmentId,
      String enrollmentNo,
      String studentName,
      String productName,
      String status,
      List<CourseRow> courses,
      List<ServiceFeeRow> serviceFees,
      String courseAmount,
      String serviceFeeAmount,
      String extraAmount,
      String discountAmount,
      String receivableAmount,
      String paidAmount,
      String balanceAmount,
      String legacyMappingNote) {
    public FeeBreakdown {
      courses = List.copyOf(courses);
      serviceFees = List.copyOf(serviceFees);
    }
  }

  record TraceEvent(
      String happenedAt,
      String category,
      String action,
      String label,
      String detail,
      String actor) {}

  record EnrollmentTrace(
      UUID enrollmentId, String enrollmentNo, String studentName, List<TraceEvent> events) {
    public EnrollmentTrace {
      events = List.copyOf(events);
    }
  }

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final EnrollmentAccess enrollments;
  private final FundsQueries funds;

  EnrollmentInsights(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      EnrollmentAccess enrollments,
      FundsQueries funds) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.enrollments = enrollments;
    this.funds = funds;
  }

  FeeBreakdown feeBreakdown(UUID enrollmentId) {
    var actor = actors.requireAction(ACTION);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          requireSchool(actor, enrollment.schoolId());
          var row =
              sql.fetchOne(
                  "select e.enrollment_no,e.product_name,e.status,e.service_fee,"
                      + " s.name as student_name from enrollment.enrollment e"
                      + " join archive.student s on s.tenant_id=e.tenant_id and s.id=e.student_id"
                      + " where e.id=?",
                  enrollmentId);
          var courses =
              sql.fetch(
                      "select cur.name as course_name,ec.hours,ec.amount,ec.cancelled_hours,"
                          + " ec.cancelled_amount from enrollment.enrollment_course ec"
                          + " left join product.curriculum cur"
                          + " on cur.tenant_id=ec.tenant_id and cur.id=ec.curriculum_id"
                          + " where ec.enrollment_id=? order by ec.created_at,ec.id",
                      enrollmentId)
                  .map(
                      item ->
                          new CourseRow(
                              item.get("course_name", String.class),
                              money(item.get("hours", BigDecimal.class)),
                              money(item.get("amount", BigDecimal.class)),
                              money(item.get("cancelled_hours", BigDecimal.class)),
                              money(item.get("cancelled_amount", BigDecimal.class))));
          var serviceFees =
              sql.fetch(
                      "select name,amount from enrollment.service_fee_item"
                          + " where enrollment_id=? order by name,id",
                      enrollmentId)
                  .map(
                      item ->
                          new ServiceFeeRow(
                              item.get("name", String.class),
                              money(item.get("amount", BigDecimal.class))));
          var extra =
              sql.fetchOne(
                      "select coalesce(sum(amount),0) as total from enrollment.extra_consumption"
                          + " where enrollment_id=? and status='APPROVED'",
                      enrollmentId)
                  .get("total", BigDecimal.class);
          var paid =
              funds.allocations(enrollmentId).stream()
                  .filter(allocation -> "ACTIVE".equals(allocation.status()))
                  .map(allocation -> new BigDecimal(allocation.amount()))
                  .reduce(BigDecimal.ZERO, BigDecimal::add)
                  .setScale(2, java.math.RoundingMode.HALF_UP);
          var courseTotal =
              courses.stream()
                  .map(item -> new BigDecimal(item.amount() == null ? "0" : item.amount()))
                  .reduce(BigDecimal.ZERO, BigDecimal::add)
                  .setScale(2, java.math.RoundingMode.HALF_UP);
          var receivable = enrollment.netAmount().setScale(2, java.math.RoundingMode.HALF_UP);
          return new FeeBreakdown(
              enrollmentId,
              row.get("enrollment_no", String.class),
              row.get("student_name", String.class),
              row.get("product_name", String.class),
              row.get("status", String.class),
              courses,
              serviceFees,
              courseTotal.toPlainString(),
              money(row.get("service_fee", BigDecimal.class)),
              money(extra),
              money(enrollment.discount()),
              receivable.toPlainString(),
              paid.toPlainString(),
              receivable.subtract(paid).toPlainString(),
              "旧系统按总额承接的报名只有一条课程明细，课程金额即承接总额；服务费未分项时整体记为“服务费”，" + "附加费为审核通过的额外消费，优惠含报名减免与活动核销。");
        });
  }

  String feeBreakdownCsv(UUID schoolId) {
    var actor = actors.requireAction(ACTION);
    requireSchool(actor, schoolId);
    var csv = new StringBuilder("报名编号,学员,商品,课程金额,服务费,附加费,优惠,应收,已收,余额\n");
    tx.execute(
        actor.tenantId(),
        () -> {
          var rows =
              sql.fetch(
                      "select e.id from enrollment.enrollment e"
                          + " where e.school_id=? order by e.created_at desc,e.id limit 2000",
                      schoolId)
                  .map(row -> row.get("id", UUID.class));
          for (var id : rows) {
            var fee = feeBreakdown(id);
            csv.append(csv(fee.enrollmentNo()))
                .append(',')
                .append(csv(fee.studentName()))
                .append(',')
                .append(csv(fee.productName()))
                .append(',')
                .append(fee.courseAmount())
                .append(',')
                .append(fee.serviceFeeAmount())
                .append(',')
                .append(fee.extraAmount())
                .append(',')
                .append(fee.discountAmount())
                .append(',')
                .append(fee.receivableAmount())
                .append(',')
                .append(fee.paidAmount())
                .append(',')
                .append(fee.balanceAmount())
                .append('\n');
          }
          recordExport(actor, schoolId, "ENROLLMENT_FEE", rows.size(), null, null);
          return null;
        });
    return csv.toString();
  }

  // 日期控件传业务日，已有 API 客户端也可传带偏移量的精确时刻。
  private static String traceBoundary(String raw, boolean end) {
    if (raw == null || raw.isBlank()) return null;
    var value = raw.strip();
    try {
      if (value.length() != 10) return java.time.OffsetDateTime.parse(value).toString();
      var day = java.time.LocalDate.parse(value);
      var zone = java.time.ZoneId.of("Asia/Shanghai");
      var boundary =
          end ? day.plusDays(1).atStartOfDay(zone).minusNanos(1000) : day.atStartOfDay(zone);
      return boundary.toOffsetDateTime().toString();
    } catch (java.time.DateTimeException invalid) {
      throw new IllegalArgumentException("报名轨迹日期格式错误", invalid);
    }
  }

  EnrollmentTrace trace(UUID enrollmentId, String from, String to) {
    var actor = actors.requireAction(ACTION);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          requireSchool(actor, enrollment.schoolId());
          var events = events(enrollmentId, traceBoundary(from, false), traceBoundary(to, true));
          var row =
              sql.fetchOne(
                  "select e.enrollment_no,s.name as student_name from enrollment.enrollment e"
                      + " join archive.student s on s.tenant_id=e.tenant_id and s.id=e.student_id"
                      + " where e.id=?",
                  enrollmentId);
          return new EnrollmentTrace(
              enrollmentId,
              row.get("enrollment_no", String.class),
              row.get("student_name", String.class),
              events);
        });
  }

  String traceCsv(UUID enrollmentId, String from, String to) {
    var actor = actors.requireAction(ACTION);
    var trace = trace(enrollmentId, from, to);
    var csv = new StringBuilder("时间,分类,动作,说明,明细,操作人\n");
    for (var event : trace.events())
      csv.append(csv(event.happenedAt()))
          .append(',')
          .append(csv(event.category()))
          .append(',')
          .append(csv(event.action()))
          .append(',')
          .append(csv(event.label()))
          .append(',')
          .append(csv(event.detail()))
          .append(',')
          .append(csv(event.actor()))
          .append('\n');
    tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          recordExport(
              actor,
              enrollment.schoolId(),
              "ENROLLMENT_TRACE",
              trace.events().size(),
              traceBoundary(from, false),
              traceBoundary(to, true));
          return null;
        });
    return csv.toString();
  }

  private List<TraceEvent> events(UUID enrollmentId, String from, String to) {
    var result = new ArrayList<TraceEvent>();
    var window = window("happened_at");
    result.addAll(
        sql.fetch(
                "select e.happened_at,e.action,e.changed_fields,a.login from audit.enrollment_event e"
                    + " left join identity.account a on a.tenant_id=e.tenant_id and a.id=e.actor_id"
                    + " where e.resource_id=?"
                    + window,
                enrollmentId,
                from,
                from,
                to,
                to)
            .map(
                row ->
                    event(
                        row,
                        "报名",
                        enrollmentLabels(row.get("action", String.class)),
                        row.get("changed_fields", String.class))));
    result.addAll(
        sql.fetch(
                "select f.happened_at,f.action,f.changed_fields,f.amount,a.login"
                    + " from audit.funds_event f"
                    + " left join identity.account a on a.tenant_id=f.tenant_id and a.id=f.actor_id"
                    + " where (f.resource_id in (select id from funds.allocation where enrollment_id=?)"
                    + " or f.resource_id in (select receipt_id from funds.allocation where enrollment_id=?)"
                    + " or f.resource_id in (select id from funds.receipt where intended_enrollment_id=?))"
                    + window,
                enrollmentId,
                enrollmentId,
                enrollmentId,
                from,
                from,
                to,
                to)
            .map(
                row ->
                    event(
                        row,
                        "资金",
                        fundsLabels(row.get("action", String.class)),
                        row.get("amount", BigDecimal.class) == null
                            ? row.get("changed_fields", String.class)
                            : "金额 " + money(row.get("amount", BigDecimal.class)))));
    result.addAll(
        sql.fetch(
                "select t.happened_at,t.action,case when p.id is not null then c.name"
                    + " else t.changed_fields end as changed_fields,a.login from audit.teaching_event t"
                    + " left join identity.account a on a.tenant_id=t.tenant_id and a.id=t.actor_id"
                    + " left join teaching.class_preassignment p on p.tenant_id=t.tenant_id"
                    + " and p.id=t.resource_id and t.action in ('PREASSIGNED','PREASSIGNMENT_CONFIRMED','PREASSIGNMENT_CANCELED')"
                    + " left join teaching.class c on c.tenant_id=p.tenant_id and c.id=p.class_id"
                    + " where (t.resource_id=? or p.enrollment_id=?)"
                    + window("t.happened_at"),
                enrollmentId,
                enrollmentId,
                from,
                from,
                to,
                to)
            .map(
                row ->
                    event(
                        row,
                        "教务",
                        teachingLabels(row.get("action", String.class)),
                        row.get("changed_fields", String.class))));
    result.addAll(
        sql.fetch(
                "select p.happened_at,p.action,cast(p.amount as text) as changed_fields,a.login"
                    + " from audit.approval_event p"
                    + " left join identity.account a on a.tenant_id=p.tenant_id and a.id=p.actor_id"
                    + " where p.resource_id in (select id from approval.request where enrollment_id=?)"
                    + window,
                enrollmentId,
                from,
                from,
                to,
                to)
            .map(
                row ->
                    event(
                        row,
                        "审批",
                        approvalLabels(row.get("action", String.class)),
                        row.get("changed_fields", String.class) == null
                            ? null
                            : "金额 " + row.get("changed_fields", String.class))));
    result.addAll(
        sql.fetch(
                "select c.created_at as happened_at,'CONTRACT_GENERATED' as action,c.number as changed_fields,"
                    + " a.login from enrollment.contract c join enrollment.contract_item i"
                    + " on i.tenant_id=c.tenant_id and i.contract_id=c.id"
                    + " left join identity.account a on a.tenant_id=c.tenant_id and a.id=c.created_by"
                    + " where i.enrollment_id=?"
                    + window("c.created_at"),
                enrollmentId,
                from,
                from,
                to,
                to)
            .map(row -> event(row, "合同", "合同生成", row.get("changed_fields", String.class))));
    result.addAll(
        sql.fetch(
                "select r.created_at as happened_at,'PROMOTION_REDEEMED' as action,"
                    + " r.rule_snapshot as changed_fields,a.login"
                    + " from enrollment.promotion_redemption r"
                    + " left join identity.account a on a.tenant_id=r.tenant_id and a.id=r.created_by"
                    + " where r.enrollment_id=?"
                    + window("r.created_at"),
                enrollmentId,
                from,
                from,
                to,
                to)
            .map(row -> event(row, "优惠", "优惠核销", row.get("changed_fields", String.class))));
    result.addAll(
        sql.fetch(
                "select t.created_at as happened_at,'ENROLLMENT_CLASS_TRANSFERRED' as action,"
                    + " (t.fee_delta::text) as changed_fields,a.login"
                    + " from teaching.class_transfer t"
                    + " left join identity.account a on a.tenant_id=t.tenant_id and a.id=t.actor_id"
                    + " where t.enrollment_id=?"
                    + window("t.created_at"),
                enrollmentId,
                from,
                from,
                to,
                to)
            .map(
                row ->
                    event(
                        row,
                        "教务",
                        "转班",
                        row.get("changed_fields", String.class) == null
                            ? null
                            : "差价 " + row.get("changed_fields", String.class))));
    result.sort(
        java.util.Comparator.comparing(
            TraceEvent::happenedAt, java.util.Comparator.nullsLast(String::compareTo)));
    return List.copyOf(result);
  }

  /** 时间窗条件共用一份写法；合同/优惠/转班只有 created_at，按真实列名传前缀。 */
  private static String window(String column) {
    return " and (?::timestamptz is null or "
        + column
        + ">=?::timestamptz) and (?::timestamptz is null or "
        + column
        + "<=?::timestamptz)";
  }

  private TraceEvent event(Record row, String category, String label, String detail) {
    var happenedAt = row.get("happened_at", java.time.OffsetDateTime.class);
    return new TraceEvent(
        happenedAt == null ? null : happenedAt.toString(),
        category,
        row.get("action", String.class),
        label,
        detail,
        row.get("login", String.class));
  }

  /** 请求上下文的 trace 在定时任务/测试里可能为空，留痕列不允许为空，退回独立编号。 */
  private static UUID traceId() {
    var trace = RequestTrace.id();
    return trace == null ? UUID.randomUUID() : trace;
  }

  private void requireSchool(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的报名查看权限");
  }

  /** 导出留痕写审计查询事件表，与审计中心“谁导出了哪个业务域”的口径一致。 */
  private void recordExport(
      Actor actor, UUID schoolId, String domain, int rows, String from, String to) {
    sql.execute(
        "insert into audit.query_event(tenant_id,actor_id,school_id,action,domain,row_count,"
            + "range_from,range_to,trace_id) values (?,?,?,'AUDIT_EXPORTED',?,?,"
            + "cast(? as timestamptz),cast(? as timestamptz),?)",
        actor.tenantId(),
        actor.accountId(),
        schoolId,
        domain,
        rows,
        from,
        to,
        traceId());
  }

  private static String enrollmentLabels(String action) {
    if (action == null) return "报名事件";
    return switch (action) {
      case "ENROLLMENT_CORRECTED" -> "报名更正";
      case "ENROLLMENT_CREATED" -> "报名创建";
      case "ENROLLMENT_APPROVED" -> "报名审核";
      case "ENROLLMENT_UNAPPROVED" -> "反审核";
      case "ENROLLMENT_DEFERRED" -> "延期";
      case "ENROLLMENT_CLASS_BATCH_CREATED" -> "按班报名";
      default -> action;
    };
  }

  private static String fundsLabels(String action) {
    if (action == null) return "资金事件";
    return switch (action) {
      case "RECEIPT_REVIEWED" -> "收款审核";
      case "RECEIPT_CONFIRMED" -> "收款确认";
      case "RECEIPT_VOIDED" -> "收款作废";
      case "ALLOCATION_CREATED" -> "收款分配";
      case "ALLOCATION_RELEASED" -> "分配释放";
      case "DIFFERENCE_APPROVED" -> "差额核销";
      default -> action;
    };
  }

  private static String teachingLabels(String action) {
    if (action == null) return "教务事件";
    return switch (action) {
      case "PREASSIGNED" -> "登记预进班";
      case "PREASSIGNMENT_CANCELED" -> "撤销预进班";
      case "PREASSIGNMENT_CONFIRMED" -> "确认入班";
      case "ENROLLMENT_CLASS_TRANSFERRED" -> "转班";
      case "ENROLLMENT_CLASS_ASSIGNED" -> "进班";
      case "ENROLLMENT_CLASS_WITHDRAWN" -> "退班";
      default -> action;
    };
  }

  private static String approvalLabels(String action) {
    if (action == null) return "审批事件";
    return switch (action) {
      case "REQUESTED" -> "提交审批";
      case "APPROVED" -> "审批通过";
      case "REJECTED" -> "审批驳回";
      case "CONSUMED" -> "审批使用";
      default -> action;
    };
  }

  private static String csv(String value) {
    if (value == null) return "";
    var text = value.replace("\"", "\"\"");
    return text.contains(",") || text.contains("\"") || text.contains("\n")
        ? "\"" + text + "\""
        : text;
  }

  private static String money(BigDecimal value) {
    return value == null
        ? "0.00"
        : value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }
}
