package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.identity.api.AuthorizationConflict;
import org.teraschool.identity.api.ExportColumns;

/** A25-02 导出列与可用数据配置：按「导出类型 × 角色」保存可用列，导出时按角色裁剪并写审计； 覆盖幂等、版本冲突、权限拒绝与重置默认。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExportColumnRulesTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL_A = UUID.randomUUID(),
      SCHOOL_B = UUID.randomUUID(),
      SCHOOL_C = UUID.randomUUID(),
      SCHOOL_D = UUID.randomUUID(),
      SCHOOL_E = UUID.randomUUID(),
      ADMIN = UUID.randomUUID(),
      MEMBER = UUID.randomUUID(),
      PLAIN = UUID.randomUUID(),
      ROLE_MEMBER = UUID.randomUUID();

  @Autowired ExportColumns columns;
  @Autowired StudentExportTaskService exports;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "导出列机构");
    for (var school : new UUID[] {SCHOOL_A, SCHOOL_B, SCHOOL_C, SCHOOL_D, SCHOOL_E})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
          school,
          TENANT,
          school,
          "导出列学校" + school.toString().substring(0, 4));
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var pair :
        Map.of(ADMIN, "export-admin", MEMBER, "export-member", PLAIN, "export-plain").entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          pair.getKey(),
          TENANT,
          pair.getValue(),
          encoder.encode("p" + UUID.randomUUID()));
    for (var school : new UUID[] {SCHOOL_A, SCHOOL_B, SCHOOL_C, SCHOOL_D, SCHOOL_E})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'EXPORT_COLUMN_MAINTAIN','ALLOW')",
          TENANT,
          ADMIN,
          school);
    for (var school : new UUID[] {SCHOOL_A, SCHOOL_B, SCHOOL_C, SCHOOL_D})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'STUDENT_READ','ALLOW')",
          TENANT,
          MEMBER,
          school);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'STUDENT_EXPORT','ALLOW')",
        TENANT,
        MEMBER,
        SCHOOL_A);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'STUDENT_READ','ALLOW')",
        TENANT,
        PLAIN,
        SCHOOL_A);
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,?,?)",
        ROLE_MEMBER,
        TENANT,
        "EXPORT_COLUMN_ROLE",
        "导出列岗位");
    for (var school : new UUID[] {SCHOOL_A, SCHOOL_B, SCHOOL_C, SCHOOL_D})
      update(
          "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
          TENANT,
          MEMBER,
          ROLE_MEMBER,
          school);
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

  ExportColumns.View saveRule(
      UUID school, String type, UUID roleId, UUID requestId, Long expected, List<String> columns) {
    return asActor(
        ADMIN,
        () ->
            this.columns.save(
                new ExportColumns.SaveRule(school, type, roleId, requestId, expected, columns)));
  }

  static long auditCount(String action, UUID school) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select count(*) from audit.setting_event"
                    + " where tenant_id=? and action=? and school_id=?")) {
      statement.setObject(1, TENANT);
      statement.setString(2, action);
      statement.setObject(3, school);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  static List<String> auditColumns(String action, UUID taskId, String column) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select "
                    + column
                    + " from audit.setting_event"
                    + " where tenant_id=? and action=? and export_task_id=?")) {
      statement.setObject(1, TENANT);
      statement.setString(2, action);
      statement.setObject(3, taskId);
      try (var rows = statement.executeQuery()) {
        assertThat(rows.next()).isTrue();
        var array = rows.getArray(1);
        return array == null ? List.of() : List.of((String[]) array.getArray());
      }
    }
  }

  @Test
  void savesRuleTrimsExportAndWritesAudit() throws Exception {
    var rule =
        saveRule(
            SCHOOL_A,
            "STUDENT",
            ROLE_MEMBER,
            UUID.randomUUID(),
            null,
            List.of("studentNo", "name"));
    assertThat(rule.rules()).hasSize(1);
    assertThat(rule.rules().getFirst().exportType()).isEqualTo("STUDENT");
    assertThat(rule.rules().getFirst().columns()).containsExactly("studentNo", "name");

    var applied =
        asActor(
            MEMBER,
            () ->
                columns.apply(
                    TENANT,
                    MEMBER,
                    SCHOOL_A,
                    "STUDENT",
                    List.of("studentNo", "name", "sex"),
                    null));
    assertThat(applied.columns()).containsExactly("studentNo", "name");
    assertThat(applied.removed()).containsExactly("sex");
    assertThat(applied.applied()).hasSize(1);
    assertThat(applied.applied().getFirst().roleName()).isEqualTo("导出列岗位");

    var task =
        asActor(
            MEMBER,
            () ->
                exports.create(
                    new CreateExport(
                        "STUDENT",
                        SCHOOL_A,
                        UUID.randomUUID(),
                        null,
                        null,
                        "CSV",
                        List.of("studentNo", "name", "sex"))));
    assertThat(task.columnCount()).isEqualTo(2);

    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select export_columns from infra.export_task where id=?")) {
      statement.setObject(1, task.id());
      try (var rows = statement.executeQuery()) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo("studentNo,name");
      }
    }
    assertThat(auditColumns("EXPORT_COLUMNS_TRIMMED", task.id(), "removed_columns"))
        .containsExactly("sex");
    assertThat(auditColumns("EXPORT_COLUMNS_TRIMMED", task.id(), "exported_columns"))
        .containsExactly("studentNo", "name");
    assertThat(auditColumns("EXPORT_COLUMNS_TRIMMED", task.id(), "role_names"))
        .containsExactly("导出列岗位");
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select export_type from audit.setting_event where export_task_id=?")) {
      statement.setObject(1, task.id());
      try (var rows = statement.executeQuery()) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo("STUDENT");
      }
    }
  }

  @Test
  void noRuleLeavesColumnsUntouched() throws Exception {
    var applied =
        asActor(
            MEMBER,
            () ->
                columns.apply(
                    TENANT,
                    MEMBER,
                    SCHOOL_E,
                    "STUDENT",
                    List.of("studentNo", "name", "sex"),
                    null));
    assertThat(applied.columns()).containsExactly("studentNo", "name", "sex");
    assertThat(applied.removed()).isEmpty();
    assertThat(applied.applied()).isEmpty();
    assertThat(auditCount("EXPORT_COLUMNS_TRIMMED", SCHOOL_E)).isZero();
  }

  @Test
  void emptyIntersectionFallsBackToAllowedColumns() throws Exception {
    saveRule(
        SCHOOL_B, "STUDENT", ROLE_MEMBER, UUID.randomUUID(), null, List.of("studentNo", "name"));
    var applied =
        asActor(
            MEMBER, () -> columns.apply(TENANT, MEMBER, SCHOOL_B, "STUDENT", List.of("sex"), null));
    assertThat(applied.columns()).containsExactly("studentNo", "name");
    assertThat(applied.removed()).containsExactly("sex");
  }

  @Test
  void versionConflictAndIdempotentReplay() throws Exception {
    var request = UUID.randomUUID();
    var first =
        saveRule(
            SCHOOL_C,
            "ENROLLMENT",
            ROLE_MEMBER,
            request,
            null,
            List.of("enrollmentNo", "studentNo"));
    assertThat(first.rules()).hasSize(1);
    assertThat(first.rules().getFirst().version()).isEqualTo(1L);
    assertThat(auditCount("EXPORT_COLUMN_RULE_UPDATED", SCHOOL_C)).isEqualTo(1);

    var replay =
        saveRule(
            SCHOOL_C,
            "ENROLLMENT",
            ROLE_MEMBER,
            request,
            null,
            List.of("enrollmentNo", "studentNo"));
    assertThat(replay.rules().getFirst().version()).isEqualTo(1L);
    assertThat(auditCount("EXPORT_COLUMN_RULE_UPDATED", SCHOOL_C)).isEqualTo(1);

    assertThatThrownBy(
            () ->
                saveRule(
                    SCHOOL_C,
                    "ENROLLMENT",
                    ROLE_MEMBER,
                    UUID.randomUUID(),
                    0L,
                    List.of("enrollmentNo")))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("EXPORT_COLUMN_RULE_VERSION_CONFLICT");

    assertThatThrownBy(
            () ->
                saveRule(
                    SCHOOL_C,
                    "ENROLLMENT",
                    ROLE_MEMBER,
                    request,
                    null,
                    List.of("enrollmentNo", "studentName")))
        .isInstanceOf(AuthorizationConflict.class)
        .hasMessage("请求标识已用于不同设置参数");

    var updated =
        saveRule(
            SCHOOL_C,
            "ENROLLMENT",
            ROLE_MEMBER,
            UUID.randomUUID(),
            1L,
            List.of("enrollmentNo", "studentName"));
    assertThat(updated.rules().getFirst().version()).isEqualTo(2L);
    assertThat(auditCount("EXPORT_COLUMN_RULE_UPDATED", SCHOOL_C)).isEqualTo(2);
  }

  @Test
  void requiresExportColumnMaintainPermission() {
    assertThatThrownBy(
            () ->
                asActor(
                    PLAIN,
                    () ->
                        columns.save(
                            new ExportColumns.SaveRule(
                                SCHOOL_A,
                                "STUDENT",
                                ROLE_MEMBER,
                                UUID.randomUUID(),
                                null,
                                List.of("studentNo")))))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> asActor(PLAIN, () -> columns.view(SCHOOL_A)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void deleteResetsToAllColumns() throws Exception {
    saveRule(SCHOOL_D, "RECEIPTS", ROLE_MEMBER, UUID.randomUUID(), null, List.of("amount"));
    var trimmed =
        asActor(
            MEMBER,
            () ->
                columns.apply(
                    TENANT, MEMBER, SCHOOL_D, "RECEIPTS", List.of("amount", "method"), null));
    assertThat(trimmed.columns()).containsExactly("amount");
    assertThat(trimmed.removed()).containsExactly("method");

    asActor(
        ADMIN,
        () -> {
          columns.delete(SCHOOL_D, "RECEIPTS", ROLE_MEMBER);
          return null;
        });
    var reset =
        asActor(
            MEMBER,
            () ->
                columns.apply(
                    TENANT, MEMBER, SCHOOL_D, "RECEIPTS", List.of("amount", "method"), null));
    assertThat(reset.columns()).containsExactly("amount", "method");
    assertThat(reset.removed()).isEmpty();
    assertThat(auditCount("EXPORT_COLUMN_RULE_RESET", SCHOOL_D)).isEqualTo(1);
  }
}
