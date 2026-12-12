package org.teraschool.finance.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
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
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 成本与支出（H13-01）。
 *
 * <p>支出一律按 occurred_on（发生日）记账，可挂到学校下的某个校区，也可是学校统一支出； 类别固定为房租、水电、物料、推广、其他五类。锁月校验使用 occurred_on
 * 所在月：该月已锁时既不能录入，也不能作废。 作废只把状态改为 VOID 并记录原因，不物理删除；统计与汇总只算 RECORDED。
 *
 * <p>登记用表内 UNIQUE(tenant_id,request_id) 幂等，作废用 finance.creation_request 登记； 同一 request_id
 * 的指纹或资源不一致按 IDEMPOTENCY_MISMATCH 拒绝，避免重放覆盖他人单据。
 */
@Service
public class ExpenseService implements ExpenseQueries, ExpenseCommands {
  private static final Pattern MONEY = Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final Pattern CATEGORY_PATTERN =
      Pattern.compile("RENT|UTILITIES|MATERIAL|PROMOTION|OTHER");
  private static final Set<String> STATUSES = Set.of("RECORDED", "VOID");
  private static final int MAX_SUPPLIER = 100;
  private static final int MAX_MEMO = 200;
  private static final int MAX_VOUCHER = 60;
  private static final int MAX_REASON = 200;
  private static final int MAX_EXPORT_ROWS = 5000;
  private static final Map<String, String> CATEGORY_LABELS =
      Map.of("RENT", "房租", "UTILITIES", "水电", "MATERIAL", "物料", "PROMOTION", "推广", "OTHER", "其他");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final PeriodGate periods;

  public ExpenseService(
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
  public ExpenseReport expenses(
      UUID schoolId,
      String from,
      String to,
      String status,
      String category,
      UUID campusId,
      int page,
      int size) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    var range = range(from, to);
    var state = status == null || status.isBlank() ? null : status.trim().toUpperCase();
    if (state != null && !STATUSES.contains(state)) throw new IllegalArgumentException("支出状态不合法");
    var kind = category == null || category.isBlank() ? null : category.trim().toUpperCase();
    if (kind != null && !CATEGORY_PATTERN.matcher(kind).matches())
      throw new IllegalArgumentException("支出类别不合法");
    var actor = readScope(schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          actors.requireActionInTransaction("EXPENSE_READ");
          var where = new StringBuilder(" where x.school_id=? and x.occurred_on between ? and ?");
          var args = new ArrayList<Object>();
          args.add(schoolId);
          args.add(range.from());
          args.add(range.to());
          if (state != null) {
            where.append(" and x.status=?");
            args.add(state);
          }
          if (kind != null) {
            where.append(" and x.category=?");
            args.add(kind);
          }
          if (campusId != null) {
            where.append(" and x.campus_id=?");
            args.add(campusId);
          }
          var total =
              sql.fetchOne("select count(*) as n from finance.expense x" + where, args.toArray())
                  .get("n", Long.class);
          var pageArgs = new ArrayList<>(args);
          pageArgs.add(size);
          pageArgs.add((long) page * size);
          var rows =
              sql.fetch(
                      "select x.*,s.name as school_name,c.name as campus_name from finance.expense x"
                          + " join organization.unit s on s.id=x.school_id"
                          + " left join organization.unit c on c.id=x.campus_id"
                          + where
                          + " order by x.occurred_on desc,x.id desc limit ? offset ?",
                      pageArgs.toArray())
                  .map(ExpenseService::view);
          return new ExpenseReport(rows, page, size, total == null ? 0L : total);
        });
  }

  @Override
  public ExpenseSummary summary(UUID schoolId, String from, String to, String groupBy) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var range = range(from, to);
    var dimension =
        groupBy == null || groupBy.isBlank() ? "CATEGORY" : groupBy.trim().toUpperCase();
    if (!"CATEGORY".equals(dimension) && !"MONTH".equals(dimension) && !"CAMPUS".equals(dimension))
      throw new IllegalArgumentException("汇总维度只能是 CATEGORY、MONTH 或 CAMPUS");
    var actor = readScope(schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          actors.requireActionInTransaction("EXPENSE_READ");
          var lines = new ArrayList<ExpenseSummary.ExpenseSummaryLine>();
          long total = 0;
          long count = 0;
          if ("CAMPUS".equals(dimension)) {
            var rows =
                sql.fetch(
                    "select coalesce(x.campus_id::text,'') as key,coalesce(c.name,'未分配校区') as label,"
                        + "count(*) as n,sum(x.amount) as total from finance.expense x"
                        + " left join organization.unit c on c.id=x.campus_id"
                        + " where x.school_id=? and x.status='RECORDED' and x.occurred_on between ? and ?"
                        + " group by x.campus_id,c.name order by label",
                    schoolId,
                    range.from(),
                    range.to());
            for (var row : rows) {
              var amount = row.get("total", BigDecimal.class);
              var n = row.get("n", Long.class);
              lines.add(
                  new ExpenseSummary.ExpenseSummaryLine(
                      row.get("key", String.class),
                      row.get("label", String.class),
                      money(amount),
                      n));
              total += amount.setScale(2, RoundingMode.HALF_UP).unscaledValue().longValueExact();
              count += n;
            }
          } else {
            var group =
                "MONTH".equals(dimension) ? "to_char(x.occurred_on,'YYYY-MM')" : "x.category";
            var rows =
                sql.fetch(
                    "select "
                        + group
                        + " as key,count(*) as n,sum(x.amount) as total from finance.expense x"
                        + " where x.school_id=? and x.status='RECORDED' and x.occurred_on between ? and ?"
                        + " group by 1 order by 1",
                    schoolId,
                    range.from(),
                    range.to());
            for (var row : rows) {
              var key = row.get("key", String.class);
              var amount = row.get("total", BigDecimal.class);
              var n = row.get("n", Long.class);
              var label = "MONTH".equals(dimension) ? key : categoryLabel(key);
              lines.add(new ExpenseSummary.ExpenseSummaryLine(key, label, money(amount), n));
              total += amount.setScale(2, RoundingMode.HALF_UP).unscaledValue().longValueExact();
              count += n;
            }
          }
          return new ExpenseSummary(
              schoolId,
              range.from().toString(),
              range.to().toString(),
              dimension,
              lines,
              BigDecimal.valueOf(total)
                  .movePointLeft(2)
                  .setScale(2, RoundingMode.HALF_UP)
                  .toPlainString(),
              count);
        });
  }

  @Override
  public String exportCsv(
      UUID schoolId, String from, String to, String status, String category, UUID campusId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var range = range(from, to);
    var state = status == null || status.isBlank() ? null : status.trim().toUpperCase();
    if (state != null && !STATUSES.contains(state)) throw new IllegalArgumentException("支出状态不合法");
    var kind = category == null || category.isBlank() ? null : category.trim().toUpperCase();
    if (kind != null && !CATEGORY_PATTERN.matcher(kind).matches())
      throw new IllegalArgumentException("支出类别不合法");
    var actor = readScope(schoolId);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            actors.requireActionInTransaction("EXPENSE_READ");
            var where = new StringBuilder(" where x.school_id=? and x.occurred_on between ? and ?");
            var args = new ArrayList<Object>();
            args.add(schoolId);
            args.add(range.from());
            args.add(range.to());
            if (state != null) {
              where.append(" and x.status=?");
              args.add(state);
            }
            if (kind != null) {
              where.append(" and x.category=?");
              args.add(kind);
            }
            if (campusId != null) {
              where.append(" and x.campus_id=?");
              args.add(campusId);
            }
            args.add(MAX_EXPORT_ROWS + 1);
            var rows =
                sql.fetch(
                        "select x.*,s.name as school_name,c.name as campus_name from finance.expense x"
                            + " join organization.unit s on s.id=x.school_id"
                            + " left join organization.unit c on c.id=x.campus_id"
                            + where
                            + " order by x.occurred_on,x.id limit ?",
                        args.toArray())
                    .map(ExpenseService::view);
            CsvExport.requireComplete(rows.size());
            var csv = new StringBuilder("\ufeff");
            csv.append("发生日期,学校,校区,类别,金额,供应商,凭证号,摘要,状态,作废原因\r\n");
            var sum = BigDecimal.ZERO;
            for (var row : rows) {
              var cells =
                  new String[] {
                    row.occurredOn(),
                    row.schoolName(),
                    row.campusName(),
                    row.categoryLabel(),
                    row.amount(),
                    row.supplier(),
                    row.voucherNo(),
                    row.memo(),
                    row.status(),
                    row.voidReason()
                  };
              for (var i = 0; i < cells.length; i++) {
                if (i > 0) csv.append(',');
                csv.append(CsvExport.cell(cells[i]));
              }
              csv.append("\r\n");
              if ("RECORDED".equals(row.status())) sum = sum.add(new BigDecimal(row.amount()));
            }
            csv.append("合计,,,,," + money(sum) + ",,,,,,\r\n");
            sql.execute(
                "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,amount,changed_fields,trace_id)"
                    + " values (?,?,?,?,?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                "EXPENSE_EXPORTED",
                schoolId,
                schoolId,
                sum,
                truncate(
                    "rows=" + rows.size() + ";from=" + range.from() + ";to=" + range.to(), 400),
                RequestTrace.id());
            return csv.toString();
          });
    }
  }

  // ---------------------------------------------------------------- 命令

  @Override
  public ExpenseView record(RecordExpense command) {
    if (command == null) throw new IllegalArgumentException("需要请求内容");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求编号");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var category = command.category() == null ? "" : command.category().trim().toUpperCase();
    if (!CATEGORY_PATTERN.matcher(category).matches())
      throw new IllegalArgumentException("支出类别不合法");
    var amount = moneyAmount(command.amount(), "支出金额");
    var occurredOn = date(command.occurredOn(), "发生日期");
    var supplier = text(command.supplier(), MAX_SUPPLIER, "供应商");
    var memo = text(command.memo(), MAX_MEMO, "摘要");
    var voucherNo = text(command.voucherNo(), MAX_VOUCHER, "凭证号");
    var requestId = command.requestId().toString();
    var fingerprint =
        fingerprint(
            "EXPENSE",
            command.schoolId().toString(),
            occurredOn.toString(),
            category,
            amount.toPlainString(),
            command.campusId() == null ? "" : command.campusId().toString(),
            nullToEmpty(supplier),
            nullToEmpty(voucherNo),
            requestId);
    var actor = actors.requireAction("EXPENSE_MAINTAIN");
    if (!actor.schools().contains(command.schoolId()))
      throw new AccessDeniedException("无该学校的支出维护权限");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("EXPENSE_MAINTAIN");
            if (!verified.schools().contains(command.schoolId()))
              throw new AccessDeniedException("无该学校的支出维护权限");
            if (!schools.require(command.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能登记支出");
            if (command.campusId() != null)
              schools.requireCampus(command.schoolId(), command.campusId());
            // 先判重放再校验锁月：封账后重试同一 request_id 仍应原样返回，而不是 409。
            var previous =
                sql.fetchOne(
                    "select * from finance.expense where tenant_id=? and request_id=?",
                    actor.tenantId(),
                    requestId);
            if (previous != null) {
              if (!fingerprint.equals(previous.get("fingerprint", String.class))
                  || !actor.accountId().equals(previous.get("created_by", UUID.class)))
                throw new PeriodConflict("IDEMPOTENCY_MISMATCH");
              return view(expenseRow(previous.get("id", UUID.class)));
            }
            // 锁月按发生日归属：该月已封账时不允许补记支出。
            periods.requireOpen(command.schoolId(), occurredOn);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into finance.expense(id,tenant_id,school_id,campus_id,category,amount,occurred_on,"
                    + "supplier,memo,voucher_no,status,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,?,?,'RECORDED',?,?,?)",
                id,
                actor.tenantId(),
                command.schoolId(),
                command.campusId(),
                category,
                amount,
                occurredOn,
                supplier,
                memo,
                voucherNo,
                actor.accountId(),
                requestId,
                fingerprint);
            sql.execute(
                "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,amount,changed_fields,trace_id)"
                    + " values (?,?,?,?,?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                "EXPENSE_RECORDED",
                id,
                command.schoolId(),
                amount,
                truncate("category=" + category + ";occurred_on=" + occurredOn, 400),
                RequestTrace.id());
            return view(expenseRow(id));
          });
    }
  }

  @Override
  public ExpenseView voidExpense(UUID id, VoidExpense command) {
    if (id == null) throw new IllegalArgumentException("需要支出记录");
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var reason = text(command.reason(), MAX_REASON, "作废原因");
    if (reason == null) throw new IllegalArgumentException("作废必须填写原因");
    var actor = actors.requireAction("EXPENSE_MAINTAIN");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("EXPENSE_MAINTAIN");
            var row = sql.fetchOne("select * from finance.expense where id=? for update", id);
            if (row == null) throw new IllegalArgumentException("支出记录不存在");
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的支出维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能作废支出");
            // 先判重放再校验版本与锁月：网络重试会带着旧版本号重发同一请求，
            // 若先比版本，request_id 幂等就退化成 409 VERSION_CONFLICT。
            var expected = command.expectedVersion();
            var fingerprint =
                fingerprint(
                    "EXPENSE_VOID",
                    id.toString(),
                    expected == null ? "" : expected.toString(),
                    reason);
            if (replayed(actor, command.requestId(), "EXPENSE_VOID", id, fingerprint))
              return view(expenseRow(id));
            if (expected != null && !expected.equals(row.get("version", Long.class)))
              throw new PeriodConflict("VERSION_CONFLICT");
            periods.requireOpen(schoolId, row.get("occurred_on", LocalDate.class));
            if ("VOID".equals(row.get("status", String.class)))
              throw new PeriodConflict("EXPENSE_ALREADY_VOID");
            sql.execute(
                "update finance.expense set status='VOID',void_reason=?,voided_by=?,"
                    + "voided_at=current_timestamp,updated_at=current_timestamp,version=version+1"
                    + " where id=? and status='RECORDED'",
                reason,
                actor.accountId(),
                id);
            remember(actor, command.requestId(), "EXPENSE_VOID", id, fingerprint);
            sql.execute(
                "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,amount,changed_fields,trace_id)"
                    + " values (?,?,?,?,?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                "EXPENSE_VOIDED",
                id,
                schoolId,
                row.get("amount", BigDecimal.class),
                truncate("reason=" + reason, 400),
                RequestTrace.id());
            return view(expenseRow(id));
          });
    }
  }

  // ---------------------------------------------------------------- 辅助

  /** 查询口径：按动作取可见学校，不在范围内直接 403；再进事务复核一次。 */
  private Actor readScope(UUID schoolId) {
    var actor = actors.requireAction("EXPENSE_READ");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的支出查看权限");
    return actor;
  }

  private Record expenseRow(UUID id) {
    return sql.fetchOne(
        "select x.*,s.name as school_name,c.name as campus_name from finance.expense x"
            + " join organization.unit s on s.id=x.school_id"
            + " left join organization.unit c on c.id=x.campus_id where x.id=?",
        id);
  }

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

  private record Range(LocalDate from, LocalDate to) {}

  /** 日期区间闭区间，最多 367 天（与收款汇总报表口径一致）。 */
  private static Range range(String from, String to) {
    var start = date(from, "开始日期");
    var end = date(to, "结束日期");
    if (start == null || end == null) throw new IllegalArgumentException("需要日期区间");
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不能早于开始日期");
    if (ChronoUnit.DAYS.between(start, end) > 366)
      throw new IllegalArgumentException("支出日期范围不能超过367天");
    return new Range(start, end);
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) return null;
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException(label + "格式必须为 YYYY-MM-DD");
    }
  }

  /** 支出金额：正整数部分最多 12 位、最多两位小数，且必须大于 0。 */
  private static BigDecimal moneyAmount(String value, String label) {
    if (value == null || !MONEY.matcher(value).matches())
      throw new IllegalArgumentException(label + "必须是两位小数以内的金额");
    var parsed = new BigDecimal(value).setScale(2, RoundingMode.UNNECESSARY);
    if (parsed.signum() <= 0) throw new IllegalArgumentException(label + "必须大于0");
    return parsed;
  }

  static String money(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value)
        .setScale(2, RoundingMode.HALF_UP)
        .toPlainString();
  }

  static String categoryLabel(String category) {
    return category == null ? "" : CATEGORY_LABELS.getOrDefault(category, category);
  }

  private static String text(String value, int max, String label) {
    if (value == null) return null;
    var trimmed = value.trim();
    if (trimmed.isEmpty()) return null;
    if (trimmed.length() > max || trimmed.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return trimmed;
  }

  private static String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  private static String truncate(String value, int max) {
    if (value == null) return null;
    return value.length() <= max ? value : value.substring(0, max);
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

  static ExpenseView view(Record row) {
    var category = row.get("category", String.class);
    return new ExpenseView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("campus_id", UUID.class),
        row.get("campus_name", String.class),
        category,
        categoryLabel(category),
        money(row.get("amount", BigDecimal.class)),
        row.get("occurred_on", LocalDate.class).toString(),
        row.get("supplier", String.class),
        row.get("memo", String.class),
        row.get("voucher_no", String.class),
        row.get("status", String.class),
        row.get("void_reason", String.class),
        MonthSettlementService.uuidText(row.get("voided_by", UUID.class)),
        MonthSettlementService.instant(row.get("voided_at", OffsetDateTime.class)),
        MonthSettlementService.instant(row.get("created_at", OffsetDateTime.class)),
        row.get("version", Long.class));
  }
}
