package org.teraschool.server;

import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.*;
import org.springframework.security.web.SecurityFilterChain;

/** Cookie 会话与默认 CSRF；登录失败和受限入口返回明确 HTTP 状态。 */
@Configuration
class WebSecurity {
  /** 强制改密期间仍然可用的接口：读会话、拿 CSRF、改密、退出。 */
  private static final java.util.Set<String> PASSWORD_CHANGE_ALLOWED =
      java.util.Set.of(
          "/api/session/password",
          "/api/session/csrf",
          "/api/session/me",
          "/api/session/context",
          "/api/session/permissions",
          "/api/session/logout");

  /**
   * 会话已撤销后仍然必须可用的入口：登录页自己要取 CSRF、提交登录与退出。
   *
   * <p>改密、重置与停用只递增凭据版本、不销毁 HTTP 会话，浏览器仍带着旧 Cookie；若这里也回 401，登录页的第一个请求（取 CSRF）就会被挡下。
   */
  private static final java.util.Set<String> SESSION_ENTRY_ALLOWED =
      java.util.Set.of("/api/session/csrf", "/api/session/login", "/api/session/logout");

  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(WebSecurity.class);

  private final RejectedRequestAudit audit;
  private final org.teraschool.identity.api.CurrentActor actors;
  private final org.teraschool.identity.api.LoginEventRecorder loginEvents;

  WebSecurity(
      RejectedRequestAudit audit,
      org.teraschool.identity.api.CurrentActor actors,
      org.teraschool.identity.api.LoginEventRecorder loginEvents) {
    this.audit = audit;
    this.actors = actors;
    this.loginEvents = loginEvents;
  }

  @org.springframework.beans.factory.annotation.Value("${teraschool.login.default-code:}")
  private String defaultCode;

  @Bean
  PasswordEncoder encoder() {
    return PasswordEncoderFactories.createDelegatingPasswordEncoder();
  }

  @Bean
  SecurityFilterChain security(HttpSecurity http) throws Exception {
    return http.authorizeHttpRequests(
            a ->
                a.requestMatchers("/api/session/csrf", "/error")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .addFilterBefore(
            new org.springframework.web.filter.OncePerRequestFilter() {
              @Override
              protected void doFilterInternal(
                  jakarta.servlet.http.HttpServletRequest request,
                  jakarta.servlet.http.HttpServletResponse response,
                  jakarta.servlet.FilterChain chain)
                  throws java.io.IOException, jakarta.servlet.ServletException {
                var codes = request.getParameterValues("tenantCode");
                String code = codes == null ? defaultCode : codes.length == 1 ? codes[0] : "!";
                code = code.strip().toLowerCase(java.util.Locale.ROOT);
                if (codes != null && code.isEmpty()) code = "!";
                org.teraschool.identity.api.LoginScope.begin(code);
                try {
                  chain.doFilter(request, response);
                } finally {
                  org.teraschool.identity.api.LoginScope.end();
                }
              }

              @Override
              protected boolean shouldNotFilter(jakarta.servlet.http.HttpServletRequest request) {
                return !"POST".equals(request.getMethod())
                    || !request.getRequestURI().endsWith("/api/session/login");
              }
            },
            org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
                .class)
        .formLogin(
            f ->
                f.loginProcessingUrl("/api/session/login")
                    .successHandler(
                        (request, response, authentication) -> {
                          response.setStatus(204);
                          // 登录日志先写：认证结论已定，写入失败由服务端日志兜底，绝不改响应状态。
                          recordLoginSuccess(request, authentication);
                        })
                    .failureHandler(
                        (request, response, failure) -> {
                          // 响应体保持统一的 AUTHENTICATION_FAILED，不通过错误码区分账号是否存在或停用。
                          problem(request, response, 401, "AUTHENTICATION_FAILED");
                          recordLoginFailure(request, failure);
                        }))
        .logout(
            l ->
                l.logoutUrl("/api/session/logout")
                    .logoutSuccessHandler((q, s, a) -> s.setStatus(204)))
        .exceptionHandling(
            e ->
                e.authenticationEntryPoint(
                        (q, s, x) -> problem(q, s, 401, "AUTHENTICATION_REQUIRED"))
                    .accessDeniedHandler((q, s, x) -> problem(q, s, 403, "ACCESS_DENIED")))
        .addFilterAfter(
            new org.springframework.web.filter.OncePerRequestFilter() {
              @Override
              protected void doFilterInternal(
                  jakarta.servlet.http.HttpServletRequest request,
                  jakarta.servlet.http.HttpServletResponse response,
                  jakarta.servlet.FilterChain chain)
                  throws java.io.IOException, jakarta.servlet.ServletException {
                var authentication =
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                        .getAuthentication();
                if (authentication != null
                    && authentication.isAuthenticated()
                    && !(authentication
                        instanceof
                        org.springframework.security.authentication.AnonymousAuthenticationToken)) {
                  var sessionEntry = SESSION_ENTRY_ALLOWED.contains(request.getRequestURI());
                  try {
                    var permissions = actors.permissions();
                    // 首次登录或平台重置后必须先改密：只放行会话自身接口，其余一律拒绝。
                    if (permissions.passwordChangeRequired()
                        && !PASSWORD_CHANGE_ALLOWED.contains(request.getRequestURI())) {
                      problem(request, response, 403, "PASSWORD_CHANGE_REQUIRED");
                      return;
                    }
                  } catch (org.springframework.security.access.AccessDeniedException invalid) {
                    // 会话被撤销：业务接口立刻 401 并销毁会话；登录页自己的入口放行，
                    // 否则改完密码的第一次登录必然被“会话已撤销”打回一次（2026-11-13 反馈）。
                    if (!sessionEntry) {
                      problem(request, response, 401, "AUTHENTICATION_REQUIRED");
                      var session = request.getSession(false);
                      if (session != null) session.invalidate();
                      org.springframework.security.core.context.SecurityContextHolder
                          .clearContext();
                      return;
                    }
                  }
                }
                chain.doFilter(request, response);
              }
            },
            org.springframework.security.web.authentication.AnonymousAuthenticationFilter.class)
        .build();
  }

  /**
   * 记录成功的员工登录。
   *
   * <p>认证通过后的 principal 形如“账号id~凭据版本”，这里只取账号 id；租户与登录名由日志服务按账号回读。 强制改密不是登录失败：它在后续过滤器里以
   * PASSWORD_CHANGE_REQUIRED 拒绝业务接口，并由 RejectedRequestAudit 留痕，因此不写登录事件。
   */
  private void recordLoginSuccess(
      jakarta.servlet.http.HttpServletRequest request,
      org.springframework.security.core.Authentication authentication) {
    try {
      var name = authentication == null ? null : authentication.getName();
      if (name == null || name.isBlank()) return;
      int separator = name.indexOf('~');
      var accountId =
          java.util.UUID.fromString(separator > 0 ? name.substring(0, separator) : name);
      loginEvents.succeeded(accountId, clientIp(request), request.getHeader("User-Agent"));
    } catch (RuntimeException failure) {
      LOG.warn("LOGIN_EVENT_SUCCESS_WRITE_FAILED reason={}", failure.toString());
    }
  }

  /** 记录失败的员工登录：登录名取自表单，失败原因只区分“凭据错误”和“账号停用”，密码永不采集。 */
  private void recordLoginFailure(
      jakarta.servlet.http.HttpServletRequest request,
      org.springframework.security.core.AuthenticationException failure) {
    try {
      String failureCode =
          failure instanceof org.springframework.security.authentication.DisabledException
                  || failure instanceof org.springframework.security.authentication.LockedException
              ? "ACCOUNT_DISABLED"
              : "AUTHENTICATION_FAILED";
      loginEvents.failed(
          request.getParameter("username"),
          failureCode,
          clientIp(request),
          request.getHeader("User-Agent"));
    } catch (RuntimeException broken) {
      LOG.warn("LOGIN_EVENT_FAILURE_WRITE_FAILED reason={}", broken.toString());
    }
  }

  /** 只采信容器给出的远端地址；不读 X-Forwarded-For，避免客户端伪造来源。 */
  private static String clientIp(jakarta.servlet.http.HttpServletRequest request) {
    return request.getRemoteAddr();
  }

  private void problem(
      jakarta.servlet.http.HttpServletRequest request,
      jakarta.servlet.http.HttpServletResponse res,
      int status,
      String code)
      throws java.io.IOException {
    try {
      audit.record(request, code);
    } catch (org.teraschool.platform.api.AuditUnavailable unavailable) {
      status = 503;
      code = "AUDIT_UNAVAILABLE";
    }
    res.setStatus(status);
    res.setContentType("application/problem+json");
    res.getWriter()
        .write(
            "{\"type\":\"urn:teraschool:error:"
                + code.toLowerCase()
                + "\",\"title\":\""
                + code
                + "\",\"status\":"
                + status
                + ",\"code\":\""
                + code
                + "\",\"traceId\":\""
                + org.teraschool.platform.api.RequestTrace.id()
                + "\"}");
  }
}
