package org.teraschool.server.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** 客户资源修改日志：字段级前后值、敏感值脱敏与明文补审计、CSV 导出留痕与跨度上限。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomerChangeDetailTest extends AuditFixture {

  static final UUID TENANT = UUID.randomUUID();
  static final UUID SCHOOL = UUID.randomUUID();
  static final UUID ACCOUNT = UUID.randomUUID();
  static final UUID OUTSIDER = UUID.randomUUID();
  static final UUID CUSTOMER = UUID.randomUUID();
  static final UUID PHONE_CUSTOMER = UUID.randomUUID();
  static final Instant HAPPENED = Instant.parse("2026-12-08T03:00:00Z");

  @Autowired AuditCenterQueries audit;

  @BeforeAll
  static void seed() throws Exception {
    seedTenant(TENANT, SCHOOL, ACCOUNT, OUTSIDER, "客户变更");
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,name,phone,normalized_phone,owner_id) values (?,?,?,?,?,?,?,?)",
        CUSTOMER,
        TENANT,
        SCHOOL,
        ACCOUNT,
        "变更客户",
        "13912345678",
        "13912345678",
        ACCOUNT);
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,name,phone,normalized_phone,owner_id) values (?,?,?,?,?,?,?,?)",
        PHONE_CUSTOMER,
        TENANT,
        SCHOOL,
        ACCOUNT,
        "电话客户",
        "13800001111",
        "13800001111",
        ACCOUNT);
    update(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,action,detail,change_detail,trace_id,happened_at)"
            + " values (?,?,?,?,'PROFILE_UPDATED','客户资料修改',cast(? as jsonb),?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        SCHOOL,
        CUSTOMER,
        "{\"customer_type_code\":{\"before\":\"NEW\",\"after\":\"OLD\"},\"student_status\":{\"before\":\"未签约\",\"after\":\"已签约\"},\"no_sign_reason_code\":{\"before\":null,\"after\":\"PRICE\"}}",
        UUID.randomUUID(),
        HAPPENED.toString());
    update(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,action,detail,change_detail,trace_id,happened_at)"
            + " values (?,?,?,?,'PROFILE_UPDATED','联系电话修改',cast(? as jsonb),?,cast(? as timestamptz))",
        TENANT,
        ACCOUNT,
        SCHOOL,
        PHONE_CUSTOMER,
        "{\"phone\":{\"before\":\"13912345678\",\"after\":\"13800001111\"}}",
        UUID.randomUUID(),
        HAPPENED.plusSeconds(60).toString());
  }

  @Test
  void profileChangesCarryBeforeAndAfterWithChineseLabels() {
    var page =
        as(
            ACCOUNT,
            () -> audit.customerChanges(CUSTOMER, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
    assertThat(page.items()).hasSize(1);
    var change = page.items().getFirst();
    assertThat(change.customerName()).isEqualTo("变更客户");
    assertThat(change.actionLabel()).isEqualTo("更新客户资料");
    assertThat(change.changes())
        .extracting(AuditCenterQueries.FieldChange::label)
        .containsExactlyInAnyOrder("客户类型", "签约状态", "未签约原因");
    var status =
        change.changes().stream()
            .filter(item -> "签约状态".equals(item.label()))
            .findFirst()
            .orElseThrow();
    assertThat(status.before()).isEqualTo("未签约");
    assertThat(status.after()).isEqualTo("已签约");
    var reason =
        change.changes().stream()
            .filter(item -> "未签约原因".equals(item.label()))
            .findFirst()
            .orElseThrow();
    assertThat(reason.before()).isNull();
    assertThat(reason.after()).isEqualTo("PRICE");
  }

  @Test
  void phoneChangeIsMaskedUntilPhoneReadGrantedThenAudited() throws Exception {
    var masked =
        as(
            ACCOUNT,
            () ->
                audit.customerChanges(
                    PHONE_CUSTOMER, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
    var maskedChange = masked.items().getFirst();
    assertThat(maskedChange.changes()).hasSize(1);
    assertThat(maskedChange.changes().getFirst().before()).isEqualTo("139****5678");
    assertThat(maskedChange.changes().getFirst().after()).isEqualTo("138****1111");

    grant(ACCOUNT, TENANT, SCHOOL, "CUSTOMER_PHONE_READ");
    try {
      var plain =
          as(
              ACCOUNT,
              () ->
                  audit.customerChanges(
                      PHONE_CUSTOMER, null, SCHOOL, "2026-12-01", "2026-12-12", 0, 20));
      assertThat(plain.items().getFirst().changes().getFirst().before()).isEqualTo("13912345678");
      try (var c = admin();
          var s =
              c.prepareStatement(
                  "select count(*) as total from audit.customer_event where tenant_id=? and customer_id=? and action='PHONE_VIEWED' and detail not like '%13912345678%'")) {
        s.setObject(1, TENANT);
        s.setObject(2, PHONE_CUSTOMER);
        try (var r = s.executeQuery()) {
          r.next();
          assertThat(r.getInt("total")).isGreaterThanOrEqualTo(1);
        }
      }
    } finally {
      revoke(ACCOUNT, "CUSTOMER_PHONE_READ");
    }
  }

  @Test
  void csvExportKeepsBomRecordsAuditAndRejectsLongSpan() throws Exception {
    var export =
        as(
            ACCOUNT,
            () -> audit.exportCustomerChanges(null, null, SCHOOL, "2026-12-01", "2026-12-12"));
    assertThat(export.csv()).startsWith(String.valueOf((char) 0xFEFF)).contains("变更前,变更后");
    assertThat(export.fileName()).endsWith(".csv").contains("2026-12-01");
    try (var c = admin();
        var s =
            c.prepareStatement(
                "select count(*) as total from audit.query_event where tenant_id=? and action='AUDIT_EXPORTED' and domain='CUSTOMER'")) {
      s.setObject(1, TENANT);
      try (var r = s.executeQuery()) {
        r.next();
        assertThat(r.getInt("total")).isGreaterThanOrEqualTo(1);
      }
    }
    assertThatThrownBy(
            () ->
                as(
                    ACCOUNT,
                    () ->
                        audit.exportCustomerChanges(
                            null, null, SCHOOL, "2025-01-01", "2026-12-12")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("查询区间不能超过 366 天");
  }
}
