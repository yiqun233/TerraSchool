package org.teraschool.enrollment.internal;

import static org.teraschool.enrollment.internal.SchoolAdmissionRules.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
import org.teraschool.organization.api.BusinessNumbering;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessDocumentFiles;
import org.teraschool.platform.api.BusinessPdf;
import org.teraschool.platform.api.TenantTransactions;

@Service
class ContractService implements EnrollmentContracts {
  private static final String READ = "ENROLLMENT_READ";
  private static final String TEMPLATE_EDIT = "CONTRACT_TEMPLATE_EDIT";
  private static final String TEMPLATE_PREVIEW = "CONTRACT_TEMPLATE_PREVIEW";
  private static final String TEMPLATE_PUBLISH = "CONTRACT_TEMPLATE_PUBLISH";
  private static final String CONTRACT_USE = "CONTRACT_USE";
  private static final String PRECONTRACT_USE = "CONTRACT_PRECONTRACT_USE";
  private static final String ARCHIVE_READ = "CONTRACT_ARCHIVE_READ";
  private static final Set<String> CONTRACT_KINDS = Set.of("PRE", "FORMAL");
  private static final Set<String> ARCHIVE_STATUS = Set.of("DRAFT", "SIGNED", "CONVERTED");
  private static final Pattern TEMPLATE_VARIABLE = Pattern.compile("\\{\\{([^{}]+)}}");
  private static final Set<String> LAYOUTS = Set.of("STANDARD", "FORMAL", "OVERLAY");
  private static final Set<String> TEMPLATE_VARIABLES =
      Set.of(
          "contract.number",
          "contract.date",
          "contract.hours",
          "contract.price",
          "contract.serviceFee",
          "contract.discount",
          "contract.totalAmount",
          "contract.validUntil",
          "contract.enrolledOn",
          "contract.consultant",
          "school.name",
          "school.fullName",
          "school.city",
          "school.phone",
          "campus.name",
          "campus.address",
          "campus.phone",
          "campus.contactPhone",
          "signingParty",
          "student.name",
          "student.no",
          "student.number",
          "enrollment.items",
          "enrollment.itemTable",
          "contract.totalAmountUpper");
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final EnrollmentAccess enrollments;
  private final StudentAccess students;
  private final BusinessDocumentFiles documents;
  private final BusinessNumbering businessNumbering;
  private final BusinessPdf printer;

  ContractService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      EnrollmentAccess enrollments,
      StudentAccess students,
      BusinessDocumentFiles documents,
      BusinessNumbering businessNumbering,
      BusinessPdf printer) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.enrollments = enrollments;
    this.students = students;
    this.documents = documents;
    this.businessNumbering = businessNumbering;
    this.printer = printer;
  }

  @Override
  public ContractTemplateCatalog templateCatalog(UUID schoolId) {
    var actor = requireTemplateCatalogActor(schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var canEdit = hasActionInTransaction(TEMPLATE_EDIT, schoolId);
          var canPreview = hasActionInTransaction(TEMPLATE_PREVIEW, schoolId);
          var canPublish = hasActionInTransaction(TEMPLATE_PUBLISH, schoolId);
          var templates =
              sql.fetch(
                      "select c.id,c.tenant_id,c.school_id,c.name,c.active,v.revision,v.title,v.terms,v.all_campuses,v.all_products,v.status,v.layout"
                          + " from enrollment.contract_template_catalog c"
                          + " join lateral (select * from enrollment.contract_template_version v"
                          + " where v.tenant_id=c.tenant_id and v.template_id=c.id"
                          + " order by (v.status='DRAFT') desc,v.revision desc limit 1) v on true"
                          + " where c.school_id=? order by c.name,c.id limit 100",
                      schoolId)
                  .map(this::templateVersionView);
          var campuses =
              sql.fetch(
                      "select id,name from organization.unit"
                          + " where school_id=? and kind='CAMPUS' and active order by name,id limit 500",
                      schoolId)
                  .map(
                      row ->
                          new ContractCampusOption(
                              row.get("id", UUID.class), row.get("name", String.class)));
          var products =
              sql.fetch(
                      "select id,name from product.product"
                          + " where school_id=? and active order by name,id limit 500",
                      schoolId)
                  .map(
                      row ->
                          new ContractProductOption(
                              row.get("id", UUID.class), row.get("name", String.class)));
          return new ContractTemplateCatalog(
              templates,
              campuses,
              products,
              signingPartyOptions(schoolId),
              canEdit,
              canPreview,
              canPublish);
        });
  }

  @Override
  public ContractTemplateVersion saveTemplateDraft(UUID schoolId, SaveContractTemplateDraft input) {
    if (input == null || input.templateId() == null || input.expectedRevision() == null)
      throw new IllegalArgumentException("需要模板身份和版本");
    var name = text(input.name(), 100);
    var title = text(input.title(), 120);
    var terms = text(input.terms(), 16000);
    var layout = layout(input.layout());
    validateTemplateScope(
        input.allCampuses(), input.campusIds(), input.allProducts(), input.productIds());
    validateTemplateVariables(terms);
    var campuses = distinctIds(input.campusIds(), "适用校区");
    var products = distinctIds(input.productIds(), "适用产品");
    var actor = actors.requireAction(TEMPLATE_EDIT);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lockAndAuthorize(actor, TEMPLATE_EDIT, schoolId);
          validateScopeIds(schoolId, campuses, products);
          var catalog =
              sql.fetchOne(
                  "select id,name from enrollment.contract_template_catalog"
                      + " where id=? and school_id=? for update",
                  input.templateId(),
                  schoolId);
          long currentRevision;
          Record draft = null;
          if (catalog == null) {
            if (input.expectedRevision() != 0) throw new EnrollmentConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into enrollment.contract_template_catalog(id,tenant_id,school_id,name,created_by)"
                    + " values (?,?,?,?,?)",
                input.templateId(),
                verified.tenantId(),
                schoolId,
                name,
                verified.accountId());
            currentRevision = 0;
          } else {
            draft =
                sql.fetchOne(
                    "select revision,title,terms,all_campuses,all_products,layout from enrollment.contract_template_version"
                        + " where template_id=? and status='DRAFT' for update",
                    input.templateId());
            var latest =
                sql.fetchOne(
                    "select coalesce(max(revision),0) as revision from enrollment.contract_template_version"
                        + " where template_id=?",
                    input.templateId());
            currentRevision =
                draft == null
                    ? latest.get("revision", Long.class)
                    : draft.get("revision", Long.class);
            if (!input.expectedRevision().equals(currentRevision)) {
              if (input.expectedRevision() == 0
                  && currentRevision == 1
                  && draft != null
                  && name.equals(catalog.get("name", String.class))
                  && title.equals(draft.get("title", String.class))
                  && terms.equals(draft.get("terms", String.class))
                  && layout.equals(draft.get("layout", String.class))
                  && input.allCampuses() == draft.get("all_campuses", Boolean.class)
                  && input.allProducts() == draft.get("all_products", Boolean.class)
                  && sameScopeIds(input.templateId(), currentRevision, campuses, products))
                return templateVersion(input.templateId(), currentRevision);
              throw new EnrollmentConflict("VERSION_CONFLICT");
            }
            sql.execute(
                "update enrollment.contract_template_catalog set name=?,version=version+1 where id=?",
                name,
                input.templateId());
          }

          long revision;
          if (draft == null) {
            revision = currentRevision + 1;
            sql.execute(
                "insert into enrollment.contract_template_version"
                    + " (tenant_id,school_id,template_id,revision,title,terms,all_campuses,all_products,"
                    + "status,created_by,layout) values (?,?,?,?,?,?,?,?,'DRAFT',?,?)",
                verified.tenantId(),
                schoolId,
                input.templateId(),
                revision,
                title,
                terms,
                input.allCampuses(),
                input.allProducts(),
                verified.accountId(),
                layout);
          } else {
            revision = currentRevision + 1;
            sql.execute(
                "delete from enrollment.contract_template_campus_scope where template_id=? and revision=?",
                input.templateId(),
                currentRevision);
            sql.execute(
                "delete from enrollment.contract_template_product_scope where template_id=? and revision=?",
                input.templateId(),
                currentRevision);
            sql.execute(
                "update enrollment.contract_template_version set revision=?,title=?,terms=?,all_campuses=?,"
                    + "all_products=?,layout=? where template_id=? and revision=? and status='DRAFT'",
                revision,
                title,
                terms,
                input.allCampuses(),
                input.allProducts(),
                layout,
                input.templateId(),
                currentRevision);
          }
          insertTemplateScopes(
              verified.tenantId(), schoolId, input.templateId(), revision, campuses, products);
          audit(
              verified,
              schoolId,
              input.templateId(),
              "CONTRACT_TEMPLATE_DRAFT_SAVED",
              "revision=" + revision);
          return templateVersion(input.templateId(), revision);
        });
  }

  @Override
  public ContractTemplateVersion publishTemplate(
      UUID schoolId, UUID templateId, PublishContractTemplateVersion input) {
    if (templateId == null || input == null || input.expectedRevision() == null)
      throw new IllegalArgumentException("需要待发布模板版本");
    var actor = actors.requireAction(TEMPLATE_PUBLISH);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lockAndAuthorize(actor, TEMPLATE_PUBLISH, schoolId);
          var draft =
              sql.fetchOne(
                  "select c.id,c.tenant_id,c.school_id,c.name,c.active,v.revision,v.title,v.terms,"
                      + " v.all_campuses,v.all_products,v.status,v.layout"
                      + " from enrollment.contract_template_version v"
                      + " join enrollment.contract_template_catalog c"
                      + " on c.tenant_id=v.tenant_id and c.id=v.template_id"
                      + " where c.school_id=? and c.id=? and v.status='DRAFT' for update of v",
                  schoolId,
                  templateId);
          if (draft == null) {
            var published =
                sql.fetchOne(
                    "select revision from enrollment.contract_template_version"
                        + " where template_id=? and revision=? and status='PUBLISHED'",
                    templateId,
                    input.expectedRevision());
            if (published != null) return templateVersion(templateId, input.expectedRevision());
            throw new EnrollmentConflict("VERSION_CONFLICT");
          }
          if (!input.expectedRevision().equals(draft.get("revision", Long.class)))
            throw new EnrollmentConflict("VERSION_CONFLICT");
          var scopes = templateVersionView(draft);
          validateScopeIds(schoolId, scopes.campusIds(), scopes.productIds());
          validateTemplateScope(
              scopes.allCampuses(), scopes.campusIds(), scopes.allProducts(), scopes.productIds());
          validateTemplateVariables(scopes.terms());
          sql.execute(
              "update enrollment.contract_template_version"
                  + " set status='PUBLISHED',published_by=?,published_at=CURRENT_TIMESTAMP"
                  + " where template_id=? and revision=? and status='DRAFT'",
              verified.accountId(),
              templateId,
              scopes.revision());
          sql.execute(
              "update enrollment.contract_template_catalog set version=version+1"
                  + " where id=? and school_id=?",
              templateId,
              schoolId);
          audit(
              verified,
              schoolId,
              templateId,
              "CONTRACT_TEMPLATE_PUBLISHED",
              "revision=" + scopes.revision());
          return templateVersion(templateId, scopes.revision());
        });
  }

  @Override
  public ContractSigningParty updateSigningParty(
      UUID schoolId, UUID unitId, SaveContractSigningParty input) {
    if (unitId == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0) throw new IllegalArgumentException("需要签约主体和版本");
    var actor = actors.requireAction(TEMPLATE_EDIT);
    var displayName = input.inheritSchool() ? null : text(input.displayName(), 160);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lockAndAuthorize(actor, TEMPLATE_EDIT, schoolId);
          var unit =
              sql.fetchOne(
                  "select id,kind,name from organization.unit where id=? and school_id=? and active",
                  unitId,
                  schoolId);
          if (unit == null) throw new AccessDeniedException("学校或校区不存在、已停用或不可访问");
          boolean isSchool = "SCHOOL".equals(unit.get("kind", String.class));
          if (!isSchool && !"CAMPUS".equals(unit.get("kind", String.class)))
            throw new IllegalArgumentException("签约主体只能设置在学校或校区");
          if (isSchool != unitId.equals(schoolId))
            throw new IllegalArgumentException("签约主体层级与目标不匹配");
          if (isSchool && input.inheritSchool()) throw new IllegalArgumentException("学校默认签约主体不能为空");
          var current =
              sql.fetchOne(
                  "select display_name,version from enrollment.contract_signing_party"
                      + " where unit_id=? for update",
                  unitId);
          var version = current == null ? 0L : current.get("version", Long.class);
          if (!input.expectedVersion().equals(version))
            throw new EnrollmentConflict("VERSION_CONFLICT");
          if (displayName == null) {
            if (current != null)
              sql.execute("delete from enrollment.contract_signing_party where unit_id=?", unitId);
          } else if (current == null) {
            sql.execute(
                "insert into enrollment.contract_signing_party"
                    + " (tenant_id,school_id,unit_id,unit_kind,display_name,updated_by)"
                    + " values (?,?,?,?,?,?)",
                verified.tenantId(),
                schoolId,
                unitId,
                unit.get("kind", String.class),
                displayName,
                verified.accountId());
          } else {
            sql.execute(
                "update enrollment.contract_signing_party set display_name=?,version=version+1,"
                    + "updated_by=?,updated_at=CURRENT_TIMESTAMP where unit_id=? and version=?",
                displayName,
                verified.accountId(),
                unitId,
                version);
          }
          audit(
              verified,
              schoolId,
              unitId,
              "CONTRACT_SIGNING_PARTY_UPDATED",
              isSchool
                  ? "school-default"
                  : displayName == null ? "inherit-school" : "campus-override");
          return signingPartyView(schoolId, unitId, unit.get("name", String.class));
        });
  }

  @Override
  public String effectiveSigningPartyForReceipt(UUID schoolId, UUID campusId) {
    Actor actor;
    try {
      actor = actors.requireAction("FUNDS_RECEIPT");
    } catch (AccessDeniedException denied) {
      actor = actors.requireAction("ADMISSION_POLICY_MANAGE");
    }
    requireScope(actor, schoolId);
    return signingParty(schoolId, campusId);
  }

  @Override
  public ContractOriginal previewTemplate(UUID schoolId, ContractTemplatePreviewRequest input) {
    if (input == null
        || input.templateId() == null
        || input.revision() <= 0
        || input.enrollmentId() == null
        || input.enrollmentIds().isEmpty()
        || input.enrollmentIds().size() > 30
        || !input.enrollmentIds().contains(input.enrollmentId()))
      throw new IllegalArgumentException("需要模板版本及同一学员的报名");
    var ids = distinctIds(input.enrollmentIds(), "合同报名");
    var actor = actors.requireAction(TEMPLATE_PREVIEW);
    actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(TEMPLATE_PREVIEW);
          requireScope(verified, schoolId);
          requireScope(actors.requireActionInTransaction(READ), schoolId);
          var template = templateVersion(input.templateId(), input.revision());
          var enrollment = enrollments.require(input.enrollmentId());
          if (!enrollment.schoolId().equals(schoolId)) throw new AccessDeniedException("报名不属于模板学校");
          var covered = new ArrayList<ContractEnrollmentOption>();
          for (var id : ids) {
            var item = enrollments.require(id);
            if (!item.schoolId().equals(schoolId)
                || !item.studentId().equals(enrollment.studentId()))
              throw new AccessDeniedException("预览报名须属于同校同一学员");
            covered.add(option(id));
          }
          requireTemplateApplies(template, covered);
          requireConsistentSigningParty(schoolId, enrollment.campusId(), covered);
          var previewValues = contractVariables(schoolId, enrollment, covered, "预览合同编号");
          var preview =
              printer.render(
                  template.title(),
                  "预览合同编号",
                  printFields(
                      contractFields(schoolId, enrollment, covered, "预览合同编号"),
                      template.layout(),
                      previewValues),
                  contractRows(covered),
                  printTerms(
                      renderTemplateVariables(
                          template.terms(), schoolId, enrollment, covered, "预览合同编号"),
                      template.layout(),
                      previewValues));
          documents.audit(
              verified.tenantId(),
              schoolId,
              verified.accountId(),
              input.templateId(),
              "CONTRACT_TEMPLATE_PREVIEWED",
              "revision=" + input.revision() + ",enrollments=" + ids.size());
          return new ContractOriginal("合同预览.pdf", preview);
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
          var canUse = canUseContracts(school);
          var canPrecontract = hasActionInTransaction(PRECONTRACT_USE, school);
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
          return new ContractContext(
              canUse,
              canPrecontract,
              options,
              result,
              canUse ? applicableTemplates(school, enrollmentId) : List.of(),
              school);
        });
  }

  @Override
  public ContractSummary generate(UUID enrollmentId, CreateContract input) {
    if (input == null
        || input.templateId() == null
        || input.templateRevision() == null
        || input.templateRevision() <= 0) throw new IllegalArgumentException("需要已发布的合同模板");
    return create(
        enrollmentId,
        input.requestId(),
        input.enrollmentIds(),
        input.templateId(),
        input.templateRevision(),
        null,
        null,
        null,
        "FORMAL",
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
        null,
        signedDate(signedOn),
        text(externalNumber, 120),
        pdf,
        "FORMAL",
        null);
  }

  private ContractSummary create(
      UUID enrollmentId,
      UUID requestId,
      List<UUID> selected,
      UUID templateId,
      Long revision,
      LocalDate signedOn,
      String externalNumber,
      byte[] signedPdf,
      String kind,
      UUID convertedFrom) {
    var normalizedKind = kind == null ? "FORMAL" : kind.strip().toUpperCase(Locale.ROOT);
    if (!CONTRACT_KINDS.contains(normalizedKind)) throw new IllegalArgumentException("合同类型无效");
    if ("PRE".equals(normalizedKind) && convertedFrom != null)
      throw new IllegalArgumentException("预合同不能由其他合同转换");
    if (convertedFrom != null && !"FORMAL".equals(normalizedKind))
      throw new IllegalArgumentException("只有正式合同可以标注来源预合同");
    if (requestId == null
        || selected == null
        || selected.isEmpty()
        || selected.size() > 30
        || selected.stream().anyMatch(java.util.Objects::isNull)
        || !selected.contains(enrollmentId)) throw new IllegalArgumentException("需要本条报名及合同覆盖的报名");
    var ids = selected.stream().distinct().sorted().toList();
    var actor = actors.requireAction(READ);
    actors.requireAction(CONTRACT_USE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          var school = enrollment.schoolId();
          var verified = lockAndAuthorize(actor, READ, school);
          requireScope(actors.requireActionInTransaction(CONTRACT_USE), school);
          var signatureHash = signedPdf == null ? null : hash(signedPdf);
          var requestHash =
              hash(
                  (ids
                          + "|"
                          + templateId
                          + "|"
                          + revision
                          + "|"
                          + signedOn
                          + "|"
                          + externalNumber
                          + "|"
                          + signatureHash
                          + "|"
                          + normalizedKind
                          + "|"
                          + convertedFrom)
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
          var id = UUID.randomUUID();
          var businessDate = signedOn == null ? LocalDate.now() : signedOn;
          // 预合同只用于占位与套打，不取正式合同号段；转正式时才由编号规则发正式号。
          var number =
              "PRE".equals(normalizedKind)
                  ? "PRE-"
                      + businessDate.toString().replace("-", "")
                      + "-"
                      + UUID.randomUUID()
                          .toString()
                          .replace("-", "")
                          .substring(0, 10)
                          .toUpperCase(Locale.ROOT)
                  : businessNumbering.next(
                      id, "CONTRACT", school, enrollment.campusId(), businessDate);
          String generatedKey = null;
          String signedKey = null;
          String layout = "STANDARD";
          ContractTemplateVersion selectedTemplate = null;
          if (revision != null) {
            selectedTemplate = templateVersion(templateId, revision);
            if (!"PUBLISHED".equals(selectedTemplate.status()))
              throw new EnrollmentConflict("TEMPLATE_NOT_PUBLISHED");
            requireTemplateApplies(selectedTemplate, covered);
            requireConsistentSigningParty(school, enrollment.campusId(), covered);
            layout = selectedTemplate.layout();
            var values = contractVariables(school, enrollment, covered, number);
            var fields =
                printFields(contractFields(school, enrollment, covered, number), layout, values);
            generatedKey =
                documents.storePdf(
                    verified.tenantId(),
                    "contracts",
                    printer.render(
                        selectedTemplate.title(),
                        number,
                        fields,
                        contractRows(covered),
                        printTerms(
                            renderTemplateVariables(
                                selectedTemplate.terms(), school, enrollment, covered, number),
                            layout,
                            values)));
          } else {
            signedKey = documents.storePdf(verified.tenantId(), "signed-contracts", signedPdf);
          }
          sql.execute(
              "insert into enrollment.contract"
                  + " (id,tenant_id,school_id,student_id,number,template_id,template_revision,campus_id,"
                  + " campus_name_snapshot,signing_party_snapshot,student_name_snapshot,generated_key,signed_key,signed_hash,"
                  + " signed_on,external_number,request_id,request_hash,created_by,signed_by,layout,kind,converted_from)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              verified.tenantId(),
              school,
              enrollment.studentId(),
              number,
              templateId,
              revision,
              enrollment.campusId(),
              campusName(enrollment.campusId()),
              signingParty(school, enrollment.campusId()),
              students.require(enrollment.studentId()).name(),
              generatedKey,
              signedKey,
              signatureHash,
              signedOn,
              externalNumber,
              requestId,
              requestHash,
              verified.accountId(),
              signedOn == null ? null : verified.accountId(),
              layout,
              normalizedKind,
              convertedFrom);
          for (var item : covered) {
            sql.execute(
                "insert into enrollment.contract_item"
                    + " (tenant_id,contract_id,enrollment_id,product_label,amount,enrollment_date,"
                    + " product_id,campus_id,campus_name_snapshot) values (?,?,?,?,?,?,?,?,?)",
                verified.tenantId(),
                id,
                item.id(),
                item.productName(),
                new BigDecimal(item.amount()),
                LocalDate.parse(item.enrollmentDate()),
                item.productId(),
                item.campusId(),
                item.campusName());
          }
          audit(
              verified,
              school,
              id,
              "PRE".equals(normalizedKind)
                  ? "CONTRACT_PRECONTRACT_CREATED"
                  : convertedFrom != null
                      ? "CONTRACT_CONVERTED"
                      : signedOn == null ? "CONTRACT_GENERATED" : "SIGNED_CONTRACT_IMPORTED",
              number);
          return view(requireContract(id));
        });
  }

  @Override
  public ContractSummary precontract(UUID enrollmentId, CreatePrecontract input) {
    if (input == null
        || input.templateId() == null
        || input.templateRevision() == null
        || input.templateRevision() <= 0) throw new IllegalArgumentException("预合同需要已发布的合同模板");
    actors.requireAction(PRECONTRACT_USE);
    return create(
        enrollmentId,
        input.requestId(),
        input.enrollmentIds(),
        input.templateId(),
        input.templateRevision(),
        null,
        null,
        null,
        "PRE",
        null);
  }

  @Override
  public ContractSummary convert(UUID contractId, ConvertPrecontract input) {
    if (contractId == null || input == null || input.requestId() == null)
      throw new IllegalArgumentException("转正式需要合同与请求编号");
    var actor = actors.requireAction(READ);
    actors.requireAction(PRECONTRACT_USE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var precontract = requireContract(contractId);
          if (!"PRE".equals(precontract.get("kind", String.class)))
            throw new EnrollmentConflict("NOT_PRECONTRACT");
          var school = precontract.get("school_id", UUID.class);
          var verified = lockAndAuthorize(actor, READ, school);
          requireScope(actors.requireActionInTransaction(PRECONTRACT_USE), school);
          var existing =
              sql.fetchOne(
                  "select * from enrollment.contract where request_id=?", input.requestId());
          if (existing != null) {
            requireScope(verified, existing.get("school_id", UUID.class));
            if (!contractId.equals(existing.get("converted_from", UUID.class)))
              throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
            return view(existing);
          }
          if (sql.fetchExists(
              sql.selectOne()
                  .from("enrollment.contract")
                  .where("tenant_id=?", verified.tenantId())
                  .and("converted_from=?", contractId)))
            throw new EnrollmentConflict("PRECONTRACT_ALREADY_CONVERTED");
          var enrollmentIds =
              sql.fetch(
                      "select enrollment_id from enrollment.contract_item where contract_id=?"
                          + " order by enrollment_id",
                      contractId)
                  .map(row -> row.get("enrollment_id", UUID.class));
          if (enrollmentIds.isEmpty()) throw new EnrollmentConflict("PRECONTRACT_EMPTY");
          var templateId = precontract.get("template_id", UUID.class);
          var revision = precontract.get("template_revision", Long.class);
          if (templateId == null || revision == null)
            throw new EnrollmentConflict("NOT_PRECONTRACT");
          // 正式合同在预合同同一事务内生成，保证转换关系与正式编号同时落库。
          return create(
              enrollmentIds.getFirst(),
              input.requestId(),
              enrollmentIds,
              templateId,
              revision,
              null,
              null,
              null,
              "FORMAL",
              contractId);
        });
  }

  @Override
  public ContractArchivePage archive(
      UUID schoolId, String kind, String status, String search, int page, int size) {
    if (page < 0 || page > 100000) throw new IllegalArgumentException("页码无效");
    if (size < 1 || size > 100) throw new IllegalArgumentException("分页大小须在 1 至 100 之间");
    var normalizedKind =
        kind == null || kind.isBlank() ? null : kind.strip().toUpperCase(Locale.ROOT);
    if (normalizedKind != null && !CONTRACT_KINDS.contains(normalizedKind))
      throw new IllegalArgumentException("合同类型无效");
    var normalizedStatus =
        status == null || status.isBlank() ? null : status.strip().toUpperCase(Locale.ROOT);
    if (normalizedStatus != null && !ARCHIVE_STATUS.contains(normalizedStatus))
      throw new IllegalArgumentException("合同状态无效");
    var keyword = search == null || search.isBlank() ? null : text(search, 50);
    var actor = actors.requireAction(ARCHIVE_READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(ARCHIVE_READ);
          var where = new StringBuilder(" where 1=1");
          var params = new ArrayList<Object>();
          if (schoolId != null) {
            requireScope(verified, schoolId);
            where.append(" and c.school_id=?");
            params.add(schoolId);
          } else if (verified.schools().isEmpty()) {
            throw new AccessDeniedException("无合同档案学校范围");
          } else {
            where
                .append(" and c.school_id in (")
                .append(
                    String.join(",", java.util.Collections.nCopies(verified.schools().size(), "?")))
                .append(")");
            params.addAll(verified.schools());
          }
          if (normalizedKind != null) {
            where.append(" and c.kind=?");
            params.add(normalizedKind);
          }
          if (normalizedStatus != null) {
            where.append(
                switch (normalizedStatus) {
                  case "CONVERTED" ->
                      " and c.kind='PRE' and exists (select 1 from enrollment.contract o"
                          + " where o.tenant_id=c.tenant_id and o.converted_from=c.id)";
                  case "SIGNED" -> " and c.signed_on is not null";
                  default ->
                      " and c.signed_on is null and not exists (select 1 from enrollment.contract o"
                          + " where o.tenant_id=c.tenant_id and o.converted_from=c.id)";
                });
          }
          if (keyword != null) {
            where.append(
                " and (c.number ilike ? or c.external_number ilike ? or c.student_name_snapshot ilike ?)");
            var like = "%" + keyword + "%";
            params.add(like);
            params.add(like);
            params.add(like);
          }
          var totalRow =
              sql.fetchOne(
                  "select count(*) as total from enrollment.contract c" + where, params.toArray());
          var total = totalRow == null ? 0L : totalRow.get("total", Long.class);
          var pageParams = new ArrayList<>(params);
          pageParams.add(size);
          pageParams.add((long) page * size);
          var items =
              sql.fetch(
                      "select c.id,c.number,c.kind,c.school_id,c.student_id,c.student_name_snapshot,"
                          + "c.signed_on,c.layout,c.print_count,c.last_printed_at,c.created_at,"
                          + "c.converted_from,c.template_revision,su.name as school_name,"
                          + "cu.name as campus_name,a.login as created_by,"
                          + "(select o.id from enrollment.contract o where o.tenant_id=c.tenant_id"
                          + " and o.converted_from=c.id) as converted_contract_id,"
                          + "coalesce((select sum(i.amount) from enrollment.contract_item i"
                          + " where i.contract_id=c.id),0) as total_amount"
                          + " from enrollment.contract c"
                          + " left join organization.unit su on su.tenant_id=c.tenant_id and su.id=c.school_id"
                          + " left join organization.unit cu on cu.tenant_id=c.tenant_id and cu.id=c.campus_id"
                          + " left join identity.account a on a.tenant_id=c.tenant_id and a.id=c.created_by"
                          + where
                          + " order by c.created_at desc,c.id limit ? offset ?",
                      pageParams.toArray())
                  .map(this::archiveItem);
          return new ContractArchivePage(items, page, size, total);
        });
  }

  private ContractArchiveItem archiveItem(Record row) {
    var signedOn = row.get("signed_on", LocalDate.class);
    var convertedContractId = row.get("converted_contract_id", UUID.class);
    var createdAt = row.get("created_at", java.time.OffsetDateTime.class);
    var lastPrintedAt = row.get("last_printed_at", java.time.OffsetDateTime.class);
    var printCount = row.get("print_count", Integer.class);
    var status =
        "PRE".equals(row.get("kind", String.class)) && convertedContractId != null
            ? "CONVERTED"
            : signedOn == null ? "DRAFT" : "SIGNED";
    return new ContractArchiveItem(
        row.get("id", UUID.class),
        row.get("number", String.class),
        row.get("kind", String.class),
        status,
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("student_id", UUID.class),
        row.get("student_name_snapshot", String.class),
        row.get("campus_name", String.class),
        plain(row.get("total_amount", BigDecimal.class)),
        signedOn == null ? null : signedOn.toString(),
        row.get("layout", String.class),
        printCount == null ? 0 : printCount,
        lastPrintedAt == null ? null : lastPrintedAt.toString(),
        row.get("converted_from", UUID.class),
        convertedContractId,
        createdAt == null ? null : createdAt.toString(),
        row.get("created_by", String.class),
        row.get("template_revision", Long.class));
  }

  @Override
  public ContractSummary recordSignature(UUID contractId, String signedOn, byte[] pdf) {
    var signedDate = signedDate(signedOn);
    if (pdf == null) throw new IllegalArgumentException("需要签署后的合同 PDF");
    var digest = hash(pdf);
    var actor = actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var first = requireContract(contractId);
          var school = first.get("school_id", UUID.class);
          var verified = lockAndAuthorize(actor, READ, school);
          requireScope(actors.requireActionInTransaction(CONTRACT_USE), school);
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
          requireScope(actors.requireActionInTransaction(CONTRACT_USE), school);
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

  private Actor requireTemplateCatalogActor(UUID school) {
    for (var action : List.of(TEMPLATE_EDIT, TEMPLATE_PREVIEW, TEMPLATE_PUBLISH)) {
      try {
        var actor = actors.requireAction(action);
        if (actor.schools().contains(school)) return actor;
      } catch (AccessDeniedException ignored) {
        // The catalog is read-only and may be opened with any one of its separately granted
        // actions.
      }
    }
    throw new AccessDeniedException("没有学校合同模板权限");
  }

  private boolean hasActionInTransaction(String action, UUID school) {
    try {
      return actors.requireActionInTransaction(action).schools().contains(school);
    } catch (AccessDeniedException ignored) {
      return false;
    }
  }

  private boolean canUseContracts(UUID school) {
    try {
      return actors.requireActionInTransaction(CONTRACT_USE).schools().contains(school);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private List<ContractTemplateOption> applicableTemplates(UUID school, UUID enrollmentId) {
    var enrollment = enrollments.require(enrollmentId);
    var productId =
        sql.fetchOne("select product_id from enrollment.enrollment where id=?", enrollmentId)
            .get("product_id", UUID.class);
    return sql
        .fetch(
            "select c.id,c.tenant_id,c.school_id,c.name,c.active,v.revision,v.title,v.terms,"
                + " v.all_campuses,v.all_products,v.status,v.layout"
                + " from enrollment.contract_template_catalog c"
                + " join lateral (select * from enrollment.contract_template_version v"
                + " where v.tenant_id=c.tenant_id and v.template_id=c.id and v.status='PUBLISHED'"
                + " order by v.revision desc limit 1) v on true"
                + " where c.school_id=? and c.active order by c.name,c.id limit 100",
            school)
        .map(this::templateVersionView)
        .stream()
        .filter(template -> templateApplies(template, enrollment.campusId(), productId))
        .map(
            template ->
                new ContractTemplateOption(
                    template.templateId(), template.name(), template.revision()))
        .toList();
  }

  private ContractTemplateVersion templateVersion(UUID templateId, long revision) {
    var row =
        sql.fetchOne(
            "select c.id,c.tenant_id,c.school_id,c.name,c.active,v.revision,v.title,v.terms,"
                + " v.all_campuses,v.all_products,v.status,v.layout"
                + " from enrollment.contract_template_catalog c"
                + " join enrollment.contract_template_version v"
                + " on v.tenant_id=c.tenant_id and v.template_id=c.id"
                + " where c.id=? and v.revision=?",
            templateId,
            revision);
    if (row == null) throw new AccessDeniedException("合同模板不存在或不可访问");
    return templateVersionView(row);
  }

  private ContractTemplateVersion templateVersionView(Record row) {
    var templateId = row.get("id", UUID.class);
    var revision = row.get("revision", Long.class);
    var campusIds =
        sql.fetch(
                "select campus_id from enrollment.contract_template_campus_scope"
                    + " where template_id=? and revision=? order by campus_id",
                templateId,
                revision)
            .getValues("campus_id", UUID.class);
    var productIds =
        sql.fetch(
                "select product_id from enrollment.contract_template_product_scope"
                    + " where template_id=? and revision=? order by product_id",
                templateId,
                revision)
            .getValues("product_id", UUID.class);
    return new ContractTemplateVersion(
        templateId,
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        revision,
        row.get("title", String.class),
        row.get("terms", String.class),
        row.get("all_campuses", Boolean.class),
        campusIds,
        row.get("all_products", Boolean.class),
        productIds,
        row.get("status", String.class),
        row.get("active", Boolean.class),
        row.get("layout", String.class));
  }

  private void insertTemplateScopes(
      UUID tenant,
      UUID school,
      UUID templateId,
      long revision,
      List<UUID> campusIds,
      List<UUID> productIds) {
    if (!campusIds.isEmpty()) {
      var batch =
          sql.batch(
              "insert into enrollment.contract_template_campus_scope"
                  + " (tenant_id,school_id,template_id,revision,campus_id) values (?,?,?,?,?)");
      campusIds.forEach(id -> batch.bind(tenant, school, templateId, revision, id));
      batch.execute();
    }
    if (!productIds.isEmpty()) {
      var batch =
          sql.batch(
              "insert into enrollment.contract_template_product_scope"
                  + " (tenant_id,template_id,revision,product_id) values (?,?,?,?)");
      productIds.forEach(id -> batch.bind(tenant, templateId, revision, id));
      batch.execute();
    }
  }

  private boolean sameScopeIds(
      UUID templateId, long revision, List<UUID> campusIds, List<UUID> productIds) {
    var existingCampuses =
        sql.fetch(
                "select campus_id from enrollment.contract_template_campus_scope"
                    + " where template_id=? and revision=? order by campus_id",
                templateId,
                revision)
            .getValues("campus_id", UUID.class);
    var existingProducts =
        sql.fetch(
                "select product_id from enrollment.contract_template_product_scope"
                    + " where template_id=? and revision=? order by product_id",
                templateId,
                revision)
            .getValues("product_id", UUID.class);
    return existingCampuses.equals(campusIds.stream().sorted().toList())
        && existingProducts.equals(productIds.stream().sorted().toList());
  }

  private void validateScopeIds(UUID school, List<UUID> campusIds, List<UUID> productIds) {
    requireIdsInSchool(
        "select id from organization.unit where school_id=? and kind='CAMPUS' and active and id in (%s)",
        school, campusIds, "适用校区必须属于本校且处于启用状态");
    requireIdsInSchool(
        "select id from product.product where school_id=? and active and id in (%s)",
        school, productIds, "适用产品必须属于本校且处于启用状态");
  }

  private void requireIdsInSchool(String sqlTemplate, UUID school, List<UUID> ids, String message) {
    if (ids.isEmpty()) return;
    var placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    var bindings = new ArrayList<Object>();
    bindings.add(school);
    bindings.addAll(ids);
    var rows = sql.fetch(sqlTemplate.formatted(placeholders), bindings.toArray());
    if (rows.size() != ids.size()) throw new IllegalArgumentException(message);
  }

  private static List<UUID> distinctIds(List<UUID> ids, String label) {
    if (ids == null || ids.stream().anyMatch(java.util.Objects::isNull) || ids.size() > 500)
      throw new IllegalArgumentException(label + "数量无效");
    var unique = new HashSet<>(ids);
    if (unique.size() != ids.size()) throw new IllegalArgumentException(label + "不能重复");
    return List.copyOf(ids);
  }

  private static void validateTemplateScope(
      boolean allCampuses, List<UUID> campusIds, boolean allProducts, List<UUID> productIds) {
    if (allCampuses == !campusIds.isEmpty())
      throw new IllegalArgumentException("校区范围须选择全部校区或至少一个校区");
    if (allProducts == !productIds.isEmpty())
      throw new IllegalArgumentException("产品范围须选择全部产品或至少一个产品");
  }

  private void requireTemplateApplies(
      ContractTemplateVersion template, List<ContractEnrollmentOption> covered) {
    if (!template.active()
        || !template.schoolId().equals(enrollments.require(covered.getFirst().id()).schoolId()))
      throw new AccessDeniedException("合同模板不适用于报名学校");
    for (var item : covered) {
      if (!template.allProducts() && !template.productIds().contains(item.productId()))
        throw new EnrollmentConflict("TEMPLATE_PRODUCT_NOT_APPLICABLE");
      if (!template.allCampuses()
          && (item.campusId() == null || !template.campusIds().contains(item.campusId())))
        throw new EnrollmentConflict("TEMPLATE_CAMPUS_NOT_APPLICABLE");
    }
  }

  private static boolean templateApplies(
      ContractTemplateVersion template, UUID campusId, UUID productId) {
    return template.active()
        && "PUBLISHED".equals(template.status())
        && (template.allProducts() || template.productIds().contains(productId))
        && (template.allCampuses() || campusId != null && template.campusIds().contains(campusId));
  }

  private void requireConsistentSigningParty(
      UUID school, UUID primaryCampus, List<ContractEnrollmentOption> covered) {
    var expected = signingParty(school, primaryCampus);
    for (var item : covered)
      if (!expected.equals(signingParty(school, item.campusId())))
        throw new EnrollmentConflict("CONTRACT_SIGNING_PARTY_MISMATCH");
  }

  private static List<List<String>> contractRows(List<ContractEnrollmentOption> covered) {
    var rows = new ArrayList<List<String>>();
    rows.add(List.of("报名项目", "报名日期", "校区", "合同应收（元）"));
    for (var item : covered)
      rows.add(
          List.of(
              item.productName(),
              item.enrollmentDate(),
              java.util.Objects.toString(item.campusName(), ""),
              item.amount()));
    return rows;
  }

  private List<List<String>> contractFields(
      UUID school,
      EnrollmentAccess.EnrollmentRef enrollment,
      List<ContractEnrollmentOption> covered,
      String number) {
    var campusName = campusName(enrollment.campusId());
    return List.of(
        List.of("合同编号", number),
        List.of("培训机构", schools.require(school).name()),
        List.of("签约主体", signingParty(school, enrollment.campusId())),
        List.of("校区", campusName == null ? "" : campusName),
        List.of("学员", students.require(enrollment.studentId()).name()),
        List.of("生成日期", LocalDate.now().toString()),
        List.of("报名数量", Integer.toString(covered.size())));
  }

  private String renderTemplateVariables(
      String terms,
      UUID school,
      EnrollmentAccess.EnrollmentRef enrollment,
      List<ContractEnrollmentOption> covered,
      String number) {
    var matcher = TEMPLATE_VARIABLE.matcher(terms);
    var values = contractVariables(school, enrollment, covered, number);
    var rendered = new StringBuffer();
    while (matcher.find()) {
      var value = values.get(matcher.group(1));
      if (value == null) throw new IllegalArgumentException("合同模板包含未支持的变量：" + matcher.group(1));
      matcher.appendReplacement(rendered, Matcher.quoteReplacement(value));
    }
    matcher.appendTail(rendered);
    return rendered.toString();
  }

  /**
   * 合同模板变量取值：复刻旧版式的学校、校区、学员、金额与有效期信息。
   *
   * <p>学校行只允许城市与联系电话，校区行才有地址与电话，两者分别取单位档案的真实字段，不做跨层级回退。
   */
  private Map<String, String> contractVariables(
      UUID school,
      EnrollmentAccess.EnrollmentRef enrollment,
      List<ContractEnrollmentOption> covered,
      String number) {
    var schoolRow =
        sql.fetchOne(
            "select name,full_name,city,contact_phone from organization.unit where id=?", school);
    String campusName = null;
    String campusAddress = null;
    String campusPhone = null;
    String campusContact = null;
    if (enrollment.campusId() != null) {
      var campusRow =
          sql.fetchOne(
              "select name,address,phone,contact_phone from organization.unit"
                  + " where id=? and kind='CAMPUS'",
              enrollment.campusId());
      if (campusRow != null) {
        campusName = campusRow.get("name", String.class);
        campusAddress = campusRow.get("address", String.class);
        campusPhone = campusRow.get("phone", String.class);
        campusContact = campusRow.get("contact_phone", String.class);
      }
    }
    var student = students.require(enrollment.studentId());
    var consultantName = consultantName(enrollment.id());
    var total =
        covered.stream()
            .map(item -> new BigDecimal(item.amount()))
            .reduce(BigDecimal.ZERO, BigDecimal::add)
            .setScale(2, java.math.RoundingMode.HALF_UP);
    var values = new LinkedHashMap<String, String>();
    values.put("contract.number", number);
    values.put("contract.date", LocalDate.now().toString());
    values.put("contract.hours", plain(enrollment.hours()));
    values.put("contract.price", plain(enrollment.price()));
    values.put("contract.serviceFee", plain(enrollment.serviceFee()));
    values.put("contract.discount", plain(enrollment.discount()));
    values.put("contract.totalAmount", total.toPlainString());
    values.put("contract.totalAmountUpper", chineseAmount(total));
    values.put(
        "contract.validUntil",
        enrollment.validUntil() == null ? "" : enrollment.validUntil().toString());
    values.put("contract.enrolledOn", enrolledOn(covered));
    values.put("contract.consultant", value(consultantName));
    values.put("school.name", schoolRow.get("name", String.class));
    values.put("school.fullName", value(schoolRow.get("full_name", String.class)));
    values.put("school.city", value(schoolRow.get("city", String.class)));
    values.put("school.phone", value(schoolRow.get("contact_phone", String.class)));
    values.put("campus.name", value(campusName));
    values.put("campus.address", value(campusAddress));
    values.put("campus.phone", value(campusPhone));
    values.put("campus.contactPhone", value(campusContact));
    values.put("signingParty", signingParty(school, enrollment.campusId()));
    values.put("student.name", student.name());
    values.put("student.no", value(student.studentNo()));
    values.put("student.number", value(student.studentNo()));
    values.put(
        "enrollment.items",
        covered.stream()
            .map(item -> item.productName() + "（" + item.amount() + "元）")
            .collect(java.util.stream.Collectors.joining("；")));
    values.put(
        "enrollment.itemTable",
        covered.stream()
            .map(
                item ->
                    item.productName()
                        + " | "
                        + item.enrollmentDate()
                        + " | "
                        + value(item.campusName())
                        + " | "
                        + item.amount())
            .collect(java.util.stream.Collectors.joining("\n")));
    return values;
  }

  private String consultantName(UUID enrollmentId) {
    var row =
        sql.fetchOne(
            "select e.consultant_id,emp.name from enrollment.enrollment e"
                + " left join organization.employee emp"
                + " on emp.tenant_id=e.tenant_id and emp.id=e.consultant_id where e.id=?",
            enrollmentId);
    if (row == null) return null;
    return row.get("name", String.class);
  }

  private static String enrolledOn(List<ContractEnrollmentOption> covered) {
    return covered.isEmpty() ? "" : covered.getLast().enrollmentDate();
  }

  private static String plain(BigDecimal value) {
    return value == null ? "" : value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }

  private static final char[] CHINESE_DIGITS = "零壹贰叁肆伍陆柒捌玖".toCharArray();
  private static final String[] CHINESE_UNITS = {"", "拾", "佰", "仟"};
  private static final String[] CHINESE_SECTIONS = {"", "万", "亿", "万亿"};

  /** 合同金额大写：按人民币规范输出元角分，用于套打模板的「合计大写」。 */
  static String chineseAmount(BigDecimal value) {
    if (value == null) return "";
    var scaled = value.setScale(2, java.math.RoundingMode.HALF_UP);
    var negative = scaled.signum() < 0;
    var cents = scaled.abs().movePointRight(2).toBigIntegerExact().longValueExact();
    long yuan = cents / 100;
    int jiao = (int) (cents / 10 % 10);
    int fen = (int) (cents % 10);
    var text = new StringBuilder();
    if (negative) text.append('负');
    if (yuan == 0) text.append("零元");
    else text.append(chineseYuan(yuan)).append('元');
    if (jiao == 0 && fen == 0) {
      text.append('整');
    } else {
      if (jiao > 0) text.append(CHINESE_DIGITS[jiao]).append('角');
      else if (yuan > 0) text.append('零');
      if (fen > 0) text.append(CHINESE_DIGITS[fen]).append('分');
    }
    return text.toString();
  }

  private static String chineseYuan(long yuan) {
    var sections = new ArrayList<Integer>();
    var remaining = yuan;
    while (remaining > 0) {
      sections.add((int) (remaining % 10000));
      remaining /= 10000;
    }
    var text = new StringBuilder();
    var zeroPending = false;
    for (var index = sections.size() - 1; index >= 0; index--) {
      var section = sections.get(index);
      if (section == 0) {
        zeroPending = text.length() > 0;
        continue;
      }
      if (text.length() > 0 && (zeroPending || section < 1000)) text.append('零');
      text.append(chineseSection(section)).append(CHINESE_SECTIONS[index]);
      zeroPending = false;
    }
    return text.toString();
  }

  private static String chineseSection(int section) {
    var text = new StringBuilder();
    var zeroPending = false;
    for (var unit = 3; unit >= 0; unit--) {
      var digit = section / (int) Math.pow(10, unit) % 10;
      if (digit == 0) {
        if (text.length() > 0) zeroPending = true;
        continue;
      }
      if (zeroPending) {
        text.append('零');
        zeroPending = false;
      }
      text.append(CHINESE_DIGITS[digit]).append(CHINESE_UNITS[unit]);
    }
    return text.toString();
  }

  private static String value(String text) {
    return text == null ? "" : text;
  }

  private static String layout(String value) {
    if (value == null || value.isBlank()) return "STANDARD";
    var normalized = value.strip().toUpperCase(Locale.ROOT);
    if (!LAYOUTS.contains(normalized)) throw new IllegalArgumentException("合同版式只能是标准版、正式交付版或套打版");
    return normalized;
  }

  private static List<List<String>> printFields(
      List<List<String>> base, String layout, Map<String, String> values) {
    if (!"FORMAL".equals(layout)) return base;
    var fields = new ArrayList<>(base);
    fields.add(List.of("合同金额合计（元）", values.get("contract.totalAmount")));
    fields.add(List.of("合计大写", values.get("contract.totalAmountUpper")));
    fields.add(List.of("有效期至", values.get("contract.validUntil")));
    fields.add(List.of("学员编号", values.get("student.no")));
    return fields;
  }

  private static String printTerms(String terms, String layout, Map<String, String> values) {
    if ("FORMAL".equals(layout))
      return terms
          + "\n\n甲方（盖章）："
          + values.get("signingParty")
          + "\n乙方（签字）："
          + values.get("student.name")
          + "\n签署日期："
          + values.get("contract.date");
    if ("OVERLAY".equals(layout)) return terms + "\n\n【套打版】按预印纸张位置打印，打印后核对套打对齐与份数。";
    return terms;
  }

  private static void validateTemplateVariables(String terms) {
    var matcher = TEMPLATE_VARIABLE.matcher(terms);
    while (matcher.find())
      if (!TEMPLATE_VARIABLES.contains(matcher.group(1)))
        throw new IllegalArgumentException("合同模板包含未支持的变量：" + matcher.group(1));
  }

  private String campusName(UUID campusId) {
    if (campusId == null) return null;
    var row =
        sql.fetchOne("select name from organization.unit where id=? and kind='CAMPUS'", campusId);
    return row == null ? null : row.get("name", String.class);
  }

  private String signingParty(UUID schoolId, UUID campusId) {
    if (campusId != null) {
      var campus =
          sql.fetchOne(
              "select display_name from enrollment.contract_signing_party"
                  + " where school_id=? and unit_id=?",
              schoolId,
              campusId);
      if (campus != null) return campus.get("display_name", String.class);
    }
    var school =
        sql.fetchOne(
            "select display_name from enrollment.contract_signing_party"
                + " where school_id=? and unit_id=?",
            schoolId,
            schoolId);
    return school == null
        ? schools.require(schoolId).name()
        : school.get("display_name", String.class);
  }

  private List<ContractSigningParty> signingPartyOptions(UUID schoolId) {
    var schoolName = schools.require(schoolId).name();
    return sql.fetch(
            "select u.id,u.name,u.kind,own.display_name as own_name,own.version as own_version,"
                + " school.display_name as school_name"
                + " from organization.unit u"
                + " left join enrollment.contract_signing_party own"
                + " on own.tenant_id=u.tenant_id and own.unit_id=u.id"
                + " left join enrollment.contract_signing_party school"
                + " on school.tenant_id=u.tenant_id and school.unit_id=u.school_id"
                + " where u.id=? or (u.school_id=? and u.kind='CAMPUS' and u.active)"
                + " order by case when u.kind='SCHOOL' then 0 else 1 end,u.name,u.id",
            schoolId,
            schoolId)
        .map(
            row -> {
              var unitId = row.get("id", UUID.class);
              var unitName = row.get("name", String.class);
              boolean campus = "CAMPUS".equals(row.get("kind", String.class));
              var ownName = row.get("own_name", String.class);
              var inheritedName = row.get("school_name", String.class);
              var effectiveName =
                  ownName != null
                      ? ownName
                      : campus && inheritedName != null ? inheritedName : unitName;
              var version = row.get("own_version", Long.class);
              return new ContractSigningParty(
                  unitId,
                  unitName,
                  effectiveName,
                  campus && ownName == null,
                  version == null ? 0 : version);
            });
  }

  private ContractSigningParty signingPartyView(UUID schoolId, UUID unitId, String unitName) {
    var row =
        sql.fetchOne(
            "select u.kind,own.display_name as own_name,own.version as own_version,"
                + " school.display_name as school_name"
                + " from organization.unit u"
                + " left join enrollment.contract_signing_party own"
                + " on own.tenant_id=u.tenant_id and own.unit_id=u.id"
                + " left join enrollment.contract_signing_party school"
                + " on school.tenant_id=u.tenant_id and school.unit_id=u.school_id"
                + " where u.id=? and u.school_id=?",
            unitId,
            schoolId);
    if (row == null) throw new AccessDeniedException("签约主体不存在或不可访问");
    boolean campus = "CAMPUS".equals(row.get("kind", String.class));
    var ownName = row.get("own_name", String.class);
    var inheritedName = row.get("school_name", String.class);
    var effectiveName =
        ownName != null ? ownName : campus && inheritedName != null ? inheritedName : unitName;
    var version = row.get("own_version", Long.class);
    return new ContractSigningParty(
        unitId, unitName, effectiveName, campus && ownName == null, version == null ? 0 : version);
  }

  private Record requireContract(UUID id) {
    var row = sql.fetchOne("select * from enrollment.contract where id=?", id);
    if (row == null) throw new AccessDeniedException("合同不存在或不可访问");
    return row;
  }

  private ContractEnrollmentOption option(UUID id) {
    var row =
        sql.fetchOne(
            "select e.product_id,e.campus_id,e.product_name,e.created_at::date as enrolled_date,c.name as campus_name"
                + " from enrollment.enrollment e left join organization.unit c"
                + " on c.tenant_id=e.tenant_id and c.id=e.campus_id where e.id=?",
            id);
    return new ContractEnrollmentOption(
        id,
        row.get("product_name", String.class),
        row.get("enrolled_date", LocalDate.class).toString(),
        enrollments.require(id).netAmount().toPlainString(),
        row.get("product_id", UUID.class),
        row.get("campus_id", UUID.class),
        row.get("campus_name", String.class));
  }

  private ContractSummary view(Record row) {
    var id = row.get("id", UUID.class);
    var signedOn = row.get("signed_on", LocalDate.class);
    var covered =
        sql.fetch(
                "select i.enrollment_id,i.product_label,i.amount,i.enrollment_date,i.product_id,"
                    + " i.campus_id,i.campus_name_snapshot"
                    + " from enrollment.contract_item i join enrollment.enrollment e"
                    + " on e.tenant_id=i.tenant_id and e.id=i.enrollment_id where i.contract_id=?"
                    + " order by i.enrollment_date,i.enrollment_id",
                id)
            .map(
                item ->
                    new ContractEnrollmentOption(
                        item.get("enrollment_id", UUID.class),
                        item.get("product_label", String.class),
                        item.get("enrollment_date", LocalDate.class).toString(),
                        item.get("amount", BigDecimal.class).toPlainString(),
                        item.get("product_id", UUID.class),
                        item.get("campus_id", UUID.class),
                        item.get("campus_name_snapshot", String.class)));
    var printCount = row.get("print_count", Integer.class);
    var lastPrintedAt = row.get("last_printed_at", java.time.OffsetDateTime.class);
    var kind = row.get("kind", String.class);
    var convertedFrom = row.get("converted_from", UUID.class);
    UUID convertedContractId = null;
    if ("PRE".equals(kind)) {
      var converted =
          sql.fetchOne(
              "select id from enrollment.contract where tenant_id=? and converted_from=?",
              row.get("tenant_id", UUID.class),
              id);
      if (converted != null) convertedContractId = converted.get("id", UUID.class);
    }
    var status =
        "PRE".equals(kind) && convertedContractId != null
            ? "CONVERTED"
            : signedOn == null ? "DRAFT" : "SIGNED";
    return new ContractSummary(
        id,
        row.get("number", String.class),
        status,
        row.get("template_revision", Long.class),
        signedOn == null ? null : signedOn.toString(),
        row.get("external_number", String.class),
        row.get("generated_key") != null,
        covered,
        row.get("layout", String.class),
        printCount == null ? 0 : printCount,
        lastPrintedAt == null ? null : lastPrintedAt.toString(),
        kind,
        convertedFrom,
        convertedContractId);
  }

  @Override
  public ContractPrintRecord recordPrint(UUID contractId, RecordContractPrint input) {
    if (input == null || input.requestId() == null)
      throw new IllegalArgumentException("打印登记需要请求编号");
    int copies = input.copies() == null ? 1 : input.copies();
    if (copies < 1 || copies > 20) throw new IllegalArgumentException("打印份数须在 1 至 20 之间");
    var purpose = text(input.purpose() == null ? "正式交付" : input.purpose(), 200);
    var actor = actors.requireAction(READ);
    actors.requireAction(CONTRACT_USE);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var school = contractSchool(contractId);
          var verified = lockAndAuthorize(actor, READ, school);
          requireScope(actors.requireActionInTransaction(CONTRACT_USE), school);
          var contract =
              sql.fetchOne("select * from enrollment.contract where id=? for update", contractId);
          if (contract == null) throw new AccessDeniedException("合同不可访问");
          if (copies > 1)
            requireScope(actors.requireActionInTransaction("CONTRACT_BATCH_PRINT"), school);
          var requestHash =
              hash((contractId + "|" + copies + "|" + purpose).getBytes(StandardCharsets.UTF_8));
          var previous =
              sql.fetchOne(
                  "select p.*,a.login as printed_by from enrollment.contract_print p"
                      + " left join identity.account a"
                      + " on a.tenant_id=p.tenant_id and a.id=p.actor_id"
                      + " where p.request_id=?",
                  input.requestId().toString());
          if (previous != null) {
            if (!requestHash.equals(previous.get("fingerprint", String.class))
                || !contractId.equals(previous.get("contract_id", UUID.class)))
              throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
            return printView(
                previous,
                previous.get("printed_by", String.class),
                previous.get("printed_at", java.time.OffsetDateTime.class));
          }
          var id = UUID.randomUUID();
          if (java.util.Objects.requireNonNullElse(contract.get("print_count", Integer.class), 0)
              > 0) {
            requireScope(actors.requireActionInTransaction("CONTRACT_REPRINT"), school);
            if (input.purpose() == null || input.purpose().isBlank() || "正式交付".equals(purpose))
              throw new IllegalArgumentException("请填写合同补打原因");
          } else requireScope(actors.requireActionInTransaction("CONTRACT_PRINT"), school);
          var layout = layout(contract.get("layout", String.class));
          sql.execute(
              "insert into enrollment.contract_print"
                  + " (id,tenant_id,contract_id,layout,copies,purpose,request_id,fingerprint,actor_id)"
                  + " values (?,?,?,?,?,?,?,?,?)",
              id,
              verified.tenantId(),
              contractId,
              layout,
              copies,
              purpose,
              input.requestId().toString(),
              requestHash,
              verified.accountId());
          sql.execute(
              "update enrollment.contract set print_count=print_count+?,"
                  + " last_printed_at=CURRENT_TIMESTAMP where id=?",
              copies,
              contractId);
          audit(
              verified,
              school,
              contractId,
              "CONTRACT_PRINTED",
              "layout=" + layout + ",copies=" + copies + ",purpose=" + purpose);
          var saved =
              sql.fetchOne(
                  "select p.*,a.login as printed_by from enrollment.contract_print p"
                      + " left join identity.account a"
                      + " on a.tenant_id=p.tenant_id and a.id=p.actor_id"
                      + " where p.id=?",
                  id);
          return printView(
              saved,
              saved.get("printed_by", String.class),
              saved.get("printed_at", java.time.OffsetDateTime.class));
        });
  }

  @Override
  public List<ContractPrintRecord> prints(UUID contractId) {
    var actor = actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var school = contractSchool(contractId);
          lockAndAuthorize(actor, READ, school);
          return List.copyOf(
              sql.fetch(
                      "select p.*,a.login as printed_by from enrollment.contract_print p"
                          + " left join identity.account a"
                          + " on a.tenant_id=p.tenant_id and a.id=p.actor_id"
                          + " where p.contract_id=? order by p.printed_at desc,p.id",
                      contractId)
                  .map(
                      row ->
                          printView(
                              row,
                              row.get("printed_by", String.class),
                              row.get("printed_at", java.time.OffsetDateTime.class))));
        });
  }

  private UUID contractSchool(UUID contractId) {
    var row = sql.fetchOne("select school_id from enrollment.contract where id=?", contractId);
    if (row == null) throw new AccessDeniedException("合同不存在或不可访问");
    return row.get("school_id", UUID.class);
  }

  private ContractPrintRecord printView(
      Record row, String printedBy, java.time.OffsetDateTime printedAt) {
    return new ContractPrintRecord(
        row.get("id", UUID.class),
        row.get("contract_id", UUID.class),
        row.get("layout", String.class),
        row.get("copies", Integer.class) == null ? 0 : row.get("copies", Integer.class),
        row.get("purpose", String.class),
        printedAt == null ? null : printedAt.toString(),
        printedBy);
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
