package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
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
import org.teraschool.enrollment.api.*;
import org.teraschool.funds.api.*;
import org.teraschool.platform.api.ObjectStorage;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/** 报名与收款：价格快照、审核权限、收款与分配守恒、撤销、并发与第二入口。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EnrollmentAndReceiptTest {
  static final ConcurrentMap<String, byte[]> DOCUMENTS = new ConcurrentHashMap<>();

  @AfterEach
  void removeReceiptDictionaryFixtures() throws Exception {
    update(
        "delete from organization.dictionary_item where tenant_id=? and school_id=?"
            + " and ((dictionary_code='PAYMENT_METHOD' and item_code='CASH')"
            + " or (dictionary_code='AMOUNT_TYPE' and item_code='UNSPECIFIED'))",
        TENANT,
        SCHOOL);
  }

  @TestConfiguration
  static class ContractTestConfiguration {
    @Bean
    @Primary
    ObjectStorage contractTestStorage() {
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
      OTHER_TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      CLERK = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      TEMPLATE_ADMIN = UUID.randomUUID(),
      BANK_ACCOUNT = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @LocalServerPort int port;
  @Autowired EnrollmentCommands enrollmentCommands;
  @Autowired EnrollmentQueries enrollmentQueries;
  @Autowired FundsCommands fundsCommands;
  @Autowired FundsQueries fundsQueries;
  @Autowired org.teraschool.finance.api.FinancialReportQueries financialReports;
  @Autowired AdmissionPolicy admissionPolicies;
  @Autowired AdmissionGate admissionGate;
  @Autowired EnrollmentContracts contracts;
  @Autowired FormalReceipts formalReceipts;
  @Autowired org.jooq.DSLContext sql;
  @Autowired TenantTransactions tx;
  @Autowired EnrollmentInsights insights;
  @Autowired WorkbenchService workbench;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update(
        "insert into identity.tenant(id,name) values (?,?),(?,?)",
        TENANT,
        "报名机构甲",
        OTHER_TENANT,
        "报名机构乙");
    for (var id : new UUID[] {SCHOOL, OTHER_SCHOOL})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          id,
          TENANT,
          id,
          id.equals(SCHOOL) ? "报名学校甲" : "报名学校乙");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS',?)",
        CAMPUS,
        TENANT,
        SCHOOL,
        "报名校区甲");
    update(
        "insert into funds.school_bank_account"
            + " (id,tenant_id,school_id,account_name,bank_name,account_number,currency,is_default,status)"
            + " values (?,?,?,'报名学校甲','中国银行','6222000000000001','CNY',true,'ACTIVE')",
        BANK_ACCOUNT,
        TENANT,
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'报名课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'报名产品',1)",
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
    for (var entry :
        Map.of(
                CLERK,
                "enrollment-clerk",
                APPROVER,
                "enrollment-approver",
                READER,
                "enrollment-reader",
                TEMPLATE_ADMIN,
                "contract-template-admin")
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "ENROLLMENT_MAINTAIN",
          "CONTRACT_USE",
          "CONTRACT_PRINT",
          "CONTRACT_BATCH_PRINT",
          "FUNDS_READ",
          "FUNDS_RECEIPT",
          "FUNDS_ALLOCATE"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          CLERK,
          SCHOOL,
          action);
    for (var action : new String[] {"ENROLLMENT_READ", "ENROLLMENT_APPROVE"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          APPROVER,
          SCHOOL,
          action);
    for (var action : new String[] {"ENROLLMENT_READ", "FUNDS_READ"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          READER,
          SCHOOL,
          action);
    for (var action :
        new String[] {
          "ENROLLMENT_READ",
          "CONTRACT_TEMPLATE_EDIT",
          "CONTRACT_TEMPLATE_PREVIEW",
          "CONTRACT_TEMPLATE_PUBLISH",
          "ADMISSION_POLICY_MANAGE"
        })
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          TEMPLATE_ADMIN,
          SCHOOL,
          action);
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  /** 每个用例使用独立学员，账户余额互不影响。 */
  UUID freshStudent() {
    var id = UUID.randomUUID();
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
          id,
          TENANT,
          "S9" + id.toString().replace("-", "").substring(0, 6),
          "报名学员" + id.toString().substring(0, 4),
          "FEMALE",
          SCHOOL);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return id;
  }

  EnrollmentView enroll(UUID studentId) {
    return asActor(
        CLERK,
        () ->
            enrollmentCommands.create(
                new CreateEnrollment(UUID.randomUUID(), studentId, PRICE, "2026-02-10")));
  }

  EnrollmentView approvedEnrollment(UUID studentId) {
    var created = enroll(studentId);
    return asActor(
        APPROVER,
        () -> enrollmentCommands.approve(created.id(), new EnrollmentVersion(created.version())));
  }

  @Test
  void contractDraftPreviewPublishAndUseHaveSeparatePermissionsAndFrozenSnapshots()
      throws Exception {
    var studentId = freshStudent();
    var enrollment = approvedEnrollment(studentId);
    var schoolParty =
        asActor(
            TEMPLATE_ADMIN,
            () ->
                contracts.updateSigningParty(
                    SCHOOL,
                    SCHOOL,
                    new EnrollmentContracts.SaveContractSigningParty(
                        signingPartyVersion(SCHOOL), "报名签约中心甲", false)));
    assertThat(schoolParty.displayName()).isEqualTo("报名签约中心甲");
    var campusParty =
        asActor(
            TEMPLATE_ADMIN,
            () ->
                contracts.updateSigningParty(
                    SCHOOL,
                    CAMPUS,
                    new EnrollmentContracts.SaveContractSigningParty(
                        signingPartyVersion(CAMPUS), "报名校区主体甲", false)));
    assertThat(campusParty.inherited()).isFalse();
    update("update enrollment.enrollment set campus_id=? where id=?", CAMPUS, enrollment.id());
    var templateId = UUID.randomUUID();
    var draft =
        asActor(
            TEMPLATE_ADMIN,
            () ->
                contracts.saveTemplateDraft(
                    SCHOOL,
                    new EnrollmentContracts.SaveContractTemplateDraft(
                        templateId,
                        0L,
                        "标准培训合同",
                        "培训服务合同",
                        "学员：{{student.name}}；学校：{{school.name}}；签约主体：{{signingParty}}；编号：{{contract.number}}",
                        true,
                        List.of(),
                        true,
                        List.of(),
                        "STANDARD")));
    assertThat(draft.status()).isEqualTo("DRAFT");
    assertThat(draft.revision()).isEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    TEMPLATE_ADMIN,
                    () ->
                        contracts.generate(
                            enrollment.id(),
                            new EnrollmentContracts.CreateContract(
                                UUID.randomUUID(), List.of(enrollment.id()), templateId, 1L))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var preview =
        asActor(
            TEMPLATE_ADMIN,
            () ->
                contracts.previewTemplate(
                    SCHOOL,
                    new EnrollmentContracts.ContractTemplatePreviewRequest(
                        templateId, 1L, enrollment.id(), List.of(enrollment.id()))));
    assertThat(preview.content()).startsWith(new byte[] {'%', 'P', 'D', 'F'});

    var published =
        asActor(
            TEMPLATE_ADMIN,
            () ->
                contracts.publishTemplate(
                    SCHOOL,
                    templateId,
                    new EnrollmentContracts.PublishContractTemplateVersion(1L)));
    assertThat(published.status()).isEqualTo("PUBLISHED");

    var context = asActor(CLERK, () -> contracts.context(enrollment.id()));
    assertThat(context.canWrite()).isTrue();
    assertThat(context.templates()).extracting("id").contains(templateId);
    assertThatThrownBy(() -> asActor(CLERK, () -> contracts.templateCatalog(SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var issued =
        asActor(
            CLERK,
            () ->
                contracts.generate(
                    enrollment.id(),
                    new EnrollmentContracts.CreateContract(
                        UUID.randomUUID(), List.of(enrollment.id()), templateId, 1L)));
    var frozenBytes = asActor(CLERK, () -> contracts.download(issued.id(), false).content());
    var snapshot =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select template_id,template_revision,signing_party_snapshot,student_name_snapshot"
                        + ",campus_id,campus_name_snapshot from enrollment.contract where id=?",
                    issued.id()));
    assertThat(snapshot.get("template_id", UUID.class)).isEqualTo(templateId);
    assertThat(snapshot.get("template_revision", Long.class)).isEqualTo(1L);
    assertThat(snapshot.get("campus_id", UUID.class)).isEqualTo(CAMPUS);
    assertThat(snapshot.get("campus_name_snapshot", String.class)).isEqualTo("报名校区甲");
    assertThat(snapshot.get("signing_party_snapshot", String.class)).isEqualTo("报名校区主体甲");
    assertThat(snapshot.get("student_name_snapshot", String.class))
        .isEqualTo(enrollment.studentName());

    var restoredCampusParty =
        asActor(
            TEMPLATE_ADMIN,
            () ->
                contracts.updateSigningParty(
                    SCHOOL,
                    CAMPUS,
                    new EnrollmentContracts.SaveContractSigningParty(
                        campusParty.version(), "", true)));
    assertThat(restoredCampusParty.inherited()).isTrue();
    assertThat(restoredCampusParty.displayName()).isEqualTo("报名签约中心甲");

    asActor(
        TEMPLATE_ADMIN,
        () ->
            contracts.saveTemplateDraft(
                SCHOOL,
                new EnrollmentContracts.SaveContractTemplateDraft(
                    templateId,
                    1L,
                    "标准培训合同",
                    "培训服务合同新版",
                    "新版本正文",
                    true,
                    List.of(),
                    true,
                    List.of(),
                    null)));
    asActor(
        TEMPLATE_ADMIN,
        () ->
            contracts.publishTemplate(
                SCHOOL, templateId, new EnrollmentContracts.PublishContractTemplateVersion(2L)));
    assertThat(asActor(CLERK, () -> contracts.download(issued.id(), false).content()))
        .isEqualTo(frozenBytes);
  }

  @Test
  void receiptTemplateCampusOverridePreviewAndIssuedOriginalAreFrozen() throws Exception {
    var studentId = freshStudent();
    var enrollment = approvedEnrollment(studentId);
    update("update enrollment.enrollment set campus_id=? where id=?", CAMPUS, enrollment.id());
    asActor(
        TEMPLATE_ADMIN,
        () ->
            contracts.updateSigningParty(
                SCHOOL,
                SCHOOL,
                new EnrollmentContracts.SaveContractSigningParty(
                    signingPartyVersion(SCHOOL), "收据签约主体甲", false)));

    var initial = asActor(TEMPLATE_ADMIN, () -> formalReceipts.catalog(SCHOOL));
    assertThat(initial.school().revision()).isZero();
    assertThat(initial.campuses()).extracting("unitId").contains(CAMPUS);
    asActor(
        TEMPLATE_ADMIN,
        () ->
            formalReceipts.publish(
                SCHOOL,
                SCHOOL,
                new FormalReceipts.PublishReceiptTemplateVersion(
                    0L, "学校收据", "400-100-1000", "学校收款说明", false, true, null)));
    var campusTemplate =
        asActor(
            TEMPLATE_ADMIN,
            () ->
                formalReceipts.publish(
                    SCHOOL,
                    CAMPUS,
                    new FormalReceipts.PublishReceiptTemplateVersion(
                        0L, "甲校区收据", "400-200-2000", "校区收费说明", false, false, "甲校区收款主体")));
    assertThat(campusTemplate.revision()).isEqualTo(1L);
    var preview =
        asActor(
            TEMPLATE_ADMIN,
            () ->
                formalReceipts.preview(
                    SCHOOL,
                    CAMPUS,
                    new FormalReceipts.PreviewReceiptTemplate(
                        "预览校区收据", "400-200-2000", "预览说明", false, false, "甲校区收款主体")));
    assertThat(preview.content()).startsWith(new byte[] {'%', 'P', 'D', 'F'});

    var receipt =
        asActor(
            CLERK,
            () ->
                fundsCommands.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(),
                        SCHOOL,
                        studentId,
                        "50",
                        "BANK",
                        "2026-02-10",
                        "TUITION",
                        enrollment.id(),
                        BANK_ACCOUNT,
                        null,
                        null)));
    var issued = asActor(CLERK, () -> formalReceipts.issueReceipt(receipt.id()));
    assertThat(issued.number()).isNotBlank();
    var original = asActor(CLERK, () -> formalReceipts.download(receipt.id(), false).content());
    var voided =
        asActor(
            CLERK,
            () ->
                fundsCommands.voidReceipt(
                    receipt.id(), new FundsVersion(receipt.version(), "收据模板录入错误")));
    assertThat(voided.status()).isEqualTo("VOIDED");
    assertThat(asActor(CLERK, () -> formalReceipts.download(receipt.id(), false).content()))
        .isEqualTo(original);
    var snapshot =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select template_unit_id,template_revision,campus_id,campus_name_snapshot,"
                        + "signing_party_snapshot from funds.formal_document where receipt_id=?",
                    receipt.id()));
    assertThat(snapshot.get("template_unit_id", UUID.class)).isEqualTo(CAMPUS);
    assertThat(snapshot.get("template_revision", Long.class)).isEqualTo(1L);
    assertThat(snapshot.get("campus_id", UUID.class)).isEqualTo(CAMPUS);
    assertThat(snapshot.get("campus_name_snapshot", String.class)).isEqualTo("报名校区甲");
    assertThat(snapshot.get("signing_party_snapshot", String.class)).isEqualTo("甲校区收款主体");

    asActor(
        TEMPLATE_ADMIN,
        () ->
            formalReceipts.publish(
                SCHOOL,
                CAMPUS,
                new FormalReceipts.PublishReceiptTemplateVersion(
                    1L, "甲校区收据新版", "400-300-3000", "更新说明", false, false, "新版收款主体")));
    assertThat(asActor(CLERK, () -> formalReceipts.download(receipt.id(), false).content()))
        .isEqualTo(original);

    var schoolReceipt =
        asActor(
            CLERK,
            () ->
                fundsCommands.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(), SCHOOL, freshStudent(), "20", "CASH", "2026-02-10")));
    asActor(CLERK, () -> formalReceipts.issueReceipt(schoolReceipt.id()));
    var schoolSnapshot =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select template_unit_id,signing_party_snapshot,campus_id"
                        + " from funds.formal_document where receipt_id=?",
                    schoolReceipt.id()));
    assertThat(schoolSnapshot.get("template_unit_id", UUID.class)).isEqualTo(SCHOOL);
    assertThat(schoolSnapshot.get("signing_party_snapshot", String.class)).isEqualTo("收据签约主体甲");
    assertThat(schoolSnapshot.get("campus_id", UUID.class)).isNull();

    asActor(
        TEMPLATE_ADMIN,
        () ->
            formalReceipts.publish(
                SCHOOL,
                SCHOOL,
                new FormalReceipts.PublishReceiptTemplateVersion(
                    1L, "自定义学校收据", "学校联系方式", "学校说明", false, false, "自定义收款主体")));
    asActor(
        TEMPLATE_ADMIN,
        () ->
            formalReceipts.publish(
                SCHOOL, new FormalReceipts.PublishReceiptTemplate(2L, "旧接口更新标题", "旧接口更新说明")));
    var updatedSchoolTemplate =
        asActor(TEMPLATE_ADMIN, () -> formalReceipts.catalog(SCHOOL)).school();
    assertThat(updatedSchoolTemplate.contact()).isEqualTo("学校联系方式");
    assertThat(updatedSchoolTemplate.inheritContractParty()).isFalse();
    assertThat(updatedSchoolTemplate.signingParty()).isEqualTo("自定义收款主体");

    var inactiveCampus = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'CAMPUS','已停用历史校区')",
        inactiveCampus,
        TENANT,
        SCHOOL);
    var historicalStudent = freshStudent();
    var historicalEnrollment = approvedEnrollment(historicalStudent);
    update(
        "update enrollment.enrollment set campus_id=? where id=?",
        inactiveCampus,
        historicalEnrollment.id());
    update("update organization.unit set active=false where id=?", inactiveCampus);
    var historicalReceipt =
        asActor(
            CLERK,
            () ->
                fundsCommands.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(),
                        SCHOOL,
                        historicalStudent,
                        "30",
                        "BANK",
                        "2026-02-10",
                        "TUITION",
                        historicalEnrollment.id(),
                        BANK_ACCOUNT,
                        null,
                        null)));
    assertThat(asActor(CLERK, () -> formalReceipts.issueReceipt(historicalReceipt.id())).number())
        .isNotBlank();
    var historicalSnapshot =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select template_unit_id,campus_id,campus_name_snapshot"
                        + " from funds.formal_document where receipt_id=?",
                    historicalReceipt.id()));
    assertThat(historicalSnapshot.get("template_unit_id", UUID.class)).isEqualTo(SCHOOL);
    assertThat(historicalSnapshot.get("campus_id", UUID.class)).isEqualTo(inactiveCampus);
    assertThat(historicalSnapshot.get("campus_name_snapshot", String.class)).isEqualTo("已停用历史校区");
  }

  @Test
  void retryReturnsFrozenBundleAfterCompositionChangesAndPriceRetires() throws Exception {
    var student = freshStudent();
    var secondary = UUID.randomUUID();
    var replacement = UUID.randomUUID();
    var bundle = UUID.randomUUID();
    var price = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'组合课二'),(?,?,?,'组合课三')",
        secondary,
        TENANT,
        SCHOOL,
        replacement,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'冻结组合产品',2)",
        bundle,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',1000.00,10.00,0,2,'2026-01-01')",
        price,
        TENANT,
        bundle);
    update(
        "insert into product.product_composition(tenant_id,product_id,curriculum_id,hours)"
            + " values (?,?,?,4),(?,?,?,6)",
        TENANT,
        bundle,
        CURRICULUM,
        TENANT,
        bundle,
        secondary);
    var day = "2026-02-10";
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        enrollmentCommands.create(
                            new CreateEnrollment(UUID.randomUUID(), student, price, day))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("PRICE_COURSE_SNAPSHOT_REQUIRED");
    update(
        "insert into product.price_course(tenant_id,price_version_id,position,curriculum_id,curriculum_name,hours,amount)"
            + " values (?,?,1,?,'报名课程',4,400),(?,?,2,?,'组合课二',6,600)",
        TENANT,
        price,
        CURRICULUM,
        TENANT,
        price,
        secondary);
    var lines =
        List.of(
            new CourseLine(CURRICULUM, "4.00", "400.00"),
            new CourseLine(secondary, "6.00", "600.00"));
    var request = new CreateEnrollment(UUID.randomUUID(), student, price, day, lines);
    var original = asActor(CLERK, () -> enrollmentCommands.create(request));

    update(
        "update product.product_composition set curriculum_id=? where product_id=? and curriculum_id=?",
        replacement,
        bundle,
        secondary);
    var secondRequest = new CreateEnrollment(UUID.randomUUID(), student, price, day);
    var second = asActor(CLERK, () -> enrollmentCommands.create(secondRequest));
    assertThat(second.courses()).containsExactlyElementsOf(original.courses());
    var changed =
        List.of(
            new CourseLine(CURRICULUM, "4.00", "400.00"),
            new CourseLine(replacement, "6.00", "600.00"));
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        enrollmentCommands.create(
                            new CreateEnrollment(UUID.randomUUID(), student, price, day, changed))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("PRODUCT_COURSE_MISMATCH");
    update("update product.price_version set status='RETIRED' where id=?", price);

    var retry = asActor(CLERK, () -> enrollmentCommands.create(request));
    assertThat(retry.id()).isEqualTo(original.id());
    assertThat(original.enrollmentNo()).matches("EN-2026-\\d{6}");
    assertThat(retry.enrollmentNo()).isEqualTo(original.enrollmentNo());
    assertThat(retry.courses()).containsExactlyElementsOf(original.courses());
    assertThat(retry.courses())
        .extracting(CourseView::curriculumId)
        .containsExactlyInAnyOrder(CURRICULUM, secondary);
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        enrollmentCommands.create(
                            new CreateEnrollment(UUID.randomUUID(), student, price, day, lines))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("PRICE_VERSION_NOT_SELLABLE");
  }

  @Test
  void collectionAndReceiptReviewFollowTheStudentsSchoolPolicy() throws Exception {
    var strictActor = UUID.randomUUID();
    var strictStudent = UUID.randomUUID();
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        strictActor,
        TENANT,
        "strict-receipt-" + strictActor,
        encoder.encode(PASSWORD));
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,?,?)",
        strictStudent,
        TENANT,
        "STRICT01",
        "签约规则样本",
        "UNKNOWN",
        OTHER_SCHOOL);
    for (var action :
        List.of("ADMISSION_POLICY_MANAGE", "ENROLLMENT_READ", "FUNDS_RECEIPT", "FUNDS_READ"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          strictActor,
          OTHER_SCHOOL,
          action);
    var current =
        asActor(
            strictActor,
            () ->
                admissionPolicies.update(
                    OTHER_SCHOOL,
                    new AdmissionPolicy.AdmissionPolicyUpdate(0L, false, false, true, List.of())));
    var deposit =
        new CreateReceipt(
            UUID.randomUUID(),
            OTHER_SCHOOL,
            strictStudent,
            "100",
            "CASH",
            "2026-02-10",
            "DEPOSIT",
            null);
    var tuition =
        new CreateReceipt(
            UUID.randomUUID(),
            OTHER_SCHOOL,
            strictStudent,
            "150",
            "CASH",
            "2026-02-10",
            "TUITION",
            null);
    assertThatThrownBy(() -> asActor(strictActor, () -> fundsCommands.createReceipt(deposit)))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SIGNED_CONTRACT_REQUIRED");
    assertThat(asActor(strictActor, () -> fundsCommands.createReceipt(tuition)).purpose())
        .isEqualTo("TUITION");

    asActor(
        strictActor,
        () ->
            admissionPolicies.update(
                OTHER_SCHOOL,
                new AdmissionPolicy.AdmissionPolicyUpdate(
                    current.version(), true, true, true, List.of())));
    assertThatThrownBy(
            () ->
                asActor(
                    strictActor,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(),
                                OTHER_SCHOOL,
                                strictStudent,
                                "200",
                                "CASH",
                                "2026-02-10",
                                "TUITION",
                                null))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("SIGNED_CONTRACT_REQUIRED");
    var confirmed = asActor(strictActor, () -> fundsCommands.createReceipt(deposit));
    assertThat(asActor(strictActor, () -> fundsCommands.createReceipt(deposit)).id())
        .isEqualTo(confirmed.id());
    assertThatThrownBy(
            () -> asActor(strictActor, () -> formalReceipts.issueReceipt(confirmed.id())))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_REVIEW_REQUIRED");
    assertThatThrownBy(() -> asActor(strictActor, () -> formalReceipts.review(confirmed.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(CLERK, () -> formalReceipts.receipt(confirmed.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var other =
        asActor(
            CLERK,
            () ->
                fundsCommands.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(), SCHOOL, freshStudent(), "20", "CASH", "2026-02-10")));
    assertThat(other.purpose()).isEqualTo("UNSPECIFIED");
  }

  Receipt receipt(UUID studentId, String amount) {
    return asActor(
        CLERK,
        () ->
            fundsCommands.createReceipt(
                new CreateReceipt(
                    UUID.randomUUID(), SCHOOL, studentId, amount, "CASH", "2026-02-10")));
  }

  long signingPartyVersion(UUID unitId) {
    var row =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select version from enrollment.contract_signing_party where unit_id=?",
                    unitId));
    return row == null ? 0L : row.get("version", Long.class);
  }

  Allocation allocate(UUID receiptId, UUID enrollmentId, String amount) {
    return asActor(
        CLERK, () -> fundsCommands.allocate(new AllocateReceipt(receiptId, enrollmentId, amount)));
  }

  long countAudit(String table, UUID resource) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select count(*) from " + table + " where resource_id=?")) {
      s.setObject(1, resource);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  @Test
  void enrollmentFreezesPriceAndCreatesReceivable() throws Exception {
    var student = freshStudent();
    var input = new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-02-10");
    var created = asActor(CLERK, () -> enrollmentCommands.create(input));
    assertThat(created.price()).isEqualTo("1000.00");
    assertThat(created.hours()).isEqualTo("10.00");
    assertThat(created.netAmount()).isEqualTo("1000.00");
    assertThat(created.status()).isEqualTo("PENDING_AUDIT");
    assertThat(created.productName()).isEqualTo("报名产品");
    assertThat(created.enrollmentNo()).matches("EN-2026-\\d{6}");
    assertThat(asActor(CLERK, () -> enrollmentCommands.create(input)).id()).isEqualTo(created.id());
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        enrollmentCommands.create(
                            new CreateEnrollment(input.requestId(), student, PRICE, "2026-03-11"))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(countAudit("audit.enrollment_event", created.id())).isEqualTo(1);
  }

  @Test
  void serviceFeeOnlyEnrollmentHasNoCourseRowsAndBalancesOnlyTheFee() throws Exception {
    var student = freshStudent();
    var productId = UUID.randomUUID();
    var priceId = UUID.randomUUID();
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?, '纯服务费报名产品',1)",
        productId,
        TENANT,
        SCHOOL,
        CURRICULUM);
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + "service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,1,'PUBLISHED',0,0,120,1,'2026-01-01')",
        priceId,
        TENANT,
        productId);

    var enrollment =
        asActor(
            CLERK,
            () ->
                enrollmentCommands.create(
                    new CreateEnrollment(UUID.randomUUID(), student, priceId, "2026-02-10")));
    assertThat(enrollment.price()).isEqualTo("0.00");
    assertThat(enrollment.hours()).isEqualTo("0.00");
    assertThat(enrollment.serviceFee()).isEqualTo("120.00");
    assertThat(enrollment.netAmount()).isEqualTo("120.00");
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) as n from enrollment.enrollment_course where enrollment_id=?",
                            enrollment.id())
                        .get("n", Long.class)))
        .isZero();

    var approved =
        asActor(
            APPROVER,
            () ->
                enrollmentCommands.approve(
                    enrollment.id(), new EnrollmentVersion(enrollment.version())));
    var receipt = receipt(student, "120.00");
    var allocation = allocate(receipt.id(), approved.id(), "120.00");
    assertThat(allocation.amount()).isEqualTo("120.00");
  }

  @Test
  void unsellablePriceAndWindowRejected() throws Exception {
    var student = freshStudent();
    var draftPrice = UUID.randomUUID();
    update(
        "insert into product.price_version(id,tenant_id,product_id,version_no,status,price,hours,"
            + " service_fee,settlement_mode,effective_from)"
            + " values (?,?,?,2,'DRAFT',1100.00,10.00,0,1,'2026-01-01')",
        draftPrice,
        TENANT,
        PRODUCT);
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        enrollmentCommands.create(
                            new CreateEnrollment(
                                UUID.randomUUID(), student, draftPrice, "2026-02-10"))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("PRICE_VERSION_NOT_SELLABLE");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        enrollmentCommands.create(
                            new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2025-12-31"))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("PRICE_VERSION_NOT_SELLABLE");
  }

  @Test
  void approveNeedsSeparatePermissionAndVersion() {
    var created = enroll(freshStudent());
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        enrollmentCommands.approve(
                            created.id(), new EnrollmentVersion(created.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    APPROVER,
                    () -> enrollmentCommands.approve(created.id(), new EnrollmentVersion(99L))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("VERSION_CONFLICT");
    var approved =
        asActor(
            APPROVER,
            () ->
                enrollmentCommands.approve(created.id(), new EnrollmentVersion(created.version())));
    assertThat(approved.status()).isEqualTo("ACTIVE");
    assertThatThrownBy(
            () ->
                asActor(
                    APPROVER,
                    () ->
                        enrollmentCommands.approve(
                            approved.id(), new EnrollmentVersion(approved.version()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("ENROLLMENT_NOT_PENDING");
  }

  @Test
  void receiptThenAllocationReachesStageS2() throws Exception {
    var student = freshStudent();
    var enrollment = approvedEnrollment(student);
    var receipt = receipt(student, "1000");
    assertThat(receipt.amount()).isEqualTo("1000.00");
    assertThat(receipt.availableAmount()).isEqualTo("1000.00");
    assertThat(asActor(READER, () -> fundsQueries.balance(student)).total()).isEqualTo("1000.00");
    var allocation = allocate(receipt.id(), enrollment.id(), "1000");
    assertThat(allocation.amount()).isEqualTo("1000.00");
    assertThat(asActor(READER, () -> fundsQueries.outstanding(enrollment.id()))).isEqualTo("0.00");
    assertThat(asActor(READER, () -> fundsQueries.balance(student)).total()).isEqualTo("0.00");
    assertThat(countAudit("audit.funds_event", receipt.id())).isEqualTo(1);
    assertThat(countAudit("audit.funds_event", allocation.id())).isEqualTo(1);
  }

  @Test
  void allocationCannotExceedReceiptOrOutstanding() {
    var student = freshStudent();
    var enrollment = approvedEnrollment(student);
    var small = receipt(student, "500");
    assertThatThrownBy(() -> allocate(small.id(), enrollment.id(), "600"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_INSUFFICIENT");
    var big = receipt(student, "1500");
    assertThatThrownBy(() -> allocate(big.id(), enrollment.id(), "1200"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("ENROLLMENT_OVERPAID");
    assertThat(allocate(big.id(), enrollment.id(), "1000").amount()).isEqualTo("1000.00");
  }

  @Test
  void allocationRequiresApprovedEnrollment() {
    var student = freshStudent();
    var pending = enroll(student);
    var receipt = receipt(student, "1000");
    assertThatThrownBy(() -> allocate(receipt.id(), pending.id(), "100"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("ENROLLMENT_NOT_ACTIVE");
  }

  @Test
  void allocationRequiresSameStudent() {
    var enrollment = approvedEnrollment(freshStudent());
    var otherStudentReceipt = receipt(freshStudent(), "1000");
    assertThatThrownBy(() -> allocate(otherStudentReceipt.id(), enrollment.id(), "100"))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("STUDENT_MISMATCH");
  }

  @Test
  void releaseFreesReceiptAndEnrollment() {
    var student = freshStudent();
    var enrollment = approvedEnrollment(student);
    var receipt = receipt(student, "1000");
    var allocation = allocate(receipt.id(), enrollment.id(), "1000");
    assertThat(asActor(READER, () -> fundsQueries.outstanding(enrollment.id()))).isEqualTo("0.00");
    var released = asActor(CLERK, () -> fundsCommands.releaseAllocation(allocation.id()));
    assertThat(released.status()).isEqualTo("RELEASED");
    assertThat(asActor(READER, () -> fundsQueries.outstanding(enrollment.id())))
        .isEqualTo("1000.00");
    var refreshed = asActor(READER, () -> fundsQueries.receipts(student));
    assertThat(
            refreshed.stream()
                .filter(item -> item.id().equals(receipt.id()))
                .findFirst()
                .orElseThrow()
                .availableAmount())
        .isEqualTo("1000.00");
  }

  @Test
  void voidReceiptOnlyWhenNothingAllocated() {
    var student = freshStudent();
    var enrollment = approvedEnrollment(student);
    var receipt = receipt(student, "1000");
    var allocation = allocate(receipt.id(), enrollment.id(), "1000");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        fundsCommands.voidReceipt(
                            receipt.id(), new FundsVersion(receipt.version()))))
        .isInstanceOf(FundsConflict.class)
        .hasMessage("RECEIPT_HAS_ALLOCATIONS");
    asActor(CLERK, () -> fundsCommands.releaseAllocation(allocation.id()));
    var voided =
        asActor(
            CLERK,
            () -> fundsCommands.voidReceipt(receipt.id(), new FundsVersion(receipt.version())));
    assertThat(voided.status()).isEqualTo("VOIDED");
    assertThat(voided.availableAmount()).isEqualTo("0.00");
    var history = asActor(READER, () -> fundsQueries.receipts(student)).getFirst();
    assertThat(history.amount()).isEqualTo(receipt.amount());
    assertThat(history.availableAmount()).isEqualTo("0.00");
    assertThat(asActor(READER, () -> fundsQueries.balance(student)).total()).isEqualTo("0.00");
    assertThat(asActor(READER, () -> fundsQueries.outstanding(enrollment.id())))
        .isEqualTo("1000.00");
  }

  @Test
  void receiptRetryIsIdempotent() throws Exception {
    var input =
        new CreateReceipt(
            UUID.randomUUID(),
            SCHOOL,
            freshStudent(),
            "300",
            "BANK",
            "2026-02-11",
            null,
            null,
            BANK_ACCOUNT,
            null,
            null);
    var first = asActor(CLERK, () -> fundsCommands.createReceipt(input));
    assertThat(asActor(CLERK, () -> fundsCommands.createReceipt(input)).id()).isEqualTo(first.id());
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select count(*) from funds.account_entry where source_id=?")) {
      s.setObject(1, first.id());
      var r = s.executeQuery();
      r.next();
      assertThat(r.getLong(1)).isEqualTo(1);
    }
  }

  @Test
  void amountTypeRoleScopeFiltersReceiptReadsAndBlocksOutOfRangeWrites() throws Exception {
    var student = freshStudent();
    var reportDay = "2026-02-10";
    var deposit =
        asActor(
            CLERK,
            () ->
                fundsCommands.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(),
                        SCHOOL,
                        student,
                        "30",
                        "CASH",
                        reportDay,
                        "DEPOSIT",
                        null)));
    var tuition =
        asActor(
            CLERK,
            () ->
                fundsCommands.createReceipt(
                    new CreateReceipt(
                        UUID.randomUUID(),
                        SCHOOL,
                        student,
                        "70",
                        "CASH",
                        reportDay,
                        "TUITION",
                        null)));

    var scopedReader = UUID.randomUUID();
    var scopedClerk = UUID.randomUUID();
    var role = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?),(?,?,?,?)",
        scopedReader,
        TENANT,
        "amount-scope-reader-" + scopedReader,
        "unused",
        scopedClerk,
        TENANT,
        "amount-scope-clerk-" + scopedClerk,
        "unused");
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        role,
        TENANT,
        "AMOUNT_SCOPE_" + role.toString().replace("-", "").substring(0, 12),
        "收款金额类型范围");
    for (var action :
        List.of(
            "FUNDS_READ",
            "RECEIPTS_EXPORT",
            "FUNDS_RECEIPT",
            "FUNDS_ALLOCATE",
            "ENROLLMENT_READ",
            "TEACHING_READ"))
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,'ALLOW')",
          TENANT,
          role,
          action);
    for (var account : List.of(scopedReader, scopedClerk))
      update(
          "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
          TENANT,
          account,
          role,
          SCHOOL);
    for (var access : List.of("READ", "MAINTAIN")) {
      update(
          "insert into identity.role_amount_type_scope(tenant_id,role_id,school_id,access_level,scope_mode)"
              + " values (?,?,?,?,'SELECTED')",
          TENANT,
          role,
          SCHOOL,
          access);
      update(
          "insert into identity.role_amount_type_member(tenant_id,role_id,school_id,access_level,item_code)"
              + " values (?,?,?,?,'TUITION')",
          TENANT,
          role,
          SCHOOL,
          access);
    }

    var visible = asActor(scopedReader, () -> fundsQueries.receipts(student));
    assertThat(visible).extracting(Receipt::id).containsExactly(tuition.id());
    var exported =
        asActor(scopedReader, () -> fundsQueries.exportReceiptsCsv(SCHOOL, reportDay, reportDay));
    var studentRows =
        exported
            .lines()
            .filter(line -> line.contains("报名学员" + student.toString().substring(0, 4)))
            .toList();
    assertThat(studentRows)
        .hasSize(1)
        .allSatisfy(line -> assertThat(line).contains("70.00").doesNotContain("30.00"));
    var visibleDaily =
        asActor(
            scopedReader, () -> financialReports.receiptDailyTotals(SCHOOL, reportDay, reportDay));
    assertThat(visibleDaily)
        .extracting(org.teraschool.finance.api.ReceiptDailyTotal::purpose)
        .contains("TUITION")
        .allMatch("TUITION"::equals);
    var visibleConfirmed =
        visibleDaily.stream().filter(item -> item.status().equals("CONFIRMED")).toList();
    var expectedConfirmedAmount =
        visibleConfirmed.stream()
            .map(item -> new java.math.BigDecimal(item.grossAmount()))
            .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add)
            .setScale(2)
            .toPlainString();
    var overview = asActor(scopedReader, () -> financialReports.dailyOverview(SCHOOL, reportDay));
    assertThat(overview.confirmedReceiptCount())
        .isEqualTo(
            visibleConfirmed.stream()
                .mapToLong(org.teraschool.finance.api.ReceiptDailyTotal::receiptCount)
                .sum());
    assertThat(overview.confirmedReceiptAmount()).isEqualTo(expectedConfirmedAmount);
    assertThatThrownBy(() -> asActor(scopedReader, () -> fundsQueries.balance(student)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    scopedClerk,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(),
                                SCHOOL,
                                student,
                                "20",
                                "CASH",
                                "2026-02-11",
                                "DEPOSIT",
                                null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    scopedClerk,
                    () ->
                        fundsCommands.voidReceipt(
                            deposit.id(), new FundsVersion(deposit.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var enrollment = approvedEnrollment(student);
    assertThatThrownBy(
            () ->
                asActor(
                    scopedClerk,
                    () ->
                        fundsCommands.allocate(
                            new AllocateReceipt(deposit.id(), enrollment.id(), "10"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var allocation =
        asActor(
            scopedClerk,
            () -> fundsCommands.allocate(new AllocateReceipt(tuition.id(), enrollment.id(), "10")));
    assertThat(asActor(scopedReader, () -> fundsQueries.allocations(enrollment.id())))
        .extracting(Allocation::id)
        .containsExactly(allocation.id());
  }

  @Test
  void receiptDictionaryLabelsAreSnapshottedAndInactiveTypesCannotBeUsed() throws Exception {
    var student = freshStudent();
    update(
        "insert into organization.dictionary_item(tenant_id,school_id,dictionary_code,item_code,label)"
            + " values (?,?,'PAYMENT_METHOD','CASH','现金收款'),"
            + " (?,?,'AMOUNT_TYPE','UNSPECIFIED','预收款')",
        TENANT,
        SCHOOL,
        TENANT,
        SCHOOL);

    var created = receipt(student, "50");
    assertThat(created.methodLabel()).isEqualTo("现金收款");
    assertThat(created.purposeLabel()).isEqualTo("预收款");

    update(
        "update organization.dictionary_item set label=case item_code "
            + "when 'CASH' then '现金方式' else '普通预收' end, active=false "
            + "where tenant_id=? and school_id=? and dictionary_code in ('PAYMENT_METHOD','AMOUNT_TYPE')",
        TENANT,
        SCHOOL);
    var historical = asActor(CLERK, () -> fundsQueries.receipts(student)).getFirst();
    assertThat(historical.methodLabel()).isEqualTo("现金收款");
    assertThat(historical.purposeLabel()).isEqualTo("预收款");

    update(
        "update organization.dictionary_item set active=true where tenant_id=? and school_id=? "
            + "and dictionary_code='PAYMENT_METHOD' and item_code='CASH'",
        TENANT,
        SCHOOL);
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(), SCHOOL, student, "25", "CASH", "2026-02-12"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("金额类型已停用，请重新选择");

    update(
        "update organization.dictionary_item set active=true where tenant_id=? and school_id=? "
            + "and dictionary_code='AMOUNT_TYPE' and item_code='UNSPECIFIED'",
        TENANT,
        SCHOOL);
    update(
        "update organization.dictionary_item set active=false where tenant_id=? and school_id=? "
            + "and dictionary_code='PAYMENT_METHOD' and item_code='CASH'",
        TENANT,
        SCHOOL);
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(), SCHOOL, student, "25", "CASH", "2026-02-12"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("收款方式已停用，请重新选择");
  }

  @Test
  void concurrentAllocationsNeverDoubleSpend() throws Exception {
    var student = freshStudent();
    var enrollment = approvedEnrollment(student);
    var receipt = receipt(student, "1000");
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<String> job =
          () -> {
            barrier.await(10, TimeUnit.SECONDS);
            try {
              allocate(receipt.id(), enrollment.id(), "600");
              return "OK";
            } catch (FundsConflict conflict) {
              return conflict.code();
            }
          };
      var a = pool.submit(job);
      var b = pool.submit(job);
      var results = List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
      // 两个请求都超不出不变量：恰好一个成功，另一个按先命中的规则被拒。
      assertThat(results).contains("OK");
      assertThat(results.stream().filter(value -> !value.equals("OK")).findFirst().orElseThrow())
          .isIn("RECEIPT_INSUFFICIENT", "ENROLLMENT_OVERPAID");
      assertThat(asActor(READER, () -> fundsQueries.balance(student)).total()).isEqualTo("400.00");
    }
  }

  @Test
  void readerCannotMoveMoney() {
    var student = freshStudent();
    var enrollment = approvedEnrollment(student);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        fundsCommands.createReceipt(
                            new CreateReceipt(
                                UUID.randomUUID(), SCHOOL, student, "100", "CASH", "2026-02-10"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var receipt = receipt(student, "1000");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        fundsCommands.allocate(
                            new AllocateReceipt(receipt.id(), enrollment.id(), "100"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void tenantAdmissionDefaultsInheritOnlyWhereSchoolHasNoOverride() throws Exception {
    var tenant = UUID.randomUUID();
    var firstSchool = UUID.randomUUID();
    var secondSchool = UUID.randomUUID();
    var fullAdmin = UUID.randomUUID();
    var partialAdmin = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,?)", tenant, "租户默认规则样本");
    for (var school : List.of(firstSchool, secondSchool))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name)"
              + " values (?,?,?,'SCHOOL',?)",
          school,
          tenant,
          school,
          "租户默认样本学校");
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var account : List.of(fullAdmin, partialAdmin))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          tenant,
          "admission-defaults-" + account,
          encoder.encode(PASSWORD));
    for (var school : List.of(firstSchool, secondSchool))
      for (var action : List.of("ADMISSION_POLICY_MANAGE", "ENROLLMENT_READ"))
        update(
            "insert into identity.account_permission"
                + "(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
            tenant,
            fullAdmin,
            school,
            action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'ADMISSION_POLICY_MANAGE','ALLOW')",
        tenant,
        partialAdmin,
        firstSchool);

    var schoolOverride =
        asActor(
            fullAdmin,
            () ->
                admissionPolicies.update(
                    firstSchool,
                    new AdmissionPolicy.AdmissionPolicyUpdate(0L, false, true, false, List.of())));
    var tenantUpdate =
        new AdmissionPolicy.AdmissionPolicyUpdate(
            0L,
            true,
            false,
            true,
            List.of(
                new AdmissionPolicy.PaymentGateRule(
                    "GROUP", AdmissionGate.Checkpoint.HOLD, "PARTIAL", null)),
            true);
    var impact = asActor(fullAdmin, () -> admissionPolicies.previewTenantDefaults(tenantUpdate));
    assertThat(impact.affectedSchools())
        .extracting(AdmissionPolicy.SchoolImpact::id)
        .containsExactlyInAnyOrder(firstSchool, secondSchool);
    assertThat(impact.changedSettings()).contains("收据审核", "各阶段付款门槛", "消费服务费退款");
    var defaults = asActor(fullAdmin, () -> admissionPolicies.updateTenantDefaults(tenantUpdate));

    assertThat(schoolOverride.policySource()).isEqualTo("学校覆盖");
    assertThat(defaults.tenantVersion()).isEqualTo(1);
    var stillOverridden = asActor(fullAdmin, () -> admissionPolicies.policy(firstSchool));
    assertThat(stillOverridden.depositBeforeSign()).isFalse();
    assertThat(stillOverridden.tuitionRequiresSigned()).isTrue();
    assertThat(stillOverridden.policySource()).isEqualTo("学校覆盖");
    assertThat(
            asActor(
                fullAdmin,
                () -> tx.execute(tenant, () -> admissionGate.receiptNeedsReview(firstSchool))))
        .isFalse();
    var inherited = asActor(fullAdmin, () -> admissionPolicies.policy(secondSchool));
    assertThat(inherited.depositBeforeSign()).isTrue();
    assertThat(inherited.receiptRequiresReview()).isTrue();
    assertThat(inherited.policySource()).isEqualTo("租户默认");
    assertThat(inherited.paymentGateSource()).isEqualTo("租户默认");
    assertThat(inherited.gates()).hasSize(1);
    assertThat(inherited.blockConsumedServiceFeeRefund()).isTrue();
    assertThat(inherited.serviceFeeRefundSource()).isEqualTo("租户默认");
    assertThat(
            asActor(
                fullAdmin,
                () ->
                    tx.execute(
                        tenant, () -> admissionGate.blocksConsumedServiceFeeRefund(secondSchool))))
        .isTrue();

    var reset =
        asActor(
            fullAdmin,
            () -> admissionPolicies.inheritTenantDefaults(firstSchool, schoolOverride.version()));
    assertThat(reset.policySource()).isEqualTo("租户默认");
    assertThat(reset.depositBeforeSign()).isTrue();
    assertThat(reset.gates()).hasSize(1);
    assertThat(reset.blockConsumedServiceFeeRefund()).isTrue();
    var schoolHistory = asActor(fullAdmin, () -> admissionPolicies.history(firstSchool));
    assertThat(schoolHistory)
        .extracting(AdmissionPolicy.AdmissionPolicyVersion::version)
        .containsExactly(2L, 1L);
    var restoredSchool =
        asActor(
            fullAdmin,
            () ->
                admissionPolicies.restore(firstSchool, schoolHistory.get(1).id(), reset.version()));
    assertThat(restoredSchool.version()).isEqualTo(3);
    assertThat(restoredSchool.policySource()).isEqualTo("学校覆盖");
    assertThat(restoredSchool.depositBeforeSign()).isFalse();
    var schoolRestore = asActor(fullAdmin, () -> admissionPolicies.history(firstSchool).getFirst());
    assertThat(schoolRestore.action()).isEqualTo("RESTORE");
    assertThat(schoolRestore.restoredFrom()).isEqualTo(schoolHistory.get(1).id());

    asActor(
        fullAdmin,
        () ->
            admissionPolicies.updateTenantDefaults(
                new AdmissionPolicy.AdmissionPolicyUpdate(1L, false, false, false, List.of())));
    var tenantHistory = asActor(fullAdmin, admissionPolicies::tenantHistory);
    assertThat(tenantHistory)
        .extracting(AdmissionPolicy.AdmissionPolicyVersion::version)
        .containsExactly(2L, 1L);
    var restoredTenant =
        asActor(fullAdmin, () -> admissionPolicies.restoreTenant(tenantHistory.get(1).id(), 2L));
    assertThat(restoredTenant.version()).isEqualTo(3);
    assertThat(restoredTenant.depositBeforeSign()).isTrue();
    var tenantRestore = asActor(fullAdmin, () -> admissionPolicies.tenantHistory().getFirst());
    assertThat(tenantRestore.action()).isEqualTo("RESTORE");
    assertThat(tenantRestore.restoredFrom()).isEqualTo(tenantHistory.get(1).id());
    assertThatThrownBy(() -> asActor(partialAdmin, () -> admissionPolicies.tenantDefaults()))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("维护租户默认规则需要覆盖租户内全部学校");
  }

  @Test
  void crossTenantWriteRejectedByRls() {
    assertThatThrownBy(
            () ->
                tx.execute(
                    OTHER_TENANT,
                    () ->
                        sql.execute(
                            "insert into funds.receipt(tenant_id,school_id,student_id,amount,method,occurred_on)"
                                + " values (?,?,?,10.00,'CASH','2026-02-10')",
                            TENANT,
                            SCHOOL,
                            UUID.randomUUID())))
        .satisfies(
            error -> {
              Throwable cause = error;
              while (cause.getCause() != null) cause = cause.getCause();
              assertThat(cause).isInstanceOf(java.sql.SQLException.class);
              assertThat(((java.sql.SQLException) cause).getSQLState()).isEqualTo("42501");
            });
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

  @Test
  void httpSecondEntryKeepsAmountsAsStrings() throws Exception {
    var student = freshStudent();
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
                    "username=enrollment-clerk&password=" + PASSWORD,
                    csrf.get("token").asText())
                .statusCode())
        .isEqualTo(204);
    var token = json.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    var enrollmentBody =
        json.writeValueAsString(
            new CreateEnrollment(UUID.randomUUID(), student, PRICE, "2026-04-01"));
    var created = post(client, "/api/enrollment/enrollments", enrollmentBody, token);
    assertThat(created.statusCode()).isEqualTo(201);
    var view = json.readTree(created.body());
    assertThat(view.get("price").isTextual()).isTrue();
    assertThat(view.get("netAmount").asText()).isEqualTo("1000.00");
    var id = UUID.fromString(view.get("id").asText());
    // 只有登记权限的账号不能审核。
    assertThat(
            post(
                    client,
                    "/api/enrollment/enrollments/" + id + "/approve",
                    "{\"expectedVersion\":0}",
                    token)
                .statusCode())
        .isEqualTo(403);
    var receiptBody =
        json.writeValueAsString(
            new CreateReceipt(UUID.randomUUID(), SCHOOL, student, "1000", "CASH", "2026-04-01"));
    var receipt = post(client, "/api/funds/receipts", receiptBody, token);
    assertThat(receipt.statusCode()).isEqualTo(201);
    assertThat(json.readTree(receipt.body()).get("amount").asText()).isEqualTo("1000.00");
    var balance = get(client, "/api/funds/balance?studentId=" + student);
    assertThat(balance.statusCode()).isEqualTo(200);
    assertThat(json.readTree(balance.body()).get("total").isTextual()).isTrue();
  }

  @Test
  void contractPrintRegistersFormalCopiesAndKeepsIdempotency() throws Exception {
    var studentId = freshStudent();
    var enrollment = approvedEnrollment(studentId);
    var templateId = UUID.randomUUID();
    asActor(
        TEMPLATE_ADMIN,
        () ->
            contracts.saveTemplateDraft(
                SCHOOL,
                new EnrollmentContracts.SaveContractTemplateDraft(
                    templateId,
                    0L,
                    "正式交付合同",
                    "培训服务合同",
                    "正式版正文",
                    true,
                    List.of(),
                    true,
                    List.of(),
                    "FORMAL")));
    asActor(
        TEMPLATE_ADMIN,
        () ->
            contracts.publishTemplate(
                SCHOOL, templateId, new EnrollmentContracts.PublishContractTemplateVersion(1L)));
    var issued =
        asActor(
            CLERK,
            () ->
                contracts.generate(
                    enrollment.id(),
                    new EnrollmentContracts.CreateContract(
                        UUID.randomUUID(), List.of(enrollment.id()), templateId, 1L)));
    assertThat(issued.layout()).isEqualTo("FORMAL");
    var requestId = UUID.randomUUID();
    var printed =
        asActor(
            CLERK,
            () ->
                contracts.recordPrint(
                    issued.id(),
                    new EnrollmentContracts.RecordContractPrint(requestId, 2, "报名签约中心")));
    assertThat(printed.copies()).isEqualTo(2);
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        contracts.recordPrint(
                            issued.id(),
                            new EnrollmentContracts.RecordContractPrint(
                                UUID.randomUUID(), 1, "遗失补打"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(printed.layout()).isEqualTo("FORMAL");
    assertThat(printed.printedBy()).isEqualTo("enrollment-clerk");
    assertThat(
            asActor(
                    CLERK,
                    () ->
                        contracts.recordPrint(
                            issued.id(),
                            new EnrollmentContracts.RecordContractPrint(requestId, 2, "报名签约中心")))
                .id())
        .isEqualTo(printed.id());
    assertThat(asActor(CLERK, () -> contracts.prints(issued.id()))).hasSize(1);
    var counted =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select print_count,last_printed_at from enrollment.contract where id=?",
                    issued.id()));
    assertThat(counted.get("print_count", Integer.class)).isEqualTo(2);
    assertThat(counted.get("last_printed_at", java.time.OffsetDateTime.class)).isNotNull();
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        contracts.recordPrint(
                            issued.id(),
                            new EnrollmentContracts.RecordContractPrint(
                                UUID.randomUUID(), 0, "错误份数"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("打印份数须在 1 至 20 之间");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        contracts.recordPrint(
                            issued.id(),
                            new EnrollmentContracts.RecordContractPrint(
                                UUID.randomUUID(), 1, "越权打印"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void feeBreakdownKeepsCourseFeeAndBalanceApartFromLegacyTotal() throws Exception {
    var studentId = freshStudent();
    var enrollment = approvedEnrollment(studentId);
    var receipt = receipt(studentId, "300");
    allocate(receipt.id(), enrollment.id(), "300");
    var fee = asActor(CLERK, () -> insights.feeBreakdown(enrollment.id()));
    assertThat(fee.enrollmentNo()).isEqualTo(enrollment.enrollmentNo());
    assertThat(fee.courses()).hasSize(1);
    assertThat(fee.courses().get(0).courseName()).isEqualTo("报名课程");
    assertThat(fee.courseAmount()).isEqualTo("1000.00");
    assertThat(fee.serviceFeeAmount()).isEqualTo("0.00");
    assertThat(fee.receivableAmount()).isEqualTo("1000.00");
    assertThat(fee.paidAmount()).isEqualTo("300.00");
    assertThat(fee.balanceAmount()).isEqualTo("700.00");
    assertThat(fee.legacyMappingNote()).contains("旧系统").contains("课程明细");
    var csv = asActor(CLERK, () -> insights.feeBreakdownCsv(SCHOOL));
    assertThat(csv).startsWith("报名编号,学员,商品,课程金额,服务费,附加费,优惠,应收,已收,余额\n");
    assertThat(csv).contains(enrollment.enrollmentNo());
    var exported =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select count(*) as total from audit.query_event"
                        + " where school_id=? and actor_id=? and domain='ENROLLMENT_FEE'",
                    SCHOOL,
                    CLERK));
    assertThat(exported.get("total", Long.class)).isEqualTo(1L);
    assertThatThrownBy(() -> asActor(CLERK, () -> insights.feeBreakdown(UUID.randomUUID())))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void enrollmentTraceChainsLifecycleEventsAndAuditsExport() throws Exception {
    var studentId = freshStudent();
    var enrollment = approvedEnrollment(studentId);
    var receipt = receipt(studentId, "200");
    allocate(receipt.id(), enrollment.id(), "200");
    var trace = asActor(CLERK, () -> insights.trace(enrollment.id(), "", ""));
    assertThat(trace.events())
        .extracting("action")
        .contains("ENROLLMENT_CREATED", "RECEIPT_CONFIRMED", "ALLOCATION_CREATED");
    assertThat(trace.events()).extracting("category").contains("报名", "资金");
    assertThat(trace.events().get(0).happenedAt()).isNotBlank();
    var csv = asActor(CLERK, () -> insights.traceCsv(enrollment.id(), "", ""));
    assertThat(csv).startsWith("时间,分类,动作,说明,明细,操作人\n").contains("报名创建");
    var exported =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select count(*) as total from audit.query_event"
                        + " where domain='ENROLLMENT_TRACE' and actor_id=?",
                    CLERK));
    assertThat(exported.get("total", Long.class)).isEqualTo(1L);
    var day = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString();
    assertThat(asActor(CLERK, () -> insights.trace(enrollment.id(), day, day)).events())
        .extracting("action")
        .contains("ENROLLMENT_CREATED");
    assertThat(
            asActor(CLERK, () -> insights.trace(enrollment.id(), "2099-01-01T00:00:00Z", null))
                .events())
        .isEmpty();
  }

  @Test
  void workbenchListsRoleTodosAndHidesSectionsWithoutPermission() throws Exception {
    var studentId = freshStudent();
    enroll(studentId);
    var view = asActor(CLERK, () -> workbench.view(SCHOOL));
    assertThat(view.sections())
        .extracting("kind")
        .containsExactly("TO_AUDIT", "TO_COLLECT", "TO_ASSIGN", "TO_FOLLOW_UP");
    assertThat(view.sections().get(0).visible()).isTrue();
    assertThat(view.sections().get(0).total()).isPositive();
    assertThat(view.sections().get(2).visible()).isFalse();
    assertThat(view.sections().get(2).reason()).isEqualTo("当前账号无该分区的读取权限");
    assertThat(view.sections().get(3).visible()).isFalse();
    assertThat(view.batchEntries())
        .extracting("kind")
        .containsExactly("BATCH_ENROLL", "BATCH_COLLECT", "BATCH_COLLECT_CLASS");
    assertThat(view.batchEntries().get(0).allowed()).isTrue();
    assertThat(view.batchEntries().get(1).allowed()).isFalse();
    assertThat(view.batchEntries().get(2).allowed()).isTrue();
    assertThat(view.businessDate()).isNotBlank();
    var outsider = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        outsider,
        TENANT,
        "workbench-outsider",
        "x");
    assertThatThrownBy(() -> asActor(outsider, () -> workbench.view(SCHOOL)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessage("无该学校的工作台读取权限");
  }
}
