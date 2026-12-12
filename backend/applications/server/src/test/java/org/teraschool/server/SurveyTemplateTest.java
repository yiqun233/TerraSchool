package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.teraschool.server.EngineeringTest.update;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 问卷模板：草稿题目维护、发布固化版本、改题走新版本、答卷提交与去重、必填与选项校验、关闭后拒收、结果分布与 CSV 导出、权限与可见性。
 *
 * <p>全部用例走 HTTP 端点，覆盖 JSON 契约与权限过滤；答卷人按“本校在职员工”构造，与真实登录用户一致。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SurveyTemplateTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      CURRICULUM = UUID.randomUUID(),
      CLASS = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      NOBODY = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      STAFF = UUID.randomUUID(),
      ACADEMIC = UUID.randomUUID();
  static final String ADMIN_PASSWORD = UUID.randomUUID().toString(),
      READER_PASSWORD = UUID.randomUUID().toString(),
      NOBODY_PASSWORD = UUID.randomUUID().toString(),
      OUTSIDER_PASSWORD = UUID.randomUUID().toString(),
      STAFF_PASSWORD = UUID.randomUUID().toString(),
      ACADEMIC_PASSWORD = UUID.randomUUID().toString();
  static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");
  static final JsonMapper MAPPER = JsonMapper.builder().build();

  @LocalServerPort int port;
  HttpClient admin;
  HttpClient reader;
  HttpClient nobody;
  HttpClient outsider;
  HttpClient staff;
  HttpClient academic;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'问卷机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER_SCHOOL))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          school,
          TENANT,
          school,
          school.equals(SCHOOL) ? "问卷学校" : "外校");
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'测评课程')",
        CURRICULUM,
        TENANT,
        SCHOOL);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,status)"
            + " values (?,?,?,?,'秋季一班','ACTIVE')",
        CLASS,
        TENANT,
        SCHOOL,
        CURRICULUM);
    for (var account : List.of(ADMIN, READER, NOBODY, OUTSIDER, STAFF, ACADEMIC))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "survey-" + account,
          "unused");
    for (var account : List.of(ADMIN, READER, NOBODY, OUTSIDER, STAFF, ACADEMIC))
      update(
          "update identity.account set password_hash=? where id=?",
          PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(password(account)),
          account);
    for (var action : List.of("SURVEY_READ", "SURVEY_MAINTAIN")) grant(ADMIN, SCHOOL, action);
    grant(READER, SCHOOL, "SURVEY_READ");
    grant(OUTSIDER, OTHER_SCHOOL, "SURVEY_READ");
    employee(ADMIN, SCHOOL, "问卷管理员");
    employee(STAFF, SCHOOL, "前台员工");
    employee(ACADEMIC, SCHOOL, "教务员工");
  }

  @Test
  void createDraftPersistsQuestionsAndAudits() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    var requestId = UUID.randomUUID();
    var name = uniqueName("满意度");
    var created =
        create(
            admin,
            requestId,
            name,
            "课后满意度回收",
            List.of(
                single("整体满意度", true),
                multi("喜欢哪些方面", false),
                rating("推荐意愿", true),
                text("其他建议", false)));

    assertThat(created.get("status").asText()).isEqualTo("DRAFT");
    assertThat(created.get("version").asInt()).isEqualTo(1);
    assertThat(created.get("revision").asInt()).isZero();
    assertThat(created.get("publishedAt").isNull()).isTrue();
    assertThat(created.get("schoolName").asText()).isEqualTo("问卷学校");
    var questions = created.get("questions");
    assertThat(questions.size()).isEqualTo(4);
    assertThat(questions.get(0).get("seq").asInt()).isEqualTo(1);
    assertThat(questions.get(0).get("type").asText()).isEqualTo("SINGLE");
    assertThat(questions.get(0).get("options").size()).isEqualTo(2);
    assertThat(questions.get(0).get("options").get(0).get("label").asText()).isEqualTo("满意");
    assertThat(questions.get(2).get("type").asText()).isEqualTo("RATING");
    assertThat(questions.get(2).get("options").size()).isZero();

    var listed = get(admin, "/api/organization/surveys?schoolId=" + SCHOOL + "&keyword=" + name);
    assertThat(listed.statusCode()).isEqualTo(200);
    var page = MAPPER.readTree(listed.body());
    assertThat(page.get("items").size()).isEqualTo(1);
    assertThat(page.get("items").get(0).get("questionCount").asInt()).isEqualTo(4);
    assertThat(auditCount("SURVEY_CREATED", requestId)).isEqualTo(1);
  }

  @Test
  void updateDraftReplacesQuestionsAndRejectsStaleRevision() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    var created =
        create(admin, UUID.randomUUID(), uniqueName("草稿改题"), null, List.of(single("题一", true)));
    var surveyId = created.get("id").asText();

    var updated =
        put(
            admin,
            "/api/organization/surveys/" + surveyId,
            body(
                Map.of(
                    "requestId",
                    UUID.randomUUID(),
                    "expectedRevision",
                    0,
                    "name",
                    "草稿改题-改",
                    "description",
                    "改后说明",
                    "questions",
                    List.of(rating("题二", true), text("题三", false)))));
    assertThat(updated.statusCode()).isEqualTo(200);
    var node = MAPPER.readTree(updated.body());
    assertThat(node.get("name").asText()).isEqualTo("草稿改题-改");
    assertThat(node.get("revision").asInt()).isEqualTo(1);
    assertThat(node.get("version").asInt()).isEqualTo(1);
    assertThat(node.get("questions").size()).isEqualTo(2);
    assertThat(node.get("questions").get(0).get("type").asText()).isEqualTo("RATING");

    var stale =
        put(
            admin,
            "/api/organization/surveys/" + surveyId,
            body(
                Map.of(
                    "requestId",
                    UUID.randomUUID(),
                    "expectedRevision",
                    0,
                    "name",
                    "草稿改题-再改",
                    "questions",
                    List.of(single("题四", true)))));
    assertThat(stale.statusCode()).isEqualTo(409);
    assertThat(MAPPER.readTree(stale.body()).get("code").asText()).isEqualTo("VERSION_CONFLICT");
  }

  @Test
  void publishFreezesVersionAndRecordsAudit() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    var created =
        create(admin, UUID.randomUUID(), uniqueName("发布固化"), null, List.of(single("课程满意度", true)));
    var surveyId = created.get("id").asText();

    var published = publish(admin, surveyId, "SCHOOL", null, openFrom(), openTo(), false);
    assertThat(published.statusCode()).isEqualTo(201);
    var publish = MAPPER.readTree(published.body());
    assertThat(publish.get("version").asInt()).isEqualTo(1);
    assertThat(publish.get("status").asText()).isEqualTo("OPEN");
    assertThat(publish.get("targetType").asText()).isEqualTo("SCHOOL");
    assertThat(publish.get("anonymous").asBoolean()).isFalse();
    assertThat(publish.get("linkToken").asText().length()).isGreaterThanOrEqualTo(16);
    assertThat(publish.get("responseCount").asInt()).isZero();

    var detail = MAPPER.readTree(get(admin, "/api/organization/surveys/" + surveyId).body());
    assertThat(detail.get("status").asText()).isEqualTo("PUBLISHED");
    assertThat(detail.get("publishedAt").isNull()).isFalse();
    assertThat(detail.get("publishedBy").asText()).isEqualTo(ADMIN.toString());
    assertThat(detail.get("publishedByName").asText()).isEqualTo("问卷管理员");

    var publishes =
        MAPPER.readTree(get(admin, "/api/organization/surveys/" + surveyId + "/publishes").body());
    assertThat(publishes.size()).isEqualTo(1);
    assertThat(auditCountAny("SURVEY_PUBLISHED")).isGreaterThanOrEqualTo(1);
    assertThat(auditCountAny("SURVEY_PUBLISH_OPENED")).isGreaterThanOrEqualTo(1);
  }

  @Test
  void publishedSurveyEditRequiresNewVersion() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    var created =
        create(admin, UUID.randomUUID(), uniqueName("改题走新版本"), null, List.of(single("旧题", true)));
    var surveyId = created.get("id").asText();
    publish(admin, surveyId, "SCHOOL", null, openFrom(), openTo(), false);

    var rejected =
        put(
            admin,
            "/api/organization/surveys/" + surveyId,
            body(
                Map.of(
                    "requestId",
                    UUID.randomUUID(),
                    "expectedRevision",
                    0,
                    "name",
                    "改题走新版本-直接改",
                    "questions",
                    List.of(single("新题", true)))));
    assertThat(rejected.statusCode()).isEqualTo(409);
    assertThat(MAPPER.readTree(rejected.body()).get("code").asText())
        .isEqualTo("SURVEY_PUBLISHED_IMMUTABLE");

    var versionRequest = UUID.randomUUID();
    var versioned =
        post(
            admin,
            "/api/organization/surveys/" + surveyId + "/versions",
            body(Map.of("requestId", versionRequest)));
    assertThat(versioned.statusCode()).isEqualTo(200);
    var draft = MAPPER.readTree(versioned.body());
    assertThat(draft.get("version").asInt()).isEqualTo(2);
    assertThat(draft.get("status").asText()).isEqualTo("DRAFT");
    assertThat(draft.get("questions").size()).isEqualTo(1);
    assertThat(draft.get("questions").get(0).get("title").asText()).isEqualTo("旧题");
    assertThat(auditCount("SURVEY_VERSION_CREATED", versionRequest)).isEqualTo(1);

    var edited =
        put(
            admin,
            "/api/organization/surveys/" + surveyId,
            body(
                Map.of(
                    "requestId",
                    UUID.randomUUID(),
                    "expectedRevision",
                    draft.get("revision").asLong(),
                    "name",
                    "改题走新版本",
                    "questions",
                    List.of(single("新题", true), rating("新评分", false)))));
    assertThat(edited.statusCode()).isEqualTo(200);
    assertThat(MAPPER.readTree(edited.body()).get("questions").size()).isEqualTo(2);
  }

  @Test
  void submitResponseStoresSnapshotAndDeduplicates() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    staff = login("survey-" + STAFF, STAFF_PASSWORD);
    var created =
        create(admin, UUID.randomUUID(), uniqueName("答卷去重"), null, List.of(single("满意度", true)));
    var surveyId = created.get("id").asText();
    var questionId = created.get("questions").get(0).get("id").asText();
    var publishId =
        MAPPER
            .readTree(publish(admin, surveyId, "SCHOOL", null, openFrom(), openTo(), false).body())
            .get("id")
            .asText();

    var requestId = UUID.randomUUID();
    var first = submit(staff, publishId, requestId, List.of(singleAnswer(questionId, "A")));
    assertThat(first.statusCode()).isEqualTo(201);
    var response = MAPPER.readTree(first.body());
    assertThat(response.get("anonymous").asBoolean()).isFalse();
    assertThat(response.get("version").asInt()).isEqualTo(1);
    assertThat(auditCount("SURVEY_RESPONSE_SUBMITTED", requestId)).isEqualTo(1);

    var replay = submit(staff, publishId, requestId, List.of(singleAnswer(questionId, "A")));
    assertThat(replay.statusCode()).isEqualTo(201);
    assertThat(MAPPER.readTree(replay.body()).get("id").asText())
        .isEqualTo(response.get("id").asText());
    assertThat(auditCount("SURVEY_RESPONSE_SUBMITTED", requestId)).isEqualTo(1);

    var duplicate =
        submit(staff, publishId, UUID.randomUUID(), List.of(singleAnswer(questionId, "B")));
    assertThat(duplicate.statusCode()).isEqualTo(409);
    assertThat(MAPPER.readTree(duplicate.body()).get("code").asText())
        .isEqualTo("SURVEY_RESPONSE_DUPLICATE");

    var form =
        MAPPER.readTree(get(staff, "/api/organization/survey-publishes/" + publishId).body());
    assertThat(form.get("submitted").asBoolean()).isTrue();
    assertThat(form.get("surveyName").asText()).startsWith("答卷去重-");
    assertThat(form.get("questions").get(0).get("title").asText()).isEqualTo("满意度");
  }

  @Test
  void answerValidationRejectsMissingRequiredAndIllegalOption() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    staff = login("survey-" + STAFF, STAFF_PASSWORD);
    var created =
        create(
            admin,
            UUID.randomUUID(),
            uniqueName("校验题"),
            null,
            List.of(single("必填单选", true), rating("评分题", false)));
    var surveyId = created.get("id").asText();
    var singleId = created.get("questions").get(0).get("id").asText();
    var ratingId = created.get("questions").get(1).get("id").asText();
    var publishId =
        MAPPER
            .readTree(publish(admin, surveyId, "SCHOOL", null, openFrom(), openTo(), false).body())
            .get("id")
            .asText();

    var missing = submit(staff, publishId, UUID.randomUUID(), List.of());
    assertThat(missing.statusCode()).isEqualTo(400);
    assertThat(MAPPER.readTree(missing.body()).get("code").asText()).isEqualTo("INVALID_INPUT");

    var illegalOption =
        submit(staff, publishId, UUID.randomUUID(), List.of(singleAnswer(singleId, "Z")));
    assertThat(illegalOption.statusCode()).isEqualTo(400);
    assertThat(MAPPER.readTree(illegalOption.body()).get("code").asText())
        .isEqualTo("INVALID_INPUT");

    var illegalScore =
        submit(
            staff,
            publishId,
            UUID.randomUUID(),
            List.of(singleAnswer(singleId, "A"), Map.of("questionId", ratingId, "score", 9)));
    assertThat(illegalScore.statusCode()).isEqualTo(400);
    assertThat(MAPPER.readTree(illegalScore.body()).get("code").asText())
        .isEqualTo("INVALID_INPUT");
  }

  @Test
  void closedPublishRejectsSubmission() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    staff = login("survey-" + STAFF, STAFF_PASSWORD);
    var created =
        create(admin, UUID.randomUUID(), uniqueName("关闭拒收"), null, List.of(single("满意度", true)));
    var surveyId = created.get("id").asText();
    var questionId = created.get("questions").get(0).get("id").asText();
    var publishId =
        MAPPER
            .readTree(publish(admin, surveyId, "SCHOOL", null, openFrom(), openTo(), false).body())
            .get("id")
            .asText();

    var closeRequest = UUID.randomUUID();
    var closed =
        post(
            admin,
            "/api/organization/survey-publishes/" + publishId + "/close",
            body(Map.of("requestId", closeRequest)));
    assertThat(closed.statusCode()).isEqualTo(200);
    var closeNode = MAPPER.readTree(closed.body());
    assertThat(closeNode.get("status").asText()).isEqualTo("CLOSED");
    assertThat(closeNode.get("closedAt").isNull()).isFalse();
    assertThat(auditCount("SURVEY_PUBLISH_CLOSED", closeRequest)).isEqualTo(1);

    var rejected =
        submit(staff, publishId, UUID.randomUUID(), List.of(singleAnswer(questionId, "A")));
    assertThat(rejected.statusCode()).isEqualTo(409);
    assertThat(MAPPER.readTree(rejected.body()).get("code").asText())
        .isEqualTo("SURVEY_PUBLISH_CLOSED");
  }

  @Test
  void publishOutsideOpenWindowRejectsSubmission() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    staff = login("survey-" + STAFF, STAFF_PASSWORD);
    var created =
        create(admin, UUID.randomUUID(), uniqueName("未开放"), null, List.of(single("满意度", true)));
    var surveyId = created.get("id").asText();
    var questionId = created.get("questions").get(0).get("id").asText();
    var publishId =
        MAPPER
            .readTree(
                publish(
                        admin,
                        surveyId,
                        "SCHOOL",
                        null,
                        OffsetDateTime.now(LOCAL_ZONE).plusDays(1),
                        OffsetDateTime.now(LOCAL_ZONE).plusDays(2),
                        false)
                    .body())
            .get("id")
            .asText();

    var rejected =
        submit(staff, publishId, UUID.randomUUID(), List.of(singleAnswer(questionId, "A")));
    assertThat(rejected.statusCode()).isEqualTo(409);
    assertThat(MAPPER.readTree(rejected.body()).get("code").asText())
        .isEqualTo("SURVEY_PUBLISH_NOT_OPEN");
  }

  @Test
  void summaryAggregatesDistributionAndAverage() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    staff = login("survey-" + STAFF, STAFF_PASSWORD);
    academic = login("survey-" + ACADEMIC, ACADEMIC_PASSWORD);
    var created =
        create(
            admin,
            UUID.randomUUID(),
            uniqueName("结果分布"),
            null,
            List.of(single("课程满意度", true), multi("喜欢方面", false), rating("推荐意愿", true)));
    var surveyId = created.get("id").asText();
    var singleId = created.get("questions").get(0).get("id").asText();
    var multiId = created.get("questions").get(1).get("id").asText();
    var ratingId = created.get("questions").get(2).get("id").asText();
    var publishId =
        MAPPER
            .readTree(publish(admin, surveyId, "CLASS", CLASS, openFrom(), openTo(), false).body())
            .get("id")
            .asText();

    assertThat(
            submit(
                    staff,
                    publishId,
                    UUID.randomUUID(),
                    List.of(
                        singleAnswer(singleId, "A"),
                        Map.of("questionId", multiId, "values", List.of("A", "B")),
                        Map.of("questionId", ratingId, "score", 5)))
                .statusCode())
        .isEqualTo(201);
    assertThat(
            submit(
                    academic,
                    publishId,
                    UUID.randomUUID(),
                    List.of(
                        singleAnswer(singleId, "B"),
                        Map.of("questionId", multiId, "values", List.of("B")),
                        Map.of("questionId", ratingId, "score", 4)))
                .statusCode())
        .isEqualTo(201);

    var summary =
        MAPPER.readTree(
            get(admin, "/api/organization/survey-publishes/" + publishId + "/summary").body());
    assertThat(summary.get("responseCount").asInt()).isEqualTo(2);
    assertThat(summary.get("targetType").asText()).isEqualTo("CLASS");
    assertThat(summary.get("className").asText()).isEqualTo("秋季一班");
    var questions = summary.get("questions");
    assertThat(questions.size()).isEqualTo(3);
    var single = questions.get(0);
    assertThat(single.get("answeredCount").asInt()).isEqualTo(2);
    assertThat(countOf(single, "A")).isEqualTo(1);
    assertThat(countOf(single, "B")).isEqualTo(1);
    assertThat(single.get("average").isNull()).isTrue();
    assertThat(countOf(questions.get(1), "A")).isEqualTo(1);
    assertThat(countOf(questions.get(1), "B")).isEqualTo(2);
    assertThat(questions.get(2).get("average").asDouble()).isEqualTo(4.5);
    assertThat(countOf(questions.get(2), "5")).isEqualTo(1);
    assertThat(countOf(questions.get(2), "4")).isEqualTo(1);
  }

  @Test
  void exportCsvCarriesBomAndAudits() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    staff = login("survey-" + STAFF, STAFF_PASSWORD);
    var created =
        create(
            admin,
            UUID.randomUUID(),
            uniqueName("结果导出"),
            null,
            List.of(single("满意度", true), rating("评分", false)));
    var surveyId = created.get("id").asText();
    var singleId = created.get("questions").get(0).get("id").asText();
    var ratingId = created.get("questions").get(1).get("id").asText();
    var publishId =
        MAPPER
            .readTree(publish(admin, surveyId, "SCHOOL", null, openFrom(), openTo(), false).body())
            .get("id")
            .asText();
    submit(
        staff,
        publishId,
        UUID.randomUUID(),
        List.of(singleAnswer(singleId, "A"), Map.of("questionId", ratingId, "score", 5)));

    var export = get(admin, "/api/organization/survey-publishes/" + publishId + "/summary/export");
    assertThat(export.statusCode())
        .withFailMessage("导出失败: %s %s", export.statusCode(), export.body())
        .isEqualTo(200);
    assertThat(export.headers().firstValue("content-type").orElse("")).contains("text/csv");
    assertThat(export.headers().firstValue("content-disposition").orElse(""))
        .contains("attachment");
    var csv = export.body();
    assertThat(csv).startsWith("\uFEFF");
    var rows = csv.substring(1).split("\n");
    assertThat(rows[0]).contains("答卷编号").contains("1. 满意度").contains("2. 评分");
    assertThat(rows.length).isEqualTo(2);
    assertThat(rows[1]).contains("满意").contains("5 分");
    assertThat(auditCountAny("SURVEY_SUMMARY_EXPORTED")).isGreaterThanOrEqualTo(1);
  }

  @Test
  void permissionAndVisibilityAreEnforced() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    reader = login("survey-" + READER, READER_PASSWORD);
    nobody = login("survey-" + NOBODY, NOBODY_PASSWORD);
    outsider = login("survey-" + OUTSIDER, OUTSIDER_PASSWORD);
    var created =
        create(admin, UUID.randomUUID(), uniqueName("权限"), null, List.of(single("满意度", true)));
    var surveyId = created.get("id").asText();
    var publishId =
        MAPPER
            .readTree(publish(admin, surveyId, "SCHOOL", null, openFrom(), openTo(), false).body())
            .get("id")
            .asText();

    assertThat(get(reader, "/api/organization/surveys?schoolId=" + SCHOOL).statusCode())
        .isEqualTo(200);
    var denied =
        post(
            reader,
            "/api/organization/surveys",
            body(
                Map.of(
                    "requestId",
                    UUID.randomUUID(),
                    "schoolId",
                    SCHOOL,
                    "name",
                    uniqueName("无权限"),
                    "questions",
                    List.of(single("题", true)))));
    assertThat(denied.statusCode()).isEqualTo(403);
    assertThat(get(nobody, "/api/organization/surveys").statusCode()).isEqualTo(403);
    assertThat(get(outsider, "/api/organization/surveys/" + surveyId).statusCode()).isEqualTo(403);
    assertThat(get(nobody, "/api/organization/survey-publishes/" + publishId).statusCode())
        .isEqualTo(403);
  }

  @Test
  void anonymousPublishMarksSubmittedAndDeduplicates() throws Exception {
    admin = login("survey-" + ADMIN, ADMIN_PASSWORD);
    staff = login("survey-" + STAFF, STAFF_PASSWORD);
    var created =
        create(admin, UUID.randomUUID(), uniqueName("匿名"), null, List.of(single("匿名满意度", true)));
    var surveyId = created.get("id").asText();
    var questionId = created.get("questions").get(0).get("id").asText();
    var publish =
        MAPPER.readTree(
            publish(admin, surveyId, "SCHOOL", null, openFrom(), openTo(), true).body());
    var publishId = publish.get("id").asText();
    assertThat(publish.get("anonymous").asBoolean()).isTrue();

    var first = submit(staff, publishId, UUID.randomUUID(), List.of(singleAnswer(questionId, "A")));
    assertThat(first.statusCode()).isEqualTo(201);
    assertThat(MAPPER.readTree(first.body()).get("anonymous").asBoolean()).isTrue();

    var duplicate =
        submit(staff, publishId, UUID.randomUUID(), List.of(singleAnswer(questionId, "B")));
    assertThat(duplicate.statusCode()).isEqualTo(409);
    assertThat(MAPPER.readTree(duplicate.body()).get("code").asText())
        .isEqualTo("SURVEY_RESPONSE_DUPLICATE");

    var form =
        MAPPER.readTree(get(staff, "/api/organization/survey-publishes/" + publishId).body());
    assertThat(form.get("submitted").asBoolean()).isTrue();

    var summary =
        MAPPER.readTree(
            get(admin, "/api/organization/survey-publishes/" + publishId + "/summary").body());
    assertThat(summary.get("anonymous").asBoolean()).isTrue();
    assertThat(summary.get("responseCount").asInt()).isEqualTo(1);
  }

  // ===== 请求构造 =====

  private HttpResponse<String> publish(
      HttpClient client,
      String surveyId,
      String targetType,
      UUID classId,
      OffsetDateTime opensAt,
      OffsetDateTime closesAt,
      boolean anonymous)
      throws Exception {
    var payload = new LinkedHashMap<String, Object>();
    payload.put("requestId", UUID.randomUUID());
    payload.put("targetType", targetType);
    if (classId != null) payload.put("classId", classId.toString());
    payload.put("opensAt", opensAt.toString());
    payload.put("closesAt", closesAt.toString());
    payload.put("anonymous", anonymous);
    var response =
        post(client, "/api/organization/surveys/" + surveyId + "/publish", body(payload));
    assertThat(response.statusCode())
        .withFailMessage("发布问卷失败: %s %s", response.statusCode(), response.body())
        .isEqualTo(201);
    return response;
  }

  private JsonNode create(
      HttpClient client,
      UUID requestId,
      String name,
      String description,
      List<Map<String, Object>> questions)
      throws Exception {
    var payload = new LinkedHashMap<String, Object>();
    payload.put("requestId", requestId);
    payload.put("schoolId", SCHOOL.toString());
    payload.put("name", name);
    payload.put("description", description);
    payload.put("questions", questions);
    var response = post(client, "/api/organization/surveys", body(payload));
    assertThat(response.statusCode())
        .withFailMessage("创建问卷失败: %s %s", response.statusCode(), response.body())
        .isEqualTo(201);
    return MAPPER.readTree(response.body());
  }

  private HttpResponse<String> submit(
      HttpClient client, String publishId, UUID requestId, List<Map<String, Object>> answers)
      throws Exception {
    var payload = new LinkedHashMap<String, Object>();
    payload.put("requestId", requestId);
    payload.put("answers", answers);
    return post(
        client, "/api/organization/survey-publishes/" + publishId + "/responses", body(payload));
  }

  private static Map<String, Object> single(String title, boolean required) {
    return question("SINGLE", title, required, List.of(option("A", "满意"), option("B", "不满意")));
  }

  private static Map<String, Object> multi(String title, boolean required) {
    return question("MULTI", title, required, List.of(option("A", "课程"), option("B", "老师")));
  }

  private static Map<String, Object> rating(String title, boolean required) {
    return question("RATING", title, required, List.of());
  }

  private static Map<String, Object> text(String title, boolean required) {
    return question("TEXT", title, required, List.of());
  }

  private static Map<String, Object> question(
      String type, String title, boolean required, List<Map<String, Object>> options) {
    var question = new LinkedHashMap<String, Object>();
    question.put("type", type);
    question.put("title", title);
    question.put("required", required);
    question.put("enabled", true);
    question.put("options", options);
    return question;
  }

  private static Map<String, Object> option(String code, String label) {
    return Map.of("code", code, "label", label);
  }

  private static Map<String, Object> singleAnswer(String questionId, String code) {
    return Map.of("questionId", questionId, "values", List.of(code));
  }

  private static int countOf(JsonNode question, String code) {
    for (var option : question.get("distribution"))
      if (option.get("code").asText().equals(code)) return option.get("count").asInt();
    throw new AssertionError("结果中没有选项 " + code);
  }

  private static String body(Object payload) {
    return MAPPER.writeValueAsString(payload);
  }

  private static OffsetDateTime openFrom() {
    return OffsetDateTime.now(LOCAL_ZONE).minusHours(1);
  }

  private static OffsetDateTime openTo() {
    return OffsetDateTime.now(LOCAL_ZONE).plusHours(1);
  }

  private static String uniqueName(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
  }

  // ===== HTTP 与库操作 =====

  private HttpResponse<String> get(HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
    var token = MAPPER.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build(),
        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private HttpResponse<String> put(HttpClient client, String path, String body) throws Exception {
    var token = MAPPER.readTree(get(client, "/api/session/csrf").body()).get("token").asText();
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build(),
        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private HttpClient login(String username, String password) throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var csrf = get(client, "/api/session/csrf");
    assertThat(csrf.statusCode()).isEqualTo(200);
    var token = MAPPER.readTree(csrf.body()).get("token").asText();
    var response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", token)
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + URLEncoder.encode(username, StandardCharsets.UTF_8)
                            + "&password="
                            + URLEncoder.encode(password, StandardCharsets.UTF_8)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(204);
    return client;
  }

  private static void grant(UUID account, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        TENANT,
        account,
        school,
        action);
  }

  private static void employee(UUID account, UUID school, String name) throws Exception {
    update(
        "insert into organization.employee(id,tenant_id,school_id,name,account_id) values (?,?,?,?,?)",
        UUID.randomUUID(),
        TENANT,
        school,
        name,
        account);
  }

  private static String password(UUID account) {
    if (account.equals(ADMIN)) return ADMIN_PASSWORD;
    if (account.equals(READER)) return READER_PASSWORD;
    if (account.equals(OUTSIDER)) return OUTSIDER_PASSWORD;
    if (account.equals(STAFF)) return STAFF_PASSWORD;
    if (account.equals(ACADEMIC)) return ACADEMIC_PASSWORD;
    return NOBODY_PASSWORD;
  }

  private long auditCount(String action, UUID requestId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.survey_event where tenant_id=? and action=? and request_id=?")) {
      s.setObject(1, TENANT);
      s.setString(2, action);
      s.setObject(3, requestId);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }

  private long auditCountAny(String action) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.survey_event where tenant_id=? and action=?")) {
      s.setObject(1, TENANT);
      s.setString(2, action);
      try (var r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
  }
}
