package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.*;
import org.teraschool.organization.api.DocumentLibrary;
import org.teraschool.organization.api.DocumentLibrary.*;
import org.teraschool.organization.api.OrganizationConflict;

/**
 * 共享文档库验收：分类、版本、发布、下载、跨校与归档。
 *
 * <p>覆盖课程：分类维护（含停用与幂等）、上传新版本并保留历史、发布后下载、未发布下载被拒、
 * 跨校不可见、归档后的读写行为、HTTP 适配器整链路。需要独立空库 doclib_test 且迁移到 V210。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrganizationDocumentTest {
  static final Map<String, byte[]> objects = new ConcurrentHashMap<>();
  static final HttpServer store = startStore();
  @Autowired DocumentLibrary library;
  @org.springframework.boot.test.web.server.LocalServerPort int port;
  AuthorizationManagementTest f;

  static HttpServer startStore() {
    try {
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/",
          exchange -> {
            String key = exchange.getRequestURI().getPath();
            if (exchange.getRequestMethod().equals("PUT")) {
              objects.put(key, exchange.getRequestBody().readAllBytes());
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
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
    r.add("teraschool.storage.endpoint", () -> "http://127.0.0.1:" + store.getAddress().getPort());
    r.add("teraschool.storage.region", () -> "us-east-1");
    r.add("teraschool.storage.bucket", () -> "isolated-test");
    r.add("teraschool.storage.access-key", () -> "test-only");
    r.add("teraschool.storage.secret-key", () -> "test-only-secret");
  }

  @BeforeEach
  void seed() throws Exception {
    f = new AuthorizationManagementTest();
    f.seed();
    f.grant(f.root, "DOCUMENT_READ", f.a, "ALLOW");
    f.grant(f.root, "DOCUMENT_MAINTAIN", f.a, "ALLOW");
    f.grant(f.target, "DOCUMENT_READ", f.a, "ALLOW");
  }

  @AfterEach
  void clear() {
    f.clear();
    objects.clear();
  }

  @AfterAll
  static void closeStore() {
    store.stop(0);
  }

  CategoryView category(String name) {
    return library.createCategory(f.a, new CategoryCreate(UUID.randomUUID(), name, 0));
  }

  DocumentView document(UUID category) {
    return library.createDocument(
        f.a,
        new DocumentCreate(UUID.randomUUID(), "制度汇编", "本期有效制度", category, "SCHOOL", null));
  }

  VersionView upload(UUID document, String name, byte[] content) {
    return library.uploadVersion(
        document,
        new UploadVersion(UUID.randomUUID(), name, "application/pdf", content));
  }

  @Test
  void categoryMaintenanceIsIdempotentAndDisablingKeepsDocuments() {
    UUID request = UUID.randomUUID();
    var created = library.createCategory(f.a, new CategoryCreate(request, "制度", 10));
    assertThat(created.active()).isTrue();
    assertThat(created.sortOrder()).isEqualTo(10);
    assertThat(library.createCategory(f.a, new CategoryCreate(request, "制度", 10)))
        .isEqualTo(created);
    assertThatThrownBy(() -> library.createCategory(f.a, new CategoryCreate(request, "表格", 10)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(() -> library.createCategory(f.a, new CategoryCreate(UUID.randomUUID(), "制度", 0)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("CATEGORY_NAME_TAKEN");
    var renamed =
        library.updateCategory(created.id(), new CategoryUpdate(created.version(), "规章制度", 5, null));
    assertThat(renamed.name()).isEqualTo("规章制度");
    assertThat(renamed.sortOrder()).isEqualTo(5);
    assertThatThrownBy(
            () ->
                library.updateCategory(
                    created.id(), new CategoryUpdate(created.version(), "过期版本", null, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("VERSION_CONFLICT");
    var document = document(renamed.id());
    var disabled =
        library.updateCategory(renamed.id(), new CategoryUpdate(renamed.version(), null, null, false));
    assertThat(disabled.active()).isFalse();
    assertThat(library.listCategories(f.a, false)).isEmpty();
    assertThat(library.listCategories(f.a, true))
        .extracting(CategoryView::name)
        .containsExactly("规章制度");
    assertThat(library.listDocuments(f.a, null, null))
        .extracting(DocumentView::id)
        .contains(document.id());
    assertThatThrownBy(
            () ->
                library.createDocument(
                    f.a,
                    new DocumentCreate(
                        UUID.randomUUID(), "旧分类新文档", "", disabled.id(), "SCHOOL", null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("CATEGORY_UNAVAILABLE");
  }

  @Test
  void uploadingNewVersionsKeepsHistoryAndOnlyOneCurrent() {
    var category = category("培训资料");
    var document = document(category.id());
    byte[] first = "第一版内容".getBytes(StandardCharsets.UTF_8);
    byte[] second = "第二版内容更完整".getBytes(StandardCharsets.UTF_8);
    var v1 = upload(document.id(), "培训-v1.pdf", first);
    UUID request = UUID.randomUUID();
    var v2 =
        library.uploadVersion(
            document.id(), new UploadVersion(request, "培训-v2.pdf", "application/pdf", second));
    assertThat(v1.versionNo()).isEqualTo(1);
    assertThat(v2.versionNo()).isEqualTo(2);
    var replay =
        library.uploadVersion(
            document.id(), new UploadVersion(request, "培训-v2.pdf", "application/pdf", second));
    assertThat(replay.id()).isEqualTo(v2.id());
    assertThat(replay.versionNo()).isEqualTo(2);
    assertThatThrownBy(
            () ->
                library.uploadVersion(
                    document.id(),
                    new UploadVersion(
                        request,
                        "培训-v2.pdf",
                        "application/pdf",
                        "换了内容".getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    var versions = library.listVersions(document.id());
    assertThat(versions).hasSize(2);
    assertThat(versions.getFirst().versionNo()).isEqualTo(2);
    assertThat(versions.getFirst().current()).isTrue();
    assertThat(versions.getFirst().sha256()).hasSize(64);
    assertThat(versions.getLast().versionNo()).isEqualTo(1);
    assertThat(versions.getLast().current()).isFalse();
    var current = library.listDocuments(f.a, null, null).getFirst();
    assertThat(current.currentVersionNo()).isEqualTo(2);
    assertThat(current.currentVersionName()).isEqualTo("培训-v2.pdf");
    assertThat(current.versionCount()).isEqualTo(2);
  }

  @Test
  void onlyPublishedDocumentsDownloadForReadersAndEveryDownloadIsAudited() throws Exception {
    var category = category("制度");
    var document = document(category.id());
    byte[] content = "下载正文".getBytes(StandardCharsets.UTF_8);
    var version = upload(document.id(), "制度.pdf", content);
    f.as(f.target);
    assertThatThrownBy(() -> library.download(document.id(), version.id()))
        .isInstanceOf(AccessDeniedException.class);
    f.as(f.root);
    assertThat(library.publish(document.id(), new StatusCommand(UUID.randomUUID())).status())
        .isEqualTo("PUBLISHED");
    f.as(f.target);
    var downloaded = library.download(document.id(), version.id());
    assertThat(downloaded.content()).isEqualTo(content);
    assertThat(downloaded.name()).isEqualTo("制度.pdf");
    assertThat(downloaded.contentType()).isEqualTo("application/pdf");
    library.download(document.id(), version.id());
    f.as(f.root);
    assertThat(
            f.count(
                "select count(*) from audit.document_event where action='DOCUMENT_DOWNLOADED' and document_id=? and version_id=?",
                document.id(),
                version.id()))
        .isEqualTo(2);
  }

  @Test
  void accountsCannotReadDocumentsOfAnotherSchool() throws Exception {
    var category = category("制度");
    var document = document(category.id());
    byte[] content = "甲校内容".getBytes(StandardCharsets.UTF_8);
    var version = upload(document.id(), "甲校制度.pdf", content);
    f.as(f.root);
    library.publish(document.id(), new StatusCommand(UUID.randomUUID()));
    UUID reader = f.user(f.tenant);
    f.grant(reader, "DOCUMENT_READ", f.b, "ALLOW");
    f.as(reader);
    assertThatThrownBy(() -> library.listDocuments(f.a, null, null))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(library.listDocuments(f.b, null, null)).isEmpty();
    assertThatThrownBy(() -> library.download(document.id(), version.id()))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                library.createDocument(
                    f.a,
                    new DocumentCreate(UUID.randomUUID(), "越权文档", "", category.id(), "SCHOOL", null)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> library.listVersions(document.id()))
        .isInstanceOf(AccessDeniedException.class);
    f.as(f.root);
    assertThat(library.listDocuments(f.a, null, null))
        .extracting(DocumentView::id)
        .contains(document.id());
  }

  @Test
  void archivedDocumentIsHiddenFromReadersAndFrozenForMaintainers() throws Exception {
    var category = category("制度");
    var document = document(category.id());
    var version = upload(document.id(), "制度.pdf", "正文".getBytes(StandardCharsets.UTF_8));
    library.publish(document.id(), new StatusCommand(UUID.randomUUID()));
    UUID archiveRequest = UUID.randomUUID();
    var archived = library.archive(document.id(), new StatusCommand(archiveRequest));
    assertThat(archived.status()).isEqualTo("ARCHIVED");
    assertThat(library.archive(document.id(), new StatusCommand(archiveRequest)).status())
        .isEqualTo("ARCHIVED");
    assertThat(
            f.count(
                "select count(*) from audit.document_event where action='DOCUMENT_ARCHIVED' and document_id=?",
                document.id()))
        .isEqualTo(1);
    f.as(f.target);
    assertThat(library.listDocuments(f.a, null, null)).isEmpty();
    assertThatThrownBy(() -> library.download(document.id(), version.id()))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> library.listVersions(document.id()))
        .isInstanceOf(AccessDeniedException.class);
    f.as(f.root);
    assertThat(library.listDocuments(f.a, null, "ARCHIVED"))
        .extracting(DocumentView::id)
        .contains(document.id());
    assertThatThrownBy(
            () ->
                library.updateDocument(
                    document.id(),
                    new DocumentUpdate(archived.version(), "改名", null, null, null, null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("DOCUMENT_ARCHIVED");
    assertThatThrownBy(
            () -> upload(document.id(), "新版本.pdf", "字节".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("DOCUMENT_ARCHIVED");
  }

  @Test
  void campusScopedDocumentRequiresCampusOfTheSameSchool() throws Exception {
    UUID campus = UUID.randomUUID();
    EngineeringTest.update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','本部校区')",
        campus,
        f.tenant,
        f.a);
    var category = category("制度");
    var document =
        library.createDocument(
            f.a,
            new DocumentCreate(
                UUID.randomUUID(), "校区制度", "", category.id(), "CAMPUS", campus));
    assertThat(document.visibility()).isEqualTo("CAMPUS");
    assertThat(document.campusId()).isEqualTo(campus);
    assertThat(document.campusName()).isEqualTo("本部校区");
    UUID foreignCampus = UUID.randomUUID();
    EngineeringTest.update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS','乙校校区')",
        foreignCampus,
        f.tenant,
        f.b);
    assertThatThrownBy(
            () ->
                library.createDocument(
                    f.a,
                    new DocumentCreate(
                        UUID.randomUUID(),
                        "越界校区文档",
                        "",
                        category.id(),
                        "CAMPUS",
                        foreignCampus)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("CAMPUS_UNAVAILABLE");
    var version = upload(document.id(), "校区制度.pdf", "内容".getBytes(StandardCharsets.UTF_8));
    library.publish(document.id(), new StatusCommand(UUID.randomUUID()));
    f.as(f.target);
    assertThat(library.download(document.id(), version.id()).content())
        .isEqualTo("内容".getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void httpApiUploadsPublishesAndDownloadsDocumentVersion() throws Exception {
    var helper = new AccountLifecycleTest();
    helper.port = port;
    var client = helper.client();
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    assertThat(helper.login(client, f.root, AuthorizationManagementTest.PASSWORD).statusCode())
        .isEqualTo(204);
    var token =
        mapper.readTree(helper.get(client, "/api/session/csrf").body()).get("token").asText();
    String createCategory =
        "{\"requestId\":\""
            + UUID.randomUUID()
            + "\",\"name\":\"制度\",\"sortOrder\":0}";
    var categoryResponse =
        postJson(client, "/api/organization/document-categories?schoolId=" + f.a, token, createCategory);
    assertThat(categoryResponse.statusCode()).isEqualTo(201);
    UUID categoryId = UUID.fromString(mapper.readTree(categoryResponse.body()).get("id").asText());
    String createDocument =
        "{\"requestId\":\""
            + UUID.randomUUID()
            + "\",\"title\":\"员工手册\",\"description\":\"\",\"categoryId\":\""
            + categoryId
            + "\",\"visibility\":\"SCHOOL\",\"campusId\":null}";
    var documentResponse =
        postJson(client, "/api/organization/documents?schoolId=" + f.a, token, createDocument);
    assertThat(documentResponse.statusCode()).isEqualTo(201);
    UUID documentId = UUID.fromString(mapper.readTree(documentResponse.body()).get("id").asText());
    byte[] content = "HTTP 上传正文".getBytes(StandardCharsets.UTF_8);
    String boundary = "boundary" + UUID.randomUUID().toString().replace("-", "");
    byte[] multipart =
        (("--"
                    + boundary
                    + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"员工手册.pdf\"\r\nContent-Type: application/pdf\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
    // 拼接二进制正文与 multipart 结尾
    byte[] footer = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
    byte[] body = new byte[multipart.length + content.length + footer.length];
    System.arraycopy(multipart, 0, body, 0, multipart.length);
    System.arraycopy(content, 0, body, multipart.length, content.length);
    System.arraycopy(footer, 0, body, multipart.length + content.length, footer.length);
    var uploadRequest =
        java.net.http.HttpRequest.newBuilder(
                java.net.URI.create(
                    "http://127.0.0.1:"
                        + port
                        + "/api/organization/documents/"
                        + documentId
                        + "/versions?requestId="
                        + UUID.randomUUID()))
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .header("X-CSRF-TOKEN", token)
            .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
    var uploadResponse =
        client.send(uploadRequest, java.net.http.HttpResponse.BodyHandlers.ofString());
    assertThat(uploadResponse.statusCode()).isEqualTo(201);
    var uploaded = mapper.readTree(uploadResponse.body());
    UUID versionId = UUID.fromString(uploaded.get("id").asText());
    assertThat(uploaded.get("versionNo").asInt()).isEqualTo(1);
    var publishResponse =
        postJson(
            client,
            "/api/organization/documents/" + documentId + "/publish",
            token,
            "{\"requestId\":\"" + UUID.randomUUID() + "\"}");
    assertThat(publishResponse.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(publishResponse.body()).get("status").asText())
        .isEqualTo("PUBLISHED");
    var downloadRequest =
        java.net.http.HttpRequest.newBuilder(
                java.net.URI.create(
                    "http://127.0.0.1:"
                        + port
                        + "/api/organization/documents/"
                        + documentId
                        + "/versions/"
                        + versionId
                        + "/download"))
            .GET()
            .build();
    var downloadResponse =
        client.send(downloadRequest, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
    assertThat(downloadResponse.statusCode()).isEqualTo(200);
    assertThat(downloadResponse.body()).isEqualTo(content);
    assertThat(downloadResponse.headers().firstValue("Content-Disposition"))
        .hasValueSatisfying(value -> assertThat(value).startsWith("attachment;"));
    assertThat(downloadResponse.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
  }

  java.net.http.HttpResponse<String> postJson(
      java.net.http.HttpClient client, String path, String token, String body) throws Exception {
    var request =
        java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-TOKEN", token)
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
            .build();
    return client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
  }
}
