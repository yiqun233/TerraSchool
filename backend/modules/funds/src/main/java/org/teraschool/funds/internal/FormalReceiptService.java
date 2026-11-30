package org.teraschool.funds.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.AdmissionGate;
import org.teraschool.funds.api.FormalReceipts;
import org.teraschool.funds.api.FundsConflict;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessDocumentFiles;
import org.teraschool.platform.api.BusinessPdf;
import org.teraschool.platform.api.TenantTransactions;

@Service
class FormalReceiptService implements FormalReceipts {
  private static final String READ = "FUNDS_READ";
  private static final String ISSUE = "FUNDS_RECEIPT";
  private static final String REVIEW = "RECEIPT_REVIEW";
  private static final String REFUND = "REFUND_PAY";
  private static final String MANAGE = "ADMISSION_POLICY_MANAGE";
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final StudentAccess students;
  private final BusinessDocumentFiles documents;
  private final BusinessPdf printer;
  private final AdmissionGate admission;

  FormalReceiptService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      StudentAccess students,
      BusinessDocumentFiles documents,
      BusinessPdf printer,
      AdmissionGate admission) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.students = students;
    this.documents = documents;
    this.printer = printer;
    this.admission = admission;
  }

  @Override
  public FormalReceiptTemplate template(UUID schoolId) {
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          requireSchool(actors.requireActionInTransaction(MANAGE), schoolId);
          return latest(schoolId);
        });
  }

  @Override
  public FormalReceiptTemplate publish(UUID schoolId, PublishReceiptTemplate input) {
    if (input == null
        || input.expectedRevision() == null
        || input.title() == null
        || input.title().isBlank()
        || input.title().strip().length() > 120
        || input.footer() != null && input.footer().strip().length() > 500)
      throw new IllegalArgumentException("收据标题或页脚无效");
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lock(actor, MANAGE, schoolId);
          var old = latest(schoolId);
          if (old.revision() != input.expectedRevision())
            throw new FundsConflict("VERSION_CONFLICT");
          var value =
              new FormalReceiptTemplate(
                  old.revision() + 1,
                  input.title().strip(),
                  input.footer() == null ? "" : input.footer().strip());
          sql.execute(
              "insert into funds.receipt_template(tenant_id,school_id,revision,title,footer,created_by)"
                  + " values (?,?,?,?,?,?)",
              verified.tenantId(),
              schoolId,
              value.revision(),
              value.title(),
              value.footer(),
              verified.accountId());
          audit(
              verified,
              schoolId,
              schoolId,
              "RECEIPT_TEMPLATE_PUBLISHED",
              "revision=" + value.revision());
          return value;
        });
  }

  @Override
  public FormalReceiptView receipt(UUID id) {
    return read(id, false);
  }

  @Override
  public FormalReceiptView refund(UUID id) {
    return read(id, true);
  }

  private FormalReceiptView read(UUID id, boolean refund) {
    var actor = actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var row = require(id, refund);
          requireSchool(actors.requireActionInTransaction(READ), row.get("school_id", UUID.class));
          return view(row, refund);
        });
  }

  @Override
  public FormalReceiptView review(UUID id) {
    var actor = actors.requireAction(REVIEW);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var school = require(id, false).get("school_id", UUID.class);
          var verified = lock(actor, REVIEW, school);
          var row = require(id, false);
          if (!"CONFIRMED".equals(row.get("status", String.class)))
            throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
          if (sql.execute(
                  "insert into funds.receipt_review(receipt_id,tenant_id,reviewed_by)"
                      + " values (?,?,?) on conflict (receipt_id) do nothing",
                  id,
                  verified.tenantId(),
                  verified.accountId())
              == 1) audit(verified, school, id, "RECEIPT_REVIEWED", "");
          return view(row, false);
        });
  }

  @Override
  public FormalReceiptView issueReceipt(UUID id) {
    return issue(id, false);
  }

  @Override
  public FormalReceiptView issueRefund(UUID id) {
    return issue(id, true);
  }

  private FormalReceiptView issue(UUID id, boolean refund) {
    var action = refund ? REFUND : ISSUE;
    var actor = actors.requireAction(action);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var school = require(id, refund).get("school_id", UUID.class);
          var verified = lock(actor, action, school);
          var row = require(id, refund);
          var existing = view(row, refund);
          if (existing.number() != null) return existing;
          if (!existing.canIssue())
            throw new FundsConflict(
                existing.requiresReview() && !existing.reviewed()
                    ? "RECEIPT_REVIEW_REQUIRED"
                    : "DOCUMENT_SOURCE_NOT_CONFIRMED");
          var docId = UUID.randomUUID();
          var date =
              refund
                  ? row.get("paid_at", OffsetDateTime.class).toLocalDate()
                  : row.get("occurred_on", LocalDate.class);
          var number = documents.number(verified.tenantId(), refund ? "TK" : "SK", date);
          var fields = new ArrayList<List<String>>();
          fields.add(List.of("学校", schools.require(school).name()));
          fields.add(List.of("学员", students.require(row.get("student_id", UUID.class)).name()));
          fields.add(
              List.of(
                  refund ? "已付退款（元）" : "实收金额（元）",
                  row.get("amount", BigDecimal.class).toPlainString()));
          fields.add(List.of(refund ? "退款日期" : "到账日期", date.toString()));
          fields.add(
              List.of(
                  refund ? "付款凭据" : "收款方式",
                  refund
                      ? row.get("reference", String.class)
                      : method(row.get("method", String.class))));
          if (refund && existing.sourceNumber() != null)
            fields.add(List.of("关联原收据", existing.sourceNumber()));
          if (!refund) fields.add(List.of("收款用途", purpose(row.get("purpose", String.class))));
          var template = latest(school);
          if (!refund && !template.footer().isBlank()) fields.add(List.of("说明", template.footer()));
          var key =
              documents.storePdf(
                  verified.tenantId(),
                  refund ? "refunds" : "receipts",
                  printer.render(
                      refund ? "退款凭证" : template.title(), number, fields, List.of(), null));
          sql.execute(
              "insert into funds.formal_document"
                  + " (id,tenant_id,school_id,receipt_id,refund_id,number,template_revision,object_key,issued_by)"
                  + " values (?,?,?,?,?,?,?,?,?)",
              docId,
              verified.tenantId(),
              school,
              refund ? null : id,
              refund ? id : null,
              number,
              refund || template.revision() == 0 ? null : template.revision(),
              key,
              verified.accountId());
          audit(
              verified,
              school,
              id,
              refund ? "REFUND_VOUCHER_ISSUED" : "FORMAL_RECEIPT_ISSUED",
              number);
          return view(row, refund);
        });
  }

  @Override
  public ReceiptOriginal download(UUID id, boolean refund) {
    var actor = actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var school = require(id, refund).get("school_id", UUID.class);
          var verified = actors.requireActionInTransaction(READ);
          requireSchool(verified, school);
          var row = document(id, refund);
          if (row == null) throw new FundsConflict("DOCUMENT_NOT_ISSUED");
          var number = row.get("number", String.class);
          var bytes = documents.readPdf(row.get("object_key", String.class));
          audit(verified, school, id, "FORMAL_DOCUMENT_READ", number);
          return new ReceiptOriginal(number + ".pdf", bytes);
        });
  }

  private FormalReceiptView view(Record row, boolean refund) {
    var id = row.get("id", UUID.class);
    var school = row.get("school_id", UUID.class);
    var issued = document(id, refund);
    var status = row.get("status", String.class);
    var ready = (refund ? "PAID" : "CONFIRMED").equals(status);
    var reviewed =
        !refund
            && sql.fetchOne("select 1 from funds.receipt_review where receipt_id=?", id) != null;
    var required = !refund && admission.receiptNeedsReview(school);
    var refunded =
        refund
            ? BigDecimal.ZERO
            : sql.fetchOne(
                    "select coalesce(sum(amount),0)"
                        + " from funds.cash_refund where source_receipt_id=? and status='PAID'",
                    id)
                .get(0, BigDecimal.class);
    if (!refund && ready && refunded.signum() > 0)
      status =
          refunded.compareTo(row.get("amount", BigDecimal.class)) >= 0
              ? "REFUNDED"
              : "PARTIALLY_REFUNDED";
    var sourceId = refund ? row.get("source_receipt_id", UUID.class) : null;
    var source = sourceId == null ? null : document(sourceId, false);
    return new FormalReceiptView(
        issued == null ? null : issued.get("number", String.class),
        status,
        required,
        reviewed,
        issued == null
            && ready
            && (!required || reviewed)
            && granted(refund ? REFUND : ISSUE, school),
        !refund && issued == null && ready && !reviewed && required && granted(REVIEW, school),
        refund ? null : row.get("void_reason", String.class),
        refunded.toPlainString(),
        source == null ? null : source.get("number", String.class));
  }

  private Record require(UUID id, boolean refund) {
    var row =
        sql.fetchOne(
            "select * from " + (refund ? "funds.cash_refund" : "funds.receipt") + " where id=?",
            id);
    if (row == null) throw new AccessDeniedException("收款或退款不存在或不可访问");
    return row;
  }

  private Record document(UUID id, boolean refund) {
    return sql.fetchOne(
        "select number,object_key from funds.formal_document where "
            + (refund ? "refund_id" : "receipt_id")
            + "=?",
        id);
  }

  private FormalReceiptTemplate latest(UUID school) {
    var row =
        sql.fetchOne(
            "select revision,title,footer from funds.receipt_template where school_id=?"
                + " order by revision desc limit 1",
            school);
    return row == null
        ? new FormalReceiptTemplate(0, "收款收据", "")
        : new FormalReceiptTemplate(
            row.get("revision", Long.class),
            row.get("title", String.class),
            row.get("footer", String.class));
  }

  private Actor lock(Actor actor, String action, UUID school) {
    schools.lockTenant(actor.tenantId());
    var verified = actors.requireActionInTransaction(action);
    requireSchool(verified, school);
    if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
    return verified;
  }

  private static void requireSchool(Actor actor, UUID school) {
    if (school == null || !actor.schools().contains(school))
      throw new AccessDeniedException("无该学校的凭证权限");
  }

  private boolean granted(String action, UUID school) {
    try {
      return actors.requireActionInTransaction(action).schools().contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private void audit(Actor actor, UUID school, UUID id, String action, String detail) {
    documents.audit(actor.tenantId(), school, actor.accountId(), id, action, detail);
  }

  private static String purpose(String value) {
    return switch (value) {
      case "DEPOSIT" -> "定金";
      case "TUITION" -> "学费";
      default -> "预收或历史收款";
    };
  }

  private static String method(String value) {
    return switch (value) {
      case "CASH" -> "现金";
      case "BANK" -> "银行转账";
      default -> "其他";
    };
  }
}
