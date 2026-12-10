package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.admissions.api.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ChannelTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER = UUID.randomUUID(),
      OPS = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      CHANNEL_ONLY = UUID.randomUUID(),
      CATALOG_ADMIN = UUID.randomUUID();
  static final String CATALOG_PASSWORD = UUID.randomUUID().toString();
  @LocalServerPort int port;
  @Autowired ChannelQueries queries;
  @Autowired ChannelCommands commands;
  @Autowired AdmissionSourceQueries sourceQueries;
  @Autowired AdmissionSourceCommands sourceCommands;
  @Autowired CustomerCommands customerCommands;
  @Autowired CustomerQueries customerQueries;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'渠道机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','渠道学校')",
          school,
          TENANT,
          school);
    for (var user : List.of(OPS, READER, CHANNEL_ONLY, CATALOG_ADMIN))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          user,
          TENANT,
          "channel-" + user,
          "unused");
    update(
        "update identity.account set password_hash=? where id=?",
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(CATALOG_PASSWORD),
        CATALOG_ADMIN);
    for (var action : List.of("CHANNEL_READ", "CHANNEL_MAINTAIN"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          OPS,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'CHANNEL_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    for (var school : List.of(SCHOOL, OTHER))
      for (var action :
          List.of("CHANNEL_READ", "CHANNEL_MAINTAIN", "CUSTOMER_READ", "CUSTOMER_MAINTAIN"))
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
            TENANT,
            CATALOG_ADMIN,
            school,
            action);
    for (var school : List.of(SCHOOL, OTHER))
      for (var action : List.of("CHANNEL_READ", "CHANNEL_MAINTAIN"))
        update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
            TENANT,
            CHANNEL_ONLY,
            school,
            action);
  }

  @Test
  void admissionSourceRoutesArePublishedInTheGeneratedContract() throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var csrfResponse =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/csrf"))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(csrfResponse.statusCode()).isEqualTo(200);
    var csrf = mapper.readTree(csrfResponse.body()).get("token").asText();
    var username = "channel-" + CATALOG_ADMIN;
    var login =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", csrf)
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + URLEncoder.encode(username, StandardCharsets.UTF_8)
                            + "&password="
                            + URLEncoder.encode(CATALOG_PASSWORD, StandardCharsets.UTF_8)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(login.statusCode()).isEqualTo(204);
    var response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v3/api-docs"))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    var document = mapper.readTree(response.body());
    var paths = document.path("paths");
    assertThat(paths.has("/api/admissions/sources")).isTrue();
    assertThat(paths.has("/api/admissions/sources/customer-options")).isTrue();
    assertThat(paths.has("/api/admissions/sources/{id}/update")).isTrue();
    assertThat(paths.has("/api/admissions/sources/{id}/move-impact")).isTrue();
    assertThat(paths.has("/api/admissions/sources/{id}/move")).isTrue();
    assertThat(paths.has("/api/admissions/sources/{id}/customer-reassignment-impact")).isTrue();
    assertThat(paths.has("/api/admissions/sources/{id}/customer-reassignment")).isTrue();
    assertThat(paths.has("/api/admissions/sources/batch/preview")).isTrue();
    assertThat(paths.has("/api/admissions/sources/batch")).isTrue();
    assertThat(paths.has("/api/admissions/sources/school-options")).isTrue();
    assertThat(paths.has("/api/admissions/channels/role-scope-options")).isTrue();
    var schemas = document.path("components").path("schemas");
    assertThat(schemas.has("AdmissionSourceTreeView")).isTrue();
    assertThat(schemas.has("AdmissionSourceCategoryView")).isTrue();
    assertThat(schemas.has("CustomerSourceReassignmentImpact")).isTrue();
    assertThat(schemas.has("SourceCategoryImportPreview")).isTrue();
    assertThat(schemas.has("ChannelScopeOption")).isTrue();
    Files.writeString(Path.of("target/openapi.json"), response.body());
  }

  @Test
  void tenantSourceTreeIsSeparateFromChannelsAndSchoolOptionsRespectScope() {
    var suffix = UUID.randomUUID().toString().substring(0, 8);
    var createId = UUID.randomUUID();
    var root =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        createId, null, "ROOT-" + suffix, "线上", 10)));
    var replay =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        createId, null, "ROOT-" + suffix, "线上", 10)));
    assertThat(replay.id()).isEqualTo(root.id());
    assertThat(root.level()).isEqualTo(1);

    var sub =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(), root.id(), "SUB-" + suffix, "搜索", 20)));
    var detail =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(), sub.id(), "DETAIL-" + suffix, "自然搜索", 30)));
    assertThat(sub.level()).isEqualTo(2);
    assertThat(detail.level()).isEqualTo(3);

    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        sourceCommands.create(
                            new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                                UUID.randomUUID(), null, "LIMITED-" + suffix, "范围不足", 0))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var configVersion =
        asActor(
            OPS,
            () ->
                sourceCommands.replaceSchoolOptions(
                    new AdmissionSourceCommands.AdmissionSourceOptionsReplace(
                        SCHOOL, 0L, List.of(root.id(), detail.id()))));
    assertThat(configVersion).isEqualTo(1L);
    var tree = asActor(OPS, () -> sourceQueries.tree(SCHOOL));
    assertThat(tree.canManageCatalog()).isFalse();
    assertThat(tree.schoolConfigurationVersion()).isEqualTo(1L);
    assertThat(tree.items())
        .filteredOn(item -> Set.of(root.id(), detail.id()).contains(item.id()))
        .extracting(AdmissionSourceQueries.AdmissionSourceCategoryView::availableInSchool)
        .containsExactlyInAnyOrder(true, true);
    assertThat(asActor(CATALOG_ADMIN, () -> sourceQueries.tree(OTHER).items()))
        .filteredOn(item -> item.id().equals(root.id()))
        .singleElement()
        .extracting(AdmissionSourceQueries.AdmissionSourceCategoryView::availableInSchool)
        .isEqualTo(false);
    assertThat(asActor(CATALOG_ADMIN, () -> sourceQueries.tree(OTHER).canManageCatalog())).isTrue();

    assertThatThrownBy(
            () ->
                asActor(
                    CATALOG_ADMIN,
                    () ->
                        sourceCommands.update(
                            root.id(),
                            new AdmissionSourceCommands.AdmissionSourceCategoryUpdate(
                                "线上", false, 10, 0L))))
        .isInstanceOf(AdmissionSourceConflict.class)
        .extracting("code")
        .isEqualTo("ACTIVE_CHILDREN");
    assertThatThrownBy(
            () ->
                asActor(
                    CATALOG_ADMIN,
                    () ->
                        sourceCommands.update(
                            detail.id(),
                            new AdmissionSourceCommands.AdmissionSourceCategoryUpdate(
                                "自然搜索", false, 30, 0L))))
        .isInstanceOf(AdmissionSourceConflict.class)
        .extracting("code")
        .isEqualTo("SCHOOL_OPTIONS_EXIST");
    var cleanedConfigurationVersion =
        asActor(
            OPS,
            () ->
                sourceCommands.replaceSchoolOptions(
                    new AdmissionSourceCommands.AdmissionSourceOptionsReplace(
                        SCHOOL, 1L, List.of(root.id()))));
    assertThat(cleanedConfigurationVersion).isEqualTo(2L);
    var deactivatedDetail =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.update(
                    detail.id(),
                    new AdmissionSourceCommands.AdmissionSourceCategoryUpdate(
                        "自然搜索", false, 30, detail.version())));
    assertThat(deactivatedDetail.active()).isFalse();
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        sourceCommands.replaceSchoolOptions(
                            new AdmissionSourceCommands.AdmissionSourceOptionsReplace(
                                SCHOOL, 0L, List.of(root.id())))))
        .isInstanceOf(AdmissionSourceConflict.class)
        .extracting("code")
        .isEqualTo("VERSION_CONFLICT");
  }

  @Test
  void sourceCategoryBatchImportPreviewsAllRowsAndCommitsAtomically() throws Exception {
    var suffix = UUID.randomUUID().toString().substring(0, 8);
    var rootCode = "IMP-A-" + suffix;
    var detailCode = "IMP-B-" + suffix;
    var validRows =
        List.of(
            new AdmissionSourceQueries.SourceCategoryImportRow(rootCode, null, "导入来源", "10"),
            new AdmissionSourceQueries.SourceCategoryImportRow(detailCode, rootCode, "导入细分", "20"));
    var before = count("select count(*) from admissions.source_category");
    var invalidPreview =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceQueries.previewImport(
                    new AdmissionSourceQueries.SourceCategoryImportPreviewRequest(
                        List.of(
                            new AdmissionSourceQueries.SourceCategoryImportRow(
                                "BAD-" + suffix, "MISSING-" + suffix, "错误子级", "0")))));
    assertThat(invalidPreview.invalidRows()).isEqualTo(1);
    assertThat(count("select count(*) from admissions.source_category")).isEqualTo(before);

    var preview =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceQueries.previewImport(
                    new AdmissionSourceQueries.SourceCategoryImportPreviewRequest(validRows)));
    assertThat(preview.totalRows()).isEqualTo(2);
    assertThat(preview.validRows()).isEqualTo(2);
    assertThat(preview.invalidRows()).isZero();
    var requestId = UUID.randomUUID();
    asActor(
        CATALOG_ADMIN,
        () ->
            sourceCommands.create(
                new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                    UUID.randomUUID(), null, "STALE-" + suffix, "预览后新增", 30)));
    var staleCommand =
        new AdmissionSourceCommands.SourceCategoryImport(
            requestId, validRows, preview.previewToken(), 2);
    assertThatThrownBy(
            () -> asActor(CATALOG_ADMIN, () -> sourceCommands.importCategories(staleCommand)))
        .isInstanceOf(AdmissionSourceConflict.class)
        .extracting("code")
        .isEqualTo("IMPORT_PREVIEW_STALE");
    assertThat(
            count(
                "select count(*) from admissions.source_category where code in (?,?)",
                rootCode,
                detailCode))
        .isZero();
    preview =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceQueries.previewImport(
                    new AdmissionSourceQueries.SourceCategoryImportPreviewRequest(validRows)));
    var mismatchedConfirmation =
        new AdmissionSourceCommands.SourceCategoryImport(
            requestId, validRows, preview.previewToken(), 1);
    assertThatThrownBy(
            () ->
                asActor(
                    CATALOG_ADMIN, () -> sourceCommands.importCategories(mismatchedConfirmation)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("确认数量与预览行数不一致，整批未写入");
    assertThat(count("select count(*) from admissions.source_category")).isEqualTo(before + 1);

    var command =
        new AdmissionSourceCommands.SourceCategoryImport(
            requestId, validRows, preview.previewToken(), 2);
    var result = asActor(CATALOG_ADMIN, () -> sourceCommands.importCategories(command));
    assertThat(result.importedCount()).isEqualTo(2);
    assertThat(result.replayed()).isFalse();
    var imported =
        asActor(CATALOG_ADMIN, () -> sourceQueries.tree(SCHOOL).items()).stream()
            .filter(item -> item.code().equals(rootCode) || item.code().equals(detailCode))
            .toList();
    assertThat(imported).hasSize(2);
    assertThat(imported)
        .filteredOn(item -> item.code().equals(detailCode))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.level()).isEqualTo(2);
              assertThat(item.parentId()).isEqualTo(imported.getFirst().id());
            });
    var replay = asActor(CATALOG_ADMIN, () -> sourceCommands.importCategories(command));
    assertThat(replay.importedCount()).isEqualTo(2);
    assertThat(replay.replayed()).isTrue();
    assertThat(
            count(
                "select count(*) from admissions.source_category where code in (?,?)",
                rootCode,
                detailCode))
        .isEqualTo(2);

    var sourceTree = asActor(CATALOG_ADMIN, () -> sourceQueries.tree(SCHOOL));
    var schoolOptions =
        sourceTree.items().stream()
            .filter(item -> item.availableInSchool())
            .map(AdmissionSourceQueries.AdmissionSourceCategoryView::id)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    schoolOptions.addAll(
        imported.stream().map(AdmissionSourceQueries.AdmissionSourceCategoryView::id).toList());
    asActor(
        CATALOG_ADMIN,
        () ->
            sourceCommands.replaceSchoolOptions(
                new AdmissionSourceCommands.AdmissionSourceOptionsReplace(
                    SCHOOL, sourceTree.schoolConfigurationVersion(), List.copyOf(schoolOptions))));
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'CUSTOMER_PHONE_READ','ALLOW')",
        TENANT,
        CATALOG_ADMIN,
        SCHOOL);
    var channel =
        asActor(
            CATALOG_ADMIN,
            () ->
                commands.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "导入来源联验渠道")));
    var phone =
        "138"
            + UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 8)
                .replaceAll("[a-f]", "0");
    var customer =
        asActor(
                CATALOG_ADMIN,
                () ->
                    customerCommands.create(
                        new CustomerCommands.CustomerCreate(
                            UUID.randomUUID(),
                            SCHOOL,
                            "来源导入联验客户",
                            phone,
                            channel.id(),
                            imported.stream()
                                .filter(item -> item.code().equals(detailCode))
                                .findFirst()
                                .orElseThrow()
                                .id(),
                            null)))
            .customer();
    assertThat(customer.sourceCategoryName()).isEqualTo("导入细分");
    assertThat(
            asActor(
                    CATALOG_ADMIN,
                    () ->
                        customerQueries
                            .list(SCHOOL, 0, 100, channel.id(), customer.sourceCategoryId())
                            .items())
                .stream()
                .map(Customer::id))
        .contains(customer.id());
  }

  @Test
  void movingSourceCategoryPreviewsAndConfirmsAffectedCustomerCount() throws Exception {
    var suffix = UUID.randomUUID().toString().substring(0, 8);
    var root =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(), null, "MOVE-A-" + suffix, "原一级", 0)));
    var target =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(), null, "MOVE-B-" + suffix, "目标一级", 0)));
    var child =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(), root.id(), "MOVE-C-" + suffix, "待移动", 0)));
    var detail =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(), child.id(), "MOVE-D-" + suffix, "下级明细", 0)));
    var firstCustomer = UUID.randomUUID();
    var secondCustomer = UUID.randomUUID();
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,name,phone,normalized_phone,source_category_id,owner_id) values (?,?,?,?,?,?,?,?,?)",
        firstCustomer,
        TENANT,
        SCHOOL,
        CATALOG_ADMIN,
        "合成客户一",
        "13800000001",
        "13800000001",
        child.id(),
        CATALOG_ADMIN);
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,name,phone,normalized_phone,source_category_id,owner_id) values (?,?,?,?,?,?,?,?,?)",
        secondCustomer,
        TENANT,
        SCHOOL,
        CATALOG_ADMIN,
        "合成客户二",
        "13800000002",
        "13800000002",
        detail.id(),
        CATALOG_ADMIN);

    var impact = asActor(CATALOG_ADMIN, () -> sourceQueries.previewMove(child.id(), target.id()));
    assertThat(impact.currentParentId()).isEqualTo(root.id());
    assertThat(impact.targetParentId()).isEqualTo(target.id());
    assertThat(impact.targetLevel()).isEqualTo(2);
    assertThat(impact.subtreeCategoryCount()).isEqualTo(2);
    assertThat(impact.affectedCustomerCount()).isEqualTo(2);

    assertThatThrownBy(
            () ->
                asActor(
                    CATALOG_ADMIN,
                    () ->
                        sourceCommands.move(
                            child.id(),
                            new AdmissionSourceCommands.AdmissionSourceCategoryMove(
                                target.id(), impact.expectedVersion(), 1L))))
        .isInstanceOf(AdmissionSourceConflict.class)
        .extracting("code")
        .isEqualTo("IMPACT_CONFIRMATION_REQUIRED");

    var moved =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.move(
                    child.id(),
                    new AdmissionSourceCommands.AdmissionSourceCategoryMove(
                        target.id(), impact.expectedVersion(), impact.affectedCustomerCount())));
    assertThat(moved.parentId()).isEqualTo(target.id());
    assertThat(moved.level()).isEqualTo(2);
    var tree = asActor(CATALOG_ADMIN, () -> sourceQueries.tree(SCHOOL).items());
    assertThat(tree)
        .filteredOn(item -> item.id().equals(detail.id()))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.level()).isEqualTo(3);
              assertThat(item.version()).isEqualTo(1);
            });
    assertThat(
            count(
                "select count(*) from admissions.customer where id in (?,?) and source_category_id in (?,?)",
                firstCustomer,
                secondCustomer,
                child.id(),
                detail.id()))
        .isEqualTo(2);
    assertThat(
            count(
                "select count(*) from audit.admission_source_event where category_id=? and action='CATEGORY_UPDATED' and changed_fields='parent_id,affected_customer_count=2'",
                child.id()))
        .isEqualTo(1);

    assertThatThrownBy(
            () -> asActor(CATALOG_ADMIN, () -> sourceQueries.previewMove(target.id(), detail.id())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("不能将分类移动到自身或其下级分类");
  }

  @Test
  void historicalCustomerSourceReassignmentRequiresPreviewConfirmationAndIsIdempotent()
      throws Exception {
    var suffix = UUID.randomUUID().toString().substring(0, 8);
    var reassignmentSchool = UUID.randomUUID();
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','来源调整测试校')",
        reassignmentSchool,
        TENANT,
        reassignmentSchool);
    for (var action :
        List.of("CHANNEL_READ", "CHANNEL_MAINTAIN", "CUSTOMER_READ", "CUSTOMER_MAINTAIN"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          CATALOG_ADMIN,
          reassignmentSchool,
          action);
    for (var action : List.of("CHANNEL_READ", "CHANNEL_MAINTAIN"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          CHANNEL_ONLY,
          reassignmentSchool,
          action);
    var source =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(), null, "BULK-SRC-" + suffix, "原来源", 0)));
    var target =
        asActor(
            CATALOG_ADMIN,
            () ->
                sourceCommands.create(
                    new AdmissionSourceCommands.AdmissionSourceCategoryCreate(
                        UUID.randomUUID(), null, "BULK-DST-" + suffix, "目标来源", 1)));
    asActor(
        CATALOG_ADMIN,
        () ->
            sourceCommands.replaceSchoolOptions(
                new AdmissionSourceCommands.AdmissionSourceOptionsReplace(
                    reassignmentSchool, 0L, List.of(source.id()))));
    assertThatThrownBy(
            () ->
                asActor(
                    CHANNEL_ONLY,
                    () -> sourceQueries.previewCustomerReassignment(source.id(), target.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var firstCustomer = UUID.randomUUID();
    var secondCustomer = UUID.randomUUID();
    for (var customerId : List.of(firstCustomer, secondCustomer)) {
      var phone = "139" + customerId.toString().substring(0, 8);
      update(
          "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,normalized_phone,source_category_id) values (?,?,?,?,?,?,?,?,?)",
          customerId,
          TENANT,
          reassignmentSchool,
          CATALOG_ADMIN,
          CATALOG_ADMIN,
          "合成来源客户",
          phone,
          phone,
          source.id());
    }

    var blockedPreview =
        asActor(
            CATALOG_ADMIN,
            () -> sourceQueries.previewCustomerReassignment(source.id(), target.id()));
    assertThat(blockedPreview.affectedCustomerCount()).isEqualTo(2);
    assertThat(blockedPreview.unavailableSchoolCustomerCount()).isEqualTo(2);
    assertThatThrownBy(
            () ->
                asActor(
                    CATALOG_ADMIN,
                    () ->
                        sourceCommands.reassignCustomers(
                            source.id(),
                            new AdmissionSourceCommands.CustomerSourceReassignment(
                                UUID.randomUUID(), target.id(), 0L, 0L, 2L))))
        .isInstanceOf(AdmissionSourceConflict.class)
        .extracting("code")
        .isEqualTo("TARGET_UNAVAILABLE_IN_SCHOOL");

    asActor(
        CATALOG_ADMIN,
        () ->
            sourceCommands.replaceSchoolOptions(
                new AdmissionSourceCommands.AdmissionSourceOptionsReplace(
                    reassignmentSchool, 1L, List.of(source.id(), target.id()))));
    var impact =
        asActor(
            CATALOG_ADMIN,
            () -> sourceQueries.previewCustomerReassignment(source.id(), target.id()));
    assertThat(impact.unavailableSchoolCustomerCount()).isZero();
    var requestId = UUID.randomUUID();
    var command =
        new AdmissionSourceCommands.CustomerSourceReassignment(
            requestId,
            target.id(),
            impact.sourceCategoryVersion(),
            impact.targetCategoryVersion(),
            impact.affectedCustomerCount());
    assertThatThrownBy(
            () ->
                asActor(
                    CATALOG_ADMIN,
                    () ->
                        sourceCommands.reassignCustomers(
                            source.id(),
                            new AdmissionSourceCommands.CustomerSourceReassignment(
                                requestId,
                                target.id(),
                                impact.sourceCategoryVersion(),
                                impact.targetCategoryVersion(),
                                1L))))
        .isInstanceOf(AdmissionSourceConflict.class)
        .extracting("code")
        .isEqualTo("IMPACT_CONFIRMATION_REQUIRED");
    var result =
        asActor(CATALOG_ADMIN, () -> sourceCommands.reassignCustomers(source.id(), command));
    assertThat(result.reassignedCustomerCount()).isEqualTo(2);
    assertThat(result.replayed()).isFalse();
    assertThat(
            count(
                "select count(*) from admissions.customer where id in (?,?) and source_category_id=? and version=1",
                firstCustomer,
                secondCustomer,
                target.id()))
        .isEqualTo(2);
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and request_id=? and customer_id in (?,?) and action='SOURCE_REASSIGNED' and detail=?",
                TENANT,
                requestId,
                firstCustomer,
                secondCustomer,
                source.id() + ">" + target.id()))
        .isEqualTo(2);
    var replay =
        asActor(CATALOG_ADMIN, () -> sourceCommands.reassignCustomers(source.id(), command));
    assertThat(replay.reassignedCustomerCount()).isEqualTo(2);
    assertThat(replay.replayed()).isTrue();
    assertThat(
            count(
                "select count(*) from audit.customer_event where tenant_id=? and request_id=? and action='SOURCE_REASSIGNED'",
                TENANT,
                requestId))
        .isEqualTo(2);
  }

  <T> T asActor(UUID user, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(user), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  @Test
  void contactMethodIsVisibleOnlyWithExplicitPermissionInTheChannelSchool() throws Exception {
    var channel =
        asActor(
            OPS,
            () ->
                commands.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "联系人渠道")));
    var method = "测试联系方式 wx-example-117";
    var saved =
        asActor(
            OPS,
            () ->
                commands.updateContact(
                    channel.id(),
                    new ChannelCommands.ChannelContactUpdate("渠道对接人", method, channel.version())));
    assertThat(saved.contactName()).isEqualTo("渠道对接人");
    assertThat(asActor(READER, () -> queries.list(SCHOOL, 0, 100).items()))
        .filteredOn(row -> channel.id().equals(row.id()))
        .singleElement()
        .satisfies(
            row -> {
              var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
              assertThat(mapper.writeValueAsString(row))
                  .contains("渠道对接人")
                  .doesNotContain(method, "contactMethod");
            });
    assertThatThrownBy(() -> asActor(OPS, () -> commands.revealContact(channel.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.updateContact(
                            channel.id(),
                            new ChannelCommands.ChannelContactUpdate("禁止", null, saved.version()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'CHANNEL_CONTACT_READ','ALLOW')",
        TENANT,
        READER,
        OTHER);
    assertThatThrownBy(() -> asActor(READER, () -> commands.revealContact(channel.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'CHANNEL_CONTACT_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    assertThat(asActor(READER, () -> queries.capabilities().schools()).getFirst().canReadContact())
        .isTrue();
    assertThat(asActor(READER, () -> commands.revealContact(channel.id())).contactMethod())
        .isEqualTo(method);
    assertThat(
            count(
                "select count(*) from audit.channel_event where channel_id=? and actor_id=?"
                    + " and action='CONTACT_VIEWED' and changed_fields='contact_name,contact_method'",
                channel.id(),
                READER))
        .isEqualTo(1);
    var renamed =
        asActor(
            OPS,
            () ->
                commands.updateContact(
                    channel.id(),
                    new ChannelCommands.ChannelContactUpdate("渠道新联系人", null, saved.version())));
    assertThat(asActor(READER, () -> commands.revealContact(channel.id())).contactMethod())
        .isEqualTo(method);
    asActor(
        OPS,
        () ->
            commands.updateContact(
                channel.id(),
                new ChannelCommands.ChannelContactUpdate(null, "", renamed.version())));
    assertThat(asActor(READER, () -> commands.revealContact(channel.id())).contactMethod())
        .isNull();
    update(
        "delete from identity.account_permission where account_id=? and action='CHANNEL_CONTACT_READ'",
        READER);
    assertThatThrownBy(() -> asActor(READER, () -> commands.revealContact(channel.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void addressRespectsSchoolPermissionsAndSharedVersion() throws Exception {
    var channel =
        asActor(
            OPS,
            () ->
                commands.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "地址渠道")));
    assertThat(asActor(READER, () -> queries.address(channel.id())).address()).isEmpty();
    var saved =
        asActor(
            OPS,
            () ->
                commands.updateAddress(
                    channel.id(), new ChannelCommands.ChannelAddressUpdate("  上海市示例路  ", 0L)));
    assertThat(saved.address()).isEqualTo("上海市示例路");
    assertThat(saved.version()).isEqualTo(1);
    assertThat(asActor(READER, () -> queries.address(channel.id()))).isEqualTo(saved);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.updateAddress(
                            channel.id(), new ChannelCommands.ChannelAddressUpdate("其他地址", 1L))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.update(
                            channel.id(), new ChannelCommands.ChannelUpdate("新名称", true, 0L))))
        .isInstanceOf(ChannelConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.updateAddress(
                            channel.id(), new ChannelCommands.ChannelAddressUpdate("过期地址", 0L))))
        .isInstanceOf(ChannelConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.updateAddress(
                            channel.id(),
                            new ChannelCommands.ChannelAddressUpdate("x".repeat(51), 1L))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(
            count(
                "select count(*) from audit.channel_event where tenant_id=? and channel_id=? and action='UPDATED' and changed_fields='address'",
                TENANT,
                channel.id()))
        .isEqualTo(1);
    var other = UUID.randomUUID();
    update(
        "insert into admissions.channel(id,tenant_id,school_id,name) values (?,?,?,'其他学校渠道')",
        other,
        TENANT,
        OTHER);
    assertThatThrownBy(() -> asActor(OPS, () -> queries.address(other)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    var response = asActor(READER, () -> new ChannelHttp(queries, commands).address(channel.id()));
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
  }

  @Test
  void createIsIdempotentAndConflictingReplayIsRejected() {
    var request = new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "口碑推荐");
    var created = asActor(OPS, () -> commands.create(request));
    assertThat(asActor(OPS, () -> commands.create(request))).isEqualTo(created);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.create(
                            new ChannelCommands.ChannelCreate(
                                request.requestId(), SCHOOL, "其他渠道"))))
        .isInstanceOf(ChannelConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    var updated =
        asActor(
            OPS,
            () ->
                commands.update(
                    created.id(), new ChannelCommands.ChannelUpdate("口碑渠道", false, 0L)));
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.active()).isFalse();
    assertThat(asActor(OPS, () -> commands.create(request))).isEqualTo(created);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.update(
                            created.id(), new ChannelCommands.ChannelUpdate("过期修改", true, 0L))))
        .isInstanceOf(ChannelConflict.class)
        .hasMessage("VERSION_CONFLICT");
  }

  @Test
  void readOnlyAndOutOfScopeCannotMutateOrReadAnotherSchool() {
    var channel =
        asActor(
            OPS,
            () ->
                commands.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "公开课咨询")));
    assertThat(asActor(READER, () -> queries.list(SCHOOL, 0, 20)).items())
        .extracting(Channel::id)
        .contains(channel.id());
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.update(
                            channel.id(), new ChannelCommands.ChannelUpdate("修改", true, 0L))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(OPS, () -> queries.list(OTHER, 0, 20)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.create(
                            new ChannelCommands.ChannelCreate(UUID.randomUUID(), OTHER, "越范围"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void validationAndPaginationAreExplicit() {
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        commands.create(
                            new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "  "))))
        .isInstanceOf(IllegalArgumentException.class);
    for (int i = 0; i < 3; i++) {
      final int n = i;
      asActor(
          OPS,
          () ->
              commands.create(
                  new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "分页" + n)));
    }
    var first = asActor(OPS, () -> queries.list(SCHOOL, 0, 2));
    var second = asActor(OPS, () -> queries.list(SCHOOL, 1, 2));
    assertThat(first.items()).hasSize(2);
    assertThat(first.hasMore()).isTrue();
    assertThat(first.items())
        .extracting(Channel::id)
        .doesNotContainAnyElementsOf(second.items().stream().map(Channel::id).toList());
  }

  @Test
  void otherTenantCannotReadOrModifyChannel() throws Exception {
    var tenant = UUID.randomUUID();
    var school = UUID.randomUUID();
    var user = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'其他机构')", tenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','其他机构学校')",
        school,
        tenant,
        school);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        user,
        tenant,
        "channel-foreign-" + user,
        "unused");
    for (var action : List.of("CHANNEL_READ", "CHANNEL_MAINTAIN"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          tenant,
          user,
          school,
          action);
    var channel =
        asActor(
            OPS,
            () ->
                commands.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "本机构渠道")));
    assertThatThrownBy(
            () ->
                asActor(
                    user,
                    () ->
                        commands.update(
                            channel.id(), new ChannelCommands.ChannelUpdate("越租户", true, 0L))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(user, () -> queries.list(SCHOOL, 0, 20)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void deniedAndRolledBackWritesHaveIndependentAudit() throws Exception {
    var request = new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "回滚渠道");
    assertThatThrownBy(
            () ->
                asActor(
                    OPS,
                    () ->
                        tx.execute(
                            TENANT,
                            () -> {
                              commands.create(request);
                              throw new IllegalStateException("回滚外层事务");
                            })))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            count(
                "select count(*) from admissions.channel where tenant_id=? and name='回滚渠道'",
                TENANT))
        .isZero();
    assertThat(
            count(
                "select count(*) from audit.operation_failure where tenant_id=? and actor_id=? and action='CHANNEL_CREATE' and code='TRANSACTION_ROLLED_BACK'",
                TENANT,
                OPS))
        .isGreaterThanOrEqualTo(1);
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.create(
                            new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "只读写入"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(
            count(
                "select count(*) from audit.operation_failure where tenant_id=? and actor_id=? and action='CHANNEL_CREATE' and code='ACCESS_DENIED'",
                TENANT,
                READER))
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  void waitingWriteRechecksPermissionAfterRevocation() throws Exception {
    var user = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        user,
        TENANT,
        "channel-queued-" + user,
        "unused");
    for (var action : List.of("CHANNEL_READ", "CHANNEL_MAINTAIN"))
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          user,
          SCHOOL,
          action);
    var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
    try (var connection = EngineeringTest.admin()) {
      connection.setAutoCommit(false);
      try (var lock =
          connection.prepareStatement("select pg_advisory_xact_lock(hashtextextended(?,0))")) {
        lock.setString(1, "authorization:" + TENANT);
        lock.execute();
      }
      try (var revoke =
          connection.prepareStatement(
              "delete from identity.account_permission where tenant_id=? and account_id=? and action='CHANNEL_MAINTAIN'")) {
        revoke.setObject(1, TENANT);
        revoke.setObject(2, user);
        revoke.executeUpdate();
      }
      var queued =
          executor.submit(
              () ->
                  asActor(
                      user,
                      () ->
                          commands.create(
                              new ChannelCommands.ChannelCreate(
                                  UUID.randomUUID(), SCHOOL, "撤权排队"))));
      boolean waiting = false;
      for (int i = 0; i < 100; i++) {
        if (count(
                "select count(*) from pg_stat_activity where usename='ts_app' and wait_event='advisory' and query like '%pg_advisory_xact_lock%'")
            > 0) {
          waiting = true;
          break;
        }
        Thread.sleep(25);
      }
      assertThat(waiting).as("渠道写入等待机构锁").isTrue();
      connection.commit();
      assertThatThrownBy(() -> queued.get(20, java.util.concurrent.TimeUnit.SECONDS))
          .hasCauseInstanceOf(org.springframework.security.access.AccessDeniedException.class);
      assertThat(
              count(
                  "select count(*) from admissions.channel where tenant_id=? and name='撤权排队'",
                  TENANT))
          .isZero();
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void roleChannelEntityScopeFiltersCustomersAndBlocksOutOfRangeReadsAndWrites() throws Exception {
    var suffix = UUID.randomUUID().toString().substring(0, 8);
    var scopedAccount = UUID.randomUUID();
    var scopeManager = UUID.randomUUID();
    var roleId = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        scopedAccount,
        TENANT,
        "channel-scoped-" + scopedAccount,
        "unused");
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
        scopeManager,
        TENANT,
        "channel-scope-manager-" + scopeManager,
        "unused");
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'AUTHORIZATION_MANAGE','ALLOW')",
        TENANT,
        scopeManager,
        SCHOOL);
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        roleId,
        TENANT,
        "CHANNEL_SCOPE_" + suffix,
        "渠道范围测试");
    for (var action :
        List.of(
            "CHANNEL_READ",
            "CHANNEL_MAINTAIN",
            "CUSTOMER_READ",
            "CUSTOMER_MAINTAIN",
            "CUSTOMER_PHONE_READ"))
      update(
          "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,?,'ALLOW')",
          TENANT,
          roleId,
          action);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        scopedAccount,
        roleId,
        SCHOOL);

    var visible =
        asActor(
            OPS,
            () ->
                commands.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "范围内-" + suffix)));
    var hidden =
        asActor(
            OPS,
            () ->
                commands.create(
                    new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "范围外-" + suffix)));
    assertThat(asActor(scopeManager, () -> queries.roleScopeOptions(List.of(SCHOOL))))
        .extracting(ChannelQueries.ChannelScopeOption::id)
        .contains(visible.id(), hidden.id());
    assertThatThrownBy(() -> asActor(scopeManager, () -> queries.roleScopeOptions(List.of(OTHER))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    for (var level : List.of("READ", "MAINTAIN")) {
      update(
          "insert into identity.role_channel_scope(tenant_id,role_id,school_id,access_level,scope_mode) values (?,?,?,?,'SELECTED')",
          TENANT,
          roleId,
          SCHOOL,
          level);
      update(
          "insert into identity.role_channel_member(tenant_id,role_id,school_id,access_level,channel_id) values (?,?,?,?,?)",
          TENANT,
          roleId,
          SCHOOL,
          level,
          visible.id());
    }

    var visibleCustomer = UUID.randomUUID();
    var hiddenCustomer = UUID.randomUUID();
    for (var entry :
        List.of(Map.entry(visibleCustomer, visible.id()), Map.entry(hiddenCustomer, hidden.id()))) {
      var phone = "139" + entry.getKey().toString().replace("-", "").substring(0, 8);
      update(
          "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,normalized_phone,channel_id) values (?,?,?,?,?,?,?,?,?)",
          entry.getKey(),
          TENANT,
          SCHOOL,
          scopedAccount,
          scopedAccount,
          "渠道范围客户",
          phone,
          phone,
          entry.getValue());
    }

    assertThat(asActor(scopedAccount, () -> queries.list(SCHOOL, 0, 20)).items())
        .extracting(Channel::id)
        .containsExactly(visible.id());
    assertThatThrownBy(() -> asActor(scopedAccount, () -> queries.address(hidden.id())))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    scopedAccount,
                    () ->
                        commands.update(
                            hidden.id(), new ChannelCommands.ChannelUpdate("改名", true, 0L))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    scopedAccount,
                    () ->
                        commands.create(
                            new ChannelCommands.ChannelCreate(UUID.randomUUID(), SCHOOL, "新渠道"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    var customers = asActor(scopedAccount, () -> customerQueries.list(SCHOOL, 0, 20));
    assertThat(customers.items()).extracting(Customer::id).containsExactly(visibleCustomer);
    assertThat(customers.items().getFirst().channelId()).isEqualTo(visible.id());
    assertThatThrownBy(
            () ->
                asActor(
                    scopedAccount,
                    () ->
                        customerCommands.create(
                            new CustomerCommands.CustomerCreate(
                                UUID.randomUUID(),
                                SCHOOL,
                                "外渠道写入",
                                "13877770101",
                                hidden.id(),
                                null,
                                null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  private long count(String query, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }
}
