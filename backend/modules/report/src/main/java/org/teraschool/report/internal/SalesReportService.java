package org.teraschool.report.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CodedValueScope;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.report.api.SalesGroup;
import org.teraschool.report.api.SalesReport;
import org.teraschool.report.api.SalesReportQueries;

/**
 * 销售额与业务构成（K05-01）：只以资金事实计收入，不用报名应收代替实收。
 *
 * <p>实收取已确认收款并按收款发生日归期，退款取已付款现金退款并按付款日归期，净额=实收−退款；
 * 学费与服务费按报名价费比例拆分。产品归属取报名当时的价格快照商品名（enrollment.product_name），
 * 校区与顾问取报名上的归属；没有分配到报名的收款与没有报名关联的退款单列「未归属」，不丢弃金额。
 */
@Service
class SalesReportService implements SalesReportQueries {
  private static final String READ = "REPORT_READ";
  private static final String EXPORT = "REPORT_EXPORT";
  private static final String DOMAIN = "SALES";
  private static final String UNASSIGNED = "UNASSIGNED";
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
  private static final List<String> DIMENSIONS =
      List.of("SCHOOL", "CAMPUS", "MONTH", "PRODUCT", "CONSULTANT");
  private static final String RECEIPT_SQL =
      "with alloc as ("
          + " select r.id, r.amount, r.occurred_on, coalesce(a.enrollment_id, r.intended_enrollment_id) as enrollment_id"
          + " from funds.unreversed_receipt r"
          + " left join lateral (select al.enrollment_id from funds.allocation al"
          + " where al.receipt_id=r.id and al.status='ACTIVE'"
          + " order by al.amount desc, al.enrollment_id limit 1) a on true"
          + " where r.tenant_id=? and r.school_id=? and r.status='CONFIRMED'"
          + " and r.occurred_on between ? and ?%PURPOSE%"
          + ") select x.id, x.amount, x.occurred_on, e.product_name, e.campus_id, cu.name as campus_name,"
          + " e.consultant_id, emp.name as consultant_name, e.price, e.service_fee"
          + " from alloc x left join enrollment.enrollment e on e.id=x.enrollment_id"
          + " left join organization.unit cu on cu.id=e.campus_id"
          + " left join organization.employee emp on emp.id=e.consultant_id"
          + " order by x.occurred_on, x.id";
  private static final String REFUND_SQL =
      "select f.id, f.amount, (f.paid_at at time zone 'Asia/Shanghai')::date as paid_on,"
          + " e.product_name, e.campus_id, cu.name as campus_name, e.consultant_id,"
          + " emp.name as consultant_name, e.price, e.service_fee"
          + " from funds.cash_refund f left join enrollment.enrollment e on e.id=f.enrollment_id"
          + " left join organization.unit cu on cu.id=e.campus_id"
          + " left join organization.employee emp on emp.id=e.consultant_id"
          + " where f.tenant_id=? and f.school_id=? and f.status='PAID'"
          + " and (f.paid_at at time zone 'Asia/Shanghai')::date between ? and ?"
          + " order by paid_on, f.id";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  SalesReportService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public SalesReport sales(UUID schoolId, String from, String to, String groupBy) {
    var range = range(from, to);
    var dimension = dimension(groupBy);
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return read(
        READ,
        schoolId,
        scope -> {
          var report = build(scope, range, dimension);
          audit(scope, "REPORT_QUERIED", report.rows().size(), range);
          return report;
        });
  }

  @Override
  public String exportSalesCsv(UUID schoolId, String from, String to, String groupBy) {
    var range = range(from, to);
    var dimension = dimension(groupBy);
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return read(
        EXPORT,
        schoolId,
        scope -> {
          var report = build(scope, range, dimension);
          CsvExport.requireComplete(report.rows().size());
          audit(scope, "REPORT_EXPORTED", report.rows().size(), range);
          var csv = new StringBuilder("\ufeff");
          csv.append("分组,实收笔数,实收金额,学费实收,服务费实收,退款笔数,退款金额,净额,学费净额,服务费净额\r\n");
          for (var row : report.rows())
            csv.append(CsvExport.cell(row.label()))
                .append(",")
                .append(row.receiptCount())
                .append(",")
                .append(row.collected())
                .append(",")
                .append(row.tuitionCollected())
                .append(",")
                .append(row.serviceFeeCollected())
                .append(",")
                .append(row.refundCount())
                .append(",")
                .append(row.refunded())
                .append(",")
                .append(row.net())
                .append(",")
                .append(row.tuitionNet())
                .append(",")
                .append(row.serviceFeeNet())
                .append("\r\n");
          csv.append(CsvExport.cell("合计"))
              .append(",")
              .append(report.receiptCount())
              .append(",")
              .append(report.collected())
              .append(",")
              .append(report.tuitionCollected())
              .append(",")
              .append(report.serviceFeeCollected())
              .append(",")
              .append(report.refundCount())
              .append(",")
              .append(report.refunded())
              .append(",")
              .append(report.net())
              .append(",")
              .append(report.tuitionNet())
              .append(",")
              .append(report.serviceFeeNet())
              .append("\r\n");
          return csv.toString();
        });
  }

  // ------------------------------------------------------------ 权限与范围

  private <T> T read(String action, UUID schoolId, Function<Scope, T> work) {
    var permission = actors.requireAction(action);
    if (!permission.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的统计报表权限");
    return tx.execute(
        permission.tenantId(),
        () -> {
          schools.lockTenant(permission.tenantId());
          var verified = actors.requireActionInTransaction(action);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的统计报表权限");
          var school = schools.require(schoolId);
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, action, false);
          return work.apply(
              new Scope(
                  permission.tenantId(),
                  verified.accountId(),
                  school.id(),
                  school.name(),
                  amountTypes));
        });
  }

  // ------------------------------------------------------------ 聚合

  private SalesReport build(Scope scope, Range range, String dimension) {
    var buckets = new LinkedHashMap<String, Bucket>();
    var labels = new LinkedHashMap<String, String>();
    var receipts = receiptRows(scope, range);
    for (var row : receipts) {
      var key = key(row.day(), row.product(), row.campusId(), row.consultantId(), dimension, scope);
      buckets.computeIfAbsent(key, ignored -> new Bucket()).addReceipt(row.amount(), row.tuition());
      labels.putIfAbsent(
          key,
          label(
              row.day(), row.product(), row.campusName(), row.consultantName(), dimension, scope));
    }
    var refunds = refundRows(scope, range);
    for (var row : refunds) {
      var key = key(row.day(), row.product(), row.campusId(), row.consultantId(), dimension, scope);
      buckets.computeIfAbsent(key, ignored -> new Bucket()).addRefund(row.amount(), row.tuition());
      labels.putIfAbsent(
          key,
          label(
              row.day(), row.product(), row.campusName(), row.consultantName(), dimension, scope));
    }
    var groups = new ArrayList<SalesGroup>();
    var keys = new ArrayList<>(buckets.keySet());
    if (dimension.equals("MONTH")) keys.sort(String::compareTo);
    else
      keys.sort(
          (left, right) -> {
            var byAmount = buckets.get(right).collected.compareTo(buckets.get(left).collected);
            return byAmount != 0 ? byAmount : left.compareTo(right);
          });
    var total = new Bucket();
    for (var key : keys) {
      var bucket = buckets.get(key);
      total.merge(bucket);
      groups.add(group(key, labels.getOrDefault(key, key), bucket));
    }
    return new SalesReport(
        scope.schoolId(),
        scope.schoolName(),
        range.start().toString(),
        range.end().toString(),
        dimension,
        total.receiptCount,
        money(total.collected),
        money(total.tuition),
        money(total.serviceFee()),
        total.refundCount,
        money(total.refunded),
        money(total.net()),
        money(total.tuitionNet()),
        money(total.serviceFeeNet()),
        groups,
        "实收按收款发生日计入、退款按实际付款日计入，净额=实收−退款；产品归属取报名价格快照商品名，未分配到报名的收退款单列未归属。");
  }

  private static SalesGroup group(String key, String label, Bucket bucket) {
    return new SalesGroup(
        key,
        label,
        bucket.receiptCount,
        money(bucket.collected),
        money(bucket.tuition),
        money(bucket.serviceFee()),
        bucket.refundCount,
        money(bucket.refunded),
        money(bucket.net()),
        money(bucket.tuitionNet()),
        money(bucket.serviceFeeNet()));
  }

  private String key(
      LocalDate day,
      String product,
      UUID campusId,
      UUID consultantId,
      String dimension,
      Scope scope) {
    return switch (dimension) {
      case "SCHOOL" -> scope.schoolId().toString();
      case "CAMPUS" -> campusId == null ? UNASSIGNED : campusId.toString();
      case "MONTH" -> YearMonth.from(day).toString();
      case "PRODUCT" -> product == null || product.isBlank() ? UNASSIGNED : product.trim();
      default -> consultantId == null ? UNASSIGNED : consultantId.toString();
    };
  }

  private String label(
      LocalDate day,
      String product,
      String campusName,
      String consultantName,
      String dimension,
      Scope scope) {
    return switch (dimension) {
      case "SCHOOL" -> scope.schoolName();
      case "CAMPUS" -> campusName == null ? "未分校区" : campusName;
      case "MONTH" -> YearMonth.from(day).toString();
      case "PRODUCT" -> product == null || product.isBlank() ? "未归属产品" : product.trim();
      default -> consultantName == null ? "未归属顾问" : consultantName;
    };
  }

  // ------------------------------------------------------------ 取数

  private List<FactRow> receiptRows(Scope scope, Range range) {
    var binds = new ArrayList<Object>();
    binds.add(scope.tenantId());
    binds.add(scope.schoolId());
    binds.add(range.start());
    binds.add(range.end());
    if (!scope.amountTypes().unrestricted()) binds.addAll(scope.amountTypes().itemCodes());
    var rows = new ArrayList<FactRow>();
    for (var row :
        sql.fetch(
            RECEIPT_SQL.replace("%PURPOSE%", codedValueFilter("r.purpose", scope.amountTypes())),
            binds.toArray())) {
      var price = row.get("price", BigDecimal.class);
      var serviceFee = row.get("service_fee", BigDecimal.class);
      var amount = row.get("amount", BigDecimal.class);
      rows.add(
          new FactRow(
              row.get("occurred_on", LocalDate.class),
              amount,
              tuition(amount, price, serviceFee),
              row.get("product_name", String.class),
              row.get("campus_id", UUID.class),
              row.get("campus_name", String.class),
              row.get("consultant_id", UUID.class),
              row.get("consultant_name", String.class)));
    }
    return rows;
  }

  private List<FactRow> refundRows(Scope scope, Range range) {
    var rows = new ArrayList<FactRow>();
    for (var row :
        sql.fetch(REFUND_SQL, scope.tenantId(), scope.schoolId(), range.start(), range.end())) {
      var price = row.get("price", BigDecimal.class);
      var serviceFee = row.get("service_fee", BigDecimal.class);
      var amount = row.get("amount", BigDecimal.class);
      rows.add(
          new FactRow(
              row.get("paid_on", LocalDate.class),
              amount,
              tuition(amount, price, serviceFee),
              row.get("product_name", String.class),
              row.get("campus_id", UUID.class),
              row.get("campus_name", String.class),
              row.get("consultant_id", UUID.class),
              row.get("consultant_name", String.class)));
    }
    return rows;
  }

  /** 按报名价费比例拆学费；价费都为 0 或缺失时整笔计入学费，不凭空制造服务费。 */
  private static BigDecimal tuition(BigDecimal amount, BigDecimal price, BigDecimal serviceFee) {
    var total = amount == null ? BigDecimal.ZERO : amount;
    var p = price == null ? BigDecimal.ZERO : price;
    var s = serviceFee == null ? BigDecimal.ZERO : serviceFee;
    if (p.add(s).signum() <= 0) return total.setScale(2, RoundingMode.HALF_UP);
    return total.multiply(p).divide(p.add(s), 2, RoundingMode.HALF_UP);
  }

  private static String codedValueFilter(String column, CodedValueScope scope) {
    if (scope.unrestricted()) return "";
    if (scope.itemCodes().isEmpty()) return " and false";
    return " and "
        + column
        + " in ("
        + String.join(",", java.util.Collections.nCopies(scope.itemCodes().size(), "?"))
        + ")";
  }

  // ------------------------------------------------------------ 审计

  private void audit(Scope scope, String action, int rows, Range range) {
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      sql.execute(
          "insert into audit.query_event(tenant_id,actor_id,school_id,action,domain,row_count,range_from,range_to,trace_id) "
              + "values (?,?,?,?,?,?,?::date::timestamptz,?::date::timestamptz,?)",
          scope.tenantId(),
          scope.accountId(),
          scope.schoolId(),
          action,
          DOMAIN,
          rows,
          range.start(),
          range.end(),
          Optional.ofNullable(RequestTrace.id()).orElseGet(UUID::randomUUID));
    }
  }

  // ------------------------------------------------------------ 参数校验

  private static String dimension(String groupBy) {
    if (groupBy == null || groupBy.isBlank()) return "SCHOOL";
    var value = groupBy.trim().toUpperCase(Locale.ROOT);
    if (!DIMENSIONS.contains(value))
      throw new IllegalArgumentException("分组维度须为 SCHOOL、CAMPUS、MONTH、PRODUCT 或 CONSULTANT");
    return value;
  }

  private static Range range(String from, String to) {
    var start = date(from, "起始日期");
    var end = date(to, "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于起始日期");
    if (ChronoUnit.DAYS.between(start, end) > 366)
      throw new IllegalArgumentException("销售额报表日期范围不能超过367天");
    return new Range(start, end);
  }

  private static LocalDate date(String value, String label) {
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException | NullPointerException error) {
      throw new IllegalArgumentException(label + "格式无效，应为 YYYY-MM-DD");
    }
  }

  private static String money(BigDecimal value) {
    return (value == null ? ZERO : value).setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  // ------------------------------------------------------------ 内部记录

  private record Scope(
      UUID tenantId,
      UUID accountId,
      UUID schoolId,
      String schoolName,
      CodedValueScope amountTypes) {}

  private record Range(LocalDate start, LocalDate end) {}

  private record FactRow(
      LocalDate day,
      BigDecimal amount,
      BigDecimal tuition,
      String product,
      UUID campusId,
      String campusName,
      UUID consultantId,
      String consultantName) {}

  /** 可变的聚合桶：同一分组先加实收再加退款，比率拆分在入桶前完成。 */
  private static final class Bucket {
    long receiptCount;
    BigDecimal collected = ZERO;
    BigDecimal tuition = ZERO;
    long refundCount;
    BigDecimal refunded = ZERO;
    BigDecimal refundTuition = ZERO;

    void addReceipt(BigDecimal amount, BigDecimal tuitionPart) {
      receiptCount++;
      collected = collected.add(amount == null ? ZERO : amount);
      tuition = tuition.add(tuitionPart == null ? ZERO : tuitionPart);
    }

    void addRefund(BigDecimal amount, BigDecimal tuitionPart) {
      refundCount++;
      refunded = refunded.add(amount == null ? ZERO : amount);
      refundTuition = refundTuition.add(tuitionPart == null ? ZERO : tuitionPart);
    }

    void merge(Bucket other) {
      receiptCount += other.receiptCount;
      collected = collected.add(other.collected);
      tuition = tuition.add(other.tuition);
      refundCount += other.refundCount;
      refunded = refunded.add(other.refunded);
      refundTuition = refundTuition.add(other.refundTuition);
    }

    BigDecimal serviceFee() {
      return collected.subtract(tuition);
    }

    BigDecimal net() {
      return collected.subtract(refunded);
    }

    BigDecimal tuitionNet() {
      return tuition.subtract(refundTuition);
    }

    BigDecimal serviceFeeNet() {
      return net().subtract(tuitionNet());
    }
  }
}
