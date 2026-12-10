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
import org.teraschool.enrollment.api.EnrollmentContracts;
import org.teraschool.funds.api.FormalReceipts;
import org.teraschool.funds.api.FundsConflict;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.BusinessNumbering;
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
  private final BusinessNumbering businessNumbering;
  private final BusinessPdf printer;
  private final AdmissionGate admission;
  private final EnrollmentContracts contracts;

  FormalReceiptService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      StudentAccess students,
      BusinessDocumentFiles documents,
      BusinessNumbering businessNumbering,
      BusinessPdf printer,
      AdmissionGate admission,
      EnrollmentContracts contracts) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.students = students;
    this.documents = documents;
    this.businessNumbering = businessNumbering;
    this.printer = printer;
    this.admission = admission;
    this.contracts = contracts;
  }

  @Override
  public FormalReceiptTemplate template(UUID schoolId) {
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          requireSchool(actors.requireActionInTransaction(MANAGE), schoolId);
          var template = latest(schoolId, schoolId);
          return new FormalReceiptTemplate(
              template.revision(), template.title(), template.footer());
        });
  }

  @Override
  public FormalReceiptTemplate publish(UUID schoolId, PublishReceiptTemplate input) {
    if (input == null) throw new IllegalArgumentException("需要收据模板");
    var actor = actors.requireAction(MANAGE);
    var current =
        tx.execute(
            actor.tenantId(),
            () -> {
              requireSchool(actors.requireActionInTransaction(MANAGE), schoolId);
              return latest(schoolId, schoolId);
            });
    var published =
        publish(
            schoolId,
            schoolId,
            new PublishReceiptTemplateVersion(
                input.expectedRevision(),
                input.title(),
                current.contact(),
                input.footer(),
                false,
                current.inheritContractParty(),
                current.signingParty()));
    return new FormalReceiptTemplate(published.revision(), published.title(), published.footer());
  }

  @Override
  public ReceiptTemplateCatalog catalog(UUID schoolId) {
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(MANAGE);
          requireSchool(verified, schoolId);
          var schoolTemplate = latest(schoolId, schoolId);
          var campuses =
              sql.fetch(
                      "select id,name from organization.unit where school_id=?"
                          + " and kind='CAMPUS' and active order by name,id limit 500",
                      schoolId)
                  .map(
                      row -> {
                        var id = row.get("id", UUID.class);
                        var own = latest(schoolId, id);
                        if (own.revision() > 0) return own;
                        return new ReceiptTemplateScope(
                            id,
                            row.get("name", String.class),
                            "CAMPUS",
                            0,
                            schoolTemplate.title(),
                            schoolTemplate.contact(),
                            schoolTemplate.footer(),
                            true,
                            schoolTemplate.inheritContractParty(),
                            schoolTemplate.signingParty());
                      });
          return new ReceiptTemplateCatalog(schoolTemplate, campuses);
        });
  }

  @Override
  public ReceiptTemplateScope publish(
      UUID schoolId, UUID unitId, PublishReceiptTemplateVersion input) {
    var value = validateTemplate(input);
    if (unitId == null) throw new IllegalArgumentException("需要学校或校区");
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lock(actor, MANAGE, schoolId);
          var unit = requireTemplateUnit(schoolId, unitId);
          if ("SCHOOL".equals(unit.kind()) && value.inheritSchoolTemplate())
            throw new IllegalArgumentException("学校默认收据模板不能继承自身");
          var old = latest(schoolId, unitId);
          if (old.revision() != input.expectedRevision())
            throw new FundsConflict("VERSION_CONFLICT");
          var published =
              new ReceiptTemplateScope(
                  unitId,
                  unit.name(),
                  unit.kind(),
                  old.revision() + 1,
                  value.title(),
                  value.contact(),
                  value.footer(),
                  value.inheritSchoolTemplate(),
                  value.inheritContractParty(),
                  value.signingParty());
          sql.execute(
              "insert into funds.receipt_template"
                  + " (tenant_id,school_id,unit_id,unit_kind,revision,title,contact,footer,"
                  + " inherit_school_template,inherit_contract_party,signing_party,created_by)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?)",
              verified.tenantId(),
              schoolId,
              unitId,
              unit.kind(),
              published.revision(),
              published.title(),
              published.contact(),
              published.footer(),
              published.inheritSchoolTemplate(),
              published.inheritContractParty(),
              published.signingParty(),
              verified.accountId());
          audit(
              verified,
              schoolId,
              unitId,
              "RECEIPT_TEMPLATE_PUBLISHED",
              "revision=" + published.revision());
          return published;
        });
  }

  @Override
  public ReceiptOriginal preview(UUID schoolId, UUID unitId, PreviewReceiptTemplate input) {
    var value = validateTemplate(input);
    if (unitId == null) throw new IllegalArgumentException("需要学校或校区");
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lock(actor, MANAGE, schoolId);
          var unit = requireTemplateUnit(schoolId, unitId);
          if ("SCHOOL".equals(unit.kind()) && value.inheritSchoolTemplate())
            throw new IllegalArgumentException("学校默认收据模板不能继承自身");
          var template =
              value.inheritSchoolTemplate()
                  ? latest(schoolId, schoolId)
                  : previewScope(unit, value);
          var party =
              effectiveReceiptParty(
                  schoolId, "CAMPUS".equals(unit.kind()) ? unit.id() : null, template);
          var date = LocalDate.now();
          var fields =
              receiptFields(
                  schoolId,
                  unit.kind().equals("CAMPUS") ? unit.id() : null,
                  false,
                  "预览学员",
                  "123.45",
                  date,
                  "BANK",
                  "TUITION",
                  null,
                  template,
                  party);
          var pdf = printer.render("预览 · " + template.title(), "预览收据编号", fields, List.of(), null);
          documents.audit(
              verified.tenantId(),
              schoolId,
              verified.accountId(),
              unitId,
              "RECEIPT_TEMPLATE_PREVIEWED",
              "unit=" + unit.kind());
          return new ReceiptOriginal("收据预览.pdf", pdf);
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
          var school = row.get("school_id", UUID.class);
          requireSchool(actors.requireActionInTransaction(READ), school);
          requireAmountType(id, refund, school, READ, false);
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
          requireAmountType(id, false, school, REVIEW, true);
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
          requireAmountType(id, refund, school, action, true);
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
          var campusId = refund ? campusForRefund(row) : campusForReceipt(row);
          var number =
              businessNumbering.next(docId, refund ? "REFUND" : "RECEIPT", school, campusId, date);
          var template = refund ? null : effectiveTemplate(school, campusId);
          var signingParty = refund ? null : effectiveReceiptParty(school, campusId, template);
          var fields =
              receiptFields(
                  school,
                  campusId,
                  refund,
                  students.require(row.get("student_id", UUID.class)).name(),
                  row.get("amount", BigDecimal.class).toPlainString(),
                  date,
                  refund ? row.get("reference", String.class) : methodLabel(row),
                  refund ? "" : purposeLabel(row),
                  existing.sourceNumber(),
                  template,
                  signingParty);
          var campusSnapshot = campusId == null ? null : campusName(campusId);
          var key =
              documents.storePdf(
                  verified.tenantId(),
                  refund ? "refunds" : "receipts",
                  printer.render(
                      refund ? "退款凭证" : template.title(), number, fields, List.of(), null));
          sql.execute(
              "insert into funds.formal_document"
                  + " (id,tenant_id,school_id,receipt_id,refund_id,number,template_unit_id,template_revision,"
                  + "campus_id,campus_name_snapshot,signing_party_snapshot,object_key,issued_by)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
              docId,
              verified.tenantId(),
              school,
              refund ? null : id,
              refund ? id : null,
              number,
              refund || template.revision() == 0 ? null : template.unitId(),
              refund || template.revision() == 0 ? null : template.revision(),
              campusId,
              campusSnapshot,
              signingParty,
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
          requireAmountType(id, refund, school, READ, false);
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

  private void requireAmountType(
      UUID id, boolean refund, UUID schoolId, String action, boolean maintenance) {
    var allowed = actors.requireAmountTypeScopeInTransaction(schoolId, action, maintenance);
    var purpose =
        refund
            ? sql.fetchOne(
                    "select purpose from funds.receipt where id=(select source_receipt_id "
                        + "from funds.cash_refund where id=?)",
                    id)
                .get("purpose", String.class)
            : sql.fetchOne("select purpose from funds.receipt where id=?", id)
                .get("purpose", String.class);
    if (!allowed.allows(purpose)) throw new AccessDeniedException("无该金额类型的收据权限");
  }

  private Record document(UUID id, boolean refund) {
    return sql.fetchOne(
        "select number,object_key from funds.formal_document where "
            + (refund ? "refund_id" : "receipt_id")
            + "=?",
        id);
  }

  private ReceiptTemplateScope latest(UUID school, UUID unitId) {
    var row =
        sql.fetchOne(
            "select t.revision,t.title,t.contact,t.footer,t.inherit_school_template,"
                + "t.inherit_contract_party,t.signing_party,u.name as unit_name,u.kind as unit_kind"
                + " from funds.receipt_template t join organization.unit u"
                + " on u.tenant_id=t.tenant_id and u.id=t.unit_id"
                + " where t.school_id=? and t.unit_id=? order by t.revision desc limit 1",
            school,
            unitId);
    if (row != null)
      return new ReceiptTemplateScope(
          unitId,
          row.get("unit_name", String.class),
          row.get("unit_kind", String.class),
          row.get("revision", Long.class),
          row.get("title", String.class),
          row.get("contact", String.class),
          row.get("footer", String.class),
          row.get("inherit_school_template", Boolean.class),
          row.get("inherit_contract_party", Boolean.class),
          row.get("signing_party", String.class));
    var unit = templateUnitForRead(school, unitId);
    return new ReceiptTemplateScope(
        unitId,
        unit.name(),
        unit.kind(),
        0,
        "收款收据",
        "",
        "",
        "CAMPUS".equals(unit.kind()),
        true,
        null);
  }

  private ReceiptTemplateScope effectiveTemplate(UUID school, UUID campusId) {
    if (campusId != null) {
      var campus = latest(school, campusId);
      if (campus.revision() > 0 && !campus.inheritSchoolTemplate()) return campus;
    }
    return latest(school, school);
  }

  private ReceiptTemplateScope previewScope(ReceiptUnit unit, TemplateValues values) {
    return new ReceiptTemplateScope(
        unit.id(),
        unit.name(),
        unit.kind(),
        0,
        values.title(),
        values.contact(),
        values.footer(),
        values.inheritSchoolTemplate(),
        values.inheritContractParty(),
        values.signingParty());
  }

  private TemplateValues validateTemplate(PublishReceiptTemplateVersion input) {
    if (input == null) throw new IllegalArgumentException("需要收据模板内容");
    if (input.expectedRevision() == null) throw new IllegalArgumentException("需要收据模板版本");
    return validateTemplate(
        input.expectedRevision(),
        input.title(),
        input.contact(),
        input.footer(),
        input.inheritSchoolTemplate(),
        input.inheritContractParty(),
        input.signingParty());
  }

  private TemplateValues validateTemplate(PreviewReceiptTemplate input) {
    if (input == null) throw new IllegalArgumentException("需要收据模板内容");
    return validateTemplate(
        null,
        input.title(),
        input.contact(),
        input.footer(),
        input.inheritSchoolTemplate(),
        input.inheritContractParty(),
        input.signingParty());
  }

  private TemplateValues validateTemplate(
      Long expectedRevision,
      String title,
      String contact,
      String footer,
      boolean inheritSchoolTemplate,
      boolean inheritContractParty,
      String signingParty) {
    if (expectedRevision != null && expectedRevision < 0)
      throw new IllegalArgumentException("收据模板版本无效");
    var normalizedTitle = title == null ? "" : title.strip();
    var normalizedContact = contact == null ? "" : contact.strip();
    var normalizedFooter = footer == null ? "" : footer.strip();
    var normalizedParty = signingParty == null ? "" : signingParty.strip();
    if (normalizedTitle.isEmpty()
        || normalizedTitle.length() > 120
        || normalizedContact.length() > 300
        || normalizedFooter.length() > 500
        || !inheritContractParty && (normalizedParty.isEmpty() || normalizedParty.length() > 160)
        || inheritSchoolTemplate && !inheritContractParty)
      throw new IllegalArgumentException("收据标题、联系方式、主体或说明无效");
    return new TemplateValues(
        normalizedTitle,
        normalizedContact,
        normalizedFooter,
        inheritSchoolTemplate,
        inheritContractParty,
        inheritContractParty ? null : normalizedParty);
  }

  private ReceiptUnit requireTemplateUnit(UUID school, UUID unitId) {
    var row =
        sql.fetchOne(
            "select id,name,kind from organization.unit where id=? and school_id=?"
                + " and (id=? or (kind='CAMPUS' and active))",
            unitId,
            school,
            school);
    if (row == null) throw new IllegalArgumentException("收据范围必须是本校或启用校区");
    return new ReceiptUnit(
        row.get("id", UUID.class), row.get("name", String.class), row.get("kind", String.class));
  }

  private ReceiptUnit templateUnitForRead(UUID school, UUID unitId) {
    var row =
        sql.fetchOne(
            "select id,name,kind from organization.unit where id=? and school_id=?"
                + " and (id=? or kind='CAMPUS')",
            unitId,
            school,
            school);
    if (row == null) throw new IllegalArgumentException("收据范围必须是本校或本校区");
    return new ReceiptUnit(
        row.get("id", UUID.class), row.get("name", String.class), row.get("kind", String.class));
  }

  private UUID campusForReceipt(Record receipt) {
    var school = receipt.get("school_id", UUID.class);
    var student = receipt.get("student_id", UUID.class);
    var intended = receipt.get("intended_enrollment_id", UUID.class);
    if (intended != null) {
      var enrollment =
          sql.fetchOne(
              "select campus_id from enrollment.enrollment"
                  + " where id=? and school_id=? and student_id=?",
              intended,
              school,
              student);
      if (enrollment == null) throw new FundsConflict("RECEIPT_ENROLLMENT_MISMATCH");
      return enrollment.get("campus_id", UUID.class);
    }
    var campuses =
        sql.fetch(
                "select distinct e.campus_id from funds.allocation a"
                    + " join enrollment.enrollment e"
                    + " on e.tenant_id=a.tenant_id and e.id=a.enrollment_id"
                    + " where a.receipt_id=? and a.status='ACTIVE' and e.school_id=?"
                    + " and e.student_id=? order by e.campus_id",
                receipt.get("id", UUID.class),
                school,
                student)
            .getValues("campus_id", UUID.class);
    return campuses.size() == 1 ? campuses.getFirst() : null;
  }

  private UUID campusForRefund(Record refund) {
    var row =
        sql.fetchOne(
            "select e.campus_id from funds.cash_refund r"
                + " join enrollment.enrollment e"
                + " on e.tenant_id=r.tenant_id and e.id=r.enrollment_id"
                + " where r.id=? and r.school_id=e.school_id and r.student_id=e.student_id",
            refund.get("id", UUID.class));
    if (row == null) throw new FundsConflict("REFUND_ENROLLMENT_MISMATCH");
    return row.get("campus_id", UUID.class);
  }

  private String effectiveReceiptParty(UUID school, UUID campusId, ReceiptTemplateScope template) {
    return template.inheritContractParty()
        ? contracts.effectiveSigningPartyForReceipt(school, campusId)
        : template.signingParty();
  }

  private String campusName(UUID campusId) {
    if (campusId == null) return null;
    var row =
        sql.fetchOne("select name from organization.unit where id=? and kind='CAMPUS'", campusId);
    return row == null ? null : row.get("name", String.class);
  }

  private List<List<String>> receiptFields(
      UUID school,
      UUID campusId,
      boolean refund,
      String studentName,
      String amount,
      LocalDate date,
      String paymentMethod,
      String receiptPurpose,
      String sourceNumber,
      ReceiptTemplateScope template,
      String signingParty) {
    var fields = new ArrayList<List<String>>();
    fields.add(List.of("学校", schools.require(school).name()));
    if (campusId != null) fields.add(List.of("校区", campusName(campusId)));
    if (!refund) fields.add(List.of("收款主体", signingParty));
    if (!refund && template != null && !template.contact().isBlank())
      fields.add(List.of("联系方式", template.contact()));
    fields.add(List.of("学员", studentName));
    fields.add(List.of(refund ? "已付退款（元）" : "实收金额（元）", amount));
    fields.add(List.of(refund ? "退款日期" : "到账日期", date.toString()));
    fields.add(List.of(refund ? "付款凭据" : "收款方式", paymentMethod));
    if (refund) fields.add(List.of("关联原收据", sourceNumber));
    if (!refund) fields.add(List.of("收款用途", receiptPurpose));
    if (!refund && template != null && !template.footer().isBlank())
      fields.add(List.of("说明", template.footer()));
    return fields;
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

  private static String purposeLabel(Record receipt) {
    var snapshot = receipt.get("purpose_label_snapshot", String.class);
    if (snapshot != null) return snapshot;
    return switch (receipt.get("purpose", String.class)) {
      case "DEPOSIT" -> "定金";
      case "TUITION" -> "学费";
      default -> "预收或历史收款";
    };
  }

  private static String methodLabel(Record receipt) {
    var snapshot = receipt.get("method_label_snapshot", String.class);
    return snapshot == null ? method(receipt.get("method", String.class)) : snapshot;
  }

  private static String method(String value) {
    return switch (value) {
      case "CASH" -> "现金";
      case "BANK" -> "银行转账";
      default -> "其他";
    };
  }

  private record ReceiptUnit(UUID id, String name, String kind) {}

  private record TemplateValues(
      String title,
      String contact,
      String footer,
      boolean inheritSchoolTemplate,
      boolean inheritContractParty,
      String signingParty) {}
}
