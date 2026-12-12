package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.PreparedStatement;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.enrollment.api.AttendanceCards;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.EnrollmentVersion;
import org.teraschool.enrollment.api.EnrollmentView;
import org.teraschool.platform.api.ObjectStorage;
import tools.jackson.databind.json.JsonMapper;

/** 听课证：学校默认与校区覆盖模板、发布快照、按报名签发、编号与作废重发。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AttendanceCardTest {
  static final ConcurrentMap<String, byte[]> DOCUMENTS = new ConcurrentHashMap<>();
  static final AtomicInteger SEQUENCE = new AtomicInteger();

  @TestConfiguration
  static class CardTestConfiguration {
    @Bean
    @Primary
    ObjectStorage cardTestStorage() {
      return new ObjectStorage() {
        @Override
        public boolean configured() {
          return true;
        }

        @Override
        public void put(String key, byte[] content, String contentType) {
          DOCUMENTS.put(key, content.clone());
        }

        @Override
        public byte[] get(String key) {
          var content = DOCUMENTS.get(key);
          if (content == null) throw new IllegalArgumentException("对象不存在");
          return content.clone();
        }

        @Override
        public void delete(String key) {
          DOCUMENTS.remove(key);
        }
      };
    }
  }

  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CAMPUS_B = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      CLERK = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      CARD_ADMIN = UUID.randomUUID(),
      OTHER_SCHOOL_TEMPLATE = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired EnrollmentCommands enrollmentCommands;
  @Autowired AttendanceCards cards;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "听课证机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,code)"
            + " values (?,?,?,'SCHOOL',?,'XXA'),(?,?,?,'SCHOOL',?,'XXB')",
        SCHOOL,
        TENANT,
        SCHOOL,
        "听课证学校甲",
        OTHER_SCHOOL,
        TENANT,
        OTHER_SCHOOL,
        "听课证学校乙");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name,code)"
            + " values (?,?,?,'CAMPUS',?,'ZXA'),(?,?,?,'CAMPUS',?,'ZXB')",
        CAMPUS,
        TENANT,
        SCHOOL,
        "听课证校区甲",
        CAMPUS_B,
        TENANT,
        SCHOOL,
        "听课证校区乙");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'听课证课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'听课证产品',1)",
        PRODUCT,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,1,'2026-01-01')",
        PRICE,
        TENANT,
        PRODUCT);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    var accounts =
        java.util.Map.of(
            CLERK,
            "card-clerk",
            APPROVER,
            "card-approver",
            READER,
            "card-reader",
            CARD_ADMIN,
            "card-admin");
    for (var entry : accounts.entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action : new String[] {"ENROLLMENT_READ", "ENROLLMENT_MAINTAIN"}) grant(CLERK, action);
    for (var action : new String[] {"ENROLLMENT_READ", "ENROLLMENT_APPROVE"})
      grant(APPROVER, action);
    for (var action : new String[] {"ENROLLMENT_READ", "ATTENDANCE_CARD_READ"})
      grant(READER, action);
    for (var action :
        new String[] {"ENROLLMENT_READ", "ATTENDANCE_CARD_READ", "ATTENDANCE_CARD_MAINTAIN"})
      grant(CARD_ADMIN, action);
    // 另一学校的已发布模板：用于证明模板严格按学校隔离。
    update(
        "insert into enrollment.attendance_card_template"
            + " (id,tenant_id,school_id,campus_id,name,is_default,active,created_by)"
            + " values (?,?,?,null,'外校模板',true,true,?)",
        OTHER_SCHOOL_TEMPLATE,
        TENANT,
        OTHER_SCHOOL,
        CARD_ADMIN);
    update(
        "insert into enrollment.attendance_card_template_version"
            + " (tenant_id,school_id,template_id,revision,title,body,status,created_by,published_by,published_at)"
            + " values (?,?,?,1,'听课证','外校 {{学员姓名}}','PUBLISHED',?,?,CURRENT_TIMESTAMP)",
        TENANT,
        OTHER_SCHOOL,
        OTHER_SCHOOL_TEMPLATE,
        CARD_ADMIN,
        CARD_ADMIN);
  }

  static void grant(UUID account, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        SCHOOL,
        action);
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, java.util.List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  /** 每个用例独立学员，避免报名编号与学员数据互相干扰。 */
  UUID freshStudent() throws Exception {
    var id = UUID.randomUUID();
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        id,
        TENANT,
        "S9" + id.toString().replace("-", "").substring(0, 6),
        "听课学员" + id.toString().substring(0, 4),
        "FEMALE",
        SCHOOL);
    return id;
  }

  EnrollmentView approvedEnrollment(UUID studentId, UUID campusId) {
    var created =
        asActor(
            CLERK,
            () ->
                enrollmentCommands.create(
                    new CreateEnrollment(
                        UUID.randomUUID(), studentId, PRICE, "2026-02-10", null, campusId, null)));
    return asActor(
        APPROVER,
        () -> enrollmentCommands.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  /** 报名加入一个已生效班级，用于验证班级名称快照。 */
  void bindClass(UUID enrollmentId, String className) throws Exception {
    var classId = UUID.randomUUID();
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        classId,
        TENANT,
        SCHOOL,
        CURRICULUM,
        className);
    EngineeringTest.activateTestClass(classId);
    update(
        "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active)"
            + " values (?,?,?,CURRENT_DATE,true)",
        TENANT,
        enrollmentId,
        classId);
  }

  String uniqueName(String prefix) {
    return prefix + SEQUENCE.incrementAndGet();
  }

  AttendanceCards.CardTemplateVersion publishedTemplate(
      String name, UUID campusId, boolean defaultTemplate, String body) {
    var templateId = UUID.randomUUID();
    var draft =
        asActor(
            CARD_ADMIN,
            () ->
                cards.saveTemplate(
                    SCHOOL,
                    new AttendanceCards.SaveCardTemplate(
                        templateId, 0L, name, campusId, defaultTemplate, true, "听课证", body)));
    return asActor(
        CARD_ADMIN,
        () ->
            cards.publishTemplate(
                SCHOOL, templateId, new AttendanceCards.PublishCardTemplate(draft.revision())));
  }

  static final String FULL_BODY =
      "学员：{{学员姓名}}；报名编号：{{报名编号}}；班级：{{班级名称}}；课程：{{课程名称}}；"
          + "课时：{{课时数}}；有效期：{{有效期起}} 至 {{有效期止}}；校区：{{校区}}；"
          + "学校：{{学校}}；听课证编号：{{听课证编号}}；签发日期：{{签发日期}}。";

  static String adminString(String text, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(text)) {
      bind(s, args);
      try (var r = s.executeQuery()) {
        return r.next() ? r.getString(1) : null;
      }
    }
  }

  static long adminLong(String text, Object... args) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement(text)) {
      bind(s, args);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  static void bind(PreparedStatement statement, Object[] args) throws Exception {
    for (var index = 0; index < args.length; index++) statement.setObject(index + 1, args[index]);
  }

  @Test
  void templateDraftPublishFlowValidatesVariablesAndFreezesRevision() throws Exception {
    var name = uniqueName("学校默认模板");
    var templateId = UUID.randomUUID();
    var draft =
        asActor(
            CARD_ADMIN,
            () ->
                cards.saveTemplate(
                    SCHOOL,
                    new AttendanceCards.SaveCardTemplate(
                        templateId, 0L, name, null, true, true, "听课证", FULL_BODY)));
    assertThat(draft.status()).isEqualTo("DRAFT");
    assertThat(draft.revision()).isEqualTo(1L);
    assertThat(draft.schoolDefault()).isTrue();
    // 未支持的变量直接拒绝，不落库。
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.saveTemplate(
                            SCHOOL,
                            new AttendanceCards.SaveCardTemplate(
                                UUID.randomUUID(),
                                0L,
                                uniqueName("非法模板"),
                                null,
                                false,
                                true,
                                "听课证",
                                "{{不存在的变量}}"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("未支持的变量");
    // 同范围重名被拒。
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.saveTemplate(
                            SCHOOL,
                            new AttendanceCards.SaveCardTemplate(
                                UUID.randomUUID(), 0L, name, null, false, true, "听课证", FULL_BODY))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("TEMPLATE_NAME_TAKEN");
    var published =
        asActor(
            CARD_ADMIN,
            () ->
                cards.publishTemplate(
                    SCHOOL, templateId, new AttendanceCards.PublishCardTemplate(1L)));
    assertThat(published.status()).isEqualTo("PUBLISHED");
    // 同一版本重复发布保持幂等，不产生新版本。
    var again =
        asActor(
            CARD_ADMIN,
            () ->
                cards.publishTemplate(
                    SCHOOL, templateId, new AttendanceCards.PublishCardTemplate(1L)));
    assertThat(again.status()).isEqualTo("PUBLISHED");
    assertThat(again.revision()).isEqualTo(1L);
    assertThat(
            adminLong(
                "select count(*) from enrollment.attendance_card_template_version where template_id=?",
                templateId))
        .isEqualTo(1);
    var catalog = asActor(CARD_ADMIN, () -> cards.templateCatalog(SCHOOL));
    assertThat(catalog.variables()).hasSize(11);
    assertThat(catalog.canMaintain()).isTrue();
    assertThat(catalog.campuses())
        .extracting(AttendanceCards.TemplateCampusOption::id)
        .contains(CAMPUS, CAMPUS_B);
    assertThat(catalog.templates())
        .anySatisfy(
            template -> {
              assertThat(template.templateId()).isEqualTo(templateId);
              assertThat(template.status()).isEqualTo("PUBLISHED");
              assertThat(template.schoolDefault()).isTrue();
            });
  }

  @Test
  void previewRendersVariablesWithEnrollmentDataWithoutIssuingNumber() throws Exception {
    var template = publishedTemplate(uniqueName("预览模板"), null, true, FULL_BODY);
    var enrollment = approvedEnrollment(freshStudent(), CAMPUS);
    var previewClassName = uniqueName("春季数学提高班");
    bindClass(enrollment.id(), previewClassName);
    var issuedBefore =
        adminLong(
            "select count(*) from organization.business_number_issued"
                + " where tenant_id=? and kind='ATTENDANCE_CARD'",
            TENANT);
    var preview =
        asActor(
            CARD_ADMIN,
            () ->
                cards.previewTemplate(
                    SCHOOL,
                    template.templateId(),
                    new AttendanceCards.CardPreviewRequest(
                        template.templateId(), template.revision(), enrollment.id())));
    assertThat(preview.content()).startsWith(new byte[] {'%', 'P', 'D', 'F'});
    assertThat(preview.fileName()).endsWith(".pdf");
    // 预览不落库、不占号。
    assertThat(
            adminLong(
                "select count(*) from enrollment.attendance_card where enrollment_id=?",
                enrollment.id()))
        .isZero();
    assertThat(
            adminLong(
                "select count(*) from organization.business_number_issued"
                    + " where tenant_id=? and kind='ATTENDANCE_CARD'",
                TENANT))
        .isEqualTo(issuedBefore);
    assertThat(
            adminLong(
                "select count(*) from audit.admission_event where object_id=?"
                    + " and action='ATTENDANCE_CARD_TEMPLATE_PREVIEWED'",
                template.templateId()))
        .isEqualTo(1);
    // 校区模板只能预览本校区报名。
    var campusTemplate = publishedTemplate(uniqueName("校区模板"), CAMPUS_B, false, FULL_BODY);
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.previewTemplate(
                            SCHOOL,
                            campusTemplate.templateId(),
                            new AttendanceCards.CardPreviewRequest(
                                campusTemplate.templateId(), 1L, enrollment.id()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("TEMPLATE_CAMPUS_NOT_APPLICABLE");
  }

  @Test
  void generateIssuesCampusScopedNumberAndFreezesSnapshots() throws Exception {
    publishedTemplate(uniqueName("签发模板"), null, true, FULL_BODY);
    var enrollment = approvedEnrollment(freshStudent(), CAMPUS);
    var className = uniqueName("春季数学提高班");
    bindClass(enrollment.id(), className);
    var card =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    enrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(UUID.randomUUID(), null, null)));
    assertThat(card.number()).matches("XKQ-XXA~ZXA-\\d{4}-\\d{6}");
    assertThat(card.status()).isEqualTo("ISSUED");
    assertThat(card.studentName()).startsWith("听课学员");
    assertThat(card.className()).isEqualTo(className);
    assertThat(card.courseName()).isEqualTo("听课证课程");
    assertThat(card.hours()).isEqualTo("10");
    assertThat(card.validFrom()).matches("\\d{4}-\\d{2}-\\d{2}");
    assertThat(card.campusName()).isEqualTo("听课证校区甲");
    assertThat(card.schoolName()).isEqualTo("听课证学校甲");
    assertThat(card.templateRevision()).isEqualTo(1L);
    assertThat(card.downloadable()).isTrue();
    var body =
        adminString("select body_snapshot from enrollment.attendance_card where id=?", card.id());
    assertThat(body).doesNotContain("{{");
    assertThat(body)
        .contains(card.studentName())
        .contains(card.number())
        .contains("听课证学校甲")
        .contains("听课证校区甲");
    var key =
        adminString("select generated_key from enrollment.attendance_card where id=?", card.id());
    assertThat(key).isNotNull();
    assertThat(DOCUMENTS).containsKey(key);
    assertThat(DOCUMENTS.get(key)).startsWith(new byte[] {'%', 'P', 'D', 'F'});
    assertThat(
            adminLong(
                "select count(*) from audit.admission_event where object_id=?"
                    + " and action='ATTENDANCE_CARD_GENERATED'",
                card.id()))
        .isEqualTo(1);
    var context = asActor(CARD_ADMIN, () -> cards.context(enrollment.id()));
    assertThat(context.canWrite()).isTrue();
    assertThat(context.enrollmentActive()).isTrue();
    assertThat(context.cards())
        .extracting(AttendanceCards.AttendanceCardSummary::id)
        .containsExactly(card.id());
    assertThat(context.templates())
        .extracting(AttendanceCards.CardTemplateVersion::status)
        .containsOnly("PUBLISHED");
  }

  @Test
  void repeatedGenerationReturnsIssuedCardWithoutAllocatingNewNumber() throws Exception {
    var template = publishedTemplate(uniqueName("幂等模板"), null, true, FULL_BODY);
    var enrollment = approvedEnrollment(freshStudent(), CAMPUS);
    var requestId = UUID.randomUUID();
    var first =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    enrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(requestId, null, null)));
    var sameRequest =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    enrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(requestId, null, null)));
    assertThat(sameRequest.id()).isEqualTo(first.id());
    assertThat(sameRequest.number()).isEqualTo(first.number());
    // 换一个请求标识再点一次仍返回已有有效证，不重复占号。
    var newRequest =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    enrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(UUID.randomUUID(), null, null)));
    assertThat(newRequest.id()).isEqualTo(first.id());
    assertThat(newRequest.number()).isEqualTo(first.number());
    assertThat(
            adminLong(
                "select count(*) from enrollment.attendance_card where enrollment_id=?",
                enrollment.id()))
        .isEqualTo(1);
    assertThat(
            adminLong(
                "select count(*) from organization.business_number_issued where source_id=?",
                first.id()))
        .isEqualTo(1);
    // 同一请求标识换模板属于幂等冲突。
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.generate(
                            enrollment.id(),
                            new AttendanceCards.CreateAttendanceCard(
                                requestId, template.templateId(), template.revision()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void voidRequiresReasonKeepsNumberAndAllowsReissue() throws Exception {
    publishedTemplate(uniqueName("作废模板"), null, true, FULL_BODY);
    var enrollment = approvedEnrollment(freshStudent(), CAMPUS);
    var card =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    enrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(UUID.randomUUID(), null, null)));
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () -> cards.voidCard(card.id(), new AttendanceCards.VoidAttendanceCard("   "))))
        .isInstanceOf(IllegalArgumentException.class);
    var voided =
        asActor(
            CARD_ADMIN,
            () -> cards.voidCard(card.id(), new AttendanceCards.VoidAttendanceCard("学员退班")));
    assertThat(voided.status()).isEqualTo("VOIDED");
    assertThat(voided.voidReason()).isEqualTo("学员退班");
    assertThat(voided.number()).isEqualTo(card.number());
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.voidCard(card.id(), new AttendanceCards.VoidAttendanceCard("重复作废"))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("ATTENDANCE_CARD_ALREADY_VOIDED");
    // 作废证保留可下载，但文件名与正文均标注已作废。
    var download = asActor(CARD_ADMIN, () -> cards.download(card.id()));
    assertThat(download.fileName()).startsWith("已作废-").endsWith(".pdf");
    assertThat(download.content()).startsWith(new byte[] {'%', 'P', 'D', 'F'});
    assertThat(
            adminLong(
                "select count(*) from audit.admission_event where object_id=? and action='ATTENDANCE_CARD_VOIDED'",
                card.id()))
        .isEqualTo(1);
    // 作废后可重发，新证使用新号，旧证留痕。
    var reissued =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    enrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(UUID.randomUUID(), null, null)));
    assertThat(reissued.id()).isNotEqualTo(card.id());
    assertThat(reissued.number()).isNotEqualTo(card.number());
    assertThat(
            adminLong(
                "select count(*) from enrollment.attendance_card where enrollment_id=?",
                enrollment.id()))
        .isEqualTo(2);
    assertThat(
            adminLong(
                "select count(*) from enrollment.attendance_card where id=? and status='VOIDED'",
                card.id()))
        .isEqualTo(1);
  }

  @Test
  void campusTemplateOverridesSchoolDefaultAndIsolatesOtherCampus() throws Exception {
    var schoolTemplate = publishedTemplate(uniqueName("学校默认"), null, true, "学校 {{学校}}；校区 {{校区}}");
    var campusTemplate = publishedTemplate(uniqueName("校区覆盖"), CAMPUS_B, true, "校区覆盖 {{校区}}");
    var campusEnrollment = approvedEnrollment(freshStudent(), CAMPUS);
    var campusBEnrollment = approvedEnrollment(freshStudent(), CAMPUS_B);
    var schoolCard =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    campusEnrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(UUID.randomUUID(), null, null)));
    assertThat(schoolCard.templateName()).isEqualTo(schoolTemplate.name());
    var campusBCard =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    campusBEnrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(UUID.randomUUID(), null, null)));
    assertThat(campusBCard.templateName()).isEqualTo(campusTemplate.name());
    assertThat(campusBCard.campusName()).isEqualTo("听课证校区乙");
    // 校级默认模板适用于任意校区；校区覆盖模板只适用于本校区。
    var explicitEnrollment = approvedEnrollment(freshStudent(), CAMPUS);
    var explicit =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    explicitEnrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(
                        UUID.randomUUID(),
                        schoolTemplate.templateId(),
                        schoolTemplate.revision())));
    assertThat(explicit.templateName()).isEqualTo(schoolTemplate.name());
    var mismatchedEnrollment = approvedEnrollment(freshStudent(), CAMPUS);
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.generate(
                            mismatchedEnrollment.id(),
                            new AttendanceCards.CreateAttendanceCard(
                                UUID.randomUUID(),
                                campusTemplate.templateId(),
                                campusTemplate.revision()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("TEMPLATE_CAMPUS_NOT_APPLICABLE");
  }

  @Test
  void crossSchoolOrInactiveTemplateCannotBeUsed() throws Exception {
    publishedTemplate(uniqueName("本校模板"), null, true, FULL_BODY);
    var enrollment = approvedEnrollment(freshStudent(), CAMPUS);
    // 外校模板不能被本校报名使用。
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.generate(
                            enrollment.id(),
                            new AttendanceCards.CreateAttendanceCard(
                                UUID.randomUUID(), OTHER_SCHOOL_TEMPLATE, null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("TEMPLATE_NOT_PUBLISHED");
    // 没有外校权限时连模板目录都读不到。
    assertThatThrownBy(() -> asActor(CARD_ADMIN, () -> cards.templateCatalog(OTHER_SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    // 停用模板不能签发。
    var inactive = publishedTemplate(uniqueName("停用模板"), null, false, FULL_BODY);
    update(
        "update enrollment.attendance_card_template set active=false where id=?",
        inactive.templateId());
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.generate(
                            enrollment.id(),
                            new AttendanceCards.CreateAttendanceCard(
                                UUID.randomUUID(), inactive.templateId(), inactive.revision()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("TEMPLATE_NOT_PUBLISHED");
  }

  @Test
  void readOnlyAccountCannotMaintainOrIssue() throws Exception {
    publishedTemplate(uniqueName("只读模板"), null, true, FULL_BODY);
    var enrollment = approvedEnrollment(freshStudent(), CAMPUS);
    var context = asActor(READER, () -> cards.context(enrollment.id()));
    assertThat(context.canWrite()).isFalse();
    assertThat(context.templates()).isNotEmpty();
    var catalog = asActor(READER, () -> cards.templateCatalog(SCHOOL));
    assertThat(catalog.canMaintain()).isFalse();
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        cards.saveTemplate(
                            SCHOOL,
                            new AttendanceCards.SaveCardTemplate(
                                UUID.randomUUID(),
                                0L,
                                uniqueName("只读非法模板"),
                                null,
                                false,
                                true,
                                "听课证",
                                FULL_BODY))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        cards.generate(
                            enrollment.id(),
                            new AttendanceCards.CreateAttendanceCard(
                                UUID.randomUUID(), null, null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var card =
        asActor(
            CARD_ADMIN,
            () ->
                cards.generate(
                    enrollment.id(),
                    new AttendanceCards.CreateAttendanceCard(UUID.randomUUID(), null, null)));
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        cards.voidCard(card.id(), new AttendanceCards.VoidAttendanceCard("越权作废"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void pendingOrCampuslessEnrollmentCannotBeIssued() throws Exception {
    publishedTemplate(uniqueName("前置校验模板"), null, true, FULL_BODY);
    var pending =
        asActor(
            CLERK,
            () ->
                enrollmentCommands.create(
                    new CreateEnrollment(
                        UUID.randomUUID(),
                        freshStudentUnchecked(),
                        PRICE,
                        "2026-02-10",
                        null,
                        CAMPUS,
                        null)));
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.generate(
                            pending.id(),
                            new AttendanceCards.CreateAttendanceCard(
                                UUID.randomUUID(), null, null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("ATTENDANCE_CARD_ENROLLMENT_NOT_ACTIVE");
    var campusless = approvedEnrollment(freshStudent(), null);
    assertThatThrownBy(
            () ->
                asActor(
                    CARD_ADMIN,
                    () ->
                        cards.generate(
                            campusless.id(),
                            new AttendanceCards.CreateAttendanceCard(
                                UUID.randomUUID(), null, null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessageContaining("ATTENDANCE_CARD_CAMPUS_REQUIRED");
  }

  UUID freshStudentUnchecked() {
    try {
      return freshStudent();
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  @Test
  void httpEndpointsExposeVariablesTemplatesIssuanceAndFile() throws Exception {
    publishedTemplate(uniqueName("接口模板"), null, true, FULL_BODY);
    var enrollment = approvedEnrollment(freshStudent(), CAMPUS);
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    var csrf = json.readTree(get(client, "/api/session/csrf").body());
    assertThat(
            post(
                    client,
                    "/api/session/login",
                    "username=card-admin&password=" + PASSWORD,
                    csrf.get("token").asText())
                .statusCode())
        .isEqualTo(204);
    var token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var variables = get(client, "/api/enrollment/attendance-card-variables");
    assertThat(variables.statusCode()).isEqualTo(200);
    assertThat(json.readTree(variables.body()).get("variables").size()).isEqualTo(11);
    var catalog = get(client, "/api/enrollment/attendance-card-templates?school=" + SCHOOL);
    assertThat(catalog.statusCode()).isEqualTo(200);
    assertThat(json.readTree(catalog.body()).get("canMaintain").asBoolean()).isTrue();
    var context =
        get(client, "/api/enrollment/enrollments/" + enrollment.id() + "/attendance-cards");
    assertThat(context.statusCode()).isEqualTo(200);
    var generateBody =
        json.writeValueAsString(
            new AttendanceCards.CreateAttendanceCard(UUID.randomUUID(), null, null));
    var generated =
        post(
            client,
            "/api/enrollment/enrollments/" + enrollment.id() + "/attendance-cards",
            generateBody,
            token);
    assertThat(generated.statusCode()).isEqualTo(200);
    var cardId = json.readTree(generated.body()).get("id").asText();
    var file =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + port
                            + "/api/enrollment/attendance-cards/"
                            + cardId
                            + "/file"))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());
    assertThat(file.statusCode()).isEqualTo(200);
    assertThat(file.headers().firstValue("content-type").orElse("")).contains("application/pdf");
    assertThat(file.body()).startsWith(new byte[] {'%', 'P', 'D', 'F'});
    // 作废原因必填；请求体缺少原因时 400。
    assertThat(
            post(
                    client,
                    "/api/enrollment/attendance-cards/" + cardId + "/void",
                    "{\"reason\":\"\"}",
                    token)
                .statusCode())
        .isEqualTo(400);
    assertThat(
            post(
                    client,
                    "/api/enrollment/attendance-cards/" + cardId + "/void",
                    "{\"reason\":\"接口作废\"}",
                    token)
                .statusCode())
        .isEqualTo(200);
    // 只有查看权限的账号不能签发。
    var reader =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var readerCsrf = json.readTree(get(reader, "/api/session/csrf").body());
    assertThat(
            post(
                    reader,
                    "/api/session/login",
                    "username=card-reader&password=" + PASSWORD,
                    readerCsrf.get("token").asText())
                .statusCode())
        .isEqualTo(204);
    var readerToken = json.readTree(get(reader, "/api/session/csrf").body()).get("token").asText();
    var denied =
        post(
            reader,
            "/api/enrollment/enrollments/" + enrollment.id() + "/attendance-cards",
            generateBody,
            readerToken);
    assertThat(denied.statusCode()).isEqualTo(403);
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> post(HttpClient client, String path, String body, String token)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header(
                "Content-Type",
                path.endsWith("login") ? "application/x-www-form-urlencoded" : "application/json");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
