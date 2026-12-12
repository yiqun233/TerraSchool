package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.teraschool.server.EngineeringTest.admin;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/**
 * 门户测试共用装配：HTTP 客户端、CSRF 头、JSON 编解码与直连数据库断言。
 *
 * <p>学员/家长账号的写操作都是 JSON + CSRF 头，这里统一封装，避免每个测试类各写一份。
 */
final class PortalTestSupport {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private PortalTestSupport() {}

  record Csrf(String parameterName, String headerName, String token) {}

  static HttpClient client() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .build();
  }

  static HttpResponse<String> get(int port, HttpClient client, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static HttpResponse<String> post(int port, HttpClient client, String path, String body)
      throws Exception {
    var csrf = csrf(port, client);
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header(csrf.headerName(), csrf.token())
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static HttpResponse<String> delete(int port, HttpClient client, String path) throws Exception {
    var csrf = csrf(port, client);
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header(csrf.headerName(), csrf.token())
            .DELETE()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static HttpResponse<String> postJsonWithCsrf(
      int port, HttpClient client, String path, String body, Csrf csrf) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header(csrf.headerName(), csrf.token())
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static HttpResponse<String> postForm(int port, HttpClient client, String path, String data)
      throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(data))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static Csrf csrf(int port, HttpClient client) throws Exception {
    var response = get(port, client, "/api/session/csrf");
    assertThat(response.statusCode()).as("读取 CSRF 令牌: %s", response.body()).isEqualTo(200);
    var json = JSON.readTree(response.body());
    return new Csrf(
        json.get("parameterName").asText(),
        json.get("headerName").asText(),
        json.get("token").asText());
  }

  /** 用表单登录并断言成功；返回带 Cookie 的客户端。 */
  static HttpClient login(int port, String login, String password) throws Exception {
    var attempt = loginAttempt(port, login, password);
    assertThat(attempt.response().statusCode())
        .as("登录 %s: %s", login, attempt.response().body())
        .isEqualTo(204);
    return attempt.client();
  }

  record LoginAttempt(HttpClient client, HttpResponse<String> response) {}

  static LoginAttempt loginAttempt(int port, String login, String password) throws Exception {
    var client = client();
    var csrf = csrf(port, client);
    var body =
        "username="
            + URLEncoder.encode(login, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(password, StandardCharsets.UTF_8)
            + "&"
            + csrf.parameterName()
            + "="
            + URLEncoder.encode(csrf.token(), StandardCharsets.UTF_8);
    return new LoginAttempt(client, postForm(port, client, "/api/session/login", body));
  }

  static String json(Object value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (Exception error) {
      throw new IllegalStateException("测试 JSON 序列化失败", error);
    }
  }

  static String text(String body, String field) {
    var node = JSON.readTree(body).get(field);
    return node == null || node.isNull() ? null : node.asText();
  }

  static UUID uuid(String body, String field) {
    var value = text(body, field);
    return value == null ? null : UUID.fromString(value);
  }

  static long number(String body, String field) {
    return JSON.readTree(body).get(field).asLong();
  }

  static String text(String body, String parent, String field) {
    var node = JSON.readTree(body).get(parent);
    if (node == null || node.isNull()) return null;
    var value = node.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  static long number(String body, String parent, String field) {
    return JSON.readTree(body).get(parent).get(field).asLong();
  }

  static List<Map<String, Object>> rows(String sql, Object... args) {
    try (var connection = admin();
        var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      try (var rs = statement.executeQuery()) {
        var out = new ArrayList<Map<String, Object>>();
        var meta = rs.getMetaData();
        while (rs.next()) {
          var row = new LinkedHashMap<String, Object>();
          for (int i = 1; i <= meta.getColumnCount(); i++)
            row.put(meta.getColumnLabel(i), rs.getObject(i));
          out.add(row);
        }
        return out;
      }
    } catch (Exception error) {
      throw new IllegalStateException("测试查询失败", error);
    }
  }

  static String loginName(String prefix, UUID tenant) {
    return prefix + "-" + tenant.toString().substring(0, 8);
  }
}
