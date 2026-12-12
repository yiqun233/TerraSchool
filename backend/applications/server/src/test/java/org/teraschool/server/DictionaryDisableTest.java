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
import org.teraschool.organization.api.DataDictionaries;

/**
 * 第六批流 4（A20-01）：字典项停用留痕。
 *
 * <p>停用只改 active，并补写停用时间与停用账号；历史引用继续显示原 label，不做物理删除。 学校字典项与租户默认项共用同一段启停逻辑。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DictionaryDisableTest {
  static final String DICTIONARY = "CUSTOMER_TYPE";

  @Autowired DataDictionaries dictionaries;

  UUID tenant;
  UUID school;
  UUID user;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    user = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?,'字典测试机构')", tenant);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','字典学校')",
        school,
        tenant,
        school);
    update(
        "insert into identity.account(id,tenant_id,login,password_hash,tenant_admin) values (?,?,?,'unused',true)",
        user,
        tenant,
        "dictionary-" + user);
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(user), null, List.of()));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void disablingSchoolItemStampsMetadataAndHidesItFromActiveList() throws Exception {
    var item =
        dictionaries.create(
            school,
            DICTIONARY,
            new DataDictionaries.CreateItem(UUID.randomUUID(), code("SCH_"), "学校自定义类型", 3));
    var disabled =
        dictionaries.update(
            item.id(), new DataDictionaries.UpdateItem(item.version(), "学校自定义类型", 3, false));
    assertThat(disabled.active()).isFalse();
    assertThat(
            count(
                "select count(*) from organization.dictionary_item where id=? and disabled_at is not null and disabled_by=?",
                item.id(),
                user))
        .isEqualTo(1);
    assertThat(
            dictionaries.list(school, DICTIONARY, false).stream()
                .map(DataDictionaries.Item::id)
                .toList())
        .doesNotContain(item.id());
    var history = dictionaries.list(school, DICTIONARY, true);
    assertThat(history)
        .filteredOn(row -> row.id().equals(item.id()))
        .singleElement()
        .satisfies(row -> assertThat(row.label()).isEqualTo("学校自定义类型"));
    assertThat(
            count(
                "select count(*) from audit.business_event where tenant_id=? and action='ORGANIZATION_DICTIONARY_ITEM_UPDATED' and (detail_after::jsonb)->>'disabled'='true'",
                tenant))
        .isEqualTo(1);
  }

  @Test
  void reenablingClearsDisabledMetadata() throws Exception {
    var item =
        dictionaries.create(
            school,
            DICTIONARY,
            new DataDictionaries.CreateItem(UUID.randomUUID(), code("RE_"), "可复用类型", 1));
    var disabled =
        dictionaries.update(
            item.id(), new DataDictionaries.UpdateItem(item.version(), "可复用类型", 1, false));
    var restored =
        dictionaries.update(
            item.id(), new DataDictionaries.UpdateItem(disabled.version(), "可复用类型", 2, true));
    assertThat(restored.active()).isTrue();
    assertThat(restored.sortOrder()).isEqualTo(2);
    assertThat(
            count(
                "select count(*) from organization.dictionary_item where id=? and disabled_at is null and disabled_by is null",
                item.id()))
        .isEqualTo(1);
    assertThat(
            dictionaries.list(school, DICTIONARY, false).stream()
                .map(DataDictionaries.Item::id)
                .toList())
        .contains(item.id());
  }

  @Test
  void disablingTenantDefaultItemStampsTenantScope() throws Exception {
    var item =
        dictionaries.createTenant(
            DICTIONARY,
            new DataDictionaries.CreateItem(UUID.randomUUID(), code("TEN_"), "租户默认类型", 0));
    assertThat(item.tenantDefault()).isTrue();
    var disabled =
        dictionaries.update(
            item.id(), new DataDictionaries.UpdateItem(item.version(), "租户默认类型", 0, false));
    assertThat(disabled.active()).isFalse();
    assertThat(
            count(
                "select count(*) from organization.dictionary_item where id=? and scope_kind='TENANT' and disabled_at is not null and disabled_by=?",
                item.id(),
                user))
        .isEqualTo(1);
    assertThat(
            dictionaries.tenantItems(DICTIONARY, false).stream()
                .map(DataDictionaries.Item::id)
                .toList())
        .doesNotContain(item.id());
    assertThat(
            dictionaries.tenantItems(DICTIONARY, true).stream()
                .map(DataDictionaries.Item::id)
                .toList())
        .contains(item.id());
  }

  /** 字典项代码只能是大写字母开头的 ASCII 稳定代码，后缀用去横线的随机大写段。 */
  static String code(String prefix) {
    return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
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
