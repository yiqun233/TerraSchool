package org.teraschool.finance.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.finance.api.*;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 月结与预结算（H08-01）。
 *
 * <p>预结算按自然月现算六项口径：应收（原始应收含服务费 + 调整）、实收（已确认收款）、退费（已付款退费）、 余额（实收 − 退费）、购买课时、消费课时与剩余课时（购买 − 消费 −
 * 退课时）。固化把当次口径写成 DRAFT 快照， 确认后快照只读；重开需要独立的 FINANCE_SETTLEMENT_REOPEN 动作，且已锁月的月份不允许重开。
 *
 * <p>所有金额按两位小数 HALF_UP 归一，日期口径统一按 Asia/Shanghai 自然日归属，与既有余额对账报表保持一致。
 * 快照不叠加金额类型子范围过滤：被裁剪的范围会把“学校官方月结数”固化成局部数，口径失真且难以纠正。
 */
@Service
public class MonthSettlementService implements MonthSettlementQueries, MonthSettlementCommands {
  private static final Pattern PERIOD = Pattern.compile("\\d{4}-(0[1-9]|1[0-2])");
  private static final int MAX_REASON = 200;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final PeriodGate periods;

  public MonthSettlementService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      PeriodGate periods) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.periods = periods;
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public List<MonthSettlementView> list(UUID schoolId, String period) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireAction("FINANCE_SETTLEMENT_READ");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的月结查看权限");
    var month = period == null || period.isBlank() ? null : month(period).toString();
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          actors.requireActionInTransaction("FINANCE_SETTLEMENT_READ");
          var rows =
              month == null
                  ? sql.fetch(
                      "select *,snapshot::text as snapshot_text from finance.month_settlement"
                          + " where school_id=? order by period desc limit 24",
                      schoolId)
                  : sql.fetch(
                      "select *,snapshot::text as snapshot_text from finance.month_settlement"
                          + " where school_id=? and period=?",
                      schoolId,
                      month);
          return rows.map(MonthSettlementService::view);
        });
  }

  @Override
  public MonthSettlementPreview preview(UUID schoolId, String period) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var month = month(period);
    var actor = actors.requireAction("FINANCE_SETTLEMENT_READ");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的月结查看权限");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            actors.requireActionInTransaction("FINANCE_SETTLEMENT_READ");
            var metrics = metrics(schoolId, month);
            var existing = settlement(schoolId, month.toString());
            audit(
                actor,
                "MONTH_SETTLEMENT_PREVIEWED",
                existing == null ? schoolId : existing.get("id", UUID.class),
                schoolId,
                month.toString(),
                "应收="
                    + money(metrics.receivable())
                    + ";实收="
                    + money(metrics.collected())
                    + ";退费="
                    + money(metrics.refunded())
                    + ";余额="
                    + money(metrics.balance())
                    + ";购买="
                    + hours(metrics.purchased())
                    + ";消费="
                    + hours(metrics.consumed())
                    + ";剩余="
                    + hours(metrics.remaining()),
                RequestTrace.id());
            return new MonthSettlementPreview(
                schoolId,
                month.toString(),
                OffsetDateTime.now().toInstant().toString(),
                money(metrics.receivable()),
                money(metrics.original()),
                money(metrics.adjustment()),
                money(metrics.collected()),
                money(metrics.refunded()),
                money(metrics.balance()),
                hours(metrics.purchased()),
                hours(metrics.consumed()),
                hours(metrics.remaining()),
                metrics.chargeCount(),
                metrics.enrollmentCount(),
                metrics.receiptCount(),
                pendingReceipts(schoolId, month),
                metrics.refundCount(),
                metrics.consumptionCount(),
                existing == null ? null : view(existing));
          });
    }
  }

  private long pendingReceipts(UUID schoolId, java.time.YearMonth month) {
    return sql.fetchOne(
            "select count(*) from funds.unreversed_receipt r left join funds.receipt_review v on v.tenant_id=r.tenant_id and v.receipt_id=r.id and v.withdrawn_at is null left join funds.receipt_operator o on o.tenant_id=r.tenant_id and o.school_id=r.school_id and o.receipt_id=r.id where r.school_id=? and r.status='CONFIRMED' and r.occurred_on between ? and ? and (v.receipt_id is null or o.operator_id is null or o.operator_id=v.reviewed_by)",
            schoolId,
            month.atDay(1),
            month.atEndOfMonth())
        .get(0, Long.class);
  }

  // ---------------------------------------------------------------- 命令

  @Override
  public MonthSettlementView create(CreateMonthSettlement command) {
    if (command == null) throw new IllegalArgumentException("需要请求内容");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求编号");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var month = month(command.period());
    var requestId = command.requestId().toString();
    var fingerprint =
        fingerprint("MONTH_SETTLEMENT", command.schoolId().toString(), month.toString(), requestId);
    var actor = actors.requireAction("FINANCE_SETTLEMENT_MAINTAIN");
    if (!actor.schools().contains(command.schoolId()))
      throw new AccessDeniedException("无该学校的月结维护权限");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("FINANCE_SETTLEMENT_MAINTAIN");
            if (!verified.schools().contains(command.schoolId()))
              throw new AccessDeniedException("无该学校的月结维护权限");
            if (!schools.require(command.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能做月结");
            var existing = lockByPeriod(command.schoolId(), month.toString());
            if (existing != null) {
              if (requestId.equals(existing.get("request_id", String.class))
                  && !fingerprint.equals(existing.get("fingerprint", String.class)))
                throw new PeriodConflict("IDEMPOTENCY_MISMATCH");
              return view(existing);
            }
            var metrics = metrics(command.schoolId(), month);
            var id = UUID.randomUUID();
            // 固化时允许该月已锁：锁月禁的是业务事实写入，不禁结账；后续重开才受锁月约束。
            sql.execute(
                "insert into finance.month_settlement(id,tenant_id,school_id,period,status,snapshot,"
                    + "receivable,collected,refunded,balance,lessons_purchased,lessons_consumed,lessons_remaining,"
                    + "created_by,request_id,fingerprint) values (?,?,?,?,'DRAFT',?::jsonb,?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                command.schoolId(),
                month.toString(),
                snapshot(month, metrics),
                metrics.receivable(),
                metrics.collected(),
                metrics.refunded(),
                metrics.balance(),
                metrics.purchased(),
                metrics.consumed(),
                metrics.remaining(),
                actor.accountId(),
                requestId,
                fingerprint);
            var row = settlement(command.schoolId(), month.toString());
            audit(
                actor,
                "MONTH_SETTLEMENT_CREATED",
                id,
                command.schoolId(),
                month.toString(),
                "应收="
                    + money(metrics.receivable())
                    + ";实收="
                    + money(metrics.collected())
                    + ";退费="
                    + money(metrics.refunded()),
                RequestTrace.id());
            return view(row);
          });
    }
  }

  @Override
  public MonthSettlementView confirm(UUID id, ConfirmMonthSettlement command) {
    if (id == null) throw new IllegalArgumentException("需要月结单");
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var actor = actors.requireAction("FINANCE_SETTLEMENT_MAINTAIN");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("FINANCE_SETTLEMENT_MAINTAIN");
            var row = lockSettlement(id);
            var schoolId = row.get("school_id", UUID.class);
            requireSchool(verified, schoolId, "无该学校的月结维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能确认月结");
            var fingerprint =
                fingerprint(
                    "MONTH_SETTLEMENT_CONFIRM",
                    id.toString(),
                    versionText(command.expectedVersion()));
            // 先判重放再校验版本：同一请求体重试时本地版本号可能已推进，重放必须仍然成功，
            // 否则 request_id 幂等在网络重试下会退化成 409。
            if (replayed(actor, command.requestId(), "MONTH_SETTLEMENT_CONFIRM", id, fingerprint))
              return view(row);
            version(row, command.expectedVersion());
            if ("CONFIRMED".equals(row.get("status", String.class))) return view(row);
            var month = month(row.get("period", String.class));
            if (pendingReceipts(schoolId, month) > 0)
              throw new PeriodConflict("SETTLEMENT_RECEIPT_REVIEW_REQUIRED");
            var current = metrics(schoolId, month);
            sql.execute(
                "update finance.month_settlement set snapshot=?::jsonb,receivable=?,collected=?,refunded=?,balance=?,lessons_purchased=?,lessons_consumed=?,lessons_remaining=?,status='CONFIRMED',confirmed_by=?,"
                    + "confirmed_at=current_timestamp,updated_at=current_timestamp,version=version+1"
                    + " where id=? and status='DRAFT'",
                snapshot(month, current),
                current.receivable(),
                current.collected(),
                current.refunded(),
                current.balance(),
                current.purchased(),
                current.consumed(),
                current.remaining(),
                actor.accountId(),
                id);
            var updated = lockSettlement(id);
            remember(actor, command.requestId(), "MONTH_SETTLEMENT_CONFIRM", id, fingerprint);
            audit(
                actor,
                "MONTH_SETTLEMENT_CONFIRMED",
                id,
                schoolId,
                updated.get("period", String.class),
                "应收="
                    + money(updated.get("receivable", BigDecimal.class))
                    + ";实收="
                    + money(updated.get("collected", BigDecimal.class)),
                RequestTrace.id());
            return view(updated);
          });
    }
  }

  @Override
  public MonthSettlementView reopen(UUID id, ReopenMonthSettlement command) {
    if (id == null) throw new IllegalArgumentException("需要月结单");
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var reason = text(command.reason(), MAX_REASON, "重开原因");
    if (reason == null) throw new IllegalArgumentException("重开必须填写原因");
    var actor = actors.requireAction("FINANCE_SETTLEMENT_REOPEN");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("FINANCE_SETTLEMENT_REOPEN");
            var row = lockSettlement(id);
            var schoolId = row.get("school_id", UUID.class);
            requireSchool(verified, schoolId, "无该学校的月结重开权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能重开月结");
            var period = row.get("period", String.class);
            var fingerprint =
                fingerprint(
                    "MONTH_SETTLEMENT_REOPEN",
                    id.toString(),
                    versionText(command.expectedVersion()),
                    reason);
            if (replayed(actor, command.requestId(), "MONTH_SETTLEMENT_REOPEN", id, fingerprint))
              return view(row);
            version(row, command.expectedVersion());
            if ("DRAFT".equals(row.get("status", String.class))) return view(row);
            // 已锁月的月份不允许重开：结账口径以锁月后的账为准，重开等于改已封账数据。
            periods.requireOpen(schoolId, YearMonth.parse(period).atDay(1));
            sql.execute(
                "update finance.month_settlement set status='DRAFT',confirmed_by=null,confirmed_at=null,"
                    + "reopened_by=?,reopened_at=current_timestamp,reopen_reason=?,"
                    + "updated_at=current_timestamp,version=version+1 where id=? and status='CONFIRMED'",
                actor.accountId(),
                reason,
                id);
            var updated = lockSettlement(id);
            remember(actor, command.requestId(), "MONTH_SETTLEMENT_REOPEN", id, fingerprint);
            audit(
                actor,
                "MONTH_SETTLEMENT_REOPENED",
                id,
                schoolId,
                period,
                reason,
                RequestTrace.id());
            return view(updated);
          });
    }
  }

  // ---------------------------------------------------------------- 口径

  /** 单月口径：六段 SQL 各算一项，最后 cross join 成一行，避免多次往返。 */
  private Metrics metrics(UUID schoolId, YearMonth month) {
    var query =
        "with charges as (select coalesce(sum(c.amount) filter (where c.kind='ORIGINAL'),0) as original,"
            + "coalesce(sum(c.amount) filter (where c.kind='ADJUSTMENT'),0) as adjustment,"
            + "count(*) as charge_count from enrollment.charge c"
            + " join enrollment.enrollment e on e.id=c.enrollment_id where e.school_id=?"
            + " and (c.created_at at time zone 'Asia/Shanghai')::date between ? and ?),"
            + "receipts as (select coalesce(sum(r.amount),0) as amount,count(*) as receipt_count"
            + " from funds.unreversed_receipt r where r.school_id=? and r.status='CONFIRMED'"
            + " and r.occurred_on between ? and ?),"
            + "refunds as (select coalesce(sum(cr.amount),0) as amount,count(*) as refund_count"
            + " from funds.cash_refund cr where cr.school_id=? and cr.status='PAID'"
            + " and (cr.paid_at at time zone 'Asia/Shanghai')::date between ? and ?),"
            + "enrollments as (select coalesce(sum(e.hours),0) as hours,count(*) as enrollment_count"
            + " from enrollment.enrollment e where e.school_id=?"
            + " and (e.created_at at time zone 'Asia/Shanghai')::date between ? and ?),"
            + "consumptions as (select coalesce(sum(c.hours),0) as hours,count(*) as consumption_count"
            + " from teaching.consumption c join enrollment.enrollment e on e.id=c.enrollment_id"
            + " where e.school_id=?"
            + " and (c.posted_at at time zone 'Asia/Shanghai')::date between ? and ?),"
            + "cancellations as (select coalesce(sum(h.hours),0) as hours"
            + " from enrollment.hours_cancellation h join enrollment.enrollment e on e.id=h.enrollment_id"
            + " where e.school_id=?"
            + " and (h.applied_at at time zone 'Asia/Shanghai')::date between ? and ?)"
            + " select charges.original,charges.adjustment,charges.charge_count,"
            + "receipts.amount as collected,receipts.receipt_count,refunds.amount as refunded,refunds.refund_count,"
            + "enrollments.hours as purchased,enrollments.enrollment_count,"
            + "consumptions.hours as consumed,consumptions.consumption_count,cancellations.hours as cancelled"
            + " from charges cross join receipts cross join refunds cross join enrollments"
            + " cross join consumptions cross join cancellations";
    var args = new ArrayList<Object>();
    var from = month.atDay(1);
    var to = month.atEndOfMonth();
    for (int i = 0; i < 6; i++) {
      args.add(schoolId);
      args.add(from);
      args.add(to);
    }
    var row = sql.fetchOne(query, args.toArray());
    if (row == null) throw new IllegalStateException("月结口径计算失败");
    var original = row.get("original", BigDecimal.class);
    var adjustment = row.get("adjustment", BigDecimal.class);
    var collected = row.get("collected", BigDecimal.class);
    var refunded = row.get("refunded", BigDecimal.class);
    var purchased = row.get("purchased", BigDecimal.class);
    var consumed = row.get("consumed", BigDecimal.class);
    var cancelled = row.get("cancelled", BigDecimal.class);
    var receivable = original.add(adjustment);
    var remaining = purchased.subtract(consumed).subtract(cancelled);
    return new Metrics(
        receivable,
        original,
        adjustment,
        collected,
        refunded,
        collected.subtract(refunded),
        purchased,
        consumed,
        remaining,
        row.get("charge_count", Long.class),
        row.get("enrollment_count", Long.class),
        row.get("receipt_count", Long.class),
        row.get("refund_count", Long.class),
        row.get("consumption_count", Long.class));
  }

  private String snapshot(YearMonth month, Metrics m) {
    return "{\"period\":\""
        + month
        + "\",\"receivableOriginal\":\""
        + money(m.original())
        + "\",\"receivableAdjustment\":\""
        + money(m.adjustment())
        + "\",\"chargeCount\":"
        + m.chargeCount()
        + ",\"collected\":\""
        + money(m.collected())
        + "\",\"receiptCount\":"
        + m.receiptCount()
        + ",\"refunded\":\""
        + money(m.refunded())
        + "\",\"refundCount\":"
        + m.refundCount()
        + ",\"lessonsPurchased\":\""
        + hours(m.purchased())
        + "\",\"enrollmentCount\":"
        + m.enrollmentCount()
        + ",\"lessonsConsumed\":\""
        + hours(m.consumed())
        + "\",\"consumptionCount\":"
        + m.consumptionCount()
        + ",\"lessonsRemaining\":\""
        + hours(m.remaining())
        + "\"}";
  }

  // ---------------------------------------------------------------- 辅助

  private Record settlement(UUID schoolId, String period) {
    return sql.fetchOne(
        "select *,snapshot::text as snapshot_text from finance.month_settlement"
            + " where school_id=? and period=?",
        schoolId,
        period);
  }

  private Record lockByPeriod(UUID schoolId, String period) {
    return sql.fetchOne(
        "select *,snapshot::text as snapshot_text from finance.month_settlement"
            + " where school_id=? and period=? for update",
        schoolId,
        period);
  }

  private Record lockSettlement(UUID id) {
    var row =
        sql.fetchOne(
            "select *,snapshot::text as snapshot_text from finance.month_settlement where id=? for update",
            id);
    if (row == null) throw new IllegalArgumentException("月结单不存在");
    return row;
  }

  private static void requireSchool(Actor actor, UUID schoolId, String message) {
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException(message);
  }

  private static void version(Record row, Long expected) {
    if (expected == null) return;
    if (!expected.equals(row.get("version", Long.class)))
      throw new PeriodConflict("VERSION_CONFLICT");
  }

  private static String versionText(Long expected) {
    return expected == null ? "" : expected.toString();
  }

  /** 状态迁移幂等：同一账号同一 request_id 重放返回 null 表示已处理过；指纹不符按冲突拒绝。 */
  private boolean replayed(
      Actor actor, UUID requestId, String kind, UUID resourceId, String fingerprint) {
    var row =
        sql.fetchOne(
            "select kind,resource_id,fingerprint from finance.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return false;
    if (!kind.equals(row.get("kind", String.class))
        || !resourceId.equals(row.get("resource_id", UUID.class))
        || !fingerprint.equals(row.get("fingerprint", String.class)))
      throw new PeriodConflict("IDEMPOTENCY_MISMATCH");
    return true;
  }

  private void remember(
      Actor actor, UUID requestId, String kind, UUID resourceId, String fingerprint) {
    sql.execute(
        "insert into finance.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        requestId,
        kind,
        resourceId,
        fingerprint);
  }

  private void audit(
      Actor actor,
      String action,
      UUID resourceId,
      UUID schoolId,
      String period,
      String reason,
      UUID traceId) {
    sql.execute(
        "insert into audit.period_event(tenant_id,actor_id,action,resource_id,school_id,period,reason,trace_id)"
            + " values (?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resourceId,
        schoolId,
        period,
        truncate(reason, MAX_REASON),
        traceId);
  }

  private static YearMonth month(String value) {
    if (value == null || !PERIOD.matcher(value).matches())
      throw new IllegalArgumentException("期间必须为 YYYY-MM");
    try {
      return YearMonth.parse(value);
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("期间必须为 YYYY-MM");
    }
  }

  private static String money(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value)
        .setScale(2, RoundingMode.HALF_UP)
        .toPlainString();
  }

  private static String hours(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value)
        .setScale(2, RoundingMode.HALF_UP)
        .toPlainString();
  }

  private static String truncate(String value, int max) {
    if (value == null) return null;
    return value.length() <= max ? value : value.substring(0, max);
  }

  /** 与既有服务一致：字段过长或含 ISO 控制字符即拒绝，空白按未填处理。 */
  private static String text(String value, int max, String label) {
    if (value == null) return null;
    var trimmed = value.trim();
    if (trimmed.isEmpty()) return null;
    if (trimmed.length() > max || trimmed.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return trimmed;
  }

  static String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : parts)
        digest.update((part == null ? "" : part).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 不可用", e);
    }
  }

  static MonthSettlementView view(Record row) {
    return new MonthSettlementView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("period", String.class),
        row.get("status", String.class),
        money(row.get("receivable", BigDecimal.class)),
        money(row.get("collected", BigDecimal.class)),
        money(row.get("refunded", BigDecimal.class)),
        money(row.get("balance", BigDecimal.class)),
        hours(row.get("lessons_purchased", BigDecimal.class)),
        hours(row.get("lessons_consumed", BigDecimal.class)),
        hours(row.get("lessons_remaining", BigDecimal.class)),
        row.get("snapshot_text", String.class),
        uuidText(row.get("confirmed_by", UUID.class)),
        instant(row.get("confirmed_at", OffsetDateTime.class)),
        uuidText(row.get("reopened_by", UUID.class)),
        instant(row.get("reopened_at", OffsetDateTime.class)),
        row.get("reopen_reason", String.class),
        instant(row.get("created_at", OffsetDateTime.class)),
        row.get("version", Long.class));
  }

  static String uuidText(UUID value) {
    return value == null ? null : value.toString();
  }

  static String instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  /** 单月六段口径与笔数。 */
  private record Metrics(
      BigDecimal receivable,
      BigDecimal original,
      BigDecimal adjustment,
      BigDecimal collected,
      BigDecimal refunded,
      BigDecimal balance,
      BigDecimal purchased,
      BigDecimal consumed,
      BigDecimal remaining,
      long chargeCount,
      long enrollmentCount,
      long receiptCount,
      long refundCount,
      long consumptionCount) {}
}
