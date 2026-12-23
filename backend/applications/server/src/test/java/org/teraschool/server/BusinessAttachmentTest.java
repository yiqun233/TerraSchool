package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.funds.api.FundsCommands;
import org.teraschool.funds.api.FundsVersion;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BusinessAttachmentTest {
  static final Map<String, byte[]> objects = new ConcurrentHashMap<>();
  static final AtomicBoolean failNextPutAfterStore = new AtomicBoolean();
  static final HttpServer store = startStore();

  @Autowired BusinessAttachmentService attachments;
  @Autowired org.teraschool.migration.api.LegacyMigration migration;
  @Autowired FundsCommands funds;
  @Autowired TenantTransactions tx;
  @Autowired DSLContext sql;
  @LocalServerPort int port;

  AuthorizationManagementTest fixture;
  UUID receipt, secondReceipt;

  static HttpServer startStore() {
    try {
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/",
          exchange -> {
            String key = exchange.getRequestURI().getPath();
            if (exchange.getRequestMethod().equals("PUT")) {
              objects.put(key, exchange.getRequestBody().readAllBytes());
              if (failNextPutAfterStore.compareAndSet(true, false)) {
                exchange.sendResponseHeaders(501, -1);
                exchange.close();
                return;
              }
              exchange.getResponseHeaders().add("ETag", "\"fake-etag\"");
              exchange.sendResponseHeaders(200, -1);
            } else if (exchange.getRequestMethod().equals("DELETE")) {
              objects.remove(key);
              exchange.sendResponseHeaders(204, -1);
            } else if (exchange.getRequestMethod().equals("GET") && objects.containsKey(key)) {
              byte[] bytes = objects.get(key);
              exchange.sendResponseHeaders(200, bytes.length);
              exchange.getResponseBody().write(bytes);
            } else exchange.sendResponseHeaders(404, -1);
            exchange.close();
          });
      server.start();
      return server;
    } catch (java.io.IOException error) {
      throw new IllegalStateException(error);
    }
  }

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
    registry.add(
        "teraschool.storage.endpoint", () -> "http://127.0.0.1:" + store.getAddress().getPort());
    registry.add("teraschool.storage.region", () -> "us-east-1");
    registry.add("teraschool.storage.bucket", () -> "isolated-test");
    registry.add("teraschool.storage.access-key", () -> "test-only");
    registry.add("teraschool.storage.secret-key", () -> "test-only-secret");
  }

  @BeforeEach
  void seed() throws Exception {
    fixture = new AuthorizationManagementTest();
    fixture.seed();
    for (String action :
        List.of(
            "FUNDS_READ", "FUNDS_RECEIPT", "ATTACHMENT_DOWNLOAD", "PERSONNEL_ATTACHMENT_DOWNLOAD"))
      fixture.grant(fixture.root, action, fixture.a, "ALLOW");
    receipt = UUID.randomUUID();
    secondReceipt = UUID.randomUUID();
    UUID student = UUID.randomUUID();
    tx.execute(
        fixture.tenant,
        () -> {
          sql.execute(
              "insert into archive.student(id,tenant_id,student_no,name,sex,school_id)"
                  + " values (?,?,?,'附件测试学员','FEMALE',?)",
              student,
              fixture.tenant,
              student.toString(),
              fixture.a);
          sql.execute(
              "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,"
                  + "method_label_snapshot,purpose_label_snapshot)"
                  + " values (?,?,?,?,'10.00','CASH',?,'现金','预收或历史收款')",
              receipt,
              fixture.tenant,
              fixture.a,
              student,
              LocalDate.of(2026, 12, 9));
          sql.execute(
              "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,"
                  + "method_label_snapshot,purpose_label_snapshot)"
                  + " values (?,?,?,?,'10.00','CASH',?,'现金','预收或历史收款')",
              secondReceipt,
              fixture.tenant,
              fixture.a,
              student,
              LocalDate.of(2026, 12, 9));
          return null;
        });
  }

  @AfterEach
  void clear() {
    fixture.clear();
    objects.clear();
    failNextPutAfterStore.set(false);
  }

  @AfterAll
  static void closeStore() {
    store.stop(0);
  }

  @Test
  void receiptListDoesNotGrantDownload() throws Exception {
    fixture.as(fixture.root);
    var first =
        attachments.upload(
            BusinessAttachmentService.OwnerKind.RECEIPT,
            receipt,
            new BusinessAttachmentService.Upload(
                UUID.randomUUID(),
                null,
                null,
                "凭证.pdf",
                "%PDF-1.7\nprivate".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    EngineeringTest.update(
        "delete from identity.account_permission where account_id=? and action='ATTACHMENT_DOWNLOAD'",
        fixture.root);
    assertThat(attachments.list(BusinessAttachmentService.OwnerKind.RECEIPT, receipt)).isNotEmpty();
    assertThatThrownBy(
            () ->
                attachments.read(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, first.id()))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void receiptEvidenceCanBeRetriedReplacedReadAndRemovedWithoutLosingHistory() {
    fixture.as(fixture.root);
    byte[] original = "%PDF-1.7\nfirst".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var firstInput =
        new BusinessAttachmentService.Upload(UUID.randomUUID(), null, null, "收款凭证.pdf", original);
    var first =
        attachments.upload(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, firstInput);
    assertThat(attachments.upload(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, firstInput))
        .isEqualTo(first);
    assertThat(
            attachments
                .read(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, first.id())
                .content())
        .isEqualTo(original);

    byte[] revised = "%PDF-1.7\ncorrected".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var second =
        attachments.upload(
            BusinessAttachmentService.OwnerKind.RECEIPT,
            receipt,
            new BusinessAttachmentService.Upload(
                UUID.randomUUID(), first.slotId(), first.version(), "收款凭证.pdf", revised));
    assertThat(second.version()).isEqualTo(2);
    assertThat(second.status()).isEqualTo("ACTIVE");
    assertThat(attachments.list(BusinessAttachmentService.OwnerKind.RECEIPT, receipt))
        .extracting(BusinessAttachmentService.BusinessAttachmentView::status)
        .containsExactly("SUPERSEDED", "ACTIVE");
    assertThat(
            attachments
                .read(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, first.id())
                .content())
        .isEqualTo(original);

    attachments.remove(
        BusinessAttachmentService.OwnerKind.RECEIPT,
        receipt,
        second.id(),
        new BusinessAttachmentService.Remove((long) second.version()));
    assertThat(attachments.list(BusinessAttachmentService.OwnerKind.RECEIPT, receipt))
        .extracting(BusinessAttachmentService.BusinessAttachmentView::status)
        .containsExactly("SUPERSEDED", "REMOVED");
    assertThat(objects).hasSize(2);
    assertThatThrownBy(
            () ->
                attachments.read(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, second.id()))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void uploadRetryRecoversWhenObjectWasStoredButTheFirstResponseFailed() {
    fixture.as(fixture.root);
    byte[] content =
        "%PDF-1.7\nambiguous-store-result".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var request =
        new BusinessAttachmentService.Upload(UUID.randomUUID(), null, null, "收款凭证.pdf", content);
    failNextPutAfterStore.set(true);

    assertThatThrownBy(
            () -> attachments.upload(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, request))
        .isInstanceOf(org.teraschool.platform.api.DocumentUnavailable.class);
    assertThat(objects).hasSize(1);

    var completed =
        attachments.upload(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, request);

    assertThat(attachments.list(BusinessAttachmentService.OwnerKind.RECEIPT, receipt))
        .extracting(BusinessAttachmentService.BusinessAttachmentView::id)
        .containsExactly(completed.id());
    assertThat(
            attachments
                .read(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, completed.id())
                .content())
        .isEqualTo(content);
    assertThat(objects).hasSize(1);
  }

  @Test
  void sameTenantFileContentUsesOneStableFileAcrossBusinessReferences() {
    fixture.as(fixture.root);
    byte[] content = "%PDF-1.7\nshared".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var first =
        attachments.upload(
            BusinessAttachmentService.OwnerKind.RECEIPT,
            receipt,
            new BusinessAttachmentService.Upload(
                UUID.randomUUID(), null, null, "收款凭证.pdf", content));
    var second =
        attachments.upload(
            BusinessAttachmentService.OwnerKind.RECEIPT,
            secondReceipt,
            new BusinessAttachmentService.Upload(
                UUID.randomUUID(), null, null, "退款凭证.pdf", content));
    var references =
        tx.execute(
            fixture.tenant,
            () ->
                sql.fetch(
                        "select file_id,object_key from infra.business_attachment where id in (?,?) order by owner_id",
                        first.id(),
                        second.id())
                    .map(
                        row ->
                            List.of(
                                row.get("file_id", UUID.class),
                                row.get("object_key", String.class))));
    assertThat(references).hasSize(2);
    assertThat(references.get(0).get(0)).isEqualTo(references.get(1).get(0));
    assertThat(references.get(0).get(1)).isEqualTo(references.get(1).get(1));
    assertThat(first.fileId()).isEqualTo(second.fileId());
    assertThat(objects).hasSize(1);
    assertThat(
            attachments
                .read(BusinessAttachmentService.OwnerKind.RECEIPT, secondReceipt, second.id())
                .content())
        .isEqualTo(content);
  }

  @Test
  void legacyPersonnelAttachmentImportsToPrivateStoreAndCanBeRetried() throws Exception {
    fixture.as(fixture.root);
    fixture.grant(fixture.root, "MIGRATION_MANAGE", fixture.a, "ALLOW");
    fixture.grant(fixture.root, "PERSONNEL_READ", fixture.a, "ALLOW");
    fixture.grant(fixture.root, "EMPLOYEE_READ", fixture.a, "ALLOW");
    UUID employee = UUID.randomUUID();
    tx.execute(
        fixture.tenant,
        () -> {
          sql.execute(
              "insert into organization.employee(id,tenant_id,school_id,name,code) values (?,?,?,'旧系统员工','LEG-100')",
              employee,
              fixture.tenant,
              fixture.a);
          return null;
        });
    byte[] content = "legacy employee attachment".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    String sha256 =
        java.util.HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
    var manifest =
        new org.teraschool.migration.api.LegacyPersonnelAttachments.Manifest(
            List.of(
                new org.teraschool.migration.api.LegacyPersonnelAttachments.Attachment(
                    "LEG-A-1", "LEG-100", 2, "教师资格证", "LEG-F-1")),
            List.of(
                new org.teraschool.migration.api.LegacyPersonnelAttachments.FileStore(
                    "LEG-F-1", "pdf", (long) content.length, true, true, sha256)));

    var staged = migration.stagePersonnelAttachments(fixture.a, manifest);
    assertThat(staged.ready()).isEqualTo(1);
    var imported = migration.importPersonnelAttachment(fixture.a, "LEG-A-1", content);
    tx.execute(
        fixture.tenant,
        () -> {
          // 模拟附件事务已提交、进程在迁移映射提交前中断留下的持久状态。
          sql.execute(
              "update migration.legacy_personnel_attachment"
                  + " set status='IMPORTING',target_employee_id=null,target_attachment_id=null,imported_at=null"
                  + " where tenant_id=? and school_id=? and legacy_code='LEG-A-1'",
              fixture.tenant,
              fixture.a);
          return null;
        });
    var retried = migration.importPersonnelAttachment(fixture.a, "LEG-A-1", content);
    var repeated = migration.importPersonnelAttachment(fixture.a, "LEG-A-1", content);

    assertThat(imported.imported()).isEqualTo(1);
    assertThat(retried.imported()).isEqualTo(1);
    assertThat(repeated.imported()).isEqualTo(1);
    assertThat(retried.rows().getFirst().targetAttachmentId())
        .isEqualTo(imported.rows().getFirst().targetAttachmentId());
    assertThat(repeated.rows().getFirst().targetAttachmentId())
        .isEqualTo(imported.rows().getFirst().targetAttachmentId());
    var row =
        tx.execute(
            fixture.tenant,
            () ->
                sql.fetchOne(
                    "select id,owner_id,object_key,content_type,content_size,sha256,status"
                        + " from infra.business_attachment where id=?",
                    imported.rows().getFirst().targetAttachmentId()));
    assertThat(row.get("owner_id", UUID.class)).isEqualTo(employee);
    assertThat(row.get("content_type", String.class)).isEqualTo("application/octet-stream");
    assertThat(row.get("content_size", Long.class)).isEqualTo((long) content.length);
    assertThat(row.get("sha256", String.class)).isEqualTo(sha256);
    assertThat(objects).containsKey("/isolated-test/" + row.get("object_key", String.class));
    assertThat(
            attachments
                .read(
                    BusinessAttachmentService.OwnerKind.PERSONNEL,
                    employee,
                    row.get("id", UUID.class))
                .content())
        .isEqualTo(content);
    assertThat(
            tx.execute(
                fixture.tenant,
                () ->
                    sql.fetchOne(
                        "select legacy_type,legacy_file_code,status from migration.legacy_personnel_attachment"
                            + " where tenant_id=? and school_id=? and legacy_code='LEG-A-1'",
                        fixture.tenant,
                        fixture.a)))
        .satisfies(
            stagedRow -> {
              assertThat(stagedRow.get("legacy_type", Integer.class)).isEqualTo(2);
              assertThat(stagedRow.get("legacy_file_code", String.class)).isEqualTo("LEG-F-1");
              assertThat(stagedRow.get("status", String.class)).isEqualTo("IMPORTED");
            });
  }

  @Test
  void voidedReceiptKeepsExistingEvidenceReadableAndBlocksFurtherChanges() {
    fixture.as(fixture.root);
    byte[] evidence =
        "%PDF-1.7\nvoided receipt evidence".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var attachment =
        attachments.upload(
            BusinessAttachmentService.OwnerKind.RECEIPT,
            receipt,
            new BusinessAttachmentService.Upload(
                UUID.randomUUID(), null, null, "收据凭证.pdf", evidence));
    long version =
        tx.execute(
            fixture.tenant,
            () ->
                sql.fetchOne("select version from funds.receipt where id=?", receipt)
                    .get(0, Long.class));

    var voided = funds.voidReceipt(receipt, new FundsVersion(version, "收据录入错误"));
    assertThat(voided.status()).isEqualTo("VOIDED");
    assertThat(attachments.list(BusinessAttachmentService.OwnerKind.RECEIPT, receipt))
        .extracting(BusinessAttachmentService.BusinessAttachmentView::id)
        .containsExactly(attachment.id());
    assertThat(
            attachments
                .read(BusinessAttachmentService.OwnerKind.RECEIPT, receipt, attachment.id())
                .content())
        .isEqualTo(evidence);

    assertThatThrownBy(
            () ->
                attachments.upload(
                    BusinessAttachmentService.OwnerKind.RECEIPT,
                    receipt,
                    new BusinessAttachmentService.Upload(
                        UUID.randomUUID(), null, null, "补充凭证.pdf", evidence)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                attachments.upload(
                    BusinessAttachmentService.OwnerKind.RECEIPT,
                    receipt,
                    new BusinessAttachmentService.Upload(
                        UUID.randomUUID(),
                        attachment.slotId(),
                        attachment.version(),
                        "收据凭证.pdf",
                        evidence)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                attachments.remove(
                    BusinessAttachmentService.OwnerKind.RECEIPT,
                    receipt,
                    attachment.id(),
                    new BusinessAttachmentService.Remove((long) attachment.version())))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void httpMultipartUploadRequiresCsrfAndSupportsPreviewAndRemoval() throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    String token = csrfToken(client, json);
    var login =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", token)
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + fixture.root
                            + "&password="
                            + AuthorizationManagementTest.PASSWORD))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(login.statusCode()).isEqualTo(204);

    UUID requestId = UUID.randomUUID();
    String boundary = "teraschool-" + UUID.randomUUID();
    String content = "%PDF-1.7\nhttp evidence";
    String multipart =
        "--"
            + boundary
            + "\r\n"
            + "Content-Disposition: form-data; name=\"requestId\"\r\n\r\n"
            + requestId
            + "\r\n--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"http.pdf\"\r\n"
            + "Content-Type: application/pdf\r\n\r\n"
            + content
            + "\r\n--"
            + boundary
            + "--\r\n";
    token = csrfToken(client, json);
    var uploaded =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + port
                            + "/api/business-attachments/RECEIPT/"
                            + receipt))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("X-CSRF-TOKEN", token)
                .POST(HttpRequest.BodyPublishers.ofString(multipart))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(uploaded.statusCode()).isEqualTo(201);
    UUID attachment = UUID.fromString(json.readTree(uploaded.body()).get("id").asText());

    var preview =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + port
                            + "/api/business-attachments/RECEIPT/"
                            + receipt
                            + "/"
                            + attachment))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(preview.statusCode()).isEqualTo(200);
    assertThat(preview.body()).isEqualTo(content);
    assertThat(preview.headers().firstValue("Content-Disposition").orElse("")).contains("inline");

    token = csrfToken(client, json);
    var removed =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + port
                            + "/api/business-attachments/RECEIPT/"
                            + receipt
                            + "/"
                            + attachment
                            + "/remove"))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", token)
                .POST(HttpRequest.BodyPublishers.ofString("{\"expectedVersion\":1}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(removed.statusCode()).isEqualTo(204);
    var denied =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + port
                            + "/api/business-attachments/RECEIPT/"
                            + receipt
                            + "/"
                            + attachment))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(denied.statusCode()).isEqualTo(403);
  }

  @Test
  void openApiIncludesBusinessAttachmentRoutesAndWritesTypeGenerationInput() throws Exception {
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    var csrf =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/csrf"))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    String token = json.readTree(csrf.body()).get("token").asText();
    var login =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", token)
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + fixture.root
                            + "&password="
                            + AuthorizationManagementTest.PASSWORD))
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
    var paths = json.readTree(response.body()).path("paths");
    assertThat(paths.has("/api/business-attachments/{kind}/{owner}")).isTrue();
    assertThat(paths.has("/api/business-attachments/{kind}/{owner}/{id}")).isTrue();
    assertThat(paths.has("/api/funds/enrollments/{id}/service-fee-refunds")).isTrue();
    var schemas = json.readTree(response.body()).path("components").path("schemas");
    assertThat(schemas.has("BusinessAttachmentView")).isTrue();
    assertThat(schemas.path("BusinessAttachmentView").path("properties").has("fileId")).isTrue();
    assertThat(schemas.path("BusinessAttachmentView").path("properties").has("slotId")).isTrue();
  }

  private String csrfToken(HttpClient client, JsonMapper json) throws Exception {
    var response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/session/csrf"))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    return json.readTree(response.body()).get("token").asText();
  }

  @Test
  void receiptScopeAndFileTypeAreCheckedBeforeAccess() throws Exception {
    fixture.grant(fixture.target, "FUNDS_READ", fixture.b, "ALLOW");
    fixture.as(fixture.target);
    assertThatThrownBy(() -> attachments.list(BusinessAttachmentService.OwnerKind.RECEIPT, receipt))
        .isInstanceOf(AccessDeniedException.class);
    byte[] validPdf = "%PDF-1.7\nvalid".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThatThrownBy(
            () ->
                attachments.upload(
                    BusinessAttachmentService.OwnerKind.RECEIPT,
                    receipt,
                    new BusinessAttachmentService.Upload(
                        UUID.randomUUID(), null, null, "valid.pdf", validPdf)))
        .isInstanceOf(AccessDeniedException.class);
    fixture.as(fixture.root);
    assertThatThrownBy(
            () ->
                attachments.upload(
                    BusinessAttachmentService.OwnerKind.RECEIPT,
                    receipt,
                    new BusinessAttachmentService.Upload(
                        UUID.randomUUID(), null, null, "active.svg", "<svg/>".getBytes())))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(objects).isEmpty();
  }
}
