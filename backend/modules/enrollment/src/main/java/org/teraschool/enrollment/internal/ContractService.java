package org.teraschool.enrollment.internal;

import static org.teraschool.enrollment.internal.SchoolAdmissionRules.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.EnrollmentContracts;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessDocumentFiles;
import org.teraschool.platform.api.BusinessPdf;
import org.teraschool.platform.api.TenantTransactions;

@Service
class ContractService implements EnrollmentContracts {
  private static final String READ = "ENROLLMENT_READ";
  private static final String MAINTAIN = "ENROLLMENT_MAINTAIN";
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final EnrollmentAccess enrollments;
  private final StudentAccess students;
  private final BusinessDocumentFiles documents;
  private final BusinessPdf printer;

  ContractService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      EnrollmentAccess enrollments,
      StudentAccess students,
      BusinessDocumentFiles documents,
      BusinessPdf printer) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.enrollments = enrollments;
    this.students = students;
    this.documents = documents;
    this.printer = printer;
  }

  @Override
  public ContractTemplate template(UUID schoolId) {
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          requireScope(actors.requireActionInTransaction(MANAGE), schoolId);
          return currentTemplate(schoolId);
        });
  }

  @Override
  public ContractTemplate publish(UUID schoolId, PublishContractTemplate input) {
    if (input == null || input.expectedRevision() == null)
      throw new IllegalArgumentException("需要模板版本");
    var title = text(input.title(), 120);
    var terms = text(input.terms(), 16000);
    var actor = actors.requireAction(MANAGE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lockAndAuthorize(actor, MANAGE, schoolId);
          var current = currentTemplate(schoolId);
          if (current.revision() != input.expectedRevision())
            throw new EnrollmentConflict("VERSION_CONFLICT");
          var next = current.revision() + 1;
          sql.execute(
              "insert into enrollment.contract_template(tenant_id,school_id,revision,title,terms,created_by)"
                  + " values (?,?,?,?,?,?)",
              verified.tenantId(),
              schoolId,
              next,
              title,
              terms,
              verified.accountId());
          audit(verified, schoolId, schoolId, "CONTRACT_TEMPLATE_PUBLISHED", "revision=" + next);
          return new ContractTemplate(next, title, terms);
        });
  }

  @Override
  public ContractContext context(UUID enrollmentId) {
    var actor = actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          var school = enrollment.schoolId();
          requireScope(actors.requireActionInTransaction(READ), school);
          var canWrite = canMaintain(school);
          var options =
              sql.fetch(
                      "select id from enrollment.enrollment"
                          + " where school_id=? and student_id=? order by created_at desc,id limit 200",
                      school,
                      enrollment.studentId())
                  .map(row -> option(row.get("id", UUID.class)));
          var result =
              sql.fetch(
                      "select c.* from enrollment.contract c join enrollment.contract_item i"
                          + " on i.tenant_id=c.tenant_id and i.contract_id=c.id"
                          + " where i.enrollment_id=? order by c.created_at desc,c.id",
                      enrollmentId)
                  .map(this::view);
          return new ContractContext(canWrite, currentTemplate(school).revision(), options, result);
        });
  }

  @Override
  public ContractSummary generate(UUID enrollmentId, CreateContract input) {
    if (input == null || input.templateRevision() == null || input.templateRevision() <= 0)
      throw new IllegalArgumentException("需要已发布的合同模板");
    return create(
        enrollmentId,
        input.requestId(),
        input.enrollmentIds(),
        input.templateRevision(),
        null,
        null,
        null);
  }

  @Override
  public ContractSummary importSigned(
      UUID enrollmentId,
      UUID requestId,
      List<UUID> enrollmentIds,
      String signedOn,
      String externalNumber,
      byte[] pdf) {
    return create(
        enrollmentId,
        requestId,
        enrollmentIds,
        null,
        signedDate(signedOn),
        text(externalNumber, 120),
        pdf);
  }

  private ContractSummary create(
      UUID enrollmentId,
      UUID requestId,
      List<UUID> selected,
      Long revision,
      LocalDate signedOn,
      String externalNumber,
      byte[] signedPdf) {
    if (requestId == null
        || selected == null
        || selected.isEmpty()
        || selected.size() > 30
        || selected.stream().anyMatch(java.util.Objects::isNull)
        || !selected.contains(enrollmentId)) throw new IllegalArgumentException("需要本条报名及合同覆盖的报名");
    var ids = selected.stream().distinct().sorted().toList();
    var actor = actors.requireAction(MAINTAIN);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          var school = enrollment.schoolId();
          var verified = lockAndAuthorize(actor, MAINTAIN, school);
          var signatureHash = signedPdf == null ? null : hash(signedPdf);
          var requestHash =
              hash(
                  (ids
                          + "|"
                          + revision
                          + "|"
                          + signedOn
                          + "|"
                          + externalNumber
                          + "|"
                          + signatureHash)
                      .getBytes(StandardCharsets.UTF_8));
          var previous =
              sql.fetchOne("select * from enrollment.contract where request_id=?", requestId);
          if (previous != null) {
            requireScope(verified, previous.get("school_id", UUID.class));
            if (!requestHash.equals(previous.get("request_hash", String.class)))
              throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
            return view(previous);
          }
          var covered = new ArrayList<ContractEnrollmentOption>();
          for (var id : ids) {
            var row = enrollments.require(id);
            if (!row.schoolId().equals(school) || !row.studentId().equals(enrollment.studentId()))
              throw new AccessDeniedException("合同覆盖的报名须属于同校同一学员");
            covered.add(option(id));
          }
          var number = documents.number(verified.tenantId(), "HT", LocalDate.now());
          String generatedKey = null;
          String signedKey = null;
          if (revision != null) {
            var template = currentTemplate(school);
            if (template.revision() != revision) throw new EnrollmentConflict("VERSION_CONFLICT");
            var fields =
                List.of(
                    List.of("培训机构", schools.require(school).name()),
                    List.of("学员", students.require(enrollment.studentId()).name()),
                    List.of("生成日期", LocalDate.now().toString()));
            var rows = new ArrayList<List<String>>();
            rows.add(List.of("报名项目", "报名日期", "合同应收（元）"));
            for (var item : covered)
              rows.add(List.of(item.productName(), item.enrollmentDate(), item.amount()));
            generatedKey =
                documents.storePdf(
                    verified.tenantId(),
                    "contracts",
                    printer.render(template.title(), number, fields, rows, template.terms()));
          } else {
            signedKey = documents.storePdf(verified.tenantId(), "signed-contracts", signedPdf);
          }
          var id = UUID.randomUUID();
          sql.execute(
              "insert into enrollment.contract"
                  + " (id,tenant_id,school_id,student_id,number,template_revision,generated_key,signed_key,signed_hash,"
                  + " signed_on,external_number,request_id,request_hash,created_by,signed_by)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              verified.tenantId(),
              school,
              enrollment.studentId(),
              number,
              revision,
              generatedKey,
              signedKey,
              signatureHash,
              signedOn,
              externalNumber,
              requestId,
              requestHash,
              verified.accountId(),
              signedOn == null ? null : verified.accountId());
          for (var item : covered) {
            sql.execute(
                "insert into enrollment.contract_item"
                    + " (tenant_id,contract_id,enrollment_id,product_label,amount) values (?,?,?,?,?)",
                verified.tenantId(),
                id,
                item.id(),
                item.productName(),
                new BigDecimal(item.amount()));
          }
          audit(
              verified,
              school,
              id,
              signedOn == null ? "CONTRACT_GENERATED" : "SIGNED_CONTRACT_IMPORTED",
              number);
          return view(requireContract(id));
        });
  }

  @Override
  public ContractSummary recordSignature(UUID contractId, String signedOn, byte[] pdf) {
    var signedDate = signedDate(signedOn);
    if (pdf == null) throw new IllegalArgumentException("需要签署后的合同 PDF");
    var digest = hash(pdf);
    var actor = actors.requireAction(MAINTAIN);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var first = requireContract(contractId);
          var school = first.get("school_id", UUID.class);
          var verified = lockAndAuthorize(actor, MAINTAIN, school);
          var row = requireContract(contractId);
          var existing = row.get("signed_on", LocalDate.class);
          if (existing != null) {
            if (existing.equals(signedDate) && digest.equals(row.get("signed_hash", String.class)))
              return view(row);
            throw new EnrollmentConflict("CONTRACT_ALREADY_SIGNED");
          }
          var key = documents.storePdf(verified.tenantId(), "signed-contracts", pdf);
          sql.execute(
              "update enrollment.contract set signed_key=?,signed_hash=?,signed_on=?,signed_by=?"
                  + " where id=? and signed_on is null",
              key,
              digest,
              signedDate,
              verified.accountId(),
              contractId);
          audit(verified, school, contractId, "CONTRACT_SIGNED", signedDate.toString());
          return view(requireContract(contractId));
        });
  }

  @Override
  public ContractOriginal download(UUID contractId, boolean signed) {
    var actor = actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var row = requireContract(contractId);
          var school = row.get("school_id", UUID.class);
          var verified = actors.requireActionInTransaction(READ);
          requireScope(verified, school);
          var key = row.get(signed ? "signed_key" : "generated_key", String.class);
          if (key == null) throw new EnrollmentConflict("CONTRACT_ORIGINAL_UNAVAILABLE");
          var number = row.get("number", String.class);
          var bytes = documents.readPdf(key);
          audit(
              verified,
              school,
              contractId,
              "CONTRACT_ORIGINAL_READ",
              signed ? "SIGNED" : "GENERATED");
          return new ContractOriginal(number + (signed ? "-signed.pdf" : ".pdf"), bytes);
        });
  }

  private Actor lockAndAuthorize(Actor actor, String action, UUID school) {
    schools.lockTenant(actor.tenantId());
    var verified = actors.requireActionInTransaction(action);
    requireScope(verified, school);
    if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
    return verified;
  }

  private boolean canMaintain(UUID school) {
    try {
      return actors.requireActionInTransaction(MAINTAIN).schools().contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private Record requireContract(UUID id) {
    var row = sql.fetchOne("select * from enrollment.contract where id=?", id);
    if (row == null) throw new AccessDeniedException("合同不存在或不可访问");
    return row;
  }

  private ContractTemplate currentTemplate(UUID school) {
    var row =
        sql.fetchOne(
            "select revision,title,terms from enrollment.contract_template"
                + " where school_id=? order by revision desc limit 1",
            school);
    return row == null
        ? new ContractTemplate(0, "", "")
        : new ContractTemplate(
            row.get("revision", Long.class),
            row.get("title", String.class),
            row.get("terms", String.class));
  }

  private ContractEnrollmentOption option(UUID id) {
    var row =
        sql.fetchOne(
            "select product_name,created_at::date as enrolled_date from enrollment.enrollment where id=?",
            id);
    return new ContractEnrollmentOption(
        id,
        row.get("product_name", String.class),
        row.get("enrolled_date", LocalDate.class).toString(),
        enrollments.require(id).netAmount().toPlainString());
  }

  private ContractSummary view(Record row) {
    var id = row.get("id", UUID.class);
    var signedOn = row.get("signed_on", LocalDate.class);
    var covered =
        sql.fetch(
                "select i.enrollment_id,i.product_label,i.amount,e.created_at::date as enrolled_date"
                    + " from enrollment.contract_item i join enrollment.enrollment e"
                    + " on e.tenant_id=i.tenant_id and e.id=i.enrollment_id where i.contract_id=?"
                    + " order by e.created_at,i.enrollment_id",
                id)
            .map(
                item ->
                    new ContractEnrollmentOption(
                        item.get("enrollment_id", UUID.class),
                        item.get("product_label", String.class),
                        item.get("enrolled_date", LocalDate.class).toString(),
                        item.get("amount", BigDecimal.class).toPlainString()));
    return new ContractSummary(
        id,
        row.get("number", String.class),
        signedOn == null ? "DRAFT" : "SIGNED",
        row.get("template_revision", Long.class),
        signedOn == null ? null : signedOn.toString(),
        row.get("external_number", String.class),
        row.get("generated_key") != null,
        covered);
  }

  private void audit(Actor actor, UUID school, UUID id, String action, String detail) {
    documents.audit(actor.tenantId(), school, actor.accountId(), id, action, detail);
  }

  private static LocalDate signedDate(String value) {
    var on = date(value);
    if (on.isAfter(LocalDate.now())) throw new IllegalArgumentException("签署日期不能晚于今天");
    return on;
  }

  private static String hash(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }
}
