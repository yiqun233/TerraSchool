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
import org.teraschool.product.api.*;

/** 班型目录（C02-01）：名称/容量/结算模式可配，旧值导入只补缺失，被班级引用不可删。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClassModelTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      MAINTAINER = UUID.randomUUID(),
      READER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired ClassModelCommands commands;
  @Autowired ClassModelQueries queries;
  @Autowired ClassModelAccess access;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "班型机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','班型学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var account : List.of(MAINTAINER, READER))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "class-model-" + account,
          encoder.encode(PASSWORD));
    for (var action : new String[] {"PRODUCT_READ", "PRODUCT_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          MAINTAINER,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,'PRODUCT_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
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

  ClassModel create(String code, String name, Integer capacity, Integer mode) {
    return asActor(
        MAINTAINER,
        () ->
            commands.createClassModel(
                new CreateClassModel(
                    UUID.randomUUID(), SCHOOL, code, name, capacity, mode, true, "说明")));
  }

  @Test
  void classModelIsConfigurableAndIdempotent() {
    var input = new CreateClassModel(UUID.randomUUID(), SCHOOL, "tiny", "微型班", 6, 2, true, "小班");
    var created = asActor(MAINTAINER, () -> commands.createClassModel(input));
    assertThat(created.code()).isEqualTo("TINY");
    assertThat(created.defaultCapacity()).isEqualTo(6);
    assertThat(created.settlementMode()).isEqualTo(2);
    assertThat(asActor(MAINTAINER, () -> commands.createClassModel(input)).id())
        .isEqualTo(created.id());
    assertThatThrownBy(() -> create("TINY", "重复班型", 1, 1))
        .isInstanceOf(ProductConflict.class)
        .hasMessage("DUPLICATE_CLASS_MODEL_CODE");
    var updated =
        asActor(
            MAINTAINER,
            () ->
                commands.updateClassModel(
                    created.id(),
                    new UpdateClassModel(created.version(), "微型班(改)", 8, 5, true, "改为五模式")));
    assertThat(updated.defaultCapacity()).isEqualTo(8);
    assertThat(updated.settlementMode()).isEqualTo(5);
    assertThat(updated.version()).isGreaterThan(created.version());
    assertThat(asActor(READER, () -> queries.classModels(SCHOOL)))
        .extracting(ClassModel::code)
        .contains("TINY");
    tx.execute(
        TENANT,
        () -> {
          var spec = access.find(SCHOOL, "TINY").orElseThrow();
          assertThat(spec.settlementMode()).isEqualTo(5);
          assertThat(access.listCodes(SCHOOL)).contains("TINY");
          return null;
        });
  }

  @Test
  void importingLegacyClassModelsOnlyFillsMissingCodes() {
    var first =
        asActor(
            MAINTAINER,
            () ->
                commands.importClassModels(
                    new ImportClassModels(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new ImportClassModels.ClassModelRow("VIP", "VIP 班", 0, 1, true, "旧值"),
                            new ImportClassModels.ClassModelRow(
                                "ONE_TO_FOUR", "一对四", 4, 2, true, null)))));
    assertThat(first).extracting(ClassModel::code).contains("VIP", "ONE_TO_FOUR");
    var again =
        asActor(
            MAINTAINER,
            () ->
                commands.importClassModels(
                    new ImportClassModels(
                        UUID.randomUUID(),
                        SCHOOL,
                        List.of(
                            new ImportClassModels.ClassModelRow("VIP", "改名不生效", 1, 1, true, null),
                            new ImportClassModels.ClassModelRow(
                                "ONE_TO_EIGHT", "一对八", 8, 2, true, null)))));
    assertThat(again).extracting(ClassModel::code).contains("VIP", "ONE_TO_FOUR", "ONE_TO_EIGHT");
    assertThat(again)
        .filteredOn(model -> model.code().equals("VIP"))
        .extracting(ClassModel::name)
        .containsExactly("VIP 班");
  }

  @Test
  void classModelReferencedByClassCannotBeDeleted() throws Exception {
    var model = create("TINY_DEL", "待删班型", 0, 2);
    var curriculum = UUID.randomUUID();
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,'删除校验课程')",
        curriculum,
        TENANT,
        SCHOOL);
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name,class_type) values (?,?,?,?,'引用班级',?)",
        UUID.randomUUID(),
        TENANT,
        SCHOOL,
        curriculum,
        "TINY_DEL");
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.deleteClassModel(
                            model.id(), new ExpectedVersion(model.version()))))
        .isInstanceOf(ProductConflict.class)
        .hasMessage("CLASS_MODEL_IN_USE");
  }

  @Test
  void deletingUnusedClassModelRetiresIt() {
    var model = create("TINY_FREE", "可删班型", 0, 2);
    asActor(
        MAINTAINER,
        () -> commands.deleteClassModel(model.id(), new ExpectedVersion(model.version())));
    assertThat(asActor(READER, () -> queries.classModels(SCHOOL)))
        .extracting(ClassModel::code)
        .doesNotContain("TINY_FREE");
  }
}
