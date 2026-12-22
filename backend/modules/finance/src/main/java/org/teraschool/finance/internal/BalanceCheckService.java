package org.teraschool.finance.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.finance.api.BalanceCheckGroup;
import org.teraschool.finance.api.BalanceCheckQueries;
import org.teraschool.finance.api.BalanceCheckReport;
import org.teraschool.finance.api.BalanceCheckRow;
import org.teraschool.finance.api.BalanceCheckSummary;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 资金、课时与差异核对（H14-01）。
 *
 * <p>报表只读原始凭证与台账，不信任任何派生余额字段：资金侧从 funds.account_entry / receipt / allocation / cash_refund 重算，课时侧从
 * enrollment / teaching.consumption / hours_cancellation 重算。查询不检查锁月：锁月只约束写入口，锁定期间照样要能做历史对账。
 */
@Service
class BalanceCheckService implements BalanceCheckQueries {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  BalanceCheckService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public BalanceCheckReport balanceCheck(
      UUID schoolId, String from, String to, String filter, int page, int size) {
    var range = range(from, to);
    var scope = filter(filter);
    if (page < 0 || page > 100000 || size < 1 || size > 200)
      throw new IllegalArgumentException("分页超出范围");
    var permission = requireReportPermission(schoolId);
    return tx.execute(
        permission.tenantId(),
        () -> {
          schools.lockTenant(permission.tenantId());
          requireReportPermissionInTransaction(schoolId);
          var rows = rows(schoolId, range, scope, page, size);
          return new BalanceCheckReport(
              summary(schoolId, range),
              rows.items(),
              page,
              size,
              rows.total(),
              groups(schoolId, range, "SETTLEMENT_MODE"),
              groups(schoolId, range, "CAMPUS"));
        });
  }

  @Override
  public String exportBalanceCheckCsv(UUID schoolId, String from, String to, String filter) {
    var range = range(from, to);
    var scope = filter(filter);
    var permission = requireReportPermission(schoolId);
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          permission.tenantId(),
          () -> {
            schools.lockTenant(permission.tenantId());
            var verified = requireReportPermissionInTransaction(schoolId);
            var args = new ArrayList<Object>();
            var query =
                "with "
                    + detailCte(args, schoolId, range)
                    + " select d.enrollment_id,d.student_id,d.settlement_mode,d.price,d.received,d.allocated,"
                    + "d.consumed,d.refunded,d.account_balance,d.fund_diff,d.hours,d.consumed_hours,"
                    + "d.cancelled,d.hours_diff,s.name as student_name,u.name as campus_name "
                    + "from diffed d left join archive.student s on s.id=d.student_id "
                    + "left join organization.unit u on u.id=d.campus_id "
                    + mismatchOnly(scope)
                    + " order by abs(d.fund_diff) desc,abs(d.hours_diff) desc,d.enrollment_id limit ?";
            args.add(5001);
            var fetched = sql.fetch(query, args.toArray());
            CsvExport.requireComplete(fetched.size());
            var csv = new StringBuilder("\ufeff");
            csv.append("报名,学员,校区,结算方式,应收,已收,已分配,已消费,已退,账户余额,资金差异," + "已购课时,已消费课时,剩余课时,课时差异\r\n");
            BigDecimal fundDifference = BigDecimal.ZERO;
            BigDecimal hoursDifference = BigDecimal.ZERO;
            for (var row : fetched) {
              var values =
                  new String[] {
                    text(row, "enrollment_id"),
                    text(row, "student_name"),
                    text(row, "campus_name"),
                    modeLabel(row.get("settlement_mode", Integer.class)),
                    money(row.get("price", BigDecimal.class)),
                    money(row.get("received", BigDecimal.class)),
                    money(row.get("allocated", BigDecimal.class)),
                    money(row.get("consumed", BigDecimal.class)),
                    money(row.get("refunded", BigDecimal.class)),
                    money(row.get("account_balance", BigDecimal.class)),
                    money(row.get("fund_diff", BigDecimal.class)),
                    hours(row.get("hours", BigDecimal.class)),
                    hours(row.get("consumed_hours", BigDecimal.class)),
                    hours(
                        row.get("hours", BigDecimal.class)
                            .subtract(row.get("consumed_hours", BigDecimal.class))
                            .subtract(row.get("cancelled", BigDecimal.class))),
                    hours(row.get("hours_diff", BigDecimal.class))
                  };
              for (var i = 0; i < values.length; i++) {
                if (i > 0) csv.append(',');
                csv.append(CsvExport.cell(values[i]));
              }
              csv.append("\r\n");
              fundDifference = fundDifference.add(row.get("fund_diff", BigDecimal.class));
              hoursDifference = hoursDifference.add(row.get("hours_diff", BigDecimal.class));
            }
            csv.append("合计,,,,,,,,,")
                .append(money(fundDifference))
                .append(",,,")
                .append(hours(hoursDifference))
                .append("\r\n");
            sql.execute(
                "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id) values (?,?,?,?,?,?,?)",
                permission.tenantId(),
                verified.accountId(),
                "BALANCE_CHECK_EXPORTED",
                schoolId,
                schoolId,
                "filter=" + scope + ";rows=" + fetched.size(),
                RequestTrace.id());
            return csv.toString();
          });
    }
  }

  /**
   * 学校级汇总块，不受明细分页影响。
   *
   * <p>资金口径：实收 = 区间内 CONFIRMED 收款（occurred_on 归日）；现金退款 = 区间内 PAID 退款 （Asia/Shanghai
   * 支付日）；有效分配与账户余额是时点快照（历史累计）。账面差异 = 实收 − 退款 − 已消费 − 账户余额，账实一致时应为 0。课时口径：期间内新成立报名的已购课时 − 期间消费 −
   * 期间取消 = 期间剩余。
   */
  private BalanceCheckSummary summary(UUID schoolId, Range range) {
    var args = new ArrayList<Object>();
    var query =
        "with "
            + eventsCte(args, schoolId, range)
            + ",ledger as ("
            + "select coalesce(sum(e.amount) filter (where e.kind='OPENING'),0) as opening,"
            + "coalesce(sum(e.amount),0) as balance "
            + "from archive.student s left join funds.account_entry e on e.student_id=s.id "
            + "where s.school_id=?),period_receipts as ("
            + "select coalesce(sum(r.amount),0) as amount from funds.unreversed_receipt r "
            + "where r.school_id=? and r.status='CONFIRMED' and r.occurred_on between ? and ?"
            + "),period_refunds as ("
            + "select coalesce(sum(cr.amount),0) as amount from funds.cash_refund cr "
            + "where cr.school_id=? and cr.status='PAID' "
            + "and (cr.paid_at at time zone 'Asia/Shanghai')::date between ? and ?"
            + "),allocations as ("
            + "select coalesce(sum(a.amount),0) as amount from funds.allocation a "
            + "join funds.unreversed_receipt r on r.id=a.receipt_id "
            + "where r.school_id=? and a.status='ACTIVE'"
            + "),period_enrollments as ("
            + "select coalesce(sum(e.price),0) as receivable,coalesce(sum(e.hours),0) as hours "
            + "from enrollment.enrollment e where e.school_id=? "
            + "and (e.created_at at time zone 'Asia/Shanghai')::date between ? and ?"
            + "),period_cancellations as ("
            + "select coalesce(sum(h.hours),0) as hours from enrollment.hours_cancellation h "
            + "join enrollment.enrollment e on e.id=h.enrollment_id where e.school_id=? "
            + "and (h.applied_at at time zone 'Asia/Shanghai')::date between ? and ?"
            + "),event_totals as ("
            + "select coalesce(sum(hours),0) as hours,coalesce(sum(lesson_amount),0) as lesson_amount,"
            + "coalesce(sum(service_fee),0) as service_fee,coalesce(sum(extra_amount),0) as extra_amount,"
            + "coalesce(sum(difference_amount),0) as difference_amount,"
            + "coalesce(sum(refunded),0) as refunded from events) "
            + "select ledger.opening,ledger.balance,period_receipts.amount as receipts,"
            + "period_refunds.amount as refunds,allocations.amount as allocated,"
            + "period_enrollments.receivable,period_enrollments.hours as purchased_hours,"
            + "period_cancellations.hours as cancelled_hours,event_totals.hours as consumed_hours,"
            + "event_totals.lesson_amount,event_totals.service_fee,event_totals.extra_amount,"
            + "event_totals.difference_amount,event_totals.refunded "
            + "from ledger cross join period_receipts cross join period_refunds "
            + "cross join allocations cross join period_enrollments "
            + "cross join period_cancellations cross join event_totals";
    args.add(schoolId);
    args.add(schoolId);
    args.add(range.from());
    args.add(range.to());
    args.add(schoolId);
    args.add(range.from());
    args.add(range.to());
    args.add(schoolId);
    args.add(schoolId);
    args.add(range.from());
    args.add(range.to());
    args.add(schoolId);
    args.add(range.from());
    args.add(range.to());
    var row = sql.fetchOne(query, args.toArray());
    var receipts = row.get("receipts", BigDecimal.class);
    var refunds = row.get("refunds", BigDecimal.class);
    var balance = row.get("balance", BigDecimal.class);
    var lessonAmount = row.get("lesson_amount", BigDecimal.class);
    var serviceFee = row.get("service_fee", BigDecimal.class);
    var extraAmount = row.get("extra_amount", BigDecimal.class);
    var differenceAmount = row.get("difference_amount", BigDecimal.class);
    var consumed = lessonAmount.add(serviceFee).add(extraAmount).add(differenceAmount);
    var purchasedHours = row.get("purchased_hours", BigDecimal.class);
    var consumedHours = row.get("consumed_hours", BigDecimal.class);
    var cancelledHours = row.get("cancelled_hours", BigDecimal.class);
    return new BalanceCheckSummary(
        schoolId,
        range.fromText(),
        range.toText(),
        money(row.get("opening", BigDecimal.class)),
        money(receipts),
        money(refunds),
        money(row.get("allocated", BigDecimal.class)),
        money(balance),
        money(row.get("receivable", BigDecimal.class)),
        money(consumed),
        money(row.get("refunded", BigDecimal.class)),
        money(receipts.subtract(refunds).subtract(consumed).subtract(balance)),
        hours(purchasedHours),
        hours(consumedHours),
        hours(cancelledHours),
        hours(purchasedHours.subtract(consumedHours).subtract(cancelledHours)));
  }

  /**
   * 按报名的差异明细。资金差异 = 已收 − 已分配：收款已确认却没有分配、或收款被撤销而分配仍有效时暴露。 课时差异 = 已购课时 − 已取消课时 − 已排课程课时合计：超排或少排课程时暴露。
   */
  private RowPage rows(UUID schoolId, Range range, String scope, int page, int size) {
    var args = new ArrayList<Object>();
    var query =
        "with "
            + detailCte(args, schoolId, range)
            + " select d.enrollment_id,d.student_id,d.settlement_mode,d.price,d.received,d.allocated,"
            + "d.consumed,d.refunded,d.account_balance,d.fund_diff,d.hours,d.consumed_hours,"
            + "d.cancelled,d.hours_diff,s.name as student_name,u.name as campus_name,"
            + "count(*) over() as total_rows "
            + "from diffed d left join archive.student s on s.id=d.student_id "
            + "left join organization.unit u on u.id=d.campus_id "
            + mismatchOnly(scope)
            + " order by abs(d.fund_diff) desc,abs(d.hours_diff) desc,d.enrollment_id "
            + "limit ? offset ?";
    args.add(size);
    args.add((long) page * size);
    var fetched = sql.fetch(query, args.toArray());
    var items = new ArrayList<BalanceCheckRow>();
    long total = 0;
    for (var row : fetched) {
      total = row.get("total_rows", Long.class);
      items.add(
          new BalanceCheckRow(
              row.get("enrollment_id", UUID.class),
              row.get("student_id", UUID.class),
              text(row, "student_name"),
              text(row, "campus_name"),
              row.get("settlement_mode", Integer.class),
              money(row.get("price", BigDecimal.class)),
              money(row.get("received", BigDecimal.class)),
              money(row.get("allocated", BigDecimal.class)),
              money(row.get("consumed", BigDecimal.class)),
              money(row.get("refunded", BigDecimal.class)),
              money(row.get("account_balance", BigDecimal.class)),
              money(row.get("fund_diff", BigDecimal.class)),
              hours(row.get("hours", BigDecimal.class)),
              hours(row.get("consumed_hours", BigDecimal.class)),
              hours(
                  row.get("hours", BigDecimal.class)
                      .subtract(row.get("consumed_hours", BigDecimal.class))
                      .subtract(row.get("cancelled", BigDecimal.class))),
              hours(row.get("hours_diff", BigDecimal.class))));
    }
    if (fetched.isEmpty()) total = rowsTotal(schoolId, range, scope);
    return new RowPage(items, total);
  }

  /** 空页时窗口函数拿不到总数，用同一口径的计数查询补总行数。 */
  private long rowsTotal(UUID schoolId, Range range, String scope) {
    var args = new ArrayList<Object>();
    var query =
        "with "
            + detailCte(args, schoolId, range)
            + " select count(*) as total from diffed d "
            + mismatchOnly(scope);
    var row = sql.fetchOne(query, args.toArray());
    return row == null ? 0 : row.get("total", Long.class);
  }

  /** 差异分组小计：只统计有差异的报名，给出条数与小计。 */
  private List<BalanceCheckGroup> groups(UUID schoolId, Range range, String dimension) {
    var args = new ArrayList<Object>();
    var campus = "CAMPUS".equals(dimension);
    var query =
        "with "
            + detailCte(args, schoolId, range)
            + (campus
                ? " select u.id as group_key,coalesce(u.name,'') as group_label,"
                    + "count(*) as row_count,coalesce(sum(d.fund_diff),0) as fund_diff,"
                    + "coalesce(sum(d.hours_diff),0) as hours_diff from diffed d "
                    + "join enrollment.enrollment e on e.id=d.enrollment_id "
                    + "left join organization.unit u on u.id=e.campus_id "
                    + "where abs(d.fund_diff) > 0.01 or abs(d.hours_diff) > 0.01 "
                    + "group by u.id,u.name order by u.name nulls first"
                : " select d.settlement_mode as group_key,"
                    + "case d.settlement_mode when 0 then '自动' when 1 then '平均价格'"
                    + " when 2 then '课程匹配' when 3 then '完全匹配'"
                    + " when 4 then '平均价格·退课时后实际费用' when 5 then '完全匹配·退课时后实际费用'"
                    + " else '模式'||d.settlement_mode end as group_label,"
                    + "count(*) as row_count,coalesce(sum(d.fund_diff),0) as fund_diff,"
                    + "coalesce(sum(d.hours_diff),0) as hours_diff from diffed d "
                    + "where abs(d.fund_diff) > 0.01 or abs(d.hours_diff) > 0.01 "
                    + "group by d.settlement_mode order by d.settlement_mode");
    var groups = new ArrayList<BalanceCheckGroup>();
    for (var row : sql.fetch(query, args.toArray())) {
      var key = row.get("group_key");
      groups.add(
          new BalanceCheckGroup(
              dimension,
              key == null ? "" : key.toString(),
              text(row, "group_label"),
              row.get("row_count", Long.class),
              money(row.get("fund_diff", BigDecimal.class)),
              hours(row.get("hours_diff", BigDecimal.class))));
    }
    return groups;
  }

  /**
   * 每类消费事件一行，统一成 enrollment_id / hours / lesson_amount / service_fee / extra_amount /
   * difference_amount / refunded 七个字段，后续按报名聚合即可同时得到金额与课时。
   */
  private String eventsCte(List<Object> args, UUID schoolId, Range range) {
    var text =
        "events as ("
            + "select c.enrollment_id as enrollment_id,c.hours as hours,c.amount as lesson_amount,"
            + "0::numeric as service_fee,0::numeric as extra_amount,"
            + "0::numeric as difference_amount,0::numeric as refunded "
            + "from teaching.consumption c join enrollment.enrollment e on e.id=c.enrollment_id "
            + "left join teaching.lesson l on l.id=c.lesson_id "
            + "where e.school_id=? and coalesce(l.lesson_date,c.opening_occurred_on) between ? and ? "
            + "union all "
            + "select sf.enrollment_id,0::numeric,0::numeric,sf.amount,0::numeric,0::numeric,0::numeric "
            + "from enrollment.service_fee_consumption sf "
            + "join enrollment.enrollment e on e.id=sf.enrollment_id "
            + "where e.school_id=? and sf.status='APPROVED' and sf.consumed_on between ? and ? "
            + "union all "
            + "select ex.enrollment_id,0::numeric,0::numeric,0::numeric,ex.amount,0::numeric,0::numeric "
            + "from enrollment.extra_consumption ex join enrollment.enrollment e on e.id=ex.enrollment_id "
            + "where e.school_id=? and ex.status='APPROVED' and ex.occurred_on between ? and ? "
            + "union all "
            + "select d.enrollment_id,coalesce(d.hours_delta,0),0::numeric,0::numeric,0::numeric,"
            + "d.amount_delta,0::numeric from finance.difference_ledger d "
            + "join enrollment.enrollment e on e.id=d.enrollment_id "
            + "where e.school_id=? and d.status='APPROVED' and d.enrollment_id is not null "
            + "and to_date(d.period||'-01','YYYY-MM-DD') between ? and ? "
            + "union all "
            + "select cr.enrollment_id,0::numeric,0::numeric,0::numeric,0::numeric,0::numeric,cr.amount "
            + "from funds.cash_refund cr join enrollment.enrollment e on e.id=cr.enrollment_id "
            + "where e.school_id=? and cr.status='PAID' and cr.enrollment_id is not null "
            + "and (cr.paid_at at time zone 'Asia/Shanghai')::date between ? and ?"
            + ")";
    for (var i = 0; i < 5; i++) {
      args.add(schoolId);
      args.add(range.from());
      args.add(range.to());
    }
    return text;
  }

  /** 明细 CTE：期间事件 + 报名全量台账（已收、已分配、已退、已取消、课程课时），再由 diffed 求差。 */
  private String detailCte(List<Object> args, UUID schoolId, Range range) {
    var text =
        eventsCte(args, schoolId, range)
            + ",consumed as ("
            + "select enrollment_id,sum(hours) as hours,"
            + "sum(lesson_amount)+sum(service_fee)+sum(extra_amount)+sum(difference_amount) as amount "
            + "from events group by enrollment_id"
            + "),receipt_net as ("
            + "select r.id,r.amount-coalesce(sum(f.amount),0) as net from funds.unreversed_receipt r "
            + "left join funds.cash_refund f on f.source_receipt_id=r.id and f.status='PAID' "
            + "where r.school_id=? and r.status='CONFIRMED' group by r.id,r.amount"
            + "),attributed as ("
            // 退课会释放整笔再分配。先覆盖有效分配，仅将未分配的净额按最近释放顺序归属。
            + "select a.enrollment_id,least(a.amount,greatest(0,r.net-coalesce("
            + "sum(a.amount) over (partition by a.receipt_id order by (a.status='ACTIVE') desc,"
            + "a.released_at desc nulls last,a.id desc rows between unbounded preceding and 1 preceding),"
            + "0))) as amount from funds.allocation a join receipt_net r on r.id=a.receipt_id "
            + "where a.status in ('ACTIVE','RELEASED')"
            + "),rcv as (select enrollment_id,sum(amount) as amount from attributed group by enrollment_id"
            + "),detail as ("
            + "select e.id as enrollment_id,e.student_id,e.campus_id,e.settlement_mode,e.price,e.hours,"
            + "coalesce(rcv.amount,0) as received,coalesce(al.amount,0) as allocated,"
            + "coalesce(cs.amount,0) as consumed,coalesce(cs.hours,0) as consumed_hours,"
            + "coalesce(rf.amount,0) as refunded,coalesce(cc.amount,0) as cancelled,"
            + "coalesce(ch.amount,0) as course_hours from enrollment.enrollment e "
            + "left join consumed cs on cs.enrollment_id=e.id "
            + "left join rcv on rcv.enrollment_id=e.id "
            + "left join lateral (select sum(a.amount) as amount from funds.allocation a "
            + "where a.enrollment_id=e.id and a.status='ACTIVE') al on true "
            + "left join lateral (select sum(cr.amount) as amount from funds.cash_refund cr "
            + "where cr.enrollment_id=e.id and cr.status='PAID') rf on true "
            + "left join lateral (select sum(h.hours) as amount from enrollment.hours_cancellation h "
            + "where h.enrollment_id=e.id) cc on true "
            + "left join lateral (select sum(ec.hours-ec.cancelled_hours) as amount from enrollment.enrollment_course ec "
            + "where ec.enrollment_id=e.id) ch on true "
            + "where e.school_id=?"
            + "),diffed as ("
            + "select detail.*,(received-allocated) as fund_diff,"
            // 模式 1 和 4 按报名退课，不修改课程行；其余模式按课程净课时核对。
            + "(hours-case when settlement_mode in (1,4) then 0 else cancelled end"
            + "-course_hours) as hours_diff,"
            + "(allocated-consumed) as account_balance from detail"
            + ")";
    args.add(schoolId);
    args.add(schoolId);
    return text;
  }

  private static String mismatchOnly(String scope) {
    return "all".equals(scope)
        ? " where true "
        : " where abs(d.fund_diff) > 0.01 or abs(d.hours_diff) > 0.01 ";
  }

  /** 门禁：FINANCE_REPORT_READ + FUNDS_READ + 学校范围，与既有全校资金报表一致要求全部金额类型可读。 */
  private Actor requireReportPermission(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var funds = actors.requireAction("FUNDS_READ");
    var report = actors.requireAction("FINANCE_REPORT_READ");
    if (!funds.tenantId().equals(report.tenantId())
        || !funds.schools().contains(schoolId)
        || !report.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金课时对账权限");
    return funds;
  }

  private Actor requireReportPermissionInTransaction(UUID schoolId) {
    var funds = actors.requireActionInTransaction("FUNDS_READ");
    var report = actors.requireActionInTransaction("FINANCE_REPORT_READ");
    if (!funds.tenantId().equals(report.tenantId())
        || !funds.schools().contains(schoolId)
        || !report.schools().contains(schoolId)) throw new AccessDeniedException("无该学校资金课时对账权限");
    var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
    if (!amountTypes.unrestricted()) throw new AccessDeniedException("资金课时对账需要全部金额类型的查看范围");
    return funds;
  }

  private static String filter(String filter) {
    if (filter == null || filter.isBlank() || "mismatch".equals(filter)) return "mismatch";
    if ("all".equals(filter)) return "all";
    throw new IllegalArgumentException("对账过滤须为 mismatch 或 all");
  }

  private Range range(String from, String to) {
    var start = date(from, "起始日期");
    var end = date(to, "结束日期");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于起始日期");
    if (ChronoUnit.DAYS.between(start, end) > 366)
      throw new IllegalArgumentException("对账日期范围不能超过367天");
    return new Range(start, end);
  }

  private static LocalDate date(String text, String label) {
    if (text == null || text.isBlank()) throw new IllegalArgumentException(label + "不能为空");
    try {
      return LocalDate.parse(text.trim());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException(label + "格式无效，应为 YYYY-MM-DD");
    }
  }

  private static String modeLabel(Integer mode) {
    if (mode == null) return "";
    return switch (mode) {
      case 0 -> "自动";
      case 1 -> "平均价格";
      case 2 -> "课程匹配";
      case 3 -> "完全匹配";
      case 4 -> "平均价格·退课时后实际费用";
      case 5 -> "完全匹配·退课时后实际费用";
      default -> "模式" + mode;
    };
  }

  private static String text(Record row, String field) {
    var value = row.get(field);
    return value == null ? "" : value.toString();
  }

  /** 金额统一 HALF_UP 两位十进制字符串，避免前端二次舍入。 */
  private static String money(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value)
        .setScale(2, RoundingMode.HALF_UP)
        .toPlainString();
  }

  /** 课时统一 HALF_UP 一位十进制字符串。 */
  private static String hours(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value)
        .setScale(1, RoundingMode.HALF_UP)
        .toPlainString();
  }

  private record RowPage(List<BalanceCheckRow> items, long total) {}

  private record Range(LocalDate from, LocalDate to) {
    String fromText() {
      return from.toString();
    }

    String toText() {
      return to.toString();
    }
  }
}
