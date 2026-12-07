package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.net.*;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.*;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/** 组织写入的权限、真实并发、幂等、回滚及 HTTP/第二入口一致性。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrganizationMaintenanceTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      OTHER = UUID.randomUUID(),
      USER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();
  @LocalServerPort int port;
  @Autowired OrganizationCommands commands;
  @Autowired DataDictionaries dictionaries;
  @Autowired OrganizationQueries queries;
  @Autowired org.jooq.DSLContext sql;
  @Autowired TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,'维护测试机构')", TENANT);
    for (var id : List.of(SCHOOL, OTHER))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','维护测试学校')",
          id,
          TENANT,
          id);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,'maintainer-fixture',?)",
        USER,
        TENANT,
        PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    for (var id : List.of(SCHOOL, OTHER))
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect) values (?,?,?,'ORGANIZATION_READ','ALLOW')",
          USER,
          TENANT,
          id);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'ORGANIZATION_MAINTAIN','ALLOW')",
        TENANT,
        USER,
        SCHOOL);
  }

  <T> T asActor(Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(USER.toString(), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  CreateOrganizationUnit command() {
    return new CreateOrganizationUnit(UUID.randomUUID(), SCHOOL, "CAMPUS", "合成校区");
  }

  /** 只填测试关心的几列，其余保持 null（表示不改），避免每次都要写满 26 个参数。 */
  static RenameOrganizationUnit campusCommand(
      Long version,
      String name,
      String code,
      String licenseFrom,
      String licenseTo,
      String template) {
    return new RenameOrganizationUnit(
        version,
        name,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        code,
        null,
        null,
        null,
        null,
        null,
        licenseFrom,
        licenseTo,
        null,
        null,
        null,
        null,
        null,
        null,
        template,
        null);
  }

  static RenameOrganizationUnit asTemplate(RenameOrganizationUnit base, String template) {
    return new RenameOrganizationUnit(
        base.expectedVersion(),
        base.name(),
        base.shortName(),
        base.address(),
        base.postalCode(),
        base.busRoutes(),
        base.managerName(),
        base.longitude(),
        base.latitude(),
        base.schoolLicenseNumber(),
        base.code(),
        base.taxpayerName(),
        base.approvalAuthority(),
        base.registrationAuthority(),
        base.phone(),
        base.fax(),
        base.schoolLicenseValidFrom(),
        base.schoolLicenseValidTo(),
        base.icpRecordNumber(),
        base.unifiedSocialCreditCode(),
        base.businessLicenseValidFrom(),
        base.businessLicenseValidTo(),
        base.businessHours(),
        base.district(),
        template,
        base.areaGroupId());
  }

  static RenameOrganizationUnit asGroup(RenameOrganizationUnit base, UUID group) {
    return new RenameOrganizationUnit(
        base.expectedVersion(),
        base.name(),
        base.shortName(),
        base.address(),
        base.postalCode(),
        base.busRoutes(),
        base.managerName(),
        base.longitude(),
        base.latitude(),
        base.schoolLicenseNumber(),
        base.code(),
        base.taxpayerName(),
        base.approvalAuthority(),
        base.registrationAuthority(),
        base.phone(),
        base.fax(),
        base.schoolLicenseValidFrom(),
        base.schoolLicenseValidTo(),
        base.icpRecordNumber(),
        base.unifiedSocialCreditCode(),
        base.businessLicenseValidFrom(),
        base.businessLicenseValidTo(),
        base.businessHours(),
        base.district(),
        base.contractTemplateType(),
        group.toString());
  }

  long count(String table, UUID resource) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from "
                    + table
                    + " where "
                    + (table.startsWith("audit") ? "resource_id" : "id")
                    + "=?")) {
      s.setObject(1, resource);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  @Test
  void createRetryAndRenamePreserveOriginalResult() throws Exception {
    var input = command();
    var result = asActor(() -> commands.createChild(input));
    assertThat(asActor(() -> commands.createChild(input))).isEqualTo(result);
    var renamed =
        asActor(() -> commands.rename(result.id(), new RenameOrganizationUnit(0L, "新校区名")));
    assertThat(renamed.version()).isEqualTo(1);
    assertThat(renamed.name()).isEqualTo("新校区名");
    assertThat(asActor(() -> commands.createChild(input))).isEqualTo(result);
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.createChild(
                            new CreateOrganizationUnit(
                                input.requestId(), SCHOOL, "CAMPUS", "变更参数"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThat(count("audit.business_event", result.id())).isEqualTo(2);
    update(
        "delete from identity.account_permission where action='ORGANIZATION_MAINTAIN' and account_id=? and effect='ALLOW'",
        USER);
    try {
      assertThatThrownBy(() -> asActor(() -> commands.createChild(input)))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'ORGANIZATION_MAINTAIN','ALLOW')",
          TENANT,
          USER,
          SCHOOL);
    }
  }

  @Test
  void campusProfileUpdatesWithVersionAndAuditsBeforeAndAfter() throws Exception {
    var campus = asActor(() -> commands.createChild(command()));
    var updated =
        asActor(
            () ->
                commands.rename(
                    campus.id(),
                    new RenameOrganizationUnit(
                        0L,
                        "合成校区",
                        "合成",
                        "新地址",
                        "200000",
                        "2路、8路",
                        "校区负责人",
                        "121.473701",
                        "31.230416",
                        "TEST-001")));
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.shortName()).isEqualTo("合成");
    assertThat(updated.address()).isEqualTo("新地址");
    assertThat(updated.postalCode()).isEqualTo("200000");
    assertThat(updated.busRoutes()).isEqualTo("2路、8路");
    assertThat(updated.managerName()).isEqualTo("校区负责人");
    assertThat(updated.longitude()).isEqualTo("121.473701");
    assertThat(updated.latitude()).isEqualTo("31.230416");
    assertThat(updated.schoolLicenseNumber()).isEqualTo("TEST-001");
    assertThat(
            asActor(() -> queries.list(0, 100)).items().stream()
                .filter(unit -> unit.id().equals(campus.id()))
                .findFirst()
                .orElseThrow())
        .isEqualTo(updated);
    String detailBefore;
    String detailAfter;
    try (var connection = EngineeringTest.admin();
        var statement =
            connection.prepareStatement(
                "select detail_before, detail_after from audit.business_event where resource_id=? and action='ORGANIZATION_CAMPUS_PROFILE_UPDATED'")) {
      statement.setObject(1, campus.id());
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        detailBefore = result.getString("detail_before");
        detailAfter = result.getString("detail_after");
      }
    }
    // 留痕快照按字段全集输出，新增字段上线后也要保持在册，便于逐字段对比。
    assertThat(detailBefore)
        .isEqualTo(
            "{\"shortName\":null,\"address\":null,\"postalCode\":null,\"busRoutes\":null,"
                + "\"managerName\":null,\"longitude\":null,\"latitude\":null,"
                + "\"schoolLicenseNumber\":null,"
                + "\"code\":null,\"taxpayerName\":null,\"approvalAuthority\":null,"
                + "\"registrationAuthority\":null,\"phone\":null,\"fax\":null,"
                + "\"schoolLicenseValidFrom\":null,\"schoolLicenseValidTo\":null,"
                + "\"icpRecordNumber\":null,\"unifiedSocialCreditCode\":null,"
                + "\"businessLicenseValidFrom\":null,\"businessLicenseValidTo\":null,"
                + "\"businessHours\":null,\"district\":null,"
                + "\"contractTemplateType\":null,\"areaGroupId\":null}");
    assertThat(detailAfter)
        .isEqualTo(
            "{\"shortName\":\"合成\",\"address\":\"新地址\",\"postalCode\":\"200000\","
                + "\"busRoutes\":\"2路、8路\",\"managerName\":\"校区负责人\","
                + "\"longitude\":\"121.473701\",\"latitude\":\"31.230416\","
                + "\"schoolLicenseNumber\":\"TEST-001\",\"code\":null,"
                + "\"taxpayerName\":null,\"approvalAuthority\":null,"
                + "\"registrationAuthority\":null,\"phone\":null,\"fax\":null,"
                + "\"schoolLicenseValidFrom\":null,\"schoolLicenseValidTo\":null,"
                + "\"icpRecordNumber\":null,\"unifiedSocialCreditCode\":null,"
                + "\"businessLicenseValidFrom\":null,\"businessLicenseValidTo\":null,"
                + "\"businessHours\":null,\"district\":null,"
                + "\"contractTemplateType\":null,\"areaGroupId\":null}");
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.rename(
                            campus.id(),
                            new RenameOrganizationUnit(0L, "过期", "新简称", null, null, null))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.rename(
                            campus.id(),
                            new RenameOrganizationUnit(
                                1L, "合成校区", null, null, null, null, null, "181", null, null))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.rename(
                            campus.id(),
                            new RenameOrganizationUnit(
                                1L, "合成校区", null, null, null, null, null, "", null, null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("请同时填写或清空经度和纬度");
    var renamed =
        asActor(() -> commands.rename(campus.id(), new RenameOrganizationUnit(1L, "校区新名")));
    assertThat(renamed.longitude()).isEqualTo(updated.longitude());
    assertThat(renamed.managerName()).isEqualTo(updated.managerName());
    var cleared =
        asActor(
            () ->
                commands.rename(
                    campus.id(),
                    new RenameOrganizationUnit(
                        2L, "校区新名", null, null, null, null, "", "", "", "")));
    assertThat(cleared.managerName()).isNull();
    assertThat(cleared.longitude()).isNull();
    assertThat(cleared.latitude()).isNull();
    assertThat(cleared.schoolLicenseNumber()).isNull();
  }

  @Test
  void schoolDictionaryCreateRetryUpdateAndSoftDisableAreAudited() throws Exception {
    var category = testDictionaryCode();
    var create = new DataDictionaries.CreateItem(UUID.randomUUID(), "PENDING", "待联系", 10);
    var item = asActor(() -> dictionaries.create(SCHOOL, category, create));
    assertThat(asActor(() -> dictionaries.create(SCHOOL, category, create))).isEqualTo(item);
    assertThat(asActor(() -> dictionaries.list(SCHOOL, category, false))).containsExactly(item);
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        dictionaries.create(
                            SCHOOL,
                            category,
                            new DataDictionaries.CreateItem(
                                create.requestId(), "PENDING", "已联系", 10))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    var updated =
        asActor(
            () ->
                dictionaries.update(
                    item.id(), new DataDictionaries.UpdateItem(0L, "暂不跟进", 20, false)));
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.active()).isFalse();
    assertThat(asActor(() -> dictionaries.list(SCHOOL, category, false))).isEmpty();
    assertThat(asActor(() -> dictionaries.list(SCHOOL, category, true))).containsExactly(updated);
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        dictionaries.update(
                            item.id(), new DataDictionaries.UpdateItem(0L, "过期写入", 0, true))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("VERSION_CONFLICT");
    assertThat(count("organization.dictionary_item", item.id())).isEqualTo(1);
    assertThat(count("audit.business_event", item.id())).isEqualTo(2);
  }

  @Test
  void schoolDictionaryIsScopedAndStableCodesCannotBeReused() {
    var category = testDictionaryCode();
    var item =
        asActor(
            () ->
                dictionaries.create(
                    SCHOOL,
                    category,
                    new DataDictionaries.CreateItem(UUID.randomUUID(), "NEW", "新客户", 0)));
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        dictionaries.create(
                            SCHOOL,
                            category,
                            new DataDictionaries.CreateItem(
                                UUID.randomUUID(), "NEW", "另一个新客户", 1))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("DICTIONARY_ITEM_EXISTS");
    assertThat(asActor(() -> dictionaries.list(OTHER, category, true))).isEmpty();
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        dictionaries.create(
                            OTHER,
                            category,
                            new DataDictionaries.CreateItem(UUID.randomUUID(), "NEW", "跨校新增", 0))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(item.schoolId()).isEqualTo(SCHOOL);
  }

  private String testDictionaryCode() {
    return "TEST_" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
  }

  @Test
  void schoolDictionaryRejectsMalformedCodesAndLabels() {
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        dictionaries.create(
                            SCHOOL,
                            "invalid-category",
                            new DataDictionaries.CreateItem(UUID.randomUUID(), "VALID", "标签", 0))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        dictionaries.create(
                            SCHOOL,
                            "VALID_CATEGORY",
                            new DataDictionaries.CreateItem(
                                UUID.randomUUID(), "INVALID-CODE", "标签", 0))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        dictionaries.create(
                            SCHOOL,
                            "VALID_CATEGORY",
                            new DataDictionaries.CreateItem(UUID.randomUUID(), "VALID", "\n", 0))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void campusProfileIsCampusOnlyAndLengthLimited() {
    var department =
        asActor(
            () ->
                commands.createChild(
                    new CreateOrganizationUnit(UUID.randomUUID(), SCHOOL, "DEPARTMENT", "财务部")));
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.rename(
                            department.id(),
                            new RenameOrganizationUnit(0L, "财务部", "财务", null, null, null))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("CAMPUS_PROFILE_NOT_EDITABLE");
    var campus = asActor(() -> commands.createChild(command()));
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.rename(
                            campus.id(),
                            new RenameOrganizationUnit(
                                0L, "合成校区", "甲".repeat(21), null, null, null))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void areaGroupsAndExtendedCampusFieldsAreMaintained() throws Exception {
    var create = new AreaGroups.CreateAreaGroup(UUID.randomUUID(), SCHOOL, "东大区");
    var group = asActor(() -> commands.createAreaGroup(create));
    assertThat(group.name()).isEqualTo("东大区");
    assertThat(group.active()).isTrue();
    // 同一请求身份重放返回同一结果，不会建出第二个分组。
    assertThat(asActor(() -> commands.createAreaGroup(create))).isEqualTo(group);
    assertThatThrownBy(
            () ->
            asActor(
                () ->
                commands.createAreaGroup(
                    new AreaGroups.CreateAreaGroup(UUID.randomUUID(), SCHOOL, "东大区"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("AREA_GROUP_DUPLICATED");
    assertThatThrownBy(
            () ->
            asActor(
                () ->
                commands.createAreaGroup(
                    new AreaGroups.CreateAreaGroup(UUID.randomUUID(), SCHOOL, " "))))
        .isInstanceOf(IllegalArgumentException.class);

    var campus = asActor(() -> commands.createChild(command()));
    var saved =
        asActor(
            () ->
            commands.rename(
                campus.id(),
                new RenameOrganizationUnit(
                    0L,
                    "合成校区",
                    "合成",
                    "新地址",
                    "200000",
                    "2路、8路",
                    "校区负责人",
                    "121.473701",
                    "31.230416",
                    "LIC-001",
                    "CAMP01",
                    "纳税人主体",
                    "审批机关",
                    "登记注册机关",
                    "010-1234",
                    "010-5678",
                    "2024-01-01",
                    "2029-12-31",
                    "ICP-001",
                    "91310000MA1K35Q123",
                    "2024-01-01",
                    "2029-12-31",
                    "09:00-21:00",
                    "浦东新区",
                    "4",
                    group.id().toString())));
    assertThat(saved.code()).isEqualTo("CAMP01");
    assertThat(saved.taxpayerName()).isEqualTo("纳税人主体");
    assertThat(saved.schoolLicenseValidFrom()).isEqualTo("2024-01-01");
    assertThat(saved.businessLicenseValidTo()).isEqualTo("2029-12-31");
    assertThat(saved.district()).isEqualTo("浦东新区");
    assertThat(saved.contractTemplateType()).isEqualTo("4");
    assertThat(saved.areaGroupId()).isEqualTo(group.id());
    assertThat(saved.version()).isEqualTo(1);

    // 编号本校唯一；换一所学校可以重名。
    var second = asActor(() -> commands.createChild(command()));
    assertThatThrownBy(
            () ->
            asActor(
                () ->
                commands.rename(
                    second.id(), campusCommand(0L, "另一个校区", "CAMP01", null, null, null))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("CAMPUS_CODE_DUPLICATED");
    // 编号只允许数字字母，日期要能解析且顺序合理，合同模板只收内置代码。
    assertThatThrownBy(
            () ->
            asActor(
                () ->
                commands.rename(
                    second.id(), campusCommand(0L, "另一个校区", "校区-1", null, null, null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("编号");
    assertThatThrownBy(
            () ->
            asActor(
                () ->
                commands.rename(
                    second.id(),
                    campusCommand(
                        0L, "另一个校区", "CAMP02", "2029-12-31", "2024-01-01", null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("办学许可证有效期");
    assertThatThrownBy(
            () ->
            asActor(
                () ->
                commands.rename(
                    second.id(),
                    asTemplate(campusCommand(0L, "另一个校区", "CAMP02", null, null, null), "10"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("合同模板类型");

    // 分组停用后不能再挂到校区上，但历史关联与列表仍可读。
    var renamedGroup =
        asActor(
            () ->
            commands.renameAreaGroup(
                group.id(), new AreaGroups.RenameAreaGroup(0L, "东区", false)));
    assertThat(renamedGroup.name()).isEqualTo("东区");
    assertThat(renamedGroup.active()).isFalse();
    assertThat(asActor(() -> queries.areaGroups(SCHOOL, true)))
        .filteredOn(item -> item.id().equals(group.id()))
        .singleElement()
        .satisfies(item -> assertThat(item.active()).isFalse());
    assertThat(asActor(() -> queries.areaGroups(SCHOOL, false)))
        .noneMatch(item -> item.id().equals(group.id()));
    assertThatThrownBy(
            () ->
            asActor(
                () ->
                commands.rename(
                    second.id(),
                    asGroup(
                        campusCommand(0L, "另一个校区", "CAMP02", null, null, null),
                        group.id()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("已停用");
    // 其他学校的分组不能借用；直接落库，避免受本用例的维护权限范围影响。
    var foreignGroupId = UUID.randomUUID();
    update(
        "insert into organization.area_group(id,tenant_id,school_id,name) values (?,?,?,?)",
        foreignGroupId,
        TENANT,
        OTHER,
        "西大区");
    assertThatThrownBy(
            () ->
            asActor(
                () ->
                commands.rename(
                    second.id(),
                    asGroup(
                        campusCommand(0L, "另一个校区", "CAMP02", null, null, null),
                        foreignGroupId))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("不属于该学校");
  }

  @Test
  void denyOverridesAllowAndScopeIsActionSpecific() throws Exception {
    assertThat(asActor(() -> queries.schoolOptions("维护测试")))
        .extracting(OrganizationUnit::id)
        .containsExactly(SCHOOL);
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.createChild(
                            new CreateOrganizationUnit(
                                UUID.randomUUID(), OTHER, "DEPARTMENT", "部门"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'ORGANIZATION_MAINTAIN','DENY')",
        TENANT,
        USER,
        SCHOOL);
    try {
      assertThat(asActor(() -> queries.schoolOptions(""))).isEmpty();
      assertThatThrownBy(() -> asActor(() -> commands.createChild(command())))
          .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    } finally {
      update(
          "delete from identity.account_permission where action='ORGANIZATION_MAINTAIN' and account_id=? and effect='DENY'",
          USER);
    }
  }

  @Test
  void validationAndSchoolRenamingAreRejected() {
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.createChild(
                            new CreateOrganizationUnit(UUID.randomUUID(), SCHOOL, "SCHOOL", "学校"))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        commands.createChild(
                            new CreateOrganizationUnit(
                                UUID.randomUUID(), SCHOOL, "CAMPUS", " \n "))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> asActor(() -> commands.rename(SCHOOL, new RenameOrganizationUnit(0L, "学校改名"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("UNIT_KIND_NOT_EDITABLE");
  }

  @Test
  void crossTenantInsertAndAuditTamperingRejected() {
    assertThatThrownBy(
            () ->
                tx.execute(
                    UUID.randomUUID(),
                    () ->
                        sql.execute(
                            "insert into organization.unit(tenant_id,school_id,kind,name) values (?,?,'CAMPUS','越租户写入')",
                            TENANT,
                            SCHOOL)))
        .satisfies(this::assertPermissionDenied);
    assertThatThrownBy(
            () ->
                tx.execute(
                    TENANT,
                    () ->
                        sql.execute(
                            "update audit.business_event set new_name='篡改' where tenant_id=?",
                            TENANT)))
        .satisfies(this::assertPermissionDenied);
  }

  private void assertPermissionDenied(Throwable error) {
    while (error.getCause() != null) error = error.getCause();
    assertThat(error).isInstanceOf(java.sql.SQLException.class);
    assertThat(((java.sql.SQLException) error).getSQLState()).isEqualTo("42501");
  }

  @Test
  void rollbackIncludesBusinessRequestAndAudit() throws Exception {
    var input = command();
    var id = new java.util.concurrent.atomic.AtomicReference<UUID>();
    assertThatThrownBy(
            () ->
                asActor(
                    () ->
                        tx.execute(
                            TENANT,
                            () -> {
                              id.set(commands.createChild(input).id());
                              throw new IllegalStateException("强制提交前失败");
                            })))
        .isInstanceOf(IllegalStateException.class);
    assertThat(count("organization.unit", id.get())).isZero();
    assertThat(count("audit.business_event", id.get())).isZero();
    assertThat(asActor(() -> commands.createChild(input)).id()).isNotEqualTo(id.get());
  }

  @Test
  void concurrentCreateOnlyCreatesOneFact() throws Exception {
    var input = command();
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<OrganizationUnit> job =
          () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return asActor(() -> commands.createChild(input));
          };
      var a = pool.submit(job);
      var b = pool.submit(job);
      var result = a.get(20, TimeUnit.SECONDS);
      assertThat(b.get(20, TimeUnit.SECONDS)).isEqualTo(result);
      assertThat(count("audit.business_event", result.id())).isEqualTo(1);
    }
  }

  @Test
  void concurrentRenameHasOneWinner() throws Exception {
    var unit = asActor(() -> commands.createChild(command()));
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<String> job =
          () -> {
            barrier.await(10, TimeUnit.SECONDS);
            try {
              asActor(() -> commands.rename(unit.id(), new RenameOrganizationUnit(0L, "并发名称")));
              return "OK";
            } catch (OrganizationConflict e) {
              return e.code();
            }
          };
      var a = pool.submit(job);
      var b = pool.submit(job);
      assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder("OK", "VERSION_CONFLICT");
      assertThat(count("audit.business_event", unit.id())).isEqualTo(2);
    }
  }

  HttpResponse<String> get(HttpClient c, String path) throws Exception {
    return c.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> post(HttpClient c, String path, String body, String token) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header(
                "Content-Type",
                path.endsWith("login") ? "application/x-www-form-urlencoded" : "application/json");
    if (token != null) builder.header("X-CSRF-TOKEN", token);
    return c.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void actualHttpRequiresCsrfAndMatchesServiceRules() throws Exception {
    var c =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    var json = JsonMapper.builder().build();
    String token = json.readTree(get(c, "/api/session/csrf").body()).get("token").asText();
    assertThat(
            post(c, "/api/session/login", "username=maintainer-fixture&password=" + PASSWORD, token)
                .statusCode())
        .isEqualTo(204);
    var openApi = get(c, "/v3/api-docs");
    assertThat(openApi.statusCode()).isEqualTo(200);
    Files.writeString(Path.of("target/openapi.json"), openApi.body());
    var schema = json.readTree(openApi.body()).path("components").path("schemas");
    for (var field :
        List.of(
            "shortName",
            "address",
            "postalCode",
            "busRoutes",
            "managerName",
            "longitude",
            "latitude",
            "schoolLicenseNumber")) {
      assertThat(schema.path("OrganizationUnit").path("properties").has(field)).isTrue();
      assertThat(schema.path("RenameOrganizationUnit").path("properties").has(field)).isTrue();
    }
    assertThat(schema.path("CreateClass").path("properties").has("capacity")).isTrue();
    assertThat(schema.path("ClassView").path("properties").has("capacity")).isTrue();
    assertThat(
            json.readTree(openApi.body())
                .path("paths")
                .has("/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items"))
        .isTrue();
    token = json.readTree(get(c, "/api/session/csrf").body()).get("token").asText();
    assertThat(
            get(c, "/api/organization/schools/not-a-uuid/dictionaries/CUSTOMER_STATUS/items")
                .statusCode())
        .isEqualTo(400);
    assertThat(
            tx.execute(
                TENANT,
                () ->
                    sql.fetchOne(
                            "select count(*) from audit.operation_failure where action='ORGANIZATION_DICTIONARY_READ' and tenant_id=? and code='INVALID_INPUT'",
                            TENANT)
                        .get(0, Long.class)))
        .isEqualTo(1);
    var body = json.writeValueAsString(command());
    assertThat(post(c, "/api/organization/units", body, null).statusCode()).isEqualTo(403);
    var response = post(c, "/api/organization/units", body, token);
    assertThat(response.statusCode()).isEqualTo(201);
    String id = json.readTree(response.body()).get("id").asText();
    assertThat(
            post(c, "/api/organization/units/" + id + "/rename", "{\"name\":\"漏版本\"}", token)
                .statusCode())
        .isEqualTo(400);
    assertThat(
            post(
                    c,
                    "/api/organization/units/" + id + "/rename",
                    "{\"expectedVersion\":0,\"name\":123}",
                    token)
                .statusCode())
        .isEqualTo(400);
    assertThat(
            post(
                    c,
                    "/api/organization/units/" + id + "/rename",
                    "{\"expectedVersion\":0,\"name\":\"改名\"}",
                    token)
                .statusCode())
        .isEqualTo(200);
    assertThat(
            post(
                    c,
                    "/api/organization/units/" + id + "/rename",
                    "{\"expectedVersion\":0,\"name\":\"旧版本\"}",
                    token)
                .statusCode())
        .isEqualTo(409);
    assertThat(
            post(
                    c,
                    "/api/organization/units",
                    body.substring(0, body.length() - 1) + ",\"tenantId\":\"" + TENANT + "\"}",
                    token)
                .statusCode())
        .isEqualTo(400);
  }
}
