package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.teraschool.server.EngineeringTest.update;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.archive.api.StudentCommands;
import org.teraschool.archive.api.StudentConflict;
import org.teraschool.archive.api.StudentQueries;
import org.teraschool.archive.api.StudentReview;
import org.teraschool.enrollment.api.CreateEnrollment;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.EnrollmentContracts;
import org.teraschool.enrollment.api.EnrollmentVersion;
import org.teraschool.enrollment.api.EnrollmentView;
import org.teraschool.platform.api.ObjectStorage;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 第八批 W2：D08-01 预合同与套打、EX13-01 学员档案审核状态。
 *
 * <p>预合同沿用 enrollment.contract 但用 kind=PRE 区分，不占正式合同号段；转正式只允许一次，重放按 request_id 幂等。学员审核结论落在
 * archive.student，未审核通过的学员不能产生报名事实。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContractAndStudentReviewTest {
  static final ConcurrentMap<String, byte[]> DOCUMENTS = new ConcurrentHashMap<>();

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
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      PRODUCT = UUID.randomUUID(),
      PRICE = UUID.randomUUID(),
      CLERK = UUID.randomUUID(),
      APPROVER = UUID.randomUUID(),
      TEMPLATE_ADMIN = UUID.randomUUID(),
      READER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired EnrollmentCommands enrollmentCommands;
  @Autowired EnrollmentContracts contracts;
  @Autowired StudentCommands studentCommands;
  @Autowired StudentQueries studentQueries;
  @Autowired TenantTransactions tx;
  @Autowired org.jooq.DSLContext sql;
  @LocalServerPort int port;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "合同审核机构甲");
    for (var id : new UUID[] {SCHOOL, OTHER_SCHOOL})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          id,
          TENANT,
          id,
          id.equals(SCHOOL) ? "合同学校甲" : "合同学校乙");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS',?)",
        CAMPUS,
        TENANT,
        SCHOOL,
        "合同校区甲");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'合同课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into product.product(id,tenant_id,school_id,curriculum_id,name,settlement_mode)"
            + " values (?,?,?,?,'合同产品',1)",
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
                CLERK, "contract-review-clerk",
                APPROVER, "contract-review-approver",
                TEMPLATE_ADMIN, "contract-review-template",
                READER, "contract-review-reader")
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    allow(
        CLERK,
        "ENROLLMENT_READ",
        "ENROLLMENT_MAINTAIN",
        "CONTRACT_USE",
        "CONTRACT_ARCHIVE_READ",
        "CONTRACT_PRECONTRACT_USE",
        "STUDENT_READ",
        "STUDENT_REVIEW");
    allow(APPROVER, "ENROLLMENT_READ", "ENROLLMENT_APPROVE");
    allow(
        TEMPLATE_ADMIN,
        "ENROLLMENT_READ",
        "CONTRACT_TEMPLATE_EDIT",
        "CONTRACT_TEMPLATE_PREVIEW",
        "CONTRACT_TEMPLATE_PUBLISH");
    allow(READER, "ENROLLMENT_READ", "STUDENT_READ");
  }

  static void allow(UUID account, String... actions) throws Exception {
    for (var action : actions)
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
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  UUID freshStudent(String reviewStatus) {
    return freshStudent(SCHOOL, reviewStatus);
  }

  UUID freshStudent(UUID schoolId, String reviewStatus) {
    var id = UUID.randomUUID();
    var suffix = id.toString().replace("-", "").substring(0, 8);
    try {
      update(
          "insert into archive.student(id,tenant_id,student_no,name,sex,school_id,review_status)"
              + " values (?,?,?,?,?,?,?)",
          id,
          TENANT,
          "SR" + suffix,
          "审核学员" + suffix,
          "FEMALE",
          schoolId,
          reviewStatus);
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
    return id;
  }

  String studentName(UUID id) {
    return tx.execute(
        TENANT,
        () ->
            sql.fetchOne("select name from archive.student where id=?", id)
                .get("name", String.class));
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

  UUID publishedTemplate(String layout, String terms) {
    var templateId = UUID.randomUUID();
    asActor(
        TEMPLATE_ADMIN,
        () ->
            contracts.saveTemplateDraft(
                SCHOOL,
                new EnrollmentContracts.SaveContractTemplateDraft(
                    templateId,
                    0L,
                    "培训合同" + templateId.toString().substring(0, 6),
                    "培训服务合同",
                    terms,
                    true,
                    List.of(),
                    true,
                    List.of(),
                    layout)));
    asActor(
        TEMPLATE_ADMIN,
        () ->
            contracts.publishTemplate(
                SCHOOL, templateId, new EnrollmentContracts.PublishContractTemplateVersion(1L)));
    return templateId;
  }

  EnrollmentContracts.CreatePrecontract precontractInput(
      UUID requestId, List<UUID> enrollmentIds, UUID templateId) {
    return new EnrollmentContracts.CreatePrecontract(requestId, enrollmentIds, templateId, 1L);
  }

  @Test
  void precontractStaysOutsideFormalNumberRangeAndConvertsExactlyOnce() {
    var student = freshStudent("APPROVED");
    var enrollment = approvedEnrollment(student);
    var templateId = publishedTemplate("STANDARD", "学员：{{student.name}}；编号：{{contract.number}}");
    var preRequest = UUID.randomUUID();
    var pre =
        asActor(
            CLERK,
            () ->
                contracts.precontract(
                    enrollment.id(),
                    precontractInput(preRequest, List.of(enrollment.id()), templateId)));
    assertThat(pre.kind()).isEqualTo("PRE");
    assertThat(pre.number()).startsWith("PRE-");
    assertThat(pre.status()).isEqualTo("DRAFT");
    assertThat(pre.convertedContractId()).isNull();
    assertThat(pre.generated()).isTrue();

    var replayed =
        asActor(
            CLERK,
            () ->
                contracts.precontract(
                    enrollment.id(),
                    precontractInput(preRequest, List.of(enrollment.id()), templateId)));
    assertThat(replayed.id()).isEqualTo(pre.id());
    assertThat(asActor(CLERK, () -> contracts.context(enrollment.id())).canPrecontract()).isTrue();

    var convertRequest = UUID.randomUUID();
    var formal =
        asActor(
            CLERK,
            () ->
                contracts.convert(
                    pre.id(), new EnrollmentContracts.ConvertPrecontract(convertRequest)));
    assertThat(formal.kind()).isEqualTo("FORMAL");
    assertThat(formal.number()).doesNotStartWith("PRE-");
    assertThat(formal.convertedFrom()).isEqualTo(pre.id());
    assertThat(formal.status()).isEqualTo("DRAFT");

    var convertedPage =
        asActor(CLERK, () -> contracts.archive(SCHOOL, "PRE", "CONVERTED", null, 0, 20));
    assertThat(convertedPage.items()).allMatch(item -> "PRE".equals(item.kind()));
    var converted =
        convertedPage.items().stream()
            .filter(item -> item.id().equals(pre.id()))
            .findFirst()
            .orElseThrow();
    assertThat(converted.status()).isEqualTo("CONVERTED");
    assertThat(converted.convertedContractId()).isEqualTo(formal.id());
    assertThat(converted.totalAmount()).isEqualTo("1000.00");

    var replayedFormal =
        asActor(
            CLERK,
            () ->
                contracts.convert(
                    pre.id(), new EnrollmentContracts.ConvertPrecontract(convertRequest)));
    assertThat(replayedFormal.id()).isEqualTo(formal.id());
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        contracts.convert(
                            pre.id(),
                            new EnrollmentContracts.ConvertPrecontract(UUID.randomUUID()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("PRECONTRACT_ALREADY_CONVERTED");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        contracts.convert(
                            formal.id(),
                            new EnrollmentContracts.ConvertPrecontract(UUID.randomUUID()))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("NOT_PRECONTRACT");
  }

  @Test
  void precontractRequestCannotBeReusedForOtherPayloadOrConversion() {
    var firstStudent = freshStudent("APPROVED");
    var secondStudent = freshStudent("APPROVED");
    var first = approvedEnrollment(firstStudent);
    var second = approvedEnrollment(secondStudent);
    var templateId = publishedTemplate("STANDARD", "学员：{{student.name}}");
    var request = UUID.randomUUID();
    var firstPre =
        asActor(
            CLERK,
            () ->
                contracts.precontract(
                    first.id(), precontractInput(request, List.of(first.id()), templateId)));
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        contracts.precontract(
                            second.id(),
                            precontractInput(request, List.of(second.id()), templateId))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    var secondPre =
        asActor(
            CLERK,
            () ->
                contracts.precontract(
                    second.id(),
                    precontractInput(UUID.randomUUID(), List.of(second.id()), templateId)));
    var conversionRequest = UUID.randomUUID();
    asActor(
        CLERK,
        () ->
            contracts.convert(
                firstPre.id(), new EnrollmentContracts.ConvertPrecontract(conversionRequest)));
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        contracts.convert(
                            secondPre.id(),
                            new EnrollmentContracts.ConvertPrecontract(conversionRequest))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
  }

  @Test
  void archiveNeedsPermissionScopesToOwnSchoolAndValidatesPaging() {
    var student = freshStudent("APPROVED");
    var first = approvedEnrollment(student);
    var second = approvedEnrollment(student);
    var templateId = publishedTemplate("STANDARD", "学员：{{student.name}}");
    var name = studentName(student);
    var pre =
        asActor(
            CLERK,
            () ->
                contracts.precontract(
                    first.id(),
                    precontractInput(
                        UUID.randomUUID(), List.of(first.id(), second.id()), templateId)));
    assertThat(pre.covered()).hasSize(2);

    var page = asActor(CLERK, () -> contracts.archive(SCHOOL, "PRE", null, name, 0, 20));
    assertThat(page.total()).isEqualTo(1);
    assertThat(page.items()).hasSize(1);
    var item = page.items().getFirst();
    assertThat(item.id()).isEqualTo(pre.id());
    assertThat(item.schoolId()).isEqualTo(SCHOOL);
    assertThat(item.studentName()).isEqualTo(name);
    assertThat(item.totalAmount()).isEqualTo("2000.00");
    assertThat(item.createdBy()).isEqualTo("contract-review-clerk");

    assertThatThrownBy(
            () -> asActor(READER, () -> contracts.archive(SCHOOL, null, null, null, 0, 20)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> asActor(CLERK, () -> contracts.archive(OTHER_SCHOOL, null, null, null, 0, 20)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        contracts.precontract(
                            first.id(),
                            precontractInput(UUID.randomUUID(), List.of(first.id()), templateId))))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(asActor(READER, () -> contracts.context(first.id())).canPrecontract()).isFalse();

    assertThatThrownBy(
            () -> asActor(CLERK, () -> contracts.archive(SCHOOL, null, null, null, -1, 20)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> asActor(CLERK, () -> contracts.archive(SCHOOL, null, null, null, 0, 0)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> asActor(CLERK, () -> contracts.archive(SCHOOL, null, null, null, 0, 101)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> asActor(CLERK, () -> contracts.archive(SCHOOL, "BOGUS", null, null, 0, 20)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> asActor(CLERK, () -> contracts.archive(SCHOOL, null, "BOGUS", null, 0, 20)))
        .isInstanceOf(IllegalArgumentException.class);

    var firstPage = asActor(CLERK, () -> contracts.archive(SCHOOL, "PRE", null, null, 0, 1));
    assertThat(firstPage.items()).hasSize(1);
    assertThat(firstPage.size()).isEqualTo(1);
  }

  @Test
  void studentReviewGatesEnrollmentAndUndoNeedsNoBusinessFacts() {
    var student = freshStudent("PENDING");
    var name = studentName(student);
    assertThatThrownBy(() -> enroll(student))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("STUDENT_NOT_APPROVED");

    var approved =
        asActor(
            CLERK,
            () ->
                studentCommands.reviewStudent(
                    student, new StudentReview(UUID.randomUUID(), "APPROVE", null, 0L)));
    assertThat(approved.reviewStatus()).isEqualTo("APPROVED");
    assertThat(approved.reviewVersion()).isEqualTo(1L);
    assertThat(approved.reviewedAt()).isNotNull();
    assertThat(approved.reviewedBy()).isEqualTo(CLERK);
    assertThat(approved.invalidReason()).isNull();

    var approvedPage =
        asActor(
            CLERK,
            () -> studentQueries.list(0, 20, name, null, SCHOOL, "APPROVED", "studentNo", "ASC"));
    assertThat(approvedPage.items()).extracting("id").contains(student);
    var pendingPage =
        asActor(
            CLERK,
            () -> studentQueries.list(0, 20, name, null, SCHOOL, "PENDING", "studentNo", "ASC"));
    assertThat(pendingPage.items()).extracting("id").doesNotContain(student);

    enroll(student);
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        studentCommands.reviewStudent(
                            student, new StudentReview(UUID.randomUUID(), "RESET", null, 1L))))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("STUDENT_HAS_ENROLLMENTS");
  }

  @Test
  void studentReviewRejectNeedsReasonAndKeepsVersionAndIdempotency() {
    var student = freshStudent("PENDING");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        studentCommands.reviewStudent(
                            student, new StudentReview(UUID.randomUUID(), "REJECT", " ", 0L))))
        .isInstanceOf(IllegalArgumentException.class);

    var request = UUID.randomUUID();
    var rejected =
        asActor(
            CLERK,
            () ->
                studentCommands.reviewStudent(
                    student, new StudentReview(request, "REJECT", "证件信息不一致", 0L)));
    assertThat(rejected.reviewStatus()).isEqualTo("INVALID");
    assertThat(rejected.invalidReason()).isEqualTo("证件信息不一致");
    assertThat(rejected.reviewVersion()).isEqualTo(1L);

    var replayed =
        asActor(
            CLERK,
            () ->
                studentCommands.reviewStudent(
                    student, new StudentReview(request, "REJECT", "证件信息不一致", 0L)));
    assertThat(replayed.reviewVersion()).isEqualTo(1L);
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        studentCommands.reviewStudent(
                            student, new StudentReview(request, "APPROVE", null, 0L))))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        studentCommands.reviewStudent(
                            student, new StudentReview(UUID.randomUUID(), "APPROVE", null, 0L))))
        .isInstanceOf(StudentConflict.class)
        .hasMessage("VERSION_CONFLICT");

    var approved =
        asActor(
            CLERK,
            () ->
                studentCommands.reviewStudent(
                    student, new StudentReview(UUID.randomUUID(), "APPROVE", null, 1L)));
    assertThat(approved.reviewStatus()).isEqualTo("APPROVED");
    assertThat(approved.invalidReason()).isNull();
    assertThat(approved.reviewVersion()).isEqualTo(2L);

    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        studentCommands.reviewStudent(
                            student, new StudentReview(UUID.randomUUID(), "REJECT", "无权限试审", 2L))))
        .isInstanceOf(AccessDeniedException.class);
    var foreign = freshStudent(OTHER_SCHOOL, "PENDING");
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        studentCommands.reviewStudent(
                            foreign, new StudentReview(UUID.randomUUID(), "APPROVE", null, 0L))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void overlayLayoutAcceptsStudentNumberCourseTableAndChineseTotal() {
    var student = freshStudent("APPROVED");
    var enrollment = approvedEnrollment(student);
    var templateId =
        publishedTemplate(
            "FORMAL",
            "学员编号：{{student.number}}；课程明细：{{enrollment.itemTable}}；"
                + "合计：{{contract.totalAmount}} 元（{{contract.totalAmountUpper}}）");
    var pre =
        asActor(
            CLERK,
            () ->
                contracts.precontract(
                    enrollment.id(),
                    precontractInput(UUID.randomUUID(), List.of(enrollment.id()), templateId)));
    var formal =
        asActor(
            CLERK,
            () ->
                contracts.convert(
                    pre.id(), new EnrollmentContracts.ConvertPrecontract(UUID.randomUUID())));
    assertThat(formal.generated()).isTrue();
    assertThat(asActor(CLERK, () -> contracts.download(formal.id(), false).content()))
        .startsWith(new byte[] {'%', 'P', 'D', 'F'});

    var draftId = UUID.randomUUID();
    asActor(
        TEMPLATE_ADMIN,
        () ->
            contracts.saveTemplateDraft(
                SCHOOL,
                new EnrollmentContracts.SaveContractTemplateDraft(
                    draftId,
                    0L,
                    "未发布模板",
                    "培训服务合同",
                    "学员：{{student.name}}",
                    true,
                    List.of(),
                    true,
                    List.of(),
                    "STANDARD")));
    assertThatThrownBy(
            () ->
                asActor(
                    CLERK,
                    () ->
                        contracts.precontract(
                            enrollment.id(),
                            new EnrollmentContracts.CreatePrecontract(
                                UUID.randomUUID(), List.of(enrollment.id()), draftId, 1L))))
        .isInstanceOf(EnrollmentConflict.class)
        .hasMessage("TEMPLATE_NOT_PUBLISHED");
    assertThatThrownBy(
            () ->
                asActor(
                    TEMPLATE_ADMIN,
                    () ->
                        contracts.saveTemplateDraft(
                            SCHOOL,
                            new EnrollmentContracts.SaveContractTemplateDraft(
                                UUID.randomUUID(),
                                0L,
                                "非法变量模板",
                                "培训服务合同",
                                "{{contract.bogus}}",
                                true,
                                List.of(),
                                true,
                                List.of(),
                                "FORMAL"))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /**
   * HTTP 层契约：新端点必须出现在 OpenAPI 里，预合同/转正式/审核走真实会话 + CSRF。
   *
   * <p>这里同时导出 target/openapi.json，前端 pnpm generate 依赖该产物。
   */
  @Test
  void httpEndpointsServeOpenApiPrecontractArchiveAndReview() throws Exception {
    var mapper = JsonMapper.builder().build();
    var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    var csrf = mapper.readTree(get(client, "/api/session/csrf").body());
    var login =
        "username=contract-review-clerk&password="
            + PASSWORD
            + "&"
            + csrf.get("parameterName").asText()
            + "="
            + URLEncoder.encode(csrf.get("token").asText(), StandardCharsets.UTF_8);
    assertThat(
            client
                .send(
                    HttpRequest.newBuilder(uri("/api/session/login"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(login))
                        .build(),
                    HttpResponse.BodyHandlers.ofString())
                .statusCode())
        .isEqualTo(204);
    assertThat(get(client, "/api/enrollment/contracts").statusCode()).isEqualTo(200);

    var schema = get(client, "/v3/api-docs");
    assertThat(schema.statusCode()).isEqualTo(200);
    Files.createDirectories(Path.of("target"));
    Files.writeString(Path.of("target/openapi.json"), schema.body());
    var paths = mapper.readTree(schema.body()).get("paths");
    assertThat(paths.has("/api/enrollment/enrollments/{id}/precontracts")).isTrue();
    assertThat(paths.has("/api/enrollment/contracts/{id}/convert")).isTrue();
    assertThat(paths.has("/api/enrollment/contracts")).isTrue();
    assertThat(paths.has("/api/archive/students/{id}/review")).isTrue();

    var student = freshStudent("APPROVED");
    var enrollment = approvedEnrollment(student);
    var templateId = publishedTemplate("STANDARD", "学员：{{student.name}}");
    var created =
        post(
            client,
            "/api/enrollment/enrollments/" + enrollment.id() + "/precontracts",
            mapper.writeValueAsString(
                precontractInput(UUID.randomUUID(), List.of(enrollment.id()), templateId)));
    assertThat(created.statusCode()).isEqualTo(200);
    var pre = mapper.readTree(created.body());
    assertThat(pre.get("kind").asText()).isEqualTo("PRE");
    assertThat(pre.get("number").asText()).startsWith("PRE-");

    var converted =
        post(
            client,
            "/api/enrollment/contracts/" + pre.get("id").asText() + "/convert",
            mapper.writeValueAsString(
                new EnrollmentContracts.ConvertPrecontract(UUID.randomUUID())));
    assertThat(converted.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(converted.body()).get("kind").asText()).isEqualTo("FORMAL");

    var repeated =
        post(
            client,
            "/api/enrollment/contracts/" + pre.get("id").asText() + "/convert",
            mapper.writeValueAsString(
                new EnrollmentContracts.ConvertPrecontract(UUID.randomUUID())));
    assertThat(repeated.statusCode()).isEqualTo(409);
    assertThat(repeated.body()).contains("PRECONTRACT_ALREADY_CONVERTED");

    var archive = get(client, "/api/enrollment/contracts?kind=PRE&status=CONVERTED&page=0&size=20");
    assertThat(archive.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(archive.body()).get("total").asLong()).isPositive();
    assertThat(get(client, "/api/enrollment/contracts?size=101").statusCode()).isEqualTo(400);

    var pending = freshStudent("PENDING");
    var reviewed =
        post(
            client,
            "/api/archive/students/" + pending + "/review",
            mapper.writeValueAsString(new StudentReview(UUID.randomUUID(), "APPROVE", null, 0L)));
    assertThat(reviewed.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(reviewed.body()).get("reviewStatus").asText()).isEqualTo("APPROVED");
    assertThat(
            post(
                    client,
                    "/api/archive/students/" + pending + "/review",
                    mapper.writeValueAsString(
                        new StudentReview(UUID.randomUUID(), "REJECT", null, 1L)))
                .statusCode())
        .isEqualTo(400);
    assertThat(get(client, "/api/archive/students?reviewStatus=APPROVED&size=20").statusCode())
        .isEqualTo(200);
    assertThat(get(client, "/api/archive/students?reviewStatus=BOGUS").statusCode()).isEqualTo(400);
  }

  URI uri(String path) {
    return URI.create("http://127.0.0.1:" + port + path);
  }

  HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
    var token = JsonMapper.builder().build().readTree(get(client, "/api/session/csrf").body());
    return client.send(
        HttpRequest.newBuilder(uri(path))
            .header("Content-Type", "application/json")
            .header(token.get("headerName").asText(), token.get("token").asText())
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
