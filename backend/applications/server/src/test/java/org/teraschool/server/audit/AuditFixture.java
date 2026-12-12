package org.teraschool.server.audit;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 审计中心测试夹具：合成租户、学校、账号与授权；数据只进临时库，不进入产品初始化。 */
abstract class AuditFixture {

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    r.add("teraschool.database.url", () -> System.getenv("TS_JDBC_URL"));
    for (String kind : List.of("app", "identity", "session", "audit", "scheduler", "platform")) {
      r.add("teraschool.database." + kind + ".username", () -> "ts_" + kind);
      r.add(
          "teraschool.database." + kind + ".password",
          () -> System.getenv("TS_" + kind.toUpperCase() + "_PASSWORD"));
    }
    r.add("server.servlet.session.cookie.secure", () -> false);
    r.add("teraschool.database.pool-size", () -> "2");
  }

  static Connection admin() throws Exception {
    return DriverManager.getConnection(
        System.getenv("TS_JDBC_URL"), "postgres", System.getenv("TS_ADMIN_PASSWORD"));
  }

  /** 直连管理库造数：审计表只写不读的角色无法准备夹具。 */
  static void update(String text, Object... args) throws Exception {
    try (var c = admin();
        var s = c.prepareStatement(text)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      s.executeUpdate();
    }
  }

  static String principal(UUID account) throws Exception {
    try (var c = admin();
        var s = c.prepareStatement("select credential_version from identity.account where id=?")) {
      s.setObject(1, account);
      var r = s.executeQuery();
      if (!r.next()) return account.toString();
      return account + "~" + r.getLong(1);
    }
  }

  static <T> T as(UUID account, Supplier<T> work) {
    try {
      SecurityContextHolder.getContext()
          .setAuthentication(
              new UsernamePasswordAuthenticationToken(principal(account), null, List.of()));
    } catch (Exception error) {
      throw new IllegalStateException("合成账号不存在", error);
    }
    try {
      return work.get();
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  static void as(UUID account, Runnable work) {
    as(
        account,
        () -> {
          work.run();
          return null;
        });
  }

  /** 合成租户、学校、“可读审计”账号与“无权限”账号，并登记操作人姓名。 */
  static void seedTenant(UUID tenant, UUID school, UUID account, UUID other, String label)
      throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", tenant, label + "机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
        school,
        tenant,
        school,
        label + "学校");
    for (var id : List.of(account, other))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          id,
          tenant,
          "audit-" + id,
          "{noop}fixture");
    update(
        "insert into organization.employee(tenant_id,school_id,name,account_id) values (?,?,?,?)",
        tenant,
        school,
        label + "审计员",
        account);
    update(
        "insert into organization.employee(tenant_id,school_id,name,account_id) values (?,?,?,?)",
        tenant,
        school,
        label + "普通员工",
        other);
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect) values (?,?,?,'AUDIT_READ','ALLOW')",
        account,
        tenant,
        school);
  }

  /** 学校级动作授权；用于验证敏感字段明文返回与权限联动。 */
  static void grant(UUID account, UUID tenant, UUID school, String action) throws Exception {
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
        account,
        tenant,
        school,
        action);
  }

  static void revoke(UUID account, String action) throws Exception {
    update(
        "delete from identity.account_permission where account_id=? and action=?", account, action);
  }
}
