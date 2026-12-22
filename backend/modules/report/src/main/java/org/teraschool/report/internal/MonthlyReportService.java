package org.teraschool.report.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CodedValueScope;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.report.api.MonthlyBlock;
import org.teraschool.report.api.MonthlyMetric;
import org.teraschool.report.api.MonthlyReport;
import org.teraschool.report.api.MonthlyReportQueries;
import org.teraschool.report.api.ReportConflict;

/**
 * 月度运营报告（K03-01）：招生、报名收款、退费、成本支出、课消与教师课时六个内容块，每个指标给出上月对照。
 *
 * <p>定稿后读取的是定稿时的快照（report.monthly_report.content）；未定稿月份按当前业务事实实时计算并标 provisional，
 * 因此同一个月在定稿前的多次访问可能得到不同数字。财务月结表（finance.month_settlement）不在本批次交付范围内，
 * 费用支出表（finance.expense）也由财务流单独建设，本服务在运行时探测器是否存在：存在才并入对应内容块，不存在则在块备注中说明， 避免迁移对尚未合并的表形成硬依赖。
 */
@Service
class MonthlyReportService implements MonthlyReportQueries {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String READ = "REPORT_READ";
  private static final String EXPORT = "REPORT_EXPORT";
  private static final String FINALIZE = "REPORT_MONTHLY_FINALIZE";
  private static final String DOMAIN = "MONTHLY";
  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  private static final String EXPENSE_NOTE = "财务费用支出表尚未在本环境上线，本块只统计市场活动实付成本；合并财务流后自动并入费用支出。";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  MonthlyReportService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public MonthlyReport monthly(UUID schoolId, String period) {
    var month = month(period);
    requireSchoolId(schoolId);
    return read(
        READ,
        schoolId,
        scope -> {
          var report = load(scope, month);
          audit(scope, "REPORT_QUERIED", metricCount(report), month);
          return report;
        });
  }

  @Override
  public MonthlyReport finalizeMonthly(UUID schoolId, String period, UUID requestId) {
    var month = month(period);
    requireSchoolId(schoolId);
    if (requestId == null) throw new IllegalArgumentException("需要请求编号 requestId");
    return read(
        FINALIZE,
        schoolId,
        scope -> {
          var fingerprint = fingerprint(schoolId, month.toString());
          var existing = storedByRequest(scope.tenantId(), schoolId, requestId);
          if (existing != null) {
            if (!fingerprint.equals(existing.fingerprint()))
              throw new ReportConflict("IDEMPOTENCY_MISMATCH");
            return view(scope.tenantId(), schoolId, existing);
          }
          if (storedByPeriod(scope.tenantId(), schoolId, month.toString()) != null)
            throw new ReportConflict("MONTHLY_REPORT_FINALIZED");
          var live = compute(scope, month, true);
          var content =
              new StoredContent(
                  live.schoolName(), live.period(), live.generatedAt(), live.note(), live.blocks());
          try {
            sql.execute(
                "insert into report.monthly_report(tenant_id,school_id,period,content,status,finalized_by,finalized_at,request_id,fingerprint,created_at,updated_at) "
                    + "values (?,?,?,?::jsonb,?,?,now(),?,?,now(),now())",
                scope.tenantId(),
                schoolId,
                month.toString(),
                JSON.writeValueAsString(content),
                "FINALIZED",
                scope.accountId(),
                requestId,
                fingerprint);
          } catch (DataAccessException error) {
            // 并发定稿时唯一键抢先落库：按同一请求重放规则返回先到的那份快照。
            var raced = storedByRequest(scope.tenantId(), schoolId, requestId);
            if (raced != null && fingerprint.equals(raced.fingerprint()))
              return view(scope.tenantId(), schoolId, raced);
            throw new ReportConflict("MONTHLY_REPORT_FINALIZED");
          } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("月度报告快照序列化失败", error);
          }
          var stored = storedByRequest(scope.tenantId(), schoolId, requestId);
          if (stored == null) throw new IllegalStateException("月度报告定稿后未能读取快照");
          audit(scope, "REPORT_MONTHLY_FINALIZED", metricCount(live), month);
          return view(scope.tenantId(), schoolId, stored);
        });
  }

  @Override
  public String exportMonthlyCsv(UUID schoolId, String period) {
    var month = month(period);
    requireSchoolId(schoolId);
    return read(
        EXPORT,
        schoolId,
        scope -> {
          var report = load(scope, month);
          var total = metricCount(report);
          CsvExport.requireComplete(total);
          audit(scope, "REPORT_EXPORTED", total, month);
          var csv = new StringBuilder("\ufeff");
          csv.append("区块,指标,本月,上月,变化,变化率,单位\r\n");
          for (var block : report.blocks())
            for (var metric : block.metrics())
              csv.append(cell(block.label()))
                  .append(",")
                  .append(cell(metric.label()))
                  .append(",")
                  .append(cell(metric.value()))
                  .append(",")
                  .append(cell(metric.previous()))
                  .append(",")
                  .append(cell(metric.change()))
                  .append(",")
                  .append(cell(metric.changeRate()))
                  .append(",")
                  .append(cell(metric.unit()))
                  .append("\r\n");
          return csv.toString();
        });
  }

  // ------------------------------------------------------------ 权限与范围

  /** 报表查询/导出/定稿共用的授权入口：动作学校范围 + 机构锁内复核 + 金额类型范围。 */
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

  private static void requireSchoolId(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
  }

  // ------------------------------------------------------------ 读取与定稿快照

  private MonthlyReport load(Scope scope, YearMonth month) {
    var stored = storedByPeriod(scope.tenantId(), scope.schoolId(), month.toString());
    if (stored != null) return view(scope.tenantId(), scope.schoolId(), stored);
    return compute(scope, month, true);
  }

  private MonthlyReport compute(Scope scope, YearMonth month, boolean provisional) {
    var current = facts(scope, month);
    var previous = facts(scope, month.minusMonths(1));
    var expenseAvailable = expenseAvailable();
    var blocks = new ArrayList<MonthlyBlock>();
    blocks.add(admissionsBlock(current, previous));
    blocks.add(enrollmentBlock(current, previous));
    blocks.add(refundBlock(current, previous));
    blocks.add(expenseBlock(current, previous, expenseAvailable));
    blocks.add(consumptionBlock(current, previous));
    blocks.add(teachingBlock(current, previous));
    var note = provisional ? "该月尚未定稿，数据按当前业务事实实时计算，后续业务变动会反映在预览中。" : "该月报告已定稿，读取的是定稿时保存的快照。";
    return new MonthlyReport(
        scope.schoolId(),
        scope.schoolName(),
        month.toString(),
        "DRAFT",
        true,
        Instant.now().toString(),
        null,
        null,
        null,
        blocks,
        note);
  }

  private MonthlyBlock admissionsBlock(Facts current, Facts previous) {
    var conversion = rate(current.converted(), current.registered());
    var previousConversion = rate(previous.converted(), previous.registered());
    return new MonthlyBlock(
        "ADMISSIONS",
        "招生",
        List.of(
            count("registered", "登记人数", current.registered(), previous.registered(), "人"),
            count(
                "effectiveConsult",
                "有效咨询",
                current.effectiveConsult(),
                previous.effectiveConsult(),
                "人"),
            count("converted", "转学员", current.converted(), previous.converted(), "人"),
            percent("conversionRate", "转化率", conversion, previousConversion)),
        "登记按客户建档时间、有效咨询按首次有效咨询时间、转学员按转学员时间落入本月。");
  }

  private static MonthlyBlock enrollmentBlock(Facts current, Facts previous) {
    return new MonthlyBlock(
        "ENROLLMENT",
        "报名与收款",
        List.of(
            count(
                "enrollmentCount",
                "报名笔数",
                current.enrollmentCount(),
                previous.enrollmentCount(),
                "笔"),
            money("receivable", "应收金额", current.receivable(), previous.receivable()),
            count("receiptCount", "收款笔数", current.receiptCount(), previous.receiptCount(), "笔"),
            money("receiptAmount", "实收金额", current.receiptAmount(), previous.receiptAmount())),
        "应收=报名价+服务费，按报名时间归月；实收只计本月已确认收款，按收款发生日归月。");
  }

  private static MonthlyBlock refundBlock(Facts current, Facts previous) {
    return new MonthlyBlock(
        "REFUND",
        "退费",
        List.of(
            count("refundCount", "退款笔数", current.refundCount(), previous.refundCount(), "笔"),
            money("refundAmount", "退款金额", current.refundAmount(), previous.refundAmount()),
            count(
                "pendingRefundCount",
                "待付退款",
                current.pendingRefundCount(),
                previous.pendingRefundCount(),
                "笔")),
        "退款只计已付款现金退款并按付款日归月；待付退款单列，不计入退款金额。");
  }

  private static MonthlyBlock expenseBlock(Facts current, Facts previous, boolean available) {
    var metrics = new ArrayList<MonthlyMetric>();
    metrics.add(money("campaignCost", "市场活动实付成本", current.campaignCost(), previous.campaignCost()));
    if (available)
      metrics.add(
          money("expenseAmount", "费用支出", current.expenseAmount(), previous.expenseAmount()));
    return new MonthlyBlock(
        "EXPENSE",
        "成本支出",
        metrics,
        available ? "市场活动成本按活动开始日期归月；费用支出按支出发生日归月，只计已记账单据。" : EXPENSE_NOTE);
  }

  private static MonthlyBlock consumptionBlock(Facts current, Facts previous) {
    return new MonthlyBlock(
        "CONSUMPTION",
        "课消",
        List.of(
            count(
                "consumptionCount",
                "课消笔数",
                current.consumptionCount(),
                previous.consumptionCount(),
                "笔"),
            hours(
                "consumptionHours",
                "课消课时",
                current.consumptionHours(),
                previous.consumptionHours()),
            money(
                "consumptionAmount",
                "课消金额",
                current.consumptionAmount(),
                previous.consumptionAmount())),
        "课消按过账时间归月，金额为课消记账金额。");
  }

  private static MonthlyBlock teachingBlock(Facts current, Facts previous) {
    return new MonthlyBlock(
        "TEACHING",
        "教师课时",
        List.of(
            count("lessonCount", "课次", current.lessonCount(), previous.lessonCount(), "次"),
            hours("lessonHours", "课时", current.lessonHours(), previous.lessonHours()),
            count("teacherCount", "授课教师", current.teacherCount(), previous.teacherCount(), "人")),
        "课次与课时按上课日期归月，教师数按课次上的教师姓名去重。");
  }

  // ------------------------------------------------------------ 取数

  private Facts facts(Scope scope, YearMonth month) {
    var from = month.atDay(1);
    var to = month.atEndOfMonth();
    var tenantId = scope.tenantId();
    var schoolId = scope.schoolId();
    long registered =
        scalarLong(
            "select count(*) from admissions.customer where tenant_id=? and school_id=? and merged_into_id is null "
                + "and (created_at at time zone 'Asia/Shanghai')::date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    long effectiveConsult =
        scalarLong(
            "select count(*) from admissions.customer where tenant_id=? and school_id=? and effective_consult_at is not null "
                + "and (effective_consult_at at time zone 'Asia/Shanghai')::date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    long converted =
        scalarLong(
            "select count(distinct customer_id) from admissions.customer_student_link "
                + "where tenant_id=? and school_id=? and (created_at at time zone 'Asia/Shanghai')::date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    var enrollment =
        sql.fetchOne(
            "select count(*) as cnt, coalesce(sum(coalesce(price,0)+coalesce(service_fee,0)),0) as total "
                + "from enrollment.enrollment where tenant_id=? and school_id=? "
                + "and (created_at at time zone 'Asia/Shanghai')::date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    var receipt =
        sql.fetchOne(
            "select count(*) as cnt, coalesce(sum(amount),0) as total from funds.unreversed_receipt r "
                + "where r.tenant_id=? and r.school_id=? and r.status='CONFIRMED' and r.occurred_on between ? and ?"
                + codedValueFilter("r.purpose", scope.amountTypes()),
            binds(tenantId, schoolId, from, to, scope.amountTypes()));
    var refund =
        sql.fetchOne(
            "select count(*) as cnt, coalesce(sum(amount),0) as total from funds.cash_refund "
                + "where tenant_id=? and school_id=? and status='PAID' "
                + "and (paid_at at time zone 'Asia/Shanghai')::date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    long pendingRefundCount =
        scalarLong(
            "select count(*) from funds.cash_refund where tenant_id=? and school_id=? and status='PREPARED' "
                + "and (prepared_at at time zone 'Asia/Shanghai')::date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    var campaign =
        sql.fetchOne(
            "select coalesce(sum(actual_amount),0) as total from admissions.marketing_campaign "
                + "where tenant_id=? and school_id=? and start_date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    var consumption =
        sql.fetchOne(
            "select count(*) as cnt, coalesce(sum(c.hours),0) as hours, coalesce(sum(c.amount),0) as total "
                + "from teaching.consumption c join enrollment.enrollment e on e.id=c.enrollment_id "
                + "where e.tenant_id=? and e.school_id=? "
                + "and (c.posted_at at time zone 'Asia/Shanghai')::date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    var lesson =
        sql.fetchOne(
            "select count(*) as cnt, coalesce(sum(l.hours),0) as hours, count(distinct l.teacher_name) as teachers "
                + "from teaching.lesson l join teaching.class c on c.id=l.class_id "
                + "where c.tenant_id=? and c.school_id=? and l.lesson_date between ? and ?",
            tenantId,
            schoolId,
            from,
            to);
    var expenseAvailable = expenseAvailable();
    var expenseAmount = BigDecimal.ZERO;
    if (expenseAvailable)
      expenseAmount =
          money(
              sql.fetchOne(
                  "select coalesce(sum(amount),0) as total from finance.expense "
                      + "where tenant_id=? and school_id=? and status='RECORDED' and occurred_on between ? and ?",
                  tenantId,
                  schoolId,
                  from,
                  to));
    return new Facts(
        registered,
        effectiveConsult,
        converted,
        bigCount(enrollment, "cnt"),
        money(enrollment),
        bigCount(receipt, "cnt"),
        money(receipt),
        bigCount(refund, "cnt"),
        money(refund),
        pendingRefundCount,
        money(campaign),
        expenseAmount,
        bigCount(consumption, "cnt"),
        decimal(consumption, "hours"),
        money(consumption),
        bigCount(lesson, "cnt"),
        decimal(lesson, "hours"),
        bigCount(lesson, "teachers"));
  }

  private boolean expenseAvailable() {
    var row = sql.fetchOne("select to_regclass('finance.expense') as t");
    return row != null && row.get("t") != null;
  }

  private long scalarLong(String query, Object... args) {
    var row = sql.fetchOne(query, args);
    return bigCount(row, "count");
  }

  private static long bigCount(org.jooq.Record row, String column) {
    if (row == null) return 0L;
    var value = row.get(column, Long.class);
    return value == null ? 0L : value;
  }

  private static BigDecimal money(org.jooq.Record row) {
    if (row == null) return BigDecimal.ZERO.setScale(2);
    return money(row.get("total", BigDecimal.class));
  }

  private static BigDecimal decimal(org.jooq.Record row, String column) {
    if (row == null) return BigDecimal.ZERO.setScale(2);
    var value = row.get(column, BigDecimal.class);
    return money(value);
  }

  private static BigDecimal money(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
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

  private static Object[] binds(
      UUID tenantId, UUID schoolId, LocalDate from, LocalDate to, CodedValueScope scope) {
    var values = new ArrayList<Object>();
    values.add(tenantId);
    values.add(schoolId);
    values.add(from);
    values.add(to);
    if (!scope.unrestricted()) values.addAll(scope.itemCodes());
    return values.toArray();
  }

  // ------------------------------------------------------------ 快照读取

  private Stored storedByRequest(UUID tenantId, UUID schoolId, UUID requestId) {
    return stored(
        "select content::text as content, finalized_by, finalized_at, fingerprint from report.monthly_report "
            + "where tenant_id=? and school_id=? and request_id=?",
        tenantId,
        schoolId,
        requestId);
  }

  private Stored storedByPeriod(UUID tenantId, UUID schoolId, String period) {
    return stored(
        "select content::text as content, finalized_by, finalized_at, fingerprint from report.monthly_report "
            + "where tenant_id=? and school_id=? and period=? and status='FINALIZED'",
        tenantId,
        schoolId,
        period);
  }

  private Stored stored(String query, Object... args) {
    var row = sql.fetchOne(query, args);
    if (row == null) return null;
    return new Stored(
        row.get("content", String.class),
        row.get("finalized_by", UUID.class),
        row.get("finalized_at", OffsetDateTime.class),
        row.get("fingerprint", String.class));
  }

  private MonthlyReport view(UUID tenantId, UUID schoolId, Stored stored) {
    final StoredContent content;
    try {
      content = JSON.readValue(stored.content(), StoredContent.class);
    } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
      throw new IllegalStateException("月度报告快照内容无法解析", error);
    }
    String finalizedByName = null;
    if (stored.finalizedBy() != null) {
      var name =
          sql.fetchOne(
              "select login from identity.account where tenant_id=? and id=?",
              tenantId,
              stored.finalizedBy());
      if (name != null) finalizedByName = name.get("login", String.class);
    }
    return new MonthlyReport(
        schoolId,
        content.schoolName(),
        content.period(),
        "FINALIZED",
        false,
        content.generatedAt(),
        stored.finalizedAt() == null ? null : stored.finalizedAt().toInstant().toString(),
        stored.finalizedBy() == null ? null : stored.finalizedBy().toString(),
        finalizedByName,
        content.blocks(),
        content.note());
  }

  // ------------------------------------------------------------ 审计

  private void audit(Scope scope, String action, int rows, YearMonth month) {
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
          month.atDay(1),
          month.atEndOfMonth(),
          Optional.ofNullable(RequestTrace.id()).orElseGet(UUID::randomUUID));
    }
  }

  // ------------------------------------------------------------ 指标构造

  private static MonthlyMetric count(
      String key, String label, long current, long previous, String unit) {
    return new MonthlyMetric(
        key,
        label,
        Long.toString(current),
        Long.toString(previous),
        Long.toString(current - previous),
        changeRate(BigDecimal.valueOf(current), BigDecimal.valueOf(previous)),
        unit);
  }

  private static MonthlyMetric money(
      String key, String label, BigDecimal current, BigDecimal previous) {
    var cur = money(current);
    var prev = money(previous);
    return new MonthlyMetric(
        key,
        label,
        cur.toPlainString(),
        prev.toPlainString(),
        cur.subtract(prev).toPlainString(),
        changeRate(cur, prev),
        "元");
  }

  private static MonthlyMetric hours(
      String key, String label, BigDecimal current, BigDecimal previous) {
    var cur = money(current);
    var prev = money(previous);
    return new MonthlyMetric(
        key,
        label,
        cur.toPlainString(),
        prev.toPlainString(),
        cur.subtract(prev).toPlainString(),
        changeRate(cur, prev),
        "课时");
  }

  private static MonthlyMetric percent(
      String key, String label, BigDecimal current, BigDecimal previous) {
    var cur = money(current);
    var prev = money(previous);
    return new MonthlyMetric(
        key,
        label,
        cur.toPlainString(),
        prev.toPlainString(),
        cur.subtract(prev).toPlainString(),
        null,
        "%");
  }

  private static String changeRate(BigDecimal current, BigDecimal previous) {
    if (previous.signum() == 0) return null;
    return current
        .subtract(previous)
        .multiply(HUNDRED)
        .divide(previous, 2, RoundingMode.HALF_UP)
        .toPlainString();
  }

  private static BigDecimal rate(long part, long whole) {
    if (whole == 0) return BigDecimal.ZERO;
    return BigDecimal.valueOf(part)
        .multiply(HUNDRED)
        .divide(BigDecimal.valueOf(whole), 2, RoundingMode.HALF_UP);
  }

  private static int metricCount(MonthlyReport report) {
    var count = 0;
    for (var block : report.blocks()) count += block.metrics().size();
    return count;
  }

  private static String cell(String value) {
    return CsvExport.cell(value == null ? "" : value);
  }

  // ------------------------------------------------------------ 期间与指纹

  private static YearMonth month(String period) {
    try {
      return YearMonth.parse(period);
    } catch (DateTimeParseException | NullPointerException error) {
      throw new IllegalArgumentException("期间格式无效，应为 YYYY-MM");
    }
  }

  private static String fingerprint(UUID schoolId, String period) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : List.of(schoolId.toString(), period))
        digest.update(part.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  // ------------------------------------------------------------ 内部记录

  private record Scope(
      UUID tenantId,
      UUID accountId,
      UUID schoolId,
      String schoolName,
      CodedValueScope amountTypes) {}

  private record Stored(
      String content, UUID finalizedBy, OffsetDateTime finalizedAt, String fingerprint) {}

  /** 快照内容：学校名与周期随内容一起冻结，避免学校改名后历史报告换名。 */
  public record StoredContent(
      String schoolName,
      String period,
      String generatedAt,
      String note,
      List<MonthlyBlock> blocks) {}

  private record Facts(
      long registered,
      long effectiveConsult,
      long converted,
      long enrollmentCount,
      BigDecimal receivable,
      long receiptCount,
      BigDecimal receiptAmount,
      long refundCount,
      BigDecimal refundAmount,
      long pendingRefundCount,
      BigDecimal campaignCost,
      BigDecimal expenseAmount,
      long consumptionCount,
      BigDecimal consumptionHours,
      BigDecimal consumptionAmount,
      long lessonCount,
      BigDecimal lessonHours,
      long teacherCount) {}
}
