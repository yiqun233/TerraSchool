package org.teraschool.finance.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.finance.api.CollectionSummary;
import org.teraschool.finance.api.CollectionSummaryRow;
import org.teraschool.finance.api.FinancialReportQueries;
import org.teraschool.finance.api.FundsReconciliation;
import org.teraschool.finance.api.ReceiptDailyTotal;
import org.teraschool.identity.api.CodedValueScope;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/** 从原始资金流水与有效分配重算学校资金平衡式。 */
@Service
class FundsReconciliationService implements FinancialReportQueries {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  FundsReconciliationService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public FundsReconciliation fundsReconciliation(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var permission = actors.requireAction("FUNDS_READ");
    if (!permission.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金对账权限");
    return tx.execute(
        permission.tenantId(),
        () -> {
          schools.lockTenant(permission.tenantId());
          var verified = actors.requireActionInTransaction("FUNDS_READ");
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金对账权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
          if (!amountTypes.unrestricted()) throw new AccessDeniedException("全校资金对账需要全部金额类型的查看范围");
          var row =
              sql.fetchOne(
                  "with ledger as ("
                      + "select coalesce(sum(e.amount) filter (where e.kind='OPENING'),0) as opening,"
                      + "coalesce(sum(e.amount) filter (where e.kind in ('RECEIPT','RECEIPT_VOID')),0) as receipts,"
                      + "coalesce(sum(e.amount) filter (where e.kind='CASH_REFUND'),0) as refunds,"
                      + "coalesce(sum(e.amount),0) as balance "
                      + "from archive.student s left join funds.account_entry e on e.student_id=s.id "
                      + "where s.school_id=?), allocations as ("
                      + "select coalesce(sum(a.amount),0) as amount from funds.allocation a "
                      + "join funds.unreversed_receipt r on r.id=a.receipt_id "
                      + "where r.school_id=? and a.status='ACTIVE') "
                      + "select ledger.opening,ledger.receipts,ledger.refunds,ledger.balance,allocations.amount "
                      + "from ledger cross join allocations",
                  schoolId,
                  schoolId);
          var opening = row.get("opening", BigDecimal.class);
          var receipts = row.get("receipts", BigDecimal.class);
          var signedRefunds = row.get("refunds", BigDecimal.class);
          var balance = row.get("balance", BigDecimal.class);
          var allocated = row.get("amount", BigDecimal.class);
          var difference =
              opening.add(receipts).add(signedRefunds).subtract(allocated).subtract(balance);
          return new FundsReconciliation(
              schoolId,
              money(opening),
              money(receipts),
              money(signedRefunds.negate()),
              money(allocated),
              money(balance),
              money(difference));
        });
  }

  @Override
  public List<ReceiptDailyTotal> receiptDailyTotals(UUID schoolId, String from, String to) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var start = reportDate(from, "起始日期");
    var end = reportDate(to, "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于起始日期");
    if (ChronoUnit.DAYS.between(start, end) > 366)
      throw new IllegalArgumentException("收款统计日期范围不能超过367天");
    var permission = actors.requireAction("FUNDS_READ");
    if (!permission.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金报表权限");
    return tx.execute(
        permission.tenantId(),
        () -> {
          schools.lockTenant(permission.tenantId());
          var verified = actors.requireActionInTransaction("FUNDS_READ");
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金报表权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
          var query =
              "select occurred_on,method,purpose,status,count(*) as receipt_count,"
                  + "coalesce(sum(amount),0) as gross_amount from funds.unreversed_receipt "
                  + "where school_id=? and occurred_on between ? and ?"
                  + codedValueFilter("purpose", amountTypes)
                  + " group by occurred_on,method,purpose,status "
                  + "order by occurred_on,method,purpose,status";
          var bindings = new java.util.ArrayList<Object>();
          bindings.add(schoolId);
          bindings.add(start);
          bindings.add(end);
          addCodedValueBindings(bindings, amountTypes);
          return sql.fetch(query, bindings.toArray())
              .map(
                  row ->
                      new ReceiptDailyTotal(
                          row.get("occurred_on", LocalDate.class).toString(),
                          row.get("method", String.class),
                          row.get("purpose", String.class),
                          row.get("status", String.class),
                          row.get("receipt_count", Long.class),
                          money(row.get("gross_amount", BigDecimal.class))));
        });
  }

  @Override
  public org.teraschool.finance.api.DailyOverview dailyOverview(UUID schoolId, String dayText) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var day = reportDate(dayText, "统计日期");
    var enrollmentScope = actors.requireResourceScope("ENROLLMENT");
    var fundsActor = actors.requireAction("FUNDS_READ");
    var teachingScope = actors.requireResourceScope("TEACHING");
    if (!enrollmentScope.tenantId().equals(fundsActor.tenantId())
        || !enrollmentScope.tenantId().equals(teachingScope.tenantId())
        || !enrollmentScope.readableSchoolIds().contains(schoolId)
        || !fundsActor.schools().contains(schoolId)
        || !teachingScope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("需要报名、资金和教务的学校读取权限");
    return tx.execute(
        enrollmentScope.tenantId(),
        () -> {
          schools.lockTenant(enrollmentScope.tenantId());
          var verifiedEnrollment = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var verifiedFunds = actors.requireActionInTransaction("FUNDS_READ");
          var verifiedTeaching = actors.requireResourceScopeInTransaction("TEACHING");
          if (!verifiedEnrollment.readableSchoolIds().contains(schoolId)
              || !verifiedFunds.schools().contains(schoolId)
              || !verifiedTeaching.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("需要报名、资金和教务的学校读取权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
          var receiptFilter = codedValueFilter("r.purpose", amountTypes);
          var bindings = new java.util.ArrayList<Object>();
          bindings.add(schoolId);
          bindings.add(day);
          bindings.add(schoolId);
          bindings.add(day);
          appendCodes(bindings, amountTypes);
          bindings.add(schoolId);
          bindings.add(day);
          appendCodes(bindings, amountTypes);
          bindings.add(schoolId);
          bindings.add(day);
          appendCodes(bindings, amountTypes);
          bindings.add(schoolId);
          bindings.add(day);
          appendCodes(bindings, amountTypes);
          bindings.add(schoolId);
          bindings.add(day);
          bindings.add(schoolId);
          bindings.add(day);
          bindings.add(schoolId);
          bindings.add(day);
          var row =
              sql.fetchOne(
                  "select"
                      + " (select count(*) from enrollment.enrollment e where e.school_id=? and e.created_at::date=?) as enrollment_count,"
                      + " (select count(*) from funds.unreversed_receipt r where r.school_id=? and r.occurred_on=? and r.status='CONFIRMED'"
                      + receiptFilter
                      + ") as confirmed_receipt_count,"
                      + " (select coalesce(sum(r.amount),0) from funds.unreversed_receipt r where r.school_id=? and r.occurred_on=? and r.status='CONFIRMED'"
                      + receiptFilter
                      + ") as confirmed_receipt_amount,"
                      + " (select count(*) from funds.unreversed_receipt r where r.school_id=? and r.occurred_on=? and r.status='VOIDED'"
                      + receiptFilter
                      + ") as voided_receipt_count,"
                      + " (select coalesce(sum(r.amount),0) from funds.unreversed_receipt r where r.school_id=? and r.occurred_on=? and r.status='VOIDED'"
                      + receiptFilter
                      + ") as voided_receipt_amount,"
                      + " (select count(*) from teaching.lesson l join teaching.class c on c.id=l.class_id and c.tenant_id=l.tenant_id where c.school_id=? and l.lesson_date=?) as lesson_count,"
                      + " (select count(*) from teaching.lesson l join teaching.class c on c.id=l.class_id and c.tenant_id=l.tenant_id where c.school_id=? and l.lesson_date=? and l.status='CLOSED') as closed_lesson_count,"
                      + " (select count(*) from teaching.attendance a join teaching.lesson l on l.id=a.lesson_id and l.tenant_id=a.tenant_id join teaching.class c on c.id=l.class_id and c.tenant_id=l.tenant_id where c.school_id=? and l.lesson_date=?) as attendance_record_count",
                  bindings.toArray());
          return new org.teraschool.finance.api.DailyOverview(
              day.toString(),
              row.get("enrollment_count", Long.class),
              row.get("confirmed_receipt_count", Long.class),
              money(row.get("confirmed_receipt_amount", BigDecimal.class)),
              row.get("voided_receipt_count", Long.class),
              money(row.get("voided_receipt_amount", BigDecimal.class)),
              row.get("lesson_count", Long.class),
              row.get("closed_lesson_count", Long.class),
              row.get("attendance_record_count", Long.class));
        });
  }

  @Override
  public CollectionSummary collectionSummary(
      UUID schoolId, String from, String to, String groupBy) {
    var dimension = dimension(groupBy);
    var start = reportDate(from, "起始日期");
    var end = reportDate(to, "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于起始日期");
    if (ChronoUnit.DAYS.between(start, end) > 366)
      throw new IllegalArgumentException("收款汇总日期范围不能超过367天");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var permission = actors.requireAction("FUNDS_READ");
    if (!permission.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金报表权限");
    return tx.execute(
        permission.tenantId(),
        () -> {
          schools.lockTenant(permission.tenantId());
          var verified = actors.requireActionInTransaction("FUNDS_READ");
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金报表权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
          return summarize(schoolId, start, end, dimension, amountTypes);
        });
  }

  @Override
  public String exportCollectionSummaryCsv(UUID schoolId, String from, String to, String groupBy) {
    var dimension = dimension(groupBy);
    var start = reportDate(from, "起始日期");
    var end = reportDate(to, "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于起始日期");
    if (ChronoUnit.DAYS.between(start, end) > 366)
      throw new IllegalArgumentException("收款汇总日期范围不能超过367天");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var permission = actors.requireAction("FUNDS_READ");
    if (!permission.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金报表权限");
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          permission.tenantId(),
          () -> {
            schools.lockTenant(permission.tenantId());
            var verified = actors.requireActionInTransaction("FUNDS_READ");
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校资金报表权限");
            var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
            var summary = summarize(schoolId, start, end, dimension, amountTypes);
            var csv = new StringBuilder("\ufeff");
            csv.append("日期,方式,校区,实收笔数,实收金额,退款笔数,退款金额,净额\r\n");
            for (var row : summary.rows())
              csv.append(CsvExport.cell(row.day()))
                  .append(',')
                  .append(CsvExport.cell(row.method()))
                  .append(',')
                  .append(CsvExport.cell(row.campusName()))
                  .append(',')
                  .append(row.receiptCount())
                  .append(',')
                  .append(row.receiptAmount())
                  .append(',')
                  .append(row.refundCount())
                  .append(',')
                  .append(row.refundAmount())
                  .append(',')
                  .append(row.netAmount())
                  .append("\r\n");
            long receiptCount = 0;
            long refundCount = 0;
            for (var row : summary.rows()) {
              receiptCount += row.receiptCount();
              refundCount += row.refundCount();
            }
            csv.append("合计,,")
                .append(receiptCount)
                .append(',')
                .append(summary.receiptTotal())
                .append(',')
                .append(refundCount)
                .append(',')
                .append(summary.refundTotal())
                .append(',')
                .append(summary.netTotal())
                .append("\r\n");
            sql.execute(
                "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id) values (?,?,?,?,?,?,?)",
                permission.tenantId(),
                verified.accountId(),
                "COLLECTION_SUMMARY_EXPORTED",
                schoolId,
                schoolId,
                "group_by=" + dimension + ";rows=" + summary.rows().size(),
                RequestTrace.id());
            return csv.toString();
          });
    }
  }

  private CollectionSummary summarize(
      UUID schoolId,
      LocalDate start,
      LocalDate end,
      String dimension,
      CodedValueScope amountTypes) {
    var accumulator = new java.util.LinkedHashMap<Object, Accumulator>();
    if ("CAMPUS".equals(dimension)) {
      var binds = new java.util.ArrayList<Object>();
      binds.add(schoolId);
      binds.add(start);
      binds.add(end);
      addCodedValueBindings(binds, amountTypes);
      for (var row :
          sql.fetch(
              "select coalesce(e.campus_id,s.campus_id) as key1,u.name as name1,count(*) as cnt,coalesce(sum(r.amount),0) as total "
                  + "from funds.unreversed_receipt r join archive.student s on s.id=r.student_id and s.tenant_id=r.tenant_id "
                  + "left join enrollment.enrollment e on e.id=coalesce(r.intended_enrollment_id,(select a.enrollment_id from funds.allocation a where a.receipt_id=r.id and a.tenant_id=r.tenant_id and a.status='ACTIVE' limit 1)) "
                  + "left join organization.unit u on u.id=coalesce(e.campus_id,s.campus_id) and u.tenant_id=r.tenant_id "
                  + "where r.school_id=? and r.occurred_on between ? and ? and r.status='CONFIRMED'"
                  + codedValueFilter("r.purpose", amountTypes)
                  + " group by 1,2 order by 2",
              binds.toArray())) {
        var key = row.get("key1", UUID.class);
        var acc = accumulator.computeIfAbsent(key, ignored -> new Accumulator());
        acc.campusName = row.get("name1", String.class);
        acc.receiptCount += row.get("cnt", Long.class);
        acc.receiptAmount = acc.receiptAmount.add(row.get("total", BigDecimal.class));
      }
      var refundBinds = new java.util.ArrayList<Object>();
      refundBinds.add(schoolId);
      refundBinds.add(start);
      refundBinds.add(end);
      for (var row :
          sql.fetch(
              "select coalesce(e.campus_id,s.campus_id) as key1,u.name as name1,count(*) as cnt,coalesce(sum(cr.amount),0) as total "
                  + "from funds.cash_refund cr join archive.student s on s.id=cr.student_id and s.tenant_id=cr.tenant_id "
                  + "left join enrollment.enrollment e on e.id=cr.enrollment_id and e.tenant_id=cr.tenant_id "
                  + "left join organization.unit u on u.id=coalesce(e.campus_id,s.campus_id) and u.tenant_id=cr.tenant_id "
                  + "where cr.school_id=? and cr.status='PAID' and (cr.paid_at at time zone 'Asia/Shanghai')::date between ? and ? "
                  + "group by 1,2 order by 2",
              refundBinds.toArray())) {
        var key = row.get("key1", UUID.class);
        var acc = accumulator.computeIfAbsent(key, ignored -> new Accumulator());
        if (acc.campusName == null) acc.campusName = row.get("name1", String.class);
        acc.refundCount += row.get("cnt", Long.class);
        acc.refundAmount = acc.refundAmount.add(row.get("total", BigDecimal.class));
      }
    } else {
      var receiptKey = "DAY".equals(dimension) ? "r.occurred_on" : "r.method";
      var binds = new java.util.ArrayList<Object>();
      binds.add(schoolId);
      binds.add(start);
      binds.add(end);
      addCodedValueBindings(binds, amountTypes);
      for (var row :
          sql.fetch(
              "select "
                  + receiptKey
                  + " as key1,count(*) as cnt,coalesce(sum(r.amount),0) as total from funds.unreversed_receipt r "
                  + "where r.school_id=? and r.occurred_on between ? and ? and r.status='CONFIRMED'"
                  + codedValueFilter("r.purpose", amountTypes)
                  + " group by 1 order by 1",
              binds.toArray())) {
        Object key =
            "DAY".equals(dimension)
                ? row.get("key1", LocalDate.class).toString()
                : row.get("key1", String.class);
        var acc = accumulator.computeIfAbsent(key, ignored -> new Accumulator());
        acc.receiptCount += row.get("cnt", Long.class);
        acc.receiptAmount = acc.receiptAmount.add(row.get("total", BigDecimal.class));
      }
      var refundKey =
          "DAY".equals(dimension) ? "(cr.paid_at at time zone 'Asia/Shanghai')::date" : "'CASH'";
      var refundBinds = new java.util.ArrayList<Object>();
      refundBinds.add(schoolId);
      refundBinds.add(start);
      refundBinds.add(end);
      for (var row :
          sql.fetch(
              "select "
                  + refundKey
                  + " as key1,count(*) as cnt,coalesce(sum(cr.amount),0) as total from funds.cash_refund cr "
                  + "where cr.school_id=? and cr.status='PAID' and (cr.paid_at at time zone 'Asia/Shanghai')::date between ? and ? group by 1 order by 1",
              refundBinds.toArray())) {
        Object key =
            "DAY".equals(dimension)
                ? row.get("key1", LocalDate.class).toString()
                : row.get("key1", String.class);
        var acc = accumulator.computeIfAbsent(key, ignored -> new Accumulator());
        acc.refundCount += row.get("cnt", Long.class);
        acc.refundAmount = acc.refundAmount.add(row.get("total", BigDecimal.class));
      }
    }
    CsvExport.requireComplete(accumulator.size());
    var rows = new java.util.ArrayList<CollectionSummaryRow>();
    var receiptTotal = BigDecimal.ZERO;
    var refundTotal = BigDecimal.ZERO;
    for (var entry : accumulator.entrySet()) {
      var acc = entry.getValue();
      var net = acc.receiptAmount.subtract(acc.refundAmount);
      receiptTotal = receiptTotal.add(acc.receiptAmount);
      refundTotal = refundTotal.add(acc.refundAmount);
      rows.add(
          new CollectionSummaryRow(
              "DAY".equals(dimension) ? entry.getKey().toString() : null,
              "METHOD".equals(dimension) ? entry.getKey().toString() : null,
              "CAMPUS".equals(dimension) ? (UUID) entry.getKey() : null,
              "CAMPUS".equals(dimension) ? acc.campusName : null,
              acc.receiptCount,
              money(acc.receiptAmount),
              acc.refundCount,
              money(acc.refundAmount),
              money(net)));
    }
    return new CollectionSummary(
        rows, money(receiptTotal), money(refundTotal), money(receiptTotal.subtract(refundTotal)));
  }

  private static String dimension(String groupBy) {
    if (groupBy == null || groupBy.isBlank()) return "CAMPUS";
    var value = groupBy.trim().toUpperCase(java.util.Locale.ROOT);
    if (!value.equals("DAY") && !value.equals("METHOD") && !value.equals("CAMPUS"))
      throw new IllegalArgumentException("分组维度须为 DAY、METHOD 或 CAMPUS");
    return value;
  }

  private static final class Accumulator {
    private long receiptCount;
    private BigDecimal receiptAmount = BigDecimal.ZERO;
    private long refundCount;
    private BigDecimal refundAmount = BigDecimal.ZERO;
    private String campusName;
  }

  private LocalDate reportDate(String value, String label) {
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException | NullPointerException error) {
      throw new IllegalArgumentException(label + "格式无效，应为 YYYY-MM-DD");
    }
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

  private static void addCodedValueBindings(
      java.util.List<Object> bindings, CodedValueScope scope) {
    appendCodes(bindings, scope);
  }

  private static void appendCodes(java.util.List<Object> bindings, CodedValueScope scope) {
    if (!scope.unrestricted()) bindings.addAll(new java.util.TreeSet<>(scope.itemCodes()));
  }

  private String money(BigDecimal value) {
    return value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }
}
