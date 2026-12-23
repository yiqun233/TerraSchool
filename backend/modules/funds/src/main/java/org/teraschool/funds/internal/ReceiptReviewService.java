package org.teraschool.funds.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.funds.api.ConfirmReceiptReviews;
import org.teraschool.funds.api.CorrectReceiptReviewDate;
import org.teraschool.funds.api.DelegateReview;
import org.teraschool.funds.api.FundsConflict;
import org.teraschool.funds.api.ReceiptReviewBatchResult;
import org.teraschool.funds.api.ReceiptReviewCommands;
import org.teraschool.funds.api.ReceiptReviewDetail;
import org.teraschool.funds.api.ReceiptReviewQueries;
import org.teraschool.funds.api.ReceiptReviewSummary;
import org.teraschool.funds.api.WithdrawReceiptReview;
import org.teraschool.identity.api.AuthorizationEligibility;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 收款审核台：汇总、明细、批量确认与审核日期更正。
 *
 * <p>审核只记录“谁在哪天核对了这笔收款”，不改收款金额与状态。审核日期可更正，但必须记录原因， 且前值、后值、操作人全部写入资金审计；更正动作单独授权，默认角色模板不包含。
 */
@Service
public class ReceiptReviewService implements ReceiptReviewQueries, ReceiptReviewCommands {
  private static final int MAX_DAYS = 366;
  private static final int MAX_BATCH = 200;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final AuthorizationEligibility eligibility;

  public ReceiptReviewService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      AuthorizationEligibility eligibility) {
    this.eligibility = eligibility;
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<ReceiptReviewSummary> summaries(UUID schoolId, String from, String to) {
    var scope = actors.requireResourceScope("FUNDS");
    actors.requireAction("RECEIPT_REVIEW");
    var start = requiredDate(from, "开始日期");
    var end = requiredDate(to, "结束日期");
    checkRange(start, end);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var actor = actors.requireActionInTransaction("RECEIPT_REVIEW");
          var readable = readableSchools(schoolId, actor.schools());
          if (readable.isEmpty()) return List.<ReceiptReviewSummary>of();
          var params = new ArrayList<Object>();
          params.add(scope.tenantId());
          var where = new StringBuilder(" where r.tenant_id=? and r.status='CONFIRMED'");
          appendSchoolFilter(where, params, "r.school_id", readable);
          where.append(" and r.occurred_on between ? and ?");
          params.add(start);
          params.add(end);
          var rows =
              sql.fetch(
                  "select r.occurred_on as day, r.method, r.school_id, u.name as school_name,"
                      + " e.campus_id, c.name as campus_name, count(*) as receipt_count,"
                      + " sum(r.amount) as amount"
                      + " from funds.unreversed_receipt r"
                      + " join organization.unit u on u.tenant_id=r.tenant_id and u.id=r.school_id"
                      + " left join enrollment.enrollment e on e.tenant_id=r.tenant_id and e.id ="
                      + "   coalesce(r.intended_enrollment_id, (select a.enrollment_id"
                      + "     from funds.allocation a where a.tenant_id=r.tenant_id"
                      + "       and a.receipt_id=r.id and a.status='ACTIVE' order by a.id limit 1))"
                      + " left join organization.unit c on c.tenant_id=e.tenant_id and c.id=e.campus_id"
                      + where
                      + " group by r.occurred_on, r.method, r.school_id, u.name, e.campus_id, c.name"
                      + " order by r.occurred_on, r.method, c.name nulls last limit 5001",
                  params.toArray());
          CsvExport.requireComplete(rows.size());
          return rows.map(
              r ->
                  new ReceiptReviewSummary(
                      r.get("day", LocalDate.class).toString(),
                      r.get("method", String.class),
                      r.get("school_id", UUID.class),
                      r.get("school_name", String.class),
                      r.get("campus_id", UUID.class),
                      r.get("campus_name", String.class),
                      r.get("receipt_count", Long.class),
                      money(r.get("amount", BigDecimal.class))));
        });
  }

  @Override
  public List<ReceiptReviewDetail> details(UUID schoolId, String from, String to) {
    var scope = actors.requireResourceScope("FUNDS");
    actors.requireAction("RECEIPT_REVIEW");
    var start = requiredDate(from, "开始日期");
    var end = requiredDate(to, "结束日期");
    checkRange(start, end);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var actor = actors.requireActionInTransaction("RECEIPT_REVIEW");
          var readable = readableSchools(schoolId, actor.schools());
          if (readable.isEmpty()) return List.<ReceiptReviewDetail>of();
          var params = new ArrayList<Object>();
          params.add(scope.tenantId());
          var where = new StringBuilder(" where r.tenant_id=? and r.status='CONFIRMED'");
          appendSchoolFilter(where, params, "r.school_id", readable);
          where.append(" and r.occurred_on between ? and ?");
          params.add(start);
          params.add(end);
          var rows =
              sql.fetch(
                  detailSql() + where + " order by r.occurred_on, r.id limit 5001",
                  params.toArray());
          CsvExport.requireComplete(rows.size());
          return rows.map(row -> detailView(row, actor.accountId()));
        });
  }

  @Override
  public String exportCsv(UUID schoolId, String from, String to, String mode) {
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return exportCsvInTrace(schoolId, from, to, mode);
    }
  }

  private String exportCsvInTrace(UUID schoolId, String from, String to, String mode) {
    var wanted = mode == null || mode.isBlank() ? "SUMMARY" : mode.strip().toUpperCase();
    if (!"SUMMARY".equals(wanted) && !"DETAIL".equals(wanted))
      throw new IllegalArgumentException("导出模式须为 SUMMARY 或 DETAIL");
    var scope = actors.requireResourceScope("FUNDS");
    var builder = new StringBuilder("\ufeff");
    int rows;
    if ("SUMMARY".equals(wanted)) {
      var summaries = summaries(schoolId, from, to);
      builder.append("收款日期,收款方式,学校,校区,笔数,金额\r\n");
      for (var row : summaries) {
        builder
            .append(CsvExport.cell(row.day()))
            .append(',')
            .append(CsvExport.cell(row.method()))
            .append(',')
            .append(CsvExport.cell(row.schoolName()))
            .append(',')
            .append(CsvExport.cell(row.campusName()))
            .append(',')
            .append(row.receiptCount())
            .append(',')
            .append(CsvExport.cell(row.amount()))
            .append("\r\n");
      }
      rows = summaries.size();
    } else {
      var details = details(schoolId, from, to);
      builder.append("收款编号,学员号,学员姓名,报名号,商品,学校,校区,金额,方式,到账日,状态,审核状态,审核日期,审核人,审核时间\r\n");
      for (var row : details) {
        builder
            .append(CsvExport.cell(row.receiptId().toString()))
            .append(',')
            .append(CsvExport.cell(row.studentNo()))
            .append(',')
            .append(CsvExport.cell(row.studentName()))
            .append(',')
            .append(CsvExport.cell(row.enrollmentNo()))
            .append(',')
            .append(CsvExport.cell(row.productName()))
            .append(',')
            .append(CsvExport.cell(row.schoolName()))
            .append(',')
            .append(CsvExport.cell(row.campusName()))
            .append(',')
            .append(CsvExport.cell(row.amount()))
            .append(',')
            .append(CsvExport.cell(row.method()))
            .append(',')
            .append(CsvExport.cell(row.occurredOn()))
            .append(',')
            .append(CsvExport.cell(row.status()))
            .append(',')
            .append(row.reviewed() ? "已审核" : "待审核")
            .append(',')
            .append(CsvExport.cell(row.reviewedOn()))
            .append(',')
            .append(CsvExport.cell(row.reviewedBy()))
            .append(',')
            .append(CsvExport.cell(row.reviewedAt()))
            .append("\r\n");
      }
      rows = details.size();
    }
    var total = rows;
    tx.execute(
        scope.tenantId(),
        () -> {
          var actor = actors.requireActionInTransaction("RECEIPT_REVIEW");
          audit(
              scope.tenantId(),
              actor.accountId(),
              "RECEIPT_REVIEWS_EXPORTED",
              schoolId,
              schoolId,
              null,
              "mode=" + wanted + ";rows=" + total);
          return null;
        });
    return builder.toString();
  }

  @Override
  public ReceiptReviewBatchResult confirmBatch(ConfirmReceiptReviews command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return confirmBatchWithTrace(command);
    }
  }

  private ReceiptReviewBatchResult confirmBatchWithTrace(ConfirmReceiptReviews command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求身份");
    var ids = new ArrayList<UUID>();
    if (command.receiptIds() != null) {
      for (var id : command.receiptIds()) {
        if (id == null) throw new IllegalArgumentException("需要收款");
        if (!ids.contains(id)) ids.add(id);
      }
    }
    if (ids.isEmpty()) throw new IllegalArgumentException("请选择要审核的收款");
    if (ids.size() > MAX_BATCH) throw new IllegalArgumentException("单次最多审核 200 笔收款");
    var sorted = new ArrayList<>(ids);
    sorted.sort(UUID::compareTo);
    var parts = new ArrayList<String>();
    parts.add("RECEIPT_REVIEW_BATCH");
    for (var id : sorted) parts.add(id.toString());
    var fp = fingerprint(parts.toArray(new String[0]));
    var scope = actors.requireResourceScope("FUNDS");
    var actor = actors.requireAction("RECEIPT_REVIEW");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireActionInTransaction("RECEIPT_REVIEW");
          var previous =
              previousRequest(
                  scope.tenantId(),
                  actor.accountId(),
                  command.requestId(),
                  fp,
                  "RECEIPT_REVIEW_BATCH");
          if (previous != null) return replay(scope.tenantId(), ids, verified.schools());
          var reviewed = new ArrayList<UUID>();
          var already = new ArrayList<UUID>();
          for (var id : ids) {
            var receipt =
                sql.fetchOne(
                    "select school_id, status, amount from funds.receipt"
                        + " where tenant_id=? and id=?",
                    scope.tenantId(),
                    id);
            if (receipt == null) throw new FundsConflict("RECEIPT_NOT_FOUND");
            if (!"CONFIRMED".equals(receipt.get("status", String.class)))
              throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
            var schoolId = receipt.get("school_id", UUID.class);
            requireSchool(verified.schools(), schoolId);
            var inserted = review(sql, id, scope.tenantId(), schoolId, verified.accountId());
            if (inserted == 1) {
              reviewed.add(id);
              audit(
                  scope.tenantId(),
                  actor.accountId(),
                  "RECEIPT_REVIEWED",
                  id,
                  schoolId,
                  receipt.get("amount", BigDecimal.class),
                  "reviewed_on=" + LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")));
            } else {
              already.add(id);
            }
          }
          rememberRequest(
              scope.tenantId(),
              actor.accountId(),
              command.requestId(),
              "RECEIPT_REVIEW_BATCH",
              ids.get(0),
              fp);
          return new ReceiptReviewBatchResult(reviewed, already);
        });
  }

  @Override
  public ReceiptReviewDetail correctReviewDate(CorrectReceiptReviewDate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return correctWithTrace(command);
    }
  }

  private ReceiptReviewDetail correctWithTrace(CorrectReceiptReviewDate command) {
    if (command == null || command.requestId() == null || command.receiptId() == null)
      throw new IllegalArgumentException("需要请求身份与收款");
    var reviewedOn = requiredDate(command.reviewedOn(), "审核日期");
    var reason = requiredText(command.reason(), 300, "更正原因");
    var fp =
        fingerprint(
            "RECEIPT_REVIEW_DATE", command.receiptId().toString(), reviewedOn.toString(), reason);
    var scope = actors.requireResourceScope("FUNDS");
    var actor = actors.requireAction("RECEIPT_REVIEW_DATE_CORRECT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireActionInTransaction("RECEIPT_REVIEW_DATE_CORRECT");
          var previous =
              previousRequest(
                  scope.tenantId(),
                  actor.accountId(),
                  command.requestId(),
                  fp,
                  "RECEIPT_REVIEW_DATE");
          if (previous != null) {
            var detail = detailOf(scope.tenantId(), command.receiptId());
            requireSchool(verified.schools(), detail.schoolId());
            return detail;
          }
          var row =
              sql.fetchOne(
                  "select rr.reviewed_on, r.school_id, r.amount from funds.receipt_review rr"
                      + " join funds.receipt r on r.tenant_id=rr.tenant_id and r.id=rr.receipt_id"
                      + " where rr.withdrawn_at is null and rr.tenant_id=? and rr.receipt_id=? for update of rr",
                  scope.tenantId(),
                  command.receiptId());
          if (row == null) throw new FundsConflict("RECEIPT_NOT_REVIEWED");
          var schoolId = row.get("school_id", UUID.class);
          requireSchool(verified.schools(), schoolId);
          var before = row.get("reviewed_on", LocalDate.class);
          sql.execute(
              "update funds.receipt_review set reviewed_on=? where tenant_id=? and receipt_id=?",
              reviewedOn,
              scope.tenantId(),
              command.receiptId());
          rememberRequest(
              scope.tenantId(),
              actor.accountId(),
              command.requestId(),
              "RECEIPT_REVIEW_DATE",
              command.receiptId(),
              fp);
          audit(
              scope.tenantId(),
              actor.accountId(),
              "RECEIPT_REVIEW_DATE_CORRECTED",
              command.receiptId(),
              schoolId,
              row.get("amount", BigDecimal.class),
              "reviewed_on:" + before + "->" + reviewedOn + ";reason=" + reason);
          return detailOf(scope.tenantId(), command.receiptId());
        });
  }

  static int review(DSLContext sql, UUID id, UUID tenant, UUID school, UUID actor) {
    var row =
        sql.fetchOne(
            "select r.id,o.operator_id from funds.unreversed_receipt r left join funds.receipt_operator o on o.tenant_id=r.tenant_id and o.school_id=r.school_id and o.receipt_id=r.id where r.tenant_id=? and r.school_id=? and r.id=? and r.status='CONFIRMED'",
            tenant,
            school,
            id);
    if (row == null) throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
    var operator = row.get("operator_id", UUID.class);
    if (operator == null) throw new FundsConflict("RECEIPT_OPERATOR_UNKNOWN");
    if (actor.equals(operator)) throw new FundsConflict("RECEIPT_SELF_REVIEW");
    return sql.execute(
        "insert into funds.receipt_review(receipt_id,tenant_id,reviewed_by) values(?,?,?) on conflict(receipt_id) do update set reviewed_by=excluded.reviewed_by,reviewed_at=excluded.reviewed_at,reviewed_on=excluded.reviewed_on,withdrawn_at=null where funds.receipt_review.tenant_id=excluded.tenant_id and funds.receipt_review.withdrawn_at is not null",
        id,
        tenant,
        actor);
  }

  @Override
  public ReceiptReviewDetail delegate(DelegateReview d) {
    if (d == null
        || d.operation() == null
        || !Set.of("APPLY", "APPROVE", "REJECT", "CANCEL").contains(d.operation()))
      throw new IllegalArgumentException("代办操作无效");
    return changeReview(
        new WithdrawReceiptReview(d.requestId(), d.receiptId(), d.reviewedAt(), d.reason()), d);
  }

  @Override
  public ReceiptReviewDetail withdraw(WithdrawReceiptReview command) {
    return changeReview(command, null);
  }

  private ReceiptReviewDetail changeReview(WithdrawReceiptReview command, DelegateReview d) {
    if (command == null || command.requestId() == null || command.receiptId() == null)
      throw new IllegalArgumentException("需要请求身份与收款");
    var reason = requiredText(command.reason(), d == null ? 250 : 180, "反审核原因");
    var expected = requiredText(command.reviewedAt(), 80, "原审核时间");
    var id = command.receiptId();
    var kind = d == null ? "REVIEW_WITHDRAW" : "REVIEW_DELEGATE";
    var op = d == null ? "DIRECT" : d.operation();
    var permission =
        d == null
            ? "RECEIPT_REVIEW_WITHDRAW"
            : Set.of("APPLY", "CANCEL").contains(op) ? "REVIEW_DELEGATE" : "REVIEW_DELEGATE_DECIDE";
    var fp =
        d == null
            ? fingerprint(kind, id.toString(), expected, reason)
            : fingerprint(
                kind,
                id.toString(),
                expected,
                reason,
                op,
                String.valueOf(d.delegationId()),
                String.valueOf(d.cause()));
    var actor = actors.requireAction(permission);
    var tenant = actor.tenantId();
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          tenant,
          () -> {
            schools.lockTenant(tenant);
            var verified =
                d == null
                    ? actors.requireActionInTransaction("RECEIPT_REVIEW_WITHDRAW")
                    : Set.of("APPLY", "CANCEL").contains(op)
                        ? actors.requireActionInTransaction("REVIEW_DELEGATE")
                        : actors.requireActionInTransaction("REVIEW_DELEGATE_DECIDE");
            var row =
                sql.fetchOne(
                    "select r.school_id,r.occurred_on,r.amount,rr.reviewed_by,rr.reviewed_at,rr.reviewed_on,rr.withdrawn_at from funds.unreversed_receipt r join funds.receipt_review rr on rr.receipt_id=r.id and rr.tenant_id=r.tenant_id where r.id=? and r.tenant_id=? and r.status='CONFIRMED' for update of rr",
                    id,
                    tenant);
            if (row == null) throw new FundsConflict("RECEIPT_NOT_REVIEWED");
            var school = row.get("school_id", UUID.class);
            requireSchool(verified.schools(), school);
            if (previousRequest(tenant, actor.accountId(), command.requestId(), fp, kind) != null)
              return detailOf(tenant, id);
            if (d == null && !actor.accountId().equals(row.get("reviewed_by", UUID.class)))
              throw new FundsConflict("RECEIPT_REVIEW_OWNER_ONLY");
            var at = row.get("reviewed_at", OffsetDateTime.class);
            if (row.get("withdrawn_at") != null || !at.toInstant().toString().equals(expected))
              throw new FundsConflict("RECEIPT_REVIEW_CHANGED");
            var owner = row.get("reviewed_by", UUID.class);
            var who = actor.accountId();
            if (d != null && !Set.of("CANCEL", "REJECT").contains(op)) {
              var original =
                  sql.fetchOne(
                      "select operator_id from funds.receipt_operator where receipt_id=? and school_id=?",
                      id,
                      school);
              if (original == null) throw new FundsConflict("RECEIPT_OPERATOR_UNKNOWN");
              if (who.equals(original.get("operator_id")))
                throw new FundsConflict("DELEGATION_CONFLICT");
            }
            if (d != null)
              requireSchool(actors.requireActionInTransaction("RECEIPT_REVIEW").schools(), school);
            var date = row.get("reviewed_on", LocalDate.class);
            if (!Set.of("REJECT", "CANCEL").contains(op)) {
              var zone = java.time.ZoneId.of("Asia/Shanghai");
              var month = YearMonth.now(zone);

              if (!month.equals(YearMonth.from(date))
                  || !month.equals(YearMonth.from(at.atZoneSameInstant(zone))))
                throw new FundsConflict("RECEIPT_REVIEW_CROSS_MONTH");
              for (var period :
                  List.of(month, YearMonth.from(row.get("occurred_on", LocalDate.class)))) {
                if (sql.fetchOne(
                        "select 1 from finance.period where school_id=? and period=? and status='LOCKED' union all select 1 from finance.month_settlement where school_id=? and period=? and status='CONFIRMED' limit 1",
                        school,
                        period.toString(),
                        school,
                        period.toString())
                    != null) throw new FundsConflict("RECEIPT_REVIEW_CLOSED");
              }
            }
            if (d != null) {
              var pending =
                  sql.fetchOne(
                      "select * from funds.review_delegation where tenant_id=? and receipt_id=? and status='PENDING' for update",
                      tenant,
                      id);
              var key = d.delegationId();
              if (op.equals("APPLY")) {
                if (pending != null || key != null) throw new FundsConflict("DELEGATION_CHANGED");
                if (d.cause() == null || !Set.of("LEFT", "LEAVE", "DISABLED").contains(d.cause()))
                  throw new IllegalArgumentException("请选择原审核人无法办理的原因");
                if (who.equals(owner)) throw new FundsConflict("DELEGATION_CONFLICT");
                if (d.cause().equals("DISABLED")
                    && sql.fetchOne("select 1 from identity.account where id=? and active", owner)
                        != null) throw new FundsConflict("REVIEWER_ACTIVE");
                key = UUID.randomUUID();
                sql.execute(
                    "insert into funds.review_delegation(id,tenant_id,school_id,receipt_id,reviewer,reviewed_at,reviewed_on,applicant,cause,reason) values(?,?,?,?,?,?::timestamptz,?::date,?,?,?)",
                    key,
                    tenant,
                    school,
                    id,
                    owner,
                    at,
                    row.get("reviewed_on"),
                    who,
                    d.cause(),
                    reason);
              } else {
                if (pending == null || key == null || !key.equals(pending.get("id")))
                  throw new FundsConflict("DELEGATION_CHANGED");
                var applicant = pending.get("applicant", UUID.class);
                if (op.equals("CANCEL")
                    ? !who.equals(applicant)
                    : who.equals(applicant) || who.equals(owner))
                  throw new FundsConflict("DELEGATION_CONFLICT");
                if (op.equals("APPROVE")) {
                  if (!owner.equals(pending.get("reviewer"))
                      || !at.equals(pending.get("reviewed_at", OffsetDateTime.class))
                      || !row.get("reviewed_on").equals(pending.get("reviewed_on"))
                      || !eligibility.hasActionAtSchool(applicant, "REVIEW_DELEGATE", school)
                      || !eligibility.hasActionAtSchool(applicant, "RECEIPT_REVIEW", school))
                    throw new FundsConflict("DELEGATION_CHANGED");
                  if ("DISABLED".equals(pending.get("cause"))
                      && sql.fetchOne("select 1 from identity.account where id=? and active", owner)
                          != null) throw new FundsConflict("REVIEWER_ACTIVE");
                }
                sql.execute(
                    "update funds.review_delegation set status=?,decided_by=?,decision=?,decided_at=clock_timestamp() where id=?",
                    op.equals("APPROVE")
                        ? "APPROVED"
                        : op.equals("REJECT") ? "REJECTED" : "CANCELLED",
                    who,
                    reason,
                    key);
              }
              audit(
                  tenant,
                  who,
                  "REVIEW_DELEGATION",
                  id,
                  school,
                  row.get("amount", BigDecimal.class),
                  op + ";id=" + key + ";owner=" + owner + ";reason=" + reason);
              if (!op.equals("APPROVE")) {
                rememberRequest(tenant, who, command.requestId(), kind, id, fp);
                return detailOf(tenant, id);
              }
            } else
              sql.execute(
                  "update funds.review_delegation set status='CANCELLED',decided_by=?,decision='原审核人自行撤回',decided_at=clock_timestamp() where receipt_id=? and status='PENDING'",
                  who,
                  id);
            sql.execute(
                "update funds.receipt_review set withdrawn_at=clock_timestamp() where tenant_id=? and receipt_id=?",
                tenant,
                id);
            rememberRequest(tenant, actor.accountId(), command.requestId(), kind, id, fp);
            audit(
                tenant,
                actor.accountId(),
                "RECEIPT_REVIEW_WITHDRAWN",
                id,
                school,
                row.get("amount", BigDecimal.class),
                "reviewed_at=" + at + ";reviewed_on=" + date + ";reason=" + reason);
            return detailOf(tenant, id);
          });
    }
  }

  private ReceiptReviewBatchResult replay(UUID tenant, List<UUID> ids, Set<UUID> schools) {
    var reviewed = new ArrayList<UUID>();
    var already = new ArrayList<UUID>();
    for (var id : ids) {
      var receipt =
          sql.fetchOne(
              "select school_id from funds.receipt where tenant_id=? and id=?", tenant, id);
      if (receipt == null) throw new FundsConflict("RECEIPT_NOT_FOUND");
      requireSchool(schools, receipt.get("school_id", UUID.class));
      var row =
          sql.fetchOne(
              "select 1 from funds.receipt_review where withdrawn_at is null and tenant_id=? and receipt_id=?",
              tenant,
              id);
      if (row == null) already.add(id);
      else reviewed.add(id);
    }
    return new ReceiptReviewBatchResult(reviewed, already);
  }

  private ReceiptReviewDetail detailOf(UUID tenant, UUID receiptId) {
    var row = sql.fetchOne(detailSql() + " where r.tenant_id=? and r.id=?", tenant, receiptId);
    if (row == null) throw new FundsConflict("RECEIPT_NOT_FOUND");
    return detailView(row, actors.requireIdentityInTransaction().accountId());
  }

  private static String detailSql() {
    return "select r.id, s.student_no, s.name as student_name, e.enrollment_no, e.product_name,"
        + " r.school_id, u.name as school_name, e.campus_id, c.name as campus_name,"
        + " r.amount, r.method, r.occurred_on, r.status,"
        + " (rr.receipt_id is not null) as reviewed, rr.reviewed_on, rr.reviewed_at,"
        + " a.login as reviewed_by,rr.reviewed_by as reviewer_id,o.operator_id,d.id as delegation_id,d.applicant,d.cause,d.reason,app.login as applicant_name"
        + " from funds.unreversed_receipt r"
        + " join organization.unit u on u.tenant_id=r.tenant_id and u.id=r.school_id"
        + " join archive.student s on s.tenant_id=r.tenant_id and s.id=r.student_id"
        + " left join enrollment.enrollment e on e.tenant_id=r.tenant_id and e.id ="
        + "   coalesce(r.intended_enrollment_id, (select a.enrollment_id"
        + "     from funds.allocation a where a.tenant_id=r.tenant_id"
        + "       and a.receipt_id=r.id and a.status='ACTIVE' order by a.id limit 1))"
        + " left join organization.unit c on c.tenant_id=e.tenant_id and c.id=e.campus_id"
        + " left join funds.receipt_operator o on o.tenant_id=r.tenant_id and o.school_id=r.school_id and o.receipt_id=r.id"
        + " left join funds.receipt_review rr on rr.tenant_id=r.tenant_id and rr.receipt_id=r.id and rr.withdrawn_at is null"
        + " left join funds.review_delegation d on d.tenant_id=r.tenant_id and d.receipt_id=r.id and d.status='PENDING' left join identity.account app on app.id=d.applicant and app.tenant_id=d.tenant_id"
        + " left join identity.account a on a.tenant_id=rr.tenant_id and a.id=rr.reviewed_by";
  }

  private ReceiptReviewDetail detailView(Record row, UUID account) {
    boolean own = account.equals(row.get("applicant"));
    boolean visible =
        row.get("delegation_id") != null
            && (own
                || eligibility.hasActionAtSchool(
                    account, "REVIEW_DELEGATE_DECIDE", row.get("school_id", UUID.class)));
    var reviewedOn = row.get("reviewed_on", LocalDate.class);
    var reviewedAt = row.get("reviewed_at", OffsetDateTime.class);
    return new ReceiptReviewDetail(
        row.get("id", UUID.class),
        row.get("student_no", String.class),
        row.get("student_name", String.class),
        row.get("enrollment_no", String.class),
        row.get("product_name", String.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("campus_id", UUID.class),
        row.get("campus_name", String.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("method", String.class),
        row.get("occurred_on", LocalDate.class).toString(),
        row.get("status", String.class),
        Boolean.TRUE.equals(row.get("reviewed", Boolean.class)),
        reviewedOn == null ? null : reviewedOn.toString(),
        row.get("reviewed_by", String.class),
        reviewedAt == null ? null : reviewedAt.toInstant().toString(),
        account.equals(row.get("reviewer_id", UUID.class)),
        account.equals(row.get("operator_id", UUID.class)),
        row.get("operator_id") == null,
        row.get("delegation_id", UUID.class),
        visible ? row.get("cause") + " · " + row.get("reason") : null,
        visible ? row.get("applicant_name", String.class) : null,
        own);
  }

  private static Set<UUID> readableSchools(UUID schoolId, Set<UUID> schools) {
    var readable = new TreeSet<>(schools);
    if (schoolId != null) {
      if (!readable.contains(schoolId)) throw new AccessDeniedException("无权访问该学校");
      readable.clear();
      readable.add(schoolId);
    }
    return readable;
  }

  private static void appendSchoolFilter(
      StringBuilder where, List<Object> params, String column, Set<UUID> schoolIds) {
    where
        .append(" and ")
        .append(column)
        .append(" in (")
        .append(String.join(",", java.util.Collections.nCopies(schoolIds.size(), "?")))
        .append(")");
    params.addAll(schoolIds);
  }

  private void requireSchool(Set<UUID> schools, UUID schoolId) {
    if (!schools.contains(schoolId)) throw new AccessDeniedException("无权访问该学校");
  }

  private UUID previousRequest(
      UUID tenant, UUID actor, UUID requestId, String fingerprint, String kind) {
    var row =
        sql.fetchOne(
            "select kind, resource_id, fingerprint from funds.receipt_review_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            tenant,
            actor,
            requestId);
    if (row == null) return null;
    if (!kind.equals(row.get("kind", String.class))
        || !fingerprint.equals(row.get("fingerprint", String.class)))
      throw new FundsConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      UUID tenant, UUID actor, UUID requestId, String kind, UUID resourceId, String fingerprint) {
    sql.execute(
        "insert into funds.receipt_review_request"
            + "(tenant_id,actor_id,request_id,kind,resource_id,fingerprint) values(?,?,?,?,?,?)",
        tenant,
        actor,
        requestId,
        kind,
        resourceId,
        fingerprint);
  }

  private void audit(
      UUID tenant,
      UUID actor,
      String action,
      UUID resource,
      UUID school,
      BigDecimal amount,
      String fields) {
    sql.execute(
        "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,amount,"
            + "changed_fields,trace_id) values(?,?,?,?,?,?,?,?)",
        tenant,
        actor,
        action,
        resource,
        school,
        amount,
        fields.length() > 400 ? fields.substring(0, 400) : fields,
        RequestTrace.id());
  }

  private static LocalDate requiredDate(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private static void checkRange(LocalDate start, LocalDate end) {
    if (end.isBefore(start)) throw new IllegalArgumentException("结束日期不得早于开始日期");
    if (start.plusDays(MAX_DAYS).isBefore(end))
      throw new IllegalArgumentException("查询区间不得超过 366 天");
  }

  private static String requiredText(String value, int max, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
    var text = value.strip();
    if (text.length() > max) throw new IllegalArgumentException(label + "过长");
    return text;
  }

  private static String money(BigDecimal value) {
    return value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  static String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : parts)
        digest.update((part == null ? "" : part).getBytes(StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
