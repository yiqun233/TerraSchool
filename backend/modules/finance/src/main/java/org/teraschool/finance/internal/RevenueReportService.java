package org.teraschool.finance.internal;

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
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.finance.api.ClassRevenueReport;
import org.teraschool.finance.api.RevenueCategory;
import org.teraschool.finance.api.RevenueDetailRow;
import org.teraschool.finance.api.RevenueReportQueries;
import org.teraschool.finance.api.SchoolRevenueGroup;
import org.teraschool.finance.api.SchoolRevenueReport;
import org.teraschool.identity.api.CodedValueScope;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 收入下钻：把资金流水折算成「报名级收入」再按班级/校区/月份汇总。
 *
 * <p>学费与服务费来自有效分配到报名的已确认收款，按报名价费比例拆分；团体培训按分摊明细计入成员报名，
 * 被团培付款单关联的收款会从个人收款口径剔除，避免同一笔钱被计两次；更正差额取课次更正审核通过后的金额净差。 报表只读，锁定月不阻断查询，但也不允许借报表写入任何资金事实。
 */
@Service
class RevenueReportService implements RevenueReportQueries {
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
  private static final List<String> CATEGORIES =
      List.of("TUITION", "SERVICE_FEE", "GROUP_TRAINING", "CORRECTION");
  private static final String DETAIL_SQL =
      "with allocs as ("
          + "select a.id as allocation_id, a.enrollment_id, a.amount, r.id as receipt_id, r.occurred_on, "
          + "e.price, e.service_fee, e.student_id, e.school_id "
          + "from funds.allocation a "
          + "join funds.unreversed_receipt r on r.id=a.receipt_id "
          + "join enrollment.enrollment e on e.id=a.enrollment_id "
          + "where r.school_id=? and r.status='CONFIRMED' and a.status='ACTIVE' "
          + "and r.occurred_on between ? and ?"
          + "%PURPOSE%"
          + " and not exists (select 1 from enrollment.group_training_payment p "
          + "where p.receipt_id=r.id and p.status='CONFIRMED')"
          + "), split as ("
          + "select allocation_id, enrollment_id, student_id, school_id, receipt_id, occurred_on, amount, "
          + "case when coalesce(price,0)+coalesce(service_fee,0) > 0 "
          + "then round(amount*coalesce(price,0)/(coalesce(price,0)+coalesce(service_fee,0)),2) "
          + "else amount end as tuition from allocs"
          + "), income as ("
          + "select 'TUITION' as category, s.enrollment_id, s.student_id, 'RECEIPT' as source_type, "
          + "s.receipt_id as source_id, s.occurred_on, s.tuition as amount from split s where s.tuition <> 0"
          + " union all "
          + "select 'SERVICE_FEE', s.enrollment_id, s.student_id, 'RECEIPT', s.receipt_id, s.occurred_on, "
          + "s.amount-s.tuition from split s where s.amount-s.tuition <> 0"
          + " union all "
          + "select 'GROUP_TRAINING', ga.enrollment_id, e.student_id, 'GROUP_PAYMENT', p.id, p.occurred_on, ga.amount "
          + "from enrollment.group_training_allocation ga "
          + "join enrollment.group_training_payment p on p.id=ga.payment_id and ga.revision=p.revision "
          + "join enrollment.enrollment e on e.id=ga.enrollment_id "
          + "where p.school_id=? and p.status='CONFIRMED' and p.occurred_on between ? and ?"
          + " union all "
          + "select 'CORRECTION', c.enrollment_id, e.student_id, 'LESSON_CORRECTION', c.id, "
          + "(c.reviewed_at at time zone 'Asia/Shanghai')::date, "
          + "coalesce(c.after_amount,0)-coalesce(c.before_amount,0) "
          + "from teaching.lesson_correction c join enrollment.enrollment e on e.id=c.enrollment_id "
          + "where e.school_id=? and c.status='APPLIED' "
          + "and (c.reviewed_at at time zone 'Asia/Shanghai')::date between ? and ?"
          + ") "
          + "select i.category, i.enrollment_id, i.student_id, st.name as student_name, i.source_type, "
          + "i.source_id, i.occurred_on, to_char(i.occurred_on,'YYYY-MM') as finance_period, i.amount, "
          + "coalesce(cl.class_campus_id,e.campus_id) as campus_id, cu.name as campus_name, "
          + "cl.class_id, cl.class_name, gp.payer_name "
          + "from income i join enrollment.enrollment e on e.id=i.enrollment_id "
          + "left join archive.student st on st.id=i.student_id "
          + "left join lateral (select c2.id as class_id, c2.name as class_name, c2.campus_id as class_campus_id "
          + "from teaching.enrollment_class ec join teaching.class c2 on c2.id=ec.class_id "
          + "where ec.enrollment_id=i.enrollment_id and ec.active order by ec.joined_on desc, c2.id limit 1) cl on true "
          + "left join organization.unit cu on cu.id=coalesce(cl.class_campus_id,e.campus_id) "
          + "left join enrollment.group_training_payment gp on gp.id=i.source_id and i.source_type='GROUP_PAYMENT' "
          + "order by i.occurred_on, i.category, i.source_id";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  RevenueReportService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public ClassRevenueReport classRevenue(UUID schoolId, UUID classId, String from, String to) {
    var range = range(from, to, "班级收入");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (classId == null) throw new IllegalArgumentException("需要班级");
    return read(
        schoolId,
        amountTypes -> {
          var className = requireClass(schoolId, classId);
          var rows = rows(schoolId, range, amountTypes);
          var scoped = new ArrayList<Row>();
          for (var row : rows) if (classId.equals(row.classId())) scoped.add(row);
          return new ClassRevenueReport(
              schoolId,
              classId,
              className,
              range.start().toString(),
              range.end().toString(),
              scoped.size(),
              money(total(scoped)),
              categories(scoped),
              details(scoped));
        });
  }

  @Override
  public SchoolRevenueReport schoolRevenue(UUID schoolId, String from, String to, String groupBy) {
    var dimension = dimension(groupBy);
    var range = range(from, to, "学校收入");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return read(
        schoolId,
        amountTypes -> {
          var rows = rows(schoolId, range, amountTypes);
          var grouped = new LinkedHashMap<String, List<Row>>();
          var labels = new LinkedHashMap<String, String>();
          for (var row : rows) {
            var key = groupKey(row, dimension);
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
            labels.putIfAbsent(key, groupLabel(row, dimension));
          }
          var groups = new ArrayList<SchoolRevenueGroup>();
          for (var entry : grouped.entrySet()) {
            var members = entry.getValue();
            groups.add(
                new SchoolRevenueGroup(
                    entry.getKey(),
                    labels.get(entry.getKey()),
                    members.size(),
                    money(total(members)),
                    categories(members)));
          }
          return new SchoolRevenueReport(
              schoolId,
              range.start().toString(),
              range.end().toString(),
              dimension,
              rows.size(),
              money(total(rows)),
              categories(rows),
              groups,
              details(rows));
        });
  }

  @Override
  public String exportClassRevenueCsv(UUID schoolId, UUID classId, String from, String to) {
    var report = classRevenue(schoolId, classId, from, to);
    CsvExport.requireComplete(report.details().size());
    var csv = new StringBuilder("\ufeff");
    csv.append("类别,学员,报名编号,来源类型,来源单据,财务月,发生日期,校区,班级,金额\r\n");
    for (var row : report.details()) csv.append(detailCsv(row));
    csv.append("合计,,,,,,,,,").append(report.total()).append("\r\n");
    audit(schoolId, report.to(), "class;class_id=" + classId + ";rows=" + report.details().size());
    return csv.toString();
  }

  @Override
  public String exportSchoolRevenueCsv(UUID schoolId, String from, String to, String groupBy) {
    var report = schoolRevenue(schoolId, from, to, groupBy);
    CsvExport.requireComplete(report.details().size());
    var csv = new StringBuilder("\ufeff");
    csv.append("类别,学员,报名编号,来源类型,来源单据,财务月,发生日期,校区,班级,金额\r\n");
    for (var row : report.details()) csv.append(detailCsv(row));
    csv.append("合计,,,,,,,,,").append(report.total()).append("\r\n");
    audit(
        schoolId,
        report.to(),
        "school;group_by=" + report.groupBy() + ";rows=" + report.details().size());
    return csv.toString();
  }

  /** 导出写审计：收入导出属于期间操作，落在 audit.period_event 上，不新建审计表。 */
  private void audit(UUID schoolId, String to, String reason) {
    var period = YearMonth.from(LocalDate.parse(to)).toString();
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var permission = actors.requireAction("FINANCE_REPORT_READ");
      if (!permission.schools().contains(schoolId)) throw new AccessDeniedException("无该学校收入报表权限");
      tx.execute(
          permission.tenantId(),
          () -> {
            schools.lockTenant(permission.tenantId());
            var verified = actors.requireActionInTransaction("FINANCE_REPORT_READ");
            sql.execute(
                "insert into audit.period_event(tenant_id,actor_id,action,resource_id,school_id,period,reason,trace_id) values (?,?,?,?,?,?,?,?)",
                permission.tenantId(),
                verified.accountId(),
                "REVENUE_EXPORTED",
                schoolId,
                schoolId,
                period,
                reason,
                RequestTrace.id());
            return null;
          });
    }
  }

  // ------------------------------------------------------------ 权限与范围

  /** 查看收入需要收入报表权限，期间维度再要期间查看权限；两者都锁定到同一学校。 */
  private <T> T read(UUID schoolId, java.util.function.Function<CodedValueScope, T> work) {
    var permission = actors.requireAction("FINANCE_REPORT_READ");
    var periodPermission = actors.requireAction("PERIOD_READ");
    if (!permission.schools().contains(schoolId) || !periodPermission.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校收入报表权限");
    if (!permission.tenantId().equals(periodPermission.tenantId()))
      throw new AccessDeniedException("无该学校收入报表权限");
    return tx.execute(
        permission.tenantId(),
        () -> {
          schools.lockTenant(permission.tenantId());
          var verified = actors.requireActionInTransaction("FINANCE_REPORT_READ");
          var periodVerified = actors.requireActionInTransaction("PERIOD_READ");
          if (!verified.schools().contains(schoolId)
              || !periodVerified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校收入报表权限");
          // 金额类型范围按报表动作本身计算，避免隐式要求额外的收款查看权限。
          var amountTypes =
              actors.requireAmountTypeScopeInTransaction(schoolId, "FINANCE_REPORT_READ", false);
          return work.apply(amountTypes);
        });
  }

  private String requireClass(UUID schoolId, UUID classId) {
    var row =
        sql.fetchOne(
            "select name from teaching.class where id=? and school_id=?", classId, schoolId);
    if (row == null) throw new IllegalArgumentException("班级不存在或不属于该学校");
    return row.get("name", String.class);
  }

  private static Range range(String from, String to, String label) {
    var start = reportDate(from, "起始日期");
    var end = reportDate(to, "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于起始日期");
    if (ChronoUnit.DAYS.between(start, end) > 366)
      throw new IllegalArgumentException(label + "日期范围不能超过367天");
    return new Range(start, end);
  }

  private static LocalDate reportDate(String value, String label) {
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException | NullPointerException error) {
      throw new IllegalArgumentException(label + "格式无效，应为 YYYY-MM-DD");
    }
  }

  private static String dimension(String groupBy) {
    if (groupBy == null || groupBy.isBlank()) return "CLASS";
    var value = groupBy.trim().toUpperCase(Locale.ROOT);
    if (!value.equals("MONTH") && !value.equals("CAMPUS") && !value.equals("CLASS"))
      throw new IllegalArgumentException("分组维度须为 MONTH、CAMPUS 或 CLASS");
    return value;
  }

  // ------------------------------------------------------------ 明细取数

  private List<Row> rows(UUID schoolId, Range range, CodedValueScope amountTypes) {
    var binds = new ArrayList<Object>();
    binds.add(schoolId);
    binds.add(range.start());
    binds.add(range.end());
    appendCodes(binds, amountTypes);
    binds.add(schoolId);
    binds.add(range.start());
    binds.add(range.end());
    binds.add(schoolId);
    binds.add(range.start());
    binds.add(range.end());
    var query = DETAIL_SQL.replace("%PURPOSE%", codedValueFilter("r.purpose", amountTypes));
    var rows = new ArrayList<Row>();
    for (var row : sql.fetch(query, binds.toArray())) {
      rows.add(
          new Row(
              row.get("category", String.class),
              row.get("enrollment_id", UUID.class),
              row.get("student_id", UUID.class),
              row.get("student_name", String.class),
              row.get("source_type", String.class),
              row.get("source_id", UUID.class),
              row.get("occurred_on", LocalDate.class),
              row.get("finance_period", String.class),
              row.get("amount", BigDecimal.class),
              row.get("campus_id", UUID.class),
              row.get("campus_name", String.class),
              row.get("class_id", UUID.class),
              row.get("class_name", String.class),
              row.get("payer_name", String.class)));
    }
    CsvExport.requireComplete(rows.size());
    return rows;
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

  private static void appendCodes(List<Object> bindings, CodedValueScope scope) {
    if (!scope.unrestricted()) bindings.addAll(new java.util.TreeSet<>(scope.itemCodes()));
  }

  // ------------------------------------------------------------ 汇总

  private static List<RevenueCategory> categories(List<Row> rows) {
    var result = new ArrayList<RevenueCategory>();
    for (var code : CATEGORIES) {
      long count = 0;
      var amount = BigDecimal.ZERO;
      for (var row : rows) {
        if (!code.equals(row.category())) continue;
        count++;
        amount = amount.add(row.amount());
      }
      result.add(new RevenueCategory(code, label(code), count, money(amount)));
    }
    return result;
  }

  private static List<RevenueDetailRow> details(List<Row> rows) {
    var result = new ArrayList<RevenueDetailRow>();
    for (var row : rows) {
      result.add(
          new RevenueDetailRow(
              row.category(),
              label(row.category()),
              row.enrollmentId(),
              row.studentId(),
              row.studentName(),
              row.sourceType(),
              sourceTypeLabel(row.sourceType()),
              row.sourceId(),
              sourceLabel(row),
              row.financePeriod(),
              row.occurredOn().toString(),
              row.campusId(),
              row.campusName() == null ? "未分校区" : row.campusName(),
              row.classId(),
              row.className() == null ? "未分班" : row.className(),
              money(row.amount())));
    }
    return result;
  }

  private static BigDecimal total(List<Row> rows) {
    var total = ZERO;
    for (var row : rows) total = total.add(row.amount());
    return total;
  }

  private static String groupKey(Row row, String dimension) {
    return switch (dimension) {
      case "MONTH" -> row.financePeriod();
      case "CAMPUS" -> row.campusId() == null ? "UNASSIGNED" : row.campusId().toString();
      default -> row.classId() == null ? "UNASSIGNED" : row.classId().toString();
    };
  }

  private static String groupLabel(Row row, String dimension) {
    return switch (dimension) {
      case "MONTH" -> row.financePeriod();
      case "CAMPUS" -> row.campusName() == null ? "未分校区" : row.campusName();
      default -> row.className() == null ? "未分班" : row.className();
    };
  }

  private static String sourceTypeLabel(String sourceType) {
    return switch (sourceType) {
      case "RECEIPT" -> "收款单";
      case "GROUP_PAYMENT" -> "团培付款";
      default -> "课次更正";
    };
  }

  private static String sourceLabel(Row row) {
    return switch (row.sourceType()) {
      case "RECEIPT" -> "收款 " + row.occurredOn();
      case "GROUP_PAYMENT" -> row.payerName() == null ? "团培付款" : "团培付款 · " + row.payerName();
      default -> "课次更正 " + row.occurredOn();
    };
  }

  private static String label(String code) {
    return switch (code) {
      case "TUITION" -> "学费";
      case "SERVICE_FEE" -> "服务费";
      case "GROUP_TRAINING" -> "团培分摊";
      default -> "更正差额";
    };
  }

  private static String detailCsv(RevenueDetailRow row) {
    return CsvExport.cell(row.categoryLabel())
        + ','
        + CsvExport.cell(row.studentName())
        + ','
        + (row.enrollmentId() == null ? "" : row.enrollmentId().toString())
        + ','
        + CsvExport.cell(row.sourceTypeLabel())
        + ','
        + CsvExport.cell(row.sourceLabel())
        + ','
        + CsvExport.cell(row.financePeriod())
        + ','
        + CsvExport.cell(row.occurredOn())
        + ','
        + CsvExport.cell(row.campusName())
        + ','
        + CsvExport.cell(row.className())
        + ','
        + row.amount()
        + "\r\n";
  }

  private static String money(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private record Range(LocalDate start, LocalDate end) {}

  private record Row(
      String category,
      UUID enrollmentId,
      UUID studentId,
      String studentName,
      String sourceType,
      UUID sourceId,
      LocalDate occurredOn,
      String financePeriod,
      BigDecimal amount,
      UUID campusId,
      String campusName,
      UUID classId,
      String className,
      String payerName) {}
}
