package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.admissions.api.*;
import org.teraschool.platform.api.RequestTrace;

/** 客户类型与签约/在读状态维护：字典校验、乐观锁、审计与列表视图。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomerProfileTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER = UUID.randomUUID(),
      MAINTAIN = UUID.randomUUID(),
      READER = UUID.randomUUID();

  @Autowired CustomerProfiles profiles;
  @Autowired CustomerQueries queries;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'客户资料机构')", TENANT);
    for (var school : List.of(SCHOOL, OTHER))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','客户资料学校')",
          school,
          TENANT,
          school);
    for (var user : List.of(MAINTAIN, READER)) {
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          user,
          TENANT,
          "customer-profile-" + user,
          "unused");
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'CUSTOMER_READ','ALLOW')",
          TENANT,
          user,
          SCHOOL);
    }
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'CUSTOMER_MAINTAIN','ALLOW')",
        TENANT,
        MAINTAIN,
        SCHOOL);
    // 学校级类型覆盖租户默认标签，原因同时存在学校级与租户默认值。
    for (var item :
        List.<Object[]>of(
            new Object[] {SCHOOL, "SCHOOL", "CUSTOMER_TYPE", "RETAINED", "老学员", 1},
            new Object[] {SCHOOL, "SCHOOL", "CUSTOMER_TYPE", "INTENT", "意向客户", 2},
            new Object[] {null, "TENANT", "CUSTOMER_TYPE", "RETAINED", "老学员（默认）", 1},
            new Object[] {null, "TENANT", "CUSTOMER_TYPE", "OTHER", "其他类型", 2},
            new Object[] {SCHOOL, "SCHOOL", "CUSTOMER_NO_SIGN_REASON", "PRICE", "价格太贵", 1},
            new Object[] {null, "TENANT", "CUSTOMER_NO_SIGN_REASON", "TIME", "距离太远", 2}))
      update(
          "insert into organization.dictionary_item(tenant_id,school_id,scope_kind,dictionary_code,item_code,label,sort_order) values (?,?,?,?,?,?,?)",
          TENANT,
          item[0],
          item[1],
          item[2],
          item[3],
          item[4],
          item[5]);
  }

  /** 直接应用层调用没有 TraceFilter，按测试约定显式建立 APPLICATION 追踪。 */
  <T> T as(UUID user, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(user), null, List.of()));
    SecurityContextHolder.setContext(context);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  static UUID customer() throws Exception {
    var id = UUID.randomUUID();
    var phone =
        String.format(
            Locale.ROOT, "139%08d", Math.floorMod(id.getLeastSignificantBits(), 100_000_000L));
    update(
        "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,normalized_phone) values (?,?,?,?,?,?,?,?)",
        id,
        TENANT,
        SCHOOL,
        MAINTAIN,
        MAINTAIN,
        "资料客户",
        phone,
        phone);
    return id;
  }

  static UpdateCustomerProfile updateProfile(
      long version, String type, Integer status, String reasonCode) {
    return new UpdateCustomerProfile(version, type, status, reasonCode, "客户资料核对");
  }

  static Map<String, Object> audit(UUID customerId) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select actor_id,request_id,trace_id,detail from audit.customer_event where customer_id=? and action='PROFILE_UPDATED'")) {
      statement.setObject(1, customerId);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) return null;
        var row = new HashMap<String, Object>();
        row.put("actorId", rows.getObject("actor_id"));
        row.put("requestId", rows.getObject("request_id"));
        row.put("traceId", rows.getObject("trace_id"));
        row.put("detail", rows.getString("detail"));
        return row;
      }
    }
  }

  static String reasonCode(UUID customerId) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select no_sign_reason_code from admissions.customer where id=?")) {
      statement.setObject(1, customerId);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  @Test
  void freshCustomerReadsUnsignedDefaultsWithDictionaryOptions() throws Exception {
    var id = customer();
    var view = as(MAINTAIN, () -> profiles.profile(id, SCHOOL));
    assertThat(view.customerId()).isEqualTo(id);
    assertThat(view.version()).isZero();
    assertThat(view.studentStatus()).isZero();
    assertThat(view.studentStatusLabel()).isEqualTo("未签约");
    assertThat(view.customerTypeCode()).isNull();
    assertThat(view.customerTypeLabel()).isNull();
    assertThat(view.noSignReasonCode()).isNull();
    assertThat(view.changedAt()).isNull();
    assertThat(view.changedBy()).isNull();
    assertThat(view.types())
        .extracting(DictionaryOption::code)
        .contains("RETAINED", "INTENT", "OTHER");
    assertThat(view.types())
        .filteredOn(option -> option.code().equals("RETAINED"))
        .singleElement()
        .extracting(DictionaryOption::label)
        .isEqualTo("老学员");
    assertThat(view.noSignReasons()).extracting(DictionaryOption::code).contains("PRICE", "TIME");
    assertThat(view.statuses())
        .extracting(StatusOption::label)
        .containsExactly("未签约", "已签约", "在读（未续费）", "已结课", "预约/定金", "在读（已续费）");
  }

  @Test
  void markTypeAndSignedStatusPersistsLabelsAndAudit() throws Exception {
    var id = customer();
    var updated =
        as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(0, "RETAINED", 1, null)));
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.customerTypeCode()).isEqualTo("RETAINED");
    assertThat(updated.customerTypeLabel()).isEqualTo("老学员");
    assertThat(updated.studentStatus()).isEqualTo(1);
    assertThat(updated.studentStatusLabel()).isEqualTo("已签约");
    assertThat(updated.noSignReasonCode()).isNull();
    assertThat(updated.changedAt()).isNotNull();
    assertThat(updated.changedBy()).isEqualTo(MAINTAIN);
    assertThat(updated.changedByName()).isEqualTo("customer-profile-" + MAINTAIN);

    var event = audit(id);
    assertThat(event).isNotNull();
    assertThat(event.get("actorId")).isEqualTo(MAINTAIN);
    assertThat(event.get("requestId")).isNull();
    assertThat(event.get("traceId")).isNotNull();
    assertThat(event.get("detail")).isEqualTo("客户资料核对");

    var listed =
        as(MAINTAIN, () -> queries.list(SCHOOL, 0, 100).items()).stream()
            .filter(row -> row.id().equals(id))
            .findFirst()
            .orElseThrow();
    assertThat(listed.customerTypeCode()).isEqualTo("RETAINED");
    assertThat(listed.customerTypeLabel()).isEqualTo("老学员");
    assertThat(listed.studentStatus()).isEqualTo(1);
    assertThat(listed.studentStatusLabel()).isEqualTo("已签约");
  }

  @Test
  void unknownCustomerTypeRejected() throws Exception {
    var id = customer();
    assertThatThrownBy(
            () -> as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(0, "NOPE", 1, null))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("CUSTOMER_TYPE_INVALID");
    assertThat(as(MAINTAIN, () -> profiles.profile(id, SCHOOL)).version()).isZero();
  }

  @Test
  void unsignedStatusRequiresKnownNoSignReason() throws Exception {
    var id = customer();
    assertThatThrownBy(
            () -> as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(0, null, 0, null))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("NO_SIGN_REASON_REQUIRED");
    assertThatThrownBy(
            () ->
                as(
                    MAINTAIN,
                    () -> profiles.updateProfile(id, updateProfile(0, null, 0, "UNKNOWN"))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("NO_SIGN_REASON_INVALID");
    assertThatThrownBy(
            () ->
                as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(0, null, 6, "PRICE"))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void switchingToSignedClearsNoSignReasonAndBackRequiresItAgain() throws Exception {
    var id = customer();
    var unsigned =
        as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(0, null, 0, "PRICE")));
    assertThat(unsigned.noSignReasonCode()).isEqualTo("PRICE");
    assertThat(unsigned.noSignReasonLabel()).isEqualTo("价格太贵");
    assertThat(unsigned.studentStatusLabel()).isEqualTo("未签约");

    var signed = as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(1, null, 1, null)));
    assertThat(signed.studentStatus()).isEqualTo(1);
    assertThat(signed.noSignReasonCode()).isNull();
    assertThat(reasonCode(id)).isNull();

    assertThatThrownBy(
            () -> as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(2, null, 0, null))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("NO_SIGN_REASON_REQUIRED");
    var back = as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(2, null, 0, "TIME")));
    assertThat(back.noSignReasonLabel()).isEqualTo("距离太远");
    assertThat(back.changedAt()).isAfter(signed.changedAt());
  }

  @Test
  void staleVersionConflictsWithoutWriting() throws Exception {
    var id = customer();
    as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(0, "INTENT", 1, null)));
    assertThatThrownBy(
            () ->
                as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(0, "INTENT", 2, null))))
        .isInstanceOf(CustomerConflict.class)
        .hasMessage("VERSION_CONFLICT");
    var current = as(MAINTAIN, () -> profiles.profile(id, SCHOOL));
    assertThat(current.version()).isEqualTo(1);
    assertThat(current.studentStatus()).isEqualTo(1);
  }

  @Test
  void readerCannotMaintainAndForeignSchoolIsDenied() throws Exception {
    var id = customer();
    assertThat(as(READER, () -> profiles.profile(id, SCHOOL)).studentStatus()).isZero();
    assertThatThrownBy(
            () -> as(READER, () -> profiles.updateProfile(id, updateProfile(0, null, 1, null))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> as(READER, () -> profiles.profile(id, OTHER)))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () -> as(MAINTAIN, () -> profiles.updateProfile(id, updateProfile(0, null, 6, null))))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
