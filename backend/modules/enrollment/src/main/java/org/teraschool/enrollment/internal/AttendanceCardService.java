package org.teraschool.enrollment.internal;

import static org.teraschool.enrollment.internal.SchoolAdmissionRules.requireScope;
import static org.teraschool.enrollment.internal.SchoolAdmissionRules.text;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.teraschool.enrollment.api.AttendanceCards;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.BusinessNumbering;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessDocumentFiles;
import org.teraschool.platform.api.BusinessPdf;
import org.teraschool.platform.api.TenantTransactions;

/** 听课证模板（学校默认 + 校区覆盖 + 发布版本）与按报名签发。 */
@Service
class AttendanceCardService implements AttendanceCards {
  private static final String READ = "ENROLLMENT_READ";

  /** 听课证查看动作；生成与作废另外要求 ATTENDANCE_CARD_MAINTAIN，字面量只落校验点。 */
  private static final String KIND = "ATTENDANCE_CARD";

  private static final Pattern VARIABLE = Pattern.compile("\\{\\{([^{}]+)}}");

  /** 变量目录顺序即前端插入菜单顺序。 */
  private static final Map<String, String[]> VARIABLES = variablesInOrder();

  private static final Set<String> VARIABLE_CODES = VARIABLES.keySet();
  private static final String TEMPLATE_SELECT =
      "select c.id,c.school_id,c.campus_id,c.name,c.active,c.version,"
          + " v.revision,v.title,v.body,v.status"
          + " from enrollment.attendance_card_template c"
          + " join enrollment.attendance_card_template_version v"
          + " on v.tenant_id=c.tenant_id and v.template_id=c.id";
  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final EnrollmentAccess enrollments;
  private final StudentAccess students;
  private final BusinessDocumentFiles documents;
  private final BusinessNumbering businessNumbering;
  private final BusinessPdf printer;

  AttendanceCardService(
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
  public VariableCatalog variables() {
    return new VariableCatalog(
        VARIABLES.entrySet().stream()
            .map(
                entry ->
                    new VariableDefinition(
                        entry.getKey(), entry.getValue()[0], entry.getValue()[1]))
            .toList());
  }

  @Override
  public CardTemplateCatalog templateCatalog(UUID schoolId) {
    var actor = requireCatalogActor(schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          // 只读成员也能看模板目录，因此维护权限只用于计算 canMaintain。
          var canMaintain = hasActionInTransaction("ATTENDANCE_CARD_MAINTAIN", schoolId);
          var verified =
              canMaintain
                  ? requireCardMaintainInTransaction()
                  : actors.requireActionInTransaction(READ);
          requireScope(verified, schoolId);
          var templates =
              sql.fetch(
                      TEMPLATE_SELECT
                          + " join lateral (select v2.revision from"
                          + " enrollment.attendance_card_template_version v2"
                          + " where v2.tenant_id=c.tenant_id and v2.template_id=c.id"
                          + " order by (v2.status='DRAFT') desc,v2.revision desc limit 1) latest"
                          + " on latest.revision=v.revision"
                          + " where c.school_id=? order by c.campus_id nulls first,c.name,c.id limit 200",
                      schoolId)
                  .map(this::templateView);
          var campuses =
              sql.fetch(
                      "select id,name from organization.unit where school_id=? and kind='CAMPUS'"
                          + " and active order by name,id limit 500",
                      schoolId)
                  .map(
                      row ->
                          new TemplateCampusOption(
                              row.get("id", UUID.class), row.get("name", String.class)));
          var variables = variables().variables();
          return new CardTemplateCatalog(templates, campuses, variables, canMaintain);
        });
  }

  @Override
  public CardTemplateVersion saveTemplate(UUID schoolId, SaveCardTemplate input) {
    if (input == null || input.templateId() == null || input.expectedRevision() == null)
      throw new IllegalArgumentException("需要模板身份和版本");
    var name = text(input.name(), 100);
    var title = text(input.title(), 120);
    var body = text(input.body(), 16000);
    validateVariables(body);
    var actor = requireCardMaintain();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lockAndAuthorize(actor, "ATTENDANCE_CARD_MAINTAIN", schoolId);
          if (input.campusId() != null) schools.requireCampus(schoolId, input.campusId());
          var templateId = input.templateId();
          var catalog =
              sql.fetchOne(
                  "select id,campus_id from enrollment.attendance_card_template"
                      + " where id=? and school_id=? for update",
                  templateId,
                  schoolId);
          long currentRevision;
          if (catalog == null) {
            if (input.expectedRevision() != 0) throw new EnrollmentConflict("VERSION_CONFLICT");
            requireNameAvailable(schoolId, input.campusId(), null, name);
            clearDefault(schoolId, input.campusId(), null, input.defaultTemplate());
            sql.execute(
                "insert into enrollment.attendance_card_template"
                    + " (id,tenant_id,school_id,campus_id,name,is_default,active,created_by)"
                    + " values (?,?,?,?,?,?,?,?)",
                templateId,
                verified.tenantId(),
                schoolId,
                input.campusId(),
                name,
                input.defaultTemplate(),
                input.active(),
                verified.accountId());
            currentRevision = 0;
          } else {
            if (!java.util.Objects.equals(catalog.get("campus_id", UUID.class), input.campusId()))
              throw new IllegalArgumentException("模板适用范围不可修改，请新建模板");
            var draft =
                sql.fetchOne(
                    "select revision from enrollment.attendance_card_template_version"
                        + " where template_id=? and status='DRAFT' for update",
                    templateId);
            var latest =
                sql.fetchOne(
                    "select coalesce(max(revision),0) as revision from"
                        + " enrollment.attendance_card_template_version where template_id=?",
                    templateId);
            currentRevision =
                draft == null
                    ? latest.get("revision", Long.class)
                    : draft.get("revision", Long.class);
            if (input.expectedRevision() != currentRevision) {
              if (input.expectedRevision() == 0
                  && currentRevision == 1
                  && sameVersion(templateId, 1, name, title, body))
                return templateVersion(templateId, 1);
              throw new EnrollmentConflict("VERSION_CONFLICT");
            }
            requireNameAvailable(schoolId, input.campusId(), templateId, name);
            clearDefault(schoolId, input.campusId(), templateId, input.defaultTemplate());
            if (draft != null)
              sql.execute(
                  "delete from enrollment.attendance_card_template_version"
                      + " where template_id=? and revision=? and status='DRAFT'",
                  templateId,
                  draft.get("revision", Long.class));
            sql.execute(
                "update enrollment.attendance_card_template set name=?,is_default=?,active=?,"
                    + "version=version+1 where id=?",
                name,
                input.defaultTemplate(),
                input.active(),
                templateId);
          }
          var revision = currentRevision + 1;
          sql.execute(
              "insert into enrollment.attendance_card_template_version"
                  + " (tenant_id,school_id,template_id,revision,title,body,status,created_by)"
                  + " values (?,?,?,?,?,?,'DRAFT',?)",
              verified.tenantId(),
              schoolId,
              templateId,
              revision,
              title,
              body,
              verified.accountId());
          sql.execute(
              "update enrollment.attendance_card_template set version=version+1 where id=?",
              templateId);
          audit(
              verified,
              schoolId,
              templateId,
              "ATTENDANCE_CARD_TEMPLATE_SAVED",
              "revision=" + revision);
          return templateVersion(templateId, revision);
        });
  }

  @Override
  public CardTemplateVersion publishTemplate(
      UUID schoolId, UUID templateId, PublishCardTemplate input) {
    if (templateId == null || input == null || input.expectedRevision() == null)
      throw new IllegalArgumentException("需要待发布模板版本");
    var actor = requireCardMaintain();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = lockAndAuthorize(actor, "ATTENDANCE_CARD_MAINTAIN", schoolId);
          var draft =
              sql.fetchOne(
                  TEMPLATE_SELECT
                      + " where c.school_id=? and c.id=? and v.status='DRAFT' for update of v",
                  schoolId,
                  templateId);
          if (draft == null) {
            var published =
                sql.fetchOne(
                    TEMPLATE_SELECT
                        + " where c.school_id=? and c.id=? and v.status='PUBLISHED'"
                        + " and v.revision=? limit 1",
                    schoolId,
                    templateId,
                    input.expectedRevision());
            if (published != null) return templateView(published);
            throw new EnrollmentConflict("VERSION_CONFLICT");
          }
          var revision = draft.get("revision", Long.class);
          if (!input.expectedRevision().equals(revision))
            throw new EnrollmentConflict("VERSION_CONFLICT");
          validateVariables(draft.get("body", String.class));
          sql.execute(
              "update enrollment.attendance_card_template_version set status='PUBLISHED',"
                  + "published_by=?,published_at=CURRENT_TIMESTAMP"
                  + " where template_id=? and revision=? and status='DRAFT'",
              verified.accountId(),
              templateId,
              revision);
          sql.execute(
              "update enrollment.attendance_card_template set version=version+1 where id=?",
              templateId);
          audit(
              verified,
              schoolId,
              templateId,
              "ATTENDANCE_CARD_TEMPLATE_PUBLISHED",
              "revision=" + revision);
          return templateVersion(templateId, revision);
        });
  }

  @Override
  public CardDocument previewTemplate(UUID schoolId, UUID templateId, CardPreviewRequest input) {
    if (templateId == null
        || input == null
        || input.revision() <= 0
        || input.enrollmentId() == null) throw new IllegalArgumentException("需要模板版本及试用报名");
    var actor = requireCardMaintain();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = requireCardMaintainInTransaction();
          requireScope(verified, schoolId);
          var template = templateVersion(templateId, input.revision());
          if (!template.schoolId().equals(schoolId))
            throw new AccessDeniedException("听课证模板不存在或不可访问");
          var enrollment = enrollments.require(input.enrollmentId());
          if (!enrollment.schoolId().equals(schoolId)) throw new AccessDeniedException("报名不属于模板学校");
          if (template.campusId() != null && !template.campusId().equals(enrollment.campusId()))
            throw new EnrollmentConflict("TEMPLATE_CAMPUS_NOT_APPLICABLE");
          var number = "预览听课证编号";
          var issuedOn = LocalDate.now();
          var values = cardValues(verified.tenantId(), enrollment, number, issuedOn);
          var body = renderTemplate(template.body(), values);
          var pdf = printer.renderNotice(template.title(), number, previewFields(values), body);
          documents.audit(
              verified.tenantId(),
              schoolId,
              verified.accountId(),
              templateId,
              "ATTENDANCE_CARD_TEMPLATE_PREVIEWED",
              "revision=" + input.revision());
          return new CardDocument(template.name() + "-预览.pdf", pdf);
        });
  }

  @Override
  public AttendanceCardContext context(UUID enrollmentId) {
    var actor = actors.requireAction(READ);
    requireCardRead();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          var verified = actors.requireActionInTransaction(READ);
          requireScope(verified, enrollment.schoolId());
          requireScope(requireCardReadInTransaction(), enrollment.schoolId());
          var cards =
              sql.fetch(
                      "select * from enrollment.attendance_card where enrollment_id=?"
                          + " order by created_at desc,id",
                      enrollmentId)
                  .map(this::cardView);
          var templates =
              sql.fetch(
                      TEMPLATE_SELECT
                          + " where c.school_id=? and c.active and v.status='PUBLISHED'"
                          + " and (c.campus_id is null or c.campus_id=?) and v.revision=(select max(v2.revision)"
                          + " from enrollment.attendance_card_template_version v2"
                          + " where v2.tenant_id=c.tenant_id and v2.template_id=c.id and v2.status='PUBLISHED')"
                          + " order by c.campus_id nulls last,c.name,c.id limit 100",
                      enrollment.schoolId(),
                      enrollment.campusId())
                  .map(this::templateView);
          var canMaintain =
              hasActionInTransaction("ATTENDANCE_CARD_MAINTAIN", enrollment.schoolId());
          return new AttendanceCardContext(
              enrollment.schoolId(),
              canMaintain,
              canMaintain,
              "ACTIVE".equals(enrollment.status()),
              cards,
              templates);
        });
  }

  @Override
  public AttendanceCardSummary generate(UUID enrollmentId, CreateAttendanceCard input) {
    if (input == null || input.requestId() == null)
      throw new IllegalArgumentException("需要本次听课证生成的请求标识");
    var actor = actors.requireAction(READ);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          if (!"ACTIVE".equals(enrollment.status()))
            throw new EnrollmentConflict("ATTENDANCE_CARD_ENROLLMENT_NOT_ACTIVE");
          var school = enrollment.schoolId();
          var verified = lockAndAuthorize(actor, READ, school);
          requireScope(requireCardMaintainInTransaction(), school);
          var requestHash =
              hash(
                  (enrollmentId + "|" + input.templateId() + "|" + input.templateRevision())
                      .getBytes(StandardCharsets.UTF_8));
          var previous =
              sql.fetchOne(
                  "select * from enrollment.attendance_card where request_id=?", input.requestId());
          if (previous != null) {
            requireScope(verified, previous.get("school_id", UUID.class));
            if (!requestHash.equals(previous.get("request_hash", String.class)))
              throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
            return cardView(previous);
          }
          var issued =
              sql.fetchOne(
                  "select * from enrollment.attendance_card"
                      + " where enrollment_id=? and status='ISSUED' for update",
                  enrollmentId);
          if (issued != null) return cardView(issued);
          if (enrollment.campusId() == null)
            throw new EnrollmentConflict("ATTENDANCE_CARD_CAMPUS_REQUIRED");
          var template =
              effectiveTemplate(
                  school, enrollment.campusId(), input.templateId(), input.templateRevision());
          var issuedOn = LocalDate.now();
          var id = UUID.randomUUID();
          var number = businessNumbering.next(id, KIND, school, enrollment.campusId(), issuedOn);
          var values = cardValues(verified.tenantId(), enrollment, number, issuedOn);
          var body = renderTemplate(template.get("body", String.class), values);
          var pdf =
              printer.renderNotice(
                  template.get("title", String.class), number, previewFields(values), body);
          var generatedKey = documents.storePdf(verified.tenantId(), "attendance-cards", pdf);
          sql.execute(
              "insert into enrollment.attendance_card"
                  + " (id,tenant_id,school_id,enrollment_id,student_id,campus_id,number,template_id,"
                  + "template_revision,template_name_snapshot,title_snapshot,body_snapshot,"
                  + "student_name_snapshot,class_name_snapshot,course_name_snapshot,hours_snapshot,"
                  + "valid_from,valid_until,campus_name_snapshot,school_name_snapshot,issued_on,"
                  + "generated_key,request_id,request_hash,created_by)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              verified.tenantId(),
              school,
              enrollmentId,
              enrollment.studentId(),
              enrollment.campusId(),
              number,
              template.get("id", UUID.class),
              template.get("revision", Long.class),
              template.get("name", String.class),
              template.get("title", String.class),
              body,
              values.get("学员姓名"),
              values.get("班级名称"),
              values.get("课程名称"),
              new BigDecimal(values.get("课时数")),
              LocalDate.parse(values.get("有效期起")),
              values.get("有效期止").isEmpty() ? null : LocalDate.parse(values.get("有效期止")),
              values.get("校区"),
              values.get("学校"),
              issuedOn,
              generatedKey,
              input.requestId(),
              requestHash,
              verified.accountId());
          audit(verified, school, id, "ATTENDANCE_CARD_GENERATED", number);
          return cardView(sql.fetchOne("select * from enrollment.attendance_card where id=?", id));
        });
  }

  @Override
  public CardDocument download(UUID cardId) {
    var actor = actors.requireAction(READ);
    requireCardRead();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var card = requireCard(cardId);
          var verified = actors.requireActionInTransaction(READ);
          requireScope(verified, card.get("school_id", UUID.class));
          requireScope(requireCardReadInTransaction(), card.get("school_id", UUID.class));
          var key = card.get("generated_key", String.class);
          var number = card.get("number", String.class);
          var voided = "VOIDED".equals(card.get("status", String.class));
          // 作废证保留可下载，但重绘为带作废标注的版本，避免被当作有效证使用。
          byte[] bytes;
          if (voided) {
            var fields = new ArrayList<List<String>>();
            fields.add(List.of("学员姓名", card.get("student_name_snapshot", String.class)));
            fields.add(List.of("报名编号", enrollmentNo(card.get("enrollment_id", UUID.class))));
            fields.add(List.of("学校", card.get("school_name_snapshot", String.class)));
            fields.add(
                List.of(
                    "校区",
                    java.util.Objects.toString(
                        card.get("campus_name_snapshot", String.class), "")));
            var body =
                card.get("body_snapshot", String.class)
                    + "\n\n【本证已作废】作废原因："
                    + java.util.Objects.toString(card.get("void_reason", String.class), "");
            bytes =
                printer.renderNotice(
                    card.get("title_snapshot", String.class) + "（已作废）", number, fields, body);
          } else {
            if (key == null) throw new EnrollmentConflict("ATTENDANCE_CARD_FILE_UNAVAILABLE");
            bytes = documents.readPdf(key);
          }
          audit(
              verified,
              card.get("school_id", UUID.class),
              cardId,
              "ATTENDANCE_CARD_READ",
              card.get("status", String.class));
          return new CardDocument((voided ? "已作废-" : "") + number + ".pdf", bytes);
        });
  }

  @Override
  public AttendanceCardSummary voidCard(UUID cardId, VoidAttendanceCard input) {
    var reason = text(input == null ? null : input.reason(), 300);
    var actor = requireCardMaintain();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var card = requireCard(cardId);
          var school = card.get("school_id", UUID.class);
          var verified = lockAndAuthorize(actor, "ATTENDANCE_CARD_MAINTAIN", school);
          if ("VOIDED".equals(card.get("status", String.class)))
            throw new EnrollmentConflict("ATTENDANCE_CARD_ALREADY_VOIDED");
          sql.execute(
              "update enrollment.attendance_card set status='VOIDED',void_reason=?,voided_by=?,"
                  + "voided_at=CURRENT_TIMESTAMP where id=? and status='ISSUED'",
              reason,
              verified.accountId(),
              cardId);
          audit(
              verified,
              school,
              cardId,
              "ATTENDANCE_CARD_VOIDED",
              card.get("number", String.class) + "；" + reason);
          return cardView(
              sql.fetchOne("select * from enrollment.attendance_card where id=?", cardId));
        });
  }

  /** 听课证查看动作；字面量在校验点，便于权限目录门禁扫描。 */
  private Actor requireCardRead() {
    return actors.requireAction("ATTENDANCE_CARD_READ");
  }

  private Actor requireCardReadInTransaction() {
    return actors.requireActionInTransaction("ATTENDANCE_CARD_READ");
  }

  /** 听课证维护动作：模板保存/发布/预览、按报名生成、作废。 */
  private Actor requireCardMaintain() {
    return actors.requireAction("ATTENDANCE_CARD_MAINTAIN");
  }

  private Actor requireCardMaintainInTransaction() {
    return actors.requireActionInTransaction("ATTENDANCE_CARD_MAINTAIN");
  }

  private Actor lockAndAuthorize(Actor actor, String action, UUID school) {
    schools.lockTenant(actor.tenantId());
    var verified = actors.requireActionInTransaction(action);
    requireScope(verified, school);
    if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
    return verified;
  }

  private Actor requireCatalogActor(UUID schoolId) {
    for (var action : List.of("ATTENDANCE_CARD_MAINTAIN", "ATTENDANCE_CARD_READ")) {
      try {
        var actor = actors.requireAction(action);
        if (actor.schools().contains(schoolId)) return actor;
      } catch (AccessDeniedException ignored) {
        // 模板目录只读展示，持有任一相关动作即可打开。
      }
    }
    throw new AccessDeniedException("没有学校听课证模板权限");
  }

  private boolean hasActionInTransaction(String action, UUID school) {
    try {
      return actors.requireActionInTransaction(action).schools().contains(school);
    } catch (AccessDeniedException ignored) {
      return false;
    }
  }

  private void requireNameAvailable(UUID school, UUID campus, UUID templateId, String name) {
    var duplicate =
        campus == null
            ? sql.fetchOne(
                "select id from enrollment.attendance_card_template"
                    + " where school_id=? and campus_id is null and name=? and id<>?",
                school,
                name,
                templateId == null ? new UUID(0, 0) : templateId)
            : sql.fetchOne(
                "select id from enrollment.attendance_card_template"
                    + " where school_id=? and campus_id=? and name=? and id<>?",
                school,
                campus,
                name,
                templateId == null ? new UUID(0, 0) : templateId);
    if (duplicate != null) throw new EnrollmentConflict("TEMPLATE_NAME_TAKEN");
  }

  private void clearDefault(UUID school, UUID campus, UUID templateId, boolean isDefault) {
    if (!isDefault) return;
    if (campus == null)
      sql.execute(
          "update enrollment.attendance_card_template set is_default=false"
              + " where school_id=? and campus_id is null and is_default",
          school);
    else
      sql.execute(
          "update enrollment.attendance_card_template set is_default=false"
              + " where school_id=? and campus_id=? and is_default",
          school,
          campus);
  }

  private boolean sameVersion(
      UUID templateId, long revision, String name, String title, String body) {
    var row =
        sql.fetchOne(TEMPLATE_SELECT + " where c.id=? and v.revision=?", templateId, revision);
    return row != null
        && name.equals(row.get("name", String.class))
        && title.equals(row.get("title", String.class))
        && body.equals(row.get("body", String.class));
  }

  private CardTemplateVersion templateVersion(UUID templateId, long revision) {
    var row =
        sql.fetchOne(TEMPLATE_SELECT + " where c.id=? and v.revision=?", templateId, revision);
    if (row == null) throw new AccessDeniedException("听课证模板不存在或不可访问");
    return templateView(row);
  }

  private CardTemplateVersion templateView(Record row) {
    var campusId = row.get("campus_id", UUID.class);
    return new CardTemplateVersion(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        campusId,
        campusId == null ? null : campusName(campusId),
        row.get("name", String.class),
        row.get("revision", Long.class),
        row.get("title", String.class),
        row.get("body", String.class),
        row.get("status", String.class),
        campusId == null,
        row.get("active", Boolean.class));
  }

  private Record effectiveTemplate(UUID school, UUID campusId, UUID templateId, Long revision) {
    if (templateId != null) {
      var row =
          revision == null
              ? sql.fetchOne(
                  TEMPLATE_SELECT
                      + " where c.id=? and c.school_id=? and c.active and v.status='PUBLISHED'"
                      + " order by v.revision desc limit 1",
                  templateId,
                  school)
              : sql.fetchOne(
                  TEMPLATE_SELECT
                      + " where c.id=? and c.school_id=? and c.active and v.status='PUBLISHED'"
                      + " and v.revision=?",
                  templateId,
                  school,
                  revision);
      if (row == null) throw new EnrollmentConflict("TEMPLATE_NOT_PUBLISHED");
      var rowCampus = row.get("campus_id", UUID.class);
      if (rowCampus != null && !rowCampus.equals(campusId))
        throw new EnrollmentConflict("TEMPLATE_CAMPUS_NOT_APPLICABLE");
      return row;
    }
    var row =
        sql.fetchOne(
            TEMPLATE_SELECT
                + " where c.school_id=? and c.active and c.is_default and c.campus_id=?"
                + " and v.status='PUBLISHED' order by v.revision desc limit 1",
            school,
            campusId);
    if (row == null)
      row =
          sql.fetchOne(
              TEMPLATE_SELECT
                  + " where c.school_id=? and c.active and c.is_default and c.campus_id is null"
                  + " and v.status='PUBLISHED' order by v.revision desc limit 1",
              school);
    if (row == null) throw new EnrollmentConflict("ATTENDANCE_CARD_TEMPLATE_MISSING");
    return row;
  }

  private Map<String, String> cardValues(
      UUID tenantId, EnrollmentAccess.EnrollmentRef enrollment, String number, LocalDate issuedOn) {
    var info =
        sql.fetchOne(
            "select e.enrollment_no,e.curriculum_name,coalesce(e.approved_at,e.created_at)::date as valid_from"
                + " from enrollment.enrollment e where e.id=?",
            enrollment.id());
    var student = students.require(enrollment.studentId());
    var classRow =
        sql.fetchOne(
            "select c.name from teaching.enrollment_class ec"
                + " join teaching.class c on c.tenant_id=ec.tenant_id and c.id=ec.class_id"
                + " where ec.tenant_id=? and ec.enrollment_id=? and ec.active"
                + " order by c.name limit 1",
            tenantId,
            enrollment.id());
    var courses =
        sql.fetch(
                "select c.name from enrollment.enrollment_course ec"
                    + " join product.curriculum c on c.tenant_id=ec.tenant_id and c.id=ec.curriculum_id"
                    + " where ec.tenant_id=? and ec.enrollment_id=? order by c.name",
                tenantId,
                enrollment.id())
            .getValues("name", String.class);
    var courseName =
        courses.isEmpty()
            ? java.util.Objects.toString(info.get("curriculum_name", String.class), "")
            : String.join("、", courses);
    var values = new LinkedHashMap<String, String>();
    values.put("学员姓名", student.name());
    values.put("报名编号", java.util.Objects.toString(info.get("enrollment_no", String.class), ""));
    values.put("班级名称", classRow == null ? "" : classRow.get("name", String.class));
    values.put("课程名称", courseName);
    values.put("课时数", hours(enrollment.hours()));
    values.put("有效期起", java.util.Objects.toString(info.get("valid_from", LocalDate.class), ""));
    values.put("有效期止", enrollment.validUntil() == null ? "" : enrollment.validUntil().toString());
    values.put("校区", java.util.Objects.toString(campusName(enrollment.campusId()), ""));
    values.put("学校", schools.require(enrollment.schoolId()).name());
    values.put("听课证编号", number);
    values.put("签发日期", issuedOn.toString());
    return values;
  }

  private List<List<String>> previewFields(Map<String, String> values) {
    var fields = new ArrayList<List<String>>();
    fields.add(List.of("学员姓名", values.get("学员姓名")));
    fields.add(List.of("报名编号", values.get("报名编号")));
    fields.add(List.of("学校", values.get("学校")));
    fields.add(List.of("校区", values.get("校区")));
    return fields;
  }

  private static String renderTemplate(String body, Map<String, String> values) {
    var matcher = VARIABLE.matcher(body);
    var rendered = new StringBuffer();
    while (matcher.find()) {
      var value = values.get(matcher.group(1));
      if (value == null) throw new IllegalArgumentException("听课证模板包含未支持的变量：" + matcher.group(1));
      matcher.appendReplacement(rendered, Matcher.quoteReplacement(value));
    }
    matcher.appendTail(rendered);
    return rendered.toString();
  }

  private static void validateVariables(String body) {
    var matcher = VARIABLE.matcher(body);
    while (matcher.find())
      if (!VARIABLE_CODES.contains(matcher.group(1)))
        throw new IllegalArgumentException("听课证模板包含未支持的变量：" + matcher.group(1));
  }

  private String enrollmentNo(UUID enrollmentId) {
    var row =
        sql.fetchOne("select enrollment_no from enrollment.enrollment where id=?", enrollmentId);
    return row == null
        ? ""
        : java.util.Objects.toString(row.get("enrollment_no", String.class), "");
  }

  private String campusName(UUID campusId) {
    if (campusId == null) return null;
    var row =
        sql.fetchOne("select name from organization.unit where id=? and kind='CAMPUS'", campusId);
    return row == null ? null : row.get("name", String.class);
  }

  private Record requireCard(UUID id) {
    var row = sql.fetchOne("select * from enrollment.attendance_card where id=?", id);
    if (row == null) throw new AccessDeniedException("听课证不存在或不可访问");
    return row;
  }

  private AttendanceCardSummary cardView(Record row) {
    var validUntil = row.get("valid_until", LocalDate.class);
    return new AttendanceCardSummary(
        row.get("id", UUID.class),
        row.get("number", String.class),
        row.get("enrollment_id", UUID.class),
        row.get("template_id", UUID.class),
        row.get("template_revision", Long.class),
        row.get("template_name_snapshot", String.class),
        row.get("status", String.class),
        row.get("student_name_snapshot", String.class),
        row.get("class_name_snapshot", String.class),
        row.get("course_name_snapshot", String.class),
        hours(row.get("hours_snapshot", BigDecimal.class)),
        row.get("valid_from", LocalDate.class).toString(),
        validUntil == null ? null : validUntil.toString(),
        row.get("campus_name_snapshot", String.class),
        row.get("school_name_snapshot", String.class),
        row.get("issued_on", LocalDate.class).toString(),
        row.get("void_reason", String.class),
        row.get("generated_key") != null);
  }

  private void audit(Actor actor, UUID school, UUID id, String action, String detail) {
    documents.audit(actor.tenantId(), school, actor.accountId(), id, action, detail);
  }

  private static String hours(BigDecimal value) {
    return value == null ? "0" : value.stripTrailingZeros().toPlainString();
  }

  private static String hash(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }

  private static Map<String, String[]> variablesInOrder() {
    var map = new LinkedHashMap<String, String[]>();
    map.put("学员姓名", new String[] {"学员姓名", "张三"});
    map.put("报名编号", new String[] {"报名编号", "BM-2026-000001"});
    map.put("班级名称", new String[] {"班级名称", "春季数学提高班"});
    map.put("课程名称", new String[] {"课程名称", "初二数学"});
    map.put("课时数", new String[] {"课时数", "48"});
    map.put("有效期起", new String[] {"有效期起", "2026-02-10"});
    map.put("有效期止", new String[] {"有效期止", "2026-08-10"});
    map.put("校区", new String[] {"校区", "中心校区"});
    map.put("学校", new String[] {"学校", "示例培训学校"});
    map.put("听课证编号", new String[] {"听课证编号", "XKQ-S001~XQ01-2026-000001"});
    map.put("签发日期", new String[] {"签发日期", "2026-02-10"});
    return java.util.Collections.unmodifiableMap(map);
  }
}
