package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.math.BigDecimal;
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
import org.teraschool.approval.api.*;

/** 审批类型目录、节点条件、路径预览与影响统计。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApprovalTypeConfigTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER_SCHOOL = UUID.randomUUID(),
      MANAGER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      DEPARTMENT = UUID.randomUUID(),
      OTHER_DEPARTMENT = UUID.randomUUID(),
      POLICY = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired ApprovalQueries queries;
  @Autowired ApprovalCommands commands;
  @Autowired org.jooq.DSLContext sql;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "审批配置机构");
    for (var pair : new Object[][] {{SCHOOL, "审批配置学校"}, {OTHER_SCHOOL, "审批配置他校"}})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name)"
              + " values (?,?,?,'SCHOOL',?)",
          pair[0],
          TENANT,
          pair[0],
          pair[1]);
    for (var pair : new Object[][] {{DEPARTMENT, "教学部"}, {OTHER_DEPARTMENT, "市场部"}})
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name)"
              + " values (?,?,?,'DEPARTMENT',?)",
          pair[0],
          TENANT,
          SCHOOL,
          pair[1]);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                MANAGER,
                "approval-config-manager",
                READER,
                "approval-config-reader",
                OUTSIDER,
                "approval-config-outsider")
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action :
        new String[] {"APPROVAL_CONFIG_READ", "APPROVAL_CONFIG_MANAGE", "APPROVAL_CONFIG_PREVIEW"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          MANAGER,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'APPROVAL_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    update(
        "insert into approval.policy(id,tenant_id,school_id,action,free_below,active)"
            + " values (?,?,?,'REFUND_HOURS',100.00,true)",
        POLICY,
        TENANT,
        SCHOOL);
    update(
        "insert into approval.policy_stage(tenant_id,policy_id,stage_number,target_account_id,"
            + "condition_operator,condition_amount) values (?,?,1,?,'GTE',500.00)",
        TENANT,
        POLICY,
        MANAGER);
    update(
        "insert into approval.policy_stage(tenant_id,policy_id,stage_number,target_account_id,"
            + "condition_operator,condition_amount) values (?,?,2,?,'LTE',300.00)",
        TENANT,
        POLICY,
        MANAGER);
    update(
        "insert into approval.policy_stage(tenant_id,policy_id,stage_number,target_account_id)"
            + " values (?,?,3,?)",
        TENANT,
        POLICY,
        MANAGER);
    update(
        "insert into approval.policy_stage(tenant_id,policy_id,stage_number,target_account_id,"
            + "department_ids) values (?,?,4,?,'{"
            + DEPARTMENT
            + "}'::uuid[])",
        TENANT,
        POLICY,
        MANAGER);
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      try (var trace =
          org.teraschool.platform.api.RequestTrace.open(
              org.teraschool.platform.api.RequestTrace.Source.APPLICATION)) {
        return work.get();
      }
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  ApprovalPathPreview preview(BigDecimal amount, UUID departmentId) {
    return asActor(
        MANAGER, () -> queries.previewPath(SCHOOL, "REFUND_HOURS", amount, departmentId));
  }

  @Test
  void catalogShowsBuiltInTypesAndCapabilities() {
    var capabilities = asActor(MANAGER, queries::configCapabilities);
    assertThat(capabilities.canRead()).isTrue();
    assertThat(capabilities.canManage()).isTrue();
    assertThat(capabilities.canPreview()).isTrue();
    assertThat(capabilities.schools())
        .extracting(ApprovalConfigCapabilities.School::name)
        .containsExactly("审批配置学校");

    var reader = asActor(READER, queries::configCapabilities);
    assertThat(reader.canRead()).isFalse();
    assertThat(reader.canManage()).isFalse();
    assertThat(reader.canPreview()).isFalse();
    assertThat(reader.schools()).isEmpty();

    var types = asActor(MANAGER, () -> queries.types(SCHOOL));
    assertThat(types).hasSize(12);
    var refund =
        types.stream()
            .filter(type -> type.action().equals("REFUND_HOURS"))
            .findFirst()
            .orElseThrow();
    assertThat(refund.name()).isEqualTo("课时退款");
    assertThat(refund.domain()).isEqualTo("FINANCE");
    assertThat(refund.active()).isTrue();
    assertThat(refund.configured()).isFalse();
    assertThat(types)
        .extracting(ApprovalTypeView::domain)
        .contains("FINANCE", "SETTLEMENT", "ENROLLMENT");

    assertThatThrownBy(() -> asActor(READER, () -> queries.types(SCHOOL)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void upsertTypeHonoursVersionAndIdempotency() {
    var requestId = UUID.randomUUID();
    var create =
        new UpsertApprovalType(
            requestId, SCHOOL, "CASH_REFUND", "现金退款（本校）", "按本校口径退款", "FINANCE", true, 0L);
    var created = asActor(MANAGER, () -> commands.upsertType(create));
    assertThat(created.configured()).isTrue();
    assertThat(created.version()).isZero();
    assertThat(created.name()).isEqualTo("现金退款（本校）");
    assertThat(asActor(MANAGER, () -> commands.upsertType(create)).version()).isZero();

    var update =
        new UpsertApprovalType(
            UUID.randomUUID(), SCHOOL, "CASH_REFUND", "现金退款（修订）", "", "FINANCE", true, 0L);
    var updated = asActor(MANAGER, () -> commands.upsertType(update));
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.name()).isEqualTo("现金退款（修订）");

    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        commands.upsertType(
                            new UpsertApprovalType(
                                UUID.randomUUID(),
                                SCHOOL,
                                "CASH_REFUND",
                                "现金退款（过期）",
                                "",
                                "FINANCE",
                                true,
                                0L))))
        .isInstanceOf(ApprovalConflict.class)
        .satisfies(
            error -> assertThat(((ApprovalConflict) error).code()).isEqualTo("VERSION_CONFLICT"));

    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        commands.upsertType(
                            new UpsertApprovalType(
                                UUID.randomUUID(),
                                SCHOOL,
                                "CASH_REFUND",
                                "无权限",
                                "",
                                "FINANCE",
                                true,
                                1L))))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void previewUsesDynamicTotalsWithoutChangingPolicy() throws Exception {
    update(
        "update approval.policy_stage set condition_operator='TOTAL' where policy_id=? and stage_number=1",
        POLICY);
    try {
      java.util.function.Function<String, ApprovalPathPreview> simulate =
          total ->
              asActor(
                  MANAGER,
                  () ->
                      queries.previewPath(
                          SCHOOL,
                          "REFUND_HOURS",
                          new BigDecimal("200"),
                          null,
                          java.util.Map.of("TOTAL", new BigDecimal(total))));
      assertThat(simulate.apply("499.99").stages().getFirst().matched()).isFalse();
      assertThat(simulate.apply("500").stages().getFirst().matched()).isTrue();
      assertThatThrownBy(() -> simulate.apply("199")).isInstanceOf(IllegalArgumentException.class);
    } finally {
      update(
          "update approval.policy_stage set condition_operator='GTE' where policy_id=? and stage_number=1",
          POLICY);
    }
  }

  @Test
  void previewExplainsMatchedAndSkippedStagesInOrder() {
    var high = preview(new BigDecimal("600.00"), null);
    assertThat(high.exempt()).isFalse();
    assertThat(high.freeBelow()).isEqualTo("100.00");
    assertThat(high.stages())
        .extracting(ApprovalPathPreview.PreviewStage::stageNumber)
        .containsExactly(1, 2, 3, 4);
    assertThat(high.stages())
        .extracting(ApprovalPathPreview.PreviewStage::matched)
        .containsExactly(true, false, true, false);
    assertThat(high.stages().get(0).reason()).contains("命中");
    assertThat(high.stages().get(1).reason()).contains("跳过");
    assertThat(high.stages().get(3).reason()).contains("部门范围");

    var middle = preview(new BigDecimal("200.00"), null);
    assertThat(middle.stages())
        .extracting(ApprovalPathPreview.PreviewStage::matched)
        .containsExactly(false, true, true, false);

    var department = preview(new BigDecimal("600.00"), DEPARTMENT);
    assertThat(department.departmentName()).isEqualTo("教学部");
    assertThat(department.stages())
        .extracting(ApprovalPathPreview.PreviewStage::matched)
        .containsExactly(true, false, true, true);

    var otherDepartment = preview(new BigDecimal("600.00"), OTHER_DEPARTMENT);
    assertThat(otherDepartment.stages().get(3).matched()).isFalse();
    assertThat(otherDepartment.stages().get(3).reason()).contains("部门范围");

    var exempt = preview(new BigDecimal("50.00"), null);
    // 预览只有金额，不能证明是普通部分退课且课时、累计都合规。
    assertThat(exempt.exempt()).isFalse();
    assertThat(exempt.stages()).hasSize(4);

    var generic =
        asActor(
            MANAGER,
            () -> queries.previewPath(SCHOOL, "ENROLLMENT_DEFER", new BigDecimal("1000.00"), null));
    assertThat(generic.freeBelow()).isNull();
    assertThat(generic.stages()).hasSize(1);
    assertThat(generic.stages().get(0).matched()).isTrue();
    assertThat(generic.stages().get(0).approverName()).isEqualTo("学校通用审批权限");

    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        queries.previewPath(
                            SCHOOL, "REFUND_HOURS", new BigDecimal("600.00"), null)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void impactCountsPendingRequestsAndSchools() throws Exception {
    for (var amount : new String[] {"100.00", "200.00"})
      update(
          "insert into approval.request(tenant_id,school_id,action,enrollment_id,amount,"
              + "requested_by) values (?,?,'REFUND_HOURS',?,?::numeric,?)",
          TENANT,
          SCHOOL,
          UUID.randomUUID(),
          amount,
          MANAGER);
    update(
        "insert into approval.request(tenant_id,school_id,action,enrollment_id,amount,"
            + "requested_by) values (?,?,'REFUND_HOURS',?,900.00,?)",
        TENANT,
        OTHER_SCHOOL,
        UUID.randomUUID(),
        MANAGER);

    var impact = asActor(MANAGER, () -> queries.impact("REFUND_HOURS"));
    assertThat(impact.pendingRequests()).isEqualTo(2L);
    assertThat(impact.pendingAmount()).isEqualTo("300.00");
    assertThat(impact.schools()).hasSize(1);
    assertThat(impact.schools().get(0).schoolName()).isEqualTo("审批配置学校");
    assertThat(impact.schools().get(0).pendingRequests()).isEqualTo(2L);

    var empty = asActor(MANAGER, () -> queries.impact("TRIAL_REQUEST"));
    assertThat(empty.pendingRequests()).isZero();
    assertThat(empty.pendingAmount()).isEqualTo("0.00");

    assertThatThrownBy(() -> asActor(OUTSIDER, () -> queries.impact("REFUND_HOURS")))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(asActor(MANAGER, () -> queries.departments(SCHOOL)))
        .extracting(ApprovalDepartmentOption::name)
        .containsExactly("市场部", "教学部");
  }
}
