package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.Geography;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.SchoolManagement;

/**
 * 第六批流 4（A03-02）：学校档案编辑页字段合同。
 *
 * <p>V124/V73 已提供编码、简称、全称、城市与城市编码、校长、K12、旧编码；大区由城市字典派生。 本类固定住编辑页一次提交后这些字段的读回形状、简称上限和清空语义，防止后续迁移回退。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SchoolProfileTest {
  @Autowired SchoolManagement schools;
  @Autowired Geography geography;

  UUID tenant;
  UUID school;
  UUID otherSchool;
  UUID user;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    otherSchool = UUID.randomUUID();
    user = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'档案测试机构')", tenant);
    for (var id : List.of(school, otherSchool))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','档案学校')",
          id,
          tenant,
          id);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,'unused',true)",
        user,
        tenant,
        "profile-" + user);
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(user), null, List.of()));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  /**
   * D04：档案保存后能读到最近修改的账号与本地时间；换另一名管理员修改后随之更新。
   *
   * <p>时间按学校所在时区（Asia/Shanghai）格式化为分钟精度，账号取登录名；账号被删除后只保留主键，登录名为空。
   */
  @Test
  void profileRemembersLastModifierAndLocalTime() throws Exception {
    var first =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                0L, "档案学校", true, "PROF-4", null, null, null, null, null, null, null));
    assertThat(first.updatedBy()).isEqualTo("profile-" + user);
    assertThat(first.updatedAt()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}");

    var second = UUID.randomUUID();
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,'unused',true)",
        second,
        tenant,
        "profile2-" + second);
    var changed =
        asActor(
            second,
            () ->
                schools.updateSchool(
                    school,
                    new SchoolManagement.UpdateSchool(
                        first.version(),
                        "档案学校（换人改）",
                        true,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null)));
    assertThat(changed.updatedBy()).isEqualTo("profile2-" + second);
    assertThat(schools.getSchool(school).updatedBy()).isEqualTo("profile2-" + second);
    // 没有档案保存的学校仍显示未记录，不伪造修改人。
    assertThat(schools.getSchool(otherSchool).updatedBy()).isNull();
    assertThat(schools.getSchool(otherSchool).updatedAt()).isNull();
  }

  /** D03：开通学校时可以同时填写编码，编码在租户内唯一，重放请求必须与第一次完全一致。 */
  @Test
  void createSchoolAcceptsCodeAndKeepsTenantWideUniqueness() {
    var request = new SchoolManagement.CreateSchool(UUID.randomUUID(), "建码学校", "ACC-B");
    var created = schools.createSchool(request);
    assertThat(schools.getSchool(created.id()).code()).isEqualTo("ACC-B");
    // 同一 requestId 原样重放返回同一所学校，不重复建校。
    assertThat(schools.createSchool(request)).isEqualTo(created);
    assertThatThrownBy(
            () ->
                schools.createSchool(
                    new SchoolManagement.CreateSchool(request.requestId(), "建码学校", "ACC-C")))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");
    assertThatThrownBy(
            () ->
                schools.createSchool(
                    new SchoolManagement.CreateSchool(UUID.randomUUID(), "另一所学校", "ACC-B")))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SCHOOL_CODE_EXISTS");
    // 留空编码等同于未维护，不占用租户内唯一编码。
    var blank =
        schools.createSchool(new SchoolManagement.CreateSchool(UUID.randomUUID(), "无码学校", "  "));
    assertThat(schools.getSchool(blank.id()).code()).isNull();
  }

  /** 在指定账号身份下执行；档案保存按当前登录账号记录修改人。 */
  <T> T asActor(UUID account, java.util.function.Supplier<T> work) {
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

  @Test
  void updatePersistsEveryEditPageFieldAndDerivesLargeZone() throws Exception {
    city("310000", "上海", "华东", true);
    var saved =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                0L, "档案学校", true, "PROF-1", "档案简", "档案学校全称", "上海", "310000", "王校长", "TRUE",
                "OLD-P1"));
    assertThat(saved.code()).isEqualTo("PROF-1");
    assertThat(saved.shortName()).isEqualTo("档案简");
    assertThat(saved.fullName()).isEqualTo("档案学校全称");
    assertThat(saved.city()).isEqualTo("上海");
    assertThat(saved.cityCode()).isEqualTo("310000");
    assertThat(saved.cityMaintained()).isTrue();
    assertThat(saved.cityName()).isEqualTo("上海");
    // 测试城市只给了大区名称：大区码保持未维护，不伪造取值。
    assertThat(saved.largeZoneCode()).isNull();
    assertThat(saved.largeZoneName()).isEqualTo("华东");
    assertThat(saved.cityActive()).isTrue();
    assertThat(saved.schoolmaster()).isEqualTo("王校长");
    assertThat(saved.k12()).isTrue();
    assertThat(saved.legacyCodeB()).isEqualTo("OLD-P1");
    assertThat(schools.getSchool(school)).isEqualTo(saved);
    assertThat(
            count(
                "select count(*) from audit.resource_event where tenant_id=? and resource_id=? and kind='SCHOOL' and action='UPDATE'",
                tenant,
                school))
        .isEqualTo(1);
  }

  @Test
  void omittedFieldsKeepStoredValuesAndShortNameIsBounded() throws Exception {
    city("310000", "上海", "华东", true);
    var first =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                0L, "档案学校", true, "PROF-2", "档案简", "档案学校全称", "上海", "310000", "王校长", "TRUE",
                "OLD-P2"));
    var renamed =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                first.version(), "档案学校（新）", true, null, null, null, null, null, null, null, null));
    assertThat(renamed.name()).isEqualTo("档案学校（新）");
    assertThat(renamed.code()).isEqualTo("PROF-2");
    assertThat(renamed.shortName()).isEqualTo("档案简");
    assertThat(renamed.cityCode()).isEqualTo("310000");
    assertThat(renamed.schoolmaster()).isEqualTo("王校长");
    assertThat(renamed.k12()).isTrue();
    assertThatThrownBy(
            () ->
                schools.updateSchool(
                    school,
                    new SchoolManagement.UpdateSchool(
                        renamed.version(),
                        "档案学校（新）",
                        true,
                        null,
                        "简".repeat(21),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("学校简称不得超过20字符且不能包含控制字符");
  }

  @Test
  void emptyValuesClearFieldsAndUnknownCityCodeIsRejected() throws Exception {
    city("310000", "上海", "华东", true);
    var first =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                0L, "档案学校", true, "PROF-3", "档案简", "档案学校全称", "上海", "310000", "王校长", "TRUE",
                "OLD-P3"));
    var cleared =
        schools.updateSchool(
            school,
            new SchoolManagement.UpdateSchool(
                first.version(), "档案学校", true, "", "", "", "", "", "", "UNKNOWN", ""));
    assertThat(cleared.code()).isNull();
    assertThat(cleared.shortName()).isNull();
    assertThat(cleared.fullName()).isNull();
    assertThat(cleared.city()).isNull();
    assertThat(cleared.cityCode()).isNull();
    assertThat(cleared.cityMaintained()).isFalse();
    assertThat(cleared.largeZoneName()).isNull();
    assertThat(cleared.schoolmaster()).isNull();
    assertThat(cleared.k12()).isNull();
    assertThat(cleared.legacyCodeB()).isNull();
    assertThatThrownBy(
            () ->
                schools.updateSchool(
                    school,
                    new SchoolManagement.UpdateSchool(
                        cleared.version(),
                        "档案学校",
                        true,
                        null,
                        null,
                        null,
                        null,
                        "999999",
                        null,
                        null,
                        null)))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("SCHOOL_CITY_NOT_MAINTAINED");
  }

  private void city(String code, String name, String zone, boolean active) {
    geography.updateCity(
        new Geography.UpdateCity(null, code, name, null, null, null, zone, active));
  }

  int count(String query, Object... args) throws Exception {
    try (var connection = EngineeringTest.admin();
        var statement = connection.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getInt(1);
      }
    }
  }
}
