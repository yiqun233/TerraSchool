package org.teraschool.finance.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.finance.api.DifferenceCommands;
import org.teraschool.finance.api.DifferenceLedger;
import org.teraschool.finance.api.DifferenceQueries;
import org.teraschool.finance.api.DifferenceView;
import org.teraschool.finance.api.PeriodConflict;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 差额台账：课次更正与服务费差额回记原财务月，财务独立复核后确认追加或核销。
 *
 * <p>台账本身只保存“应追加的金额与课时差额”，不对教务课时消费重复落账；课次更正批准时已由教务写入消费差额， 这里批准表示财务认可该差额并允许回记原月。锁月时拒绝，必须走期间解锁后重新审核。
 */
@Service
class DifferenceLedgerService implements DifferenceLedger, DifferenceQueries, DifferenceCommands {
  private static final String REVIEW = "DIFFERENCE_REVIEW";
  private static final Set<String> STATUSES = Set.of("PENDING", "APPROVED", "WRITTEN_OFF");
  private static final Set<String> SOURCES =
      Set.of(LESSON_CORRECTION, SERVICE_FEE, PRICE_CORRECTION, LESSON_SWAP, CLASS_TRANSFER);

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final PeriodGate periods;

  DifferenceLedgerService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      PeriodGate periods) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.periods = periods;
  }

  @Override
  public UUID record(RecordDifference command) {
    if (command == null
        || command.schoolId() == null
        || command.sourceId() == null
        || command.sourceType() == null) throw new IllegalArgumentException("需要差额来源与学校");
    var sourceType = command.sourceType().strip().toUpperCase(Locale.ROOT);
    if (!SOURCES.contains(sourceType)) throw new IllegalArgumentException("差额来源类型无效");
    var period = period(command.period());
    var amount = command.amountDelta() == null ? BigDecimal.ZERO : command.amountDelta();
    var hours = command.hoursDelta() == null ? BigDecimal.ZERO : command.hoursDelta();
    var reason = text(command.reason(), 200, "差额原因");
    var identity = actors.requireIdentityInTransaction();
    var existing =
        sql.fetchOne(
            "select id from finance.difference_ledger where tenant_id=? and source_type=? and source_id=?",
            identity.tenantId(),
            sourceType,
            command.sourceId());
    if (existing != null) return existing.get("id", UUID.class);
    if (amount.signum() == 0 && hours.signum() == 0) return null;
    var id = UUID.randomUUID();
    var digest =
        fingerprint(
            "DIFFERENCE",
            sourceType,
            command.sourceId().toString(),
            period,
            amount.toPlainString(),
            hours.toPlainString());
    sql.execute(
        "insert into finance.difference_ledger"
            + " (id,tenant_id,school_id,source_type,source_id,enrollment_id,class_id,period,amount_delta,"
            + "hours_delta,status,reason,created_by,request_id,fingerprint)"
            + " values (?,?,?,?,?,?,?,?,?,?,'PENDING',?,?,?,?)"
            + " on conflict (tenant_id,source_type,source_id) do nothing",
        id,
        identity.tenantId(),
        command.schoolId(),
        sourceType,
        command.sourceId(),
        command.enrollmentId(),
        command.classId(),
        period,
        amount,
        hours,
        reason,
        identity.accountId(),
        command.sourceId().toString(),
        digest);
    var saved =
        sql.fetchOne(
            "select id from finance.difference_ledger where tenant_id=? and source_type=? and source_id=?",
            identity.tenantId(),
            sourceType,
            command.sourceId());
    return saved == null ? null : saved.get("id", UUID.class);
  }

  @Override
  public void cancelPending(String sourceType, UUID sourceId) {
    if (sourceType == null || sourceId == null) return;
    sql.execute(
        "delete from finance.difference_ledger where source_type=? and source_id=? and status='PENDING'",
        sourceType.strip().toUpperCase(Locale.ROOT),
        sourceId);
  }

  @Override
  public List<DifferenceView> list(
      UUID schoolId, String status, String from, String to, String sourceType) {
    var actor = actors.requireAction(REVIEW);
    requireSchool(actor, schoolId);
    return tx.execute(actor.tenantId(), () -> rows(schoolId, status, from, to, sourceType, actor));
  }

  @Override
  public String exportCsv(UUID schoolId, String status, String from, String to, String sourceType) {
    var actor = actors.requireAction(REVIEW);
    requireSchool(actor, schoolId);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            var rows = rows(schoolId, status, from, to, sourceType, actor);
            var csv = new StringBuilder("财务月,来源类型,状态,金额差额,课时差额,报名编号,原因,审核时间,创建时间\n");
            for (var row : rows) {
              csv.append(csv(row.period()))
                  .append(',')
                  .append(csv(sourceLabel(row.sourceType())))
                  .append(',')
                  .append(csv(statusLabel(row.status())))
                  .append(',')
                  .append(csv(row.amountDelta()))
                  .append(',')
                  .append(csv(row.hoursDelta()))
                  .append(',')
                  .append(csv(row.enrollmentId() == null ? "" : row.enrollmentId().toString()))
                  .append(',')
                  .append(csv(row.reason()))
                  .append(',')
                  .append(csv(row.reviewedAt() == null ? "" : row.reviewedAt()))
                  .append(',')
                  .append(csv(row.createdAt()))
                  .append('\n');
            }
            sql.execute(
                "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,amount,changed_fields,trace_id)"
                    + " values (?,?,'DIFFERENCES_EXPORTED',?,?,null,?,?)",
                actor.tenantId(),
                actor.accountId(),
                schoolId,
                schoolId,
                "rows=" + rows.size(),
                RequestTrace.id());
            return csv.toString();
          });
    }
  }

  @Override
  public DifferenceView review(UUID id, ReviewDifference command) {
    if (id == null || command == null || command.decision() == null)
      throw new IllegalArgumentException("需要差额台账与复核决定");
    var decision = command.decision().strip().toUpperCase(Locale.ROOT);
    var target =
        switch (decision) {
          case "APPROVE" -> "APPROVED";
          case "WRITE_OFF" -> "WRITTEN_OFF";
          default -> throw new IllegalArgumentException("复核决定须为 APPROVE 或 WRITE_OFF");
        };
    var reason = text(command.reason(), 200, "复核说明");
    if (reason == null) throw new IllegalArgumentException("需要复核说明");
    var actor = actors.requireAction(REVIEW);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(REVIEW);
            var row = requireForUpdate(id);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的差额审核权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (command.version() != null && command.version() != row.get("version", Long.class))
              throw new PeriodConflict("VERSION_CONFLICT");
            var current = row.get("status", String.class);
            if (current.equals(target)
                && actor.accountId().equals(row.get("reviewed_by", UUID.class))
                && reason.equals(row.get("review_reason", String.class)))
              return view(requireForUpdate(id));
            if (!"PENDING".equals(current)
                && !("APPROVED".equals(current) && "WRITTEN_OFF".equals(target)))
              throw new PeriodConflict("DIFFERENCE_ALREADY_REVIEWED");
            periods.requireOpen(
                schoolId, YearMonth.parse(row.get("period", String.class)).atDay(1));
            var updated =
                sql.execute(
                    "update finance.difference_ledger set status=?,review_reason=?,reviewed_by=?,"
                        + "reviewed_at=clock_timestamp(),version=version+1 where id=? and status=?",
                    target,
                    reason,
                    actor.accountId(),
                    id,
                    current);
            if (updated == 0) throw new PeriodConflict("DIFFERENCE_ALREADY_REVIEWED");
            var action =
                "APPROVED".equals(target) ? "DIFFERENCE_APPROVED" : "DIFFERENCE_WRITTEN_OFF";
            audit(
                actor,
                action,
                id,
                schoolId,
                row.get("amount_delta", BigDecimal.class),
                "period="
                    + row.get("period", String.class)
                    + ",source="
                    + row.get("source_type", String.class)
                    + ",hours="
                    + row.get("hours_delta", BigDecimal.class).toPlainString());
            return view(requireForUpdate(id));
          });
    }
  }

  private List<DifferenceView> rows(
      UUID schoolId, String status, String from, String to, String sourceType, Actor actor) {
    var where = new StringBuilder(" where period>=? and period<=?");
    var params = new ArrayList<Object>();
    params.add(from == null || from.isBlank() ? "0000-01" : month(from, "开始财务月"));
    params.add(to == null || to.isBlank() ? "9999-12" : month(to, "结束财务月"));
    if (schoolId != null) {
      where.append(" and school_id=?");
      params.add(schoolId);
    } else if (actor.schools().isEmpty()) {
      throw new AccessDeniedException("无财务学校范围");
    } else {
      where
          .append(" and school_id in (")
          .append(String.join(",", java.util.Collections.nCopies(actor.schools().size(), "?")))
          .append(")");
      params.addAll(actor.schools());
    }
    if (status != null && !status.isBlank()) {
      var normalized = status.strip().toUpperCase(Locale.ROOT);
      if (!STATUSES.contains(normalized)) throw new IllegalArgumentException("差额状态无效");
      where.append(" and status=?");
      params.add(normalized);
    }
    if (sourceType != null && !sourceType.isBlank()) {
      var normalized = sourceType.strip().toUpperCase(Locale.ROOT);
      if (!SOURCES.contains(normalized)) throw new IllegalArgumentException("差额来源类型无效");
      where.append(" and source_type=?");
      params.add(normalized);
    }
    return sql.fetch(
            "select id,school_id,source_type,source_id,enrollment_id,class_id,period,amount_delta,"
                + "hours_delta,status,reason,review_reason,reviewed_by,reviewed_at,created_at,version"
                + " from finance.difference_ledger"
                + where
                + " order by period desc,created_at desc,id limit 500",
            params.toArray())
        .map(this::view);
  }

  private DifferenceView view(Record row) {
    return new DifferenceView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("source_type", String.class),
        row.get("source_id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("period", String.class),
        money(row.get("amount_delta", BigDecimal.class)),
        money(row.get("hours_delta", BigDecimal.class)),
        row.get("status", String.class),
        row.get("reason", String.class),
        row.get("review_reason", String.class),
        row.get("reviewed_at", java.time.OffsetDateTime.class) == null
            ? null
            : row.get("reviewed_at", java.time.OffsetDateTime.class).toInstant().toString(),
        row.get("created_at", java.time.OffsetDateTime.class) == null
            ? null
            : row.get("created_at", java.time.OffsetDateTime.class).toInstant().toString(),
        row.get("version", Long.class));
  }

  private Record requireForUpdate(UUID id) {
    var row = sql.fetchOne("select * from finance.difference_ledger where id=? for update", id);
    if (row == null) throw new IllegalArgumentException("差额台账不存在");
    return row;
  }

  private void requireSchool(Actor actor, UUID schoolId) {
    if (schoolId != null && !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校的差额查看权限");
  }

  private void audit(
      Actor actor, String action, UUID resource, UUID school, BigDecimal amount, String changed) {
    sql.execute(
        "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,amount,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        amount,
        changed,
        RequestTrace.id());
  }

  private String period(String value) {
    if (value == null || value.isBlank()) return YearMonth.now().toString();
    try {
      return YearMonth.parse(value.strip()).toString();
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("财务月须为 YYYY-MM");
    }
  }

  private String month(String value, String label) {
    try {
      return YearMonth.parse(value.strip()).toString();
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM");
    }
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.chars().anyMatch(c -> c < 0x20 || c == 0x7f))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private String sourceLabel(String source) {
    return switch (source) {
      case LESSON_CORRECTION -> "课次更正";
      case PRICE_CORRECTION -> "报名原售价纠错";
      case LESSON_SWAP -> "换课差价";
      case CLASS_TRANSFER -> "转班差价";
      default -> "服务费";
    };
  }

  private String statusLabel(String status) {
    return switch (status) {
      case "PENDING" -> "待审核";
      case "APPROVED" -> "已批准";
      default -> "已核销";
    };
  }

  private String csv(String value) {
    if (value == null) return "";
    var safe = value.replace("\"", "\"\"");
    if (value.startsWith("=")
        || value.startsWith("+")
        || value.startsWith("-")
        || value.startsWith("@")) safe = "'" + safe;
    return "\"" + safe + "\"";
  }

  private String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(String.join("\u001f", parts).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unsupported) {
      throw new IllegalStateException(unsupported);
    }
  }
}
