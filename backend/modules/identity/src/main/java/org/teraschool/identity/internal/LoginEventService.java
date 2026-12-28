package org.teraschool.identity.internal;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.LoginEventQueries;
import org.teraschool.identity.api.LoginEventRecorder;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 登录日志：写入与查询共用一个服务。
 *
 * <p>写入在认证过滤器里被调用，必须“永不打断登录”——租户归属查不到、数据库报错都只记日志。密码、验证码等凭据从不进入本类。
 */
@Service
public class LoginEventService implements LoginEventQueries, LoginEventRecorder {
  private static final Logger log = LoggerFactory.getLogger(LoginEventService.class);
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter CSV_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final int DEFAULT_PAGE_SIZE = 20;
  private static final int MAX_RANGE_DAYS = 367;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final JdbcTemplate identity;

  public LoginEventService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      @Qualifier("identityDataSource") DataSource identity) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.identity = new JdbcTemplate(identity);
  }

  @Override
  public void succeeded(UUID accountId, String ip, String userAgent) {
    if (accountId == null) return;
    record(accountId, null, true, null, ip, userAgent);
  }

  @Override
  public void failed(String login, String failureCode, String ip, String userAgent) {
    var value = normalize(login, 150);
    if (value == null) return;
    record(null, value, false, failureCode, ip, userAgent);
  }

  private void record(
      UUID accountId,
      String login,
      boolean succeeded,
      String failureCode,
      String ip,
      String userAgent) {
    try {
      var scope = org.teraschool.identity.api.LoginScope.current();
      if (scope != null) {
        if (scope.account() == null) return;
        accountId = scope.account();
        identity.queryForList(
            "select identity.login_result(?,?,?)", accountId, scope.version(), succeeded);
      }
      var account = accountId == null ? findByLogin(login) : findById(accountId);
      if (account == null) {
        log.warn("LOGIN_EVENT_SKIPPED login={} 账号不存在，无法确定租户", login == null ? "-" : login);
        return;
      }
      tx.execute(
          account.tenant(),
          () -> {
            sql.execute(
                "insert into identity.login_event(tenant_id,subject_type,account_id,login,succeeded,"
                    + "failure_code,ip,user_agent) select tenant_id,case when account_kind='STAFF' then 'EMPLOYEE' else account_kind end,id,login,?,?,?,? from identity.account where tenant_id=? and id=?",
                succeeded,
                succeeded ? null : failureCode,
                normalize(ip, 64),
                normalize(userAgent, 300),
                account.tenant(),
                account.id());
            return null;
          });
    } catch (RuntimeException failure) {
      // 审计写入失败不能阻断登录本身；只留服务端日志，响应仍按认证结果返回。
      log.warn(
          "LOGIN_EVENT_WRITE_FAILED login={} code={} reason={}",
          login == null ? "-" : login,
          failureCode,
          failure.toString());
    }
  }

  private record Account(UUID id, UUID tenant, String login) {}

  private Account findByLogin(String login) {
    if (login == null || login.isBlank()) return null;
    var matches =
        identity.query(
            "select id,tenant_id,login from identity.account where login=? and not (select scoped from identity.login_policy)",
            (r, n) ->
                new Account(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getString(3)),
            login);
    return matches.size() == 1 ? matches.getFirst() : null;
  }

  private Account findById(UUID id) {
    return identity
        .query(
            "select id,tenant_id,login from identity.account where id=?",
            (r, n) ->
                new Account(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getString(3)),
            id)
        .stream()
        .findFirst()
        .orElse(null);
  }

  @Override
  public LoginEventCapabilities capabilities() {
    var actor = actors.requireAction("AUDIT_READ");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var schools =
              sql.fetch(
                      "select id,name from organization.unit where tenant_id=? and kind='SCHOOL' order by name,id",
                      actor.tenantId())
                  .map(
                      row ->
                          new LoginEventSchool(
                              row.get("id", UUID.class), row.get("name", String.class)));
          // 有学校范围时只列出范围内学校；全局授权（范围为空）才列出全租户学校。
          var visible =
              actor.schools().isEmpty()
                  ? schools
                  : schools.stream()
                      .filter(school -> actor.schools().contains(school.id()))
                      .toList();
          return new LoginEventCapabilities(visible);
        });
  }

  @Override
  public LoginEventPage list(LoginEventFilter filter) {
    var actor = actors.requireAction("AUDIT_READ");
    var school = filter == null ? null : filter.schoolId();
    requireSchool(actor.schools(), school);
    var query = normalizeFilter(filter);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var where = new ArrayList<String>();
          var args = new ArrayList<Object>();
          where.add("tenant_id=?");
          args.add(actor.tenantId());
          apply(query, where, args);
          String condition = String.join(" and ", where);
          long total =
              sql.fetchOne(
                      "select count(*) as total from identity.login_event where " + condition,
                      args.toArray())
                  .get("total", Long.class);
          var itemArgs = new ArrayList<>(args);
          itemArgs.add(query.size());
          itemArgs.add((long) query.page() * query.size());
          var items =
              sql.fetch(
                      "select id,subject_type,account_id,login,succeeded,failure_code,ip,user_agent,occurred_at"
                          + " from identity.login_event where "
                          + condition
                          + " order by occurred_at desc,id desc limit ? offset ?",
                      itemArgs.toArray())
                  .map(
                      row ->
                          new LoginEventRow(
                              row.get("id", UUID.class),
                              row.get("subject_type", String.class),
                              row.get("account_id", UUID.class),
                              row.get("login", String.class),
                              Boolean.TRUE.equals(row.get("succeeded", Boolean.class)),
                              row.get("failure_code", String.class),
                              row.get("ip", String.class),
                              row.get("user_agent", String.class),
                              row.get("occurred_at", OffsetDateTime.class)));
          return new LoginEventPage(items, total, query.page(), query.size());
        });
  }

  @Override
  public String exportCsv(LoginEventFilter filter) {
    var actor = actors.requireAction("AUDIT_READ");
    var school = filter == null ? null : filter.schoolId();
    requireSchool(actor.schools(), school);
    // 导出不复用分页参数：一次抓满同步边界，超过就整体拒绝而不是悄悄截断。
    var query =
        normalizeFilter(
            new LoginEventFilter(
                school,
                filter == null ? null : filter.subjectType(),
                filter == null ? null : filter.login(),
                filter == null ? null : filter.succeeded(),
                filter == null ? null : filter.from(),
                filter == null ? null : filter.to(),
                0,
                0));
    return tx.execute(
        actor.tenantId(),
        () -> {
          var where = new ArrayList<String>();
          var args = new ArrayList<Object>();
          where.add("tenant_id=?");
          args.add(actor.tenantId());
          apply(query, where, args);
          args.add(CsvExport.MAX_ROWS + 1);
          var rows =
              sql.fetch(
                  "select subject_type,login,succeeded,failure_code,ip,user_agent,occurred_at"
                      + " from identity.login_event where "
                      + String.join(" and ", where)
                      + " order by occurred_at desc,id desc limit ?",
                  args.toArray());
          CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder("\ufeff");
          csv.append("登录名,主体类型,结果,失败原因,IP,客户端,发生时间\r\n");
          for (var row : rows) {
            boolean succeeded = Boolean.TRUE.equals(row.get("succeeded", Boolean.class));
            var occurredAt = row.get("occurred_at", OffsetDateTime.class);
            csv.append(CsvExport.cell(row.get("login", String.class)))
                .append(',')
                .append(
                    switch (row.get("subject_type", String.class)) {
                      case "STUDENT" -> "学员";
                      case "GUARDIAN" -> "家长";
                      default -> "员工";
                    })
                .append(',')
                .append(succeeded ? "成功" : "失败")
                .append(',')
                .append(CsvExport.cell(failureLabel(row.get("failure_code", String.class))))
                .append(',')
                .append(CsvExport.cell(row.get("ip", String.class)))
                .append(',')
                .append(CsvExport.cell(row.get("user_agent", String.class)))
                .append(',')
                .append(
                    occurredAt == null ? "" : CSV_TIME.format(occurredAt.atZoneSameInstant(ZONE)))
                .append("\r\n");
          }
          return csv.toString();
        });
  }

  /** 登录事件没有学校列；学校参数只校验查看者的授权边界，不参与行过滤。 */
  private void requireSchool(java.util.Set<UUID> schools, UUID schoolId) {
    if (schoolId != null && !schools.isEmpty() && !schools.contains(schoolId))
      throw new AccessDeniedException("无该学校的审计日志查看权限");
  }

  private LoginEventFilter normalizeFilter(LoginEventFilter filter) {
    var value =
        filter == null ? new LoginEventFilter(null, null, null, null, null, null, 0, 0) : filter;
    String subjectType = null;
    if (value.subjectType() != null && !value.subjectType().isBlank()) {
      subjectType = value.subjectType().strip().toUpperCase(java.util.Locale.ROOT);
      if (!SUBJECT_TYPES.contains(subjectType)) throw new IllegalArgumentException("主体类型无效");
    }
    if (value.from() != null && value.to() != null) {
      if (value.to().isBefore(value.from())) throw new IllegalArgumentException("结束日期不能早于起始日期");
      if (ChronoUnit.DAYS.between(value.from(), value.to()) > MAX_RANGE_DAYS)
        throw new IllegalArgumentException("登录日志日期范围不能超过" + (MAX_RANGE_DAYS + 1) + "天");
    }
    int page = Math.max(value.page(), 0);
    int size = value.size() <= 0 ? DEFAULT_PAGE_SIZE : Math.min(value.size(), MAX_PAGE_SIZE);
    var login = normalize(value.login(), 150);
    return new LoginEventFilter(
        value.schoolId(),
        subjectType,
        login,
        value.succeeded(),
        value.from(),
        value.to(),
        page,
        size);
  }

  private void apply(LoginEventFilter filter, List<String> where, List<Object> args) {
    if (filter.subjectType() != null) {
      where.add("subject_type=?");
      args.add(filter.subjectType());
    }
    if (filter.login() != null) {
      where.add("login ilike ? escape '\\'");
      args.add("%" + escapeLike(filter.login()) + "%");
    }
    if (filter.succeeded() != null) {
      where.add("succeeded=?");
      args.add(filter.succeeded());
    }
    if (filter.from() != null) {
      where.add("(occurred_at at time zone 'Asia/Shanghai')::date >= ?");
      args.add(filter.from());
    }
    if (filter.to() != null) {
      where.add("(occurred_at at time zone 'Asia/Shanghai')::date <= ?");
      args.add(filter.to());
    }
  }

  private String failureLabel(String code) {
    if (code == null) return null;
    return switch (code) {
      case "AUTHENTICATION_FAILED" -> "账号或密码错误";
      case "ACCOUNT_DISABLED" -> "账号已停用或锁定";
      case "PASSWORD_CHANGE_REQUIRED" -> "需要先修改密码";
      default -> code;
    };
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private static String normalize(String value, int maxLength) {
    if (value == null) return null;
    var trimmed = value.strip();
    if (trimmed.isEmpty()) return null;
    return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
  }
}
