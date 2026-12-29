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

/** 价格版本校区差异价（C03-01）：草稿可维护、发布即冻结、报名取本校快照。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CampusPriceTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      CAMPUS = UUID.randomUUID(),
      OTHER_CAMPUS = UUID.randomUUID(),
      MAINTAINER = UUID.randomUUID(),
      PUBLISHER = UUID.randomUUID(),
      SCOPED = UUID.randomUUID(),
      READER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired ProductCommands products;
  @Autowired ProductQueries productQueries;
  @Autowired CampusPriceCommands campusPrices;
  @Autowired CampusPriceQueries campusQueries;
  @Autowired PriceAccess prices;
  @Autowired org.jooq.DSLContext sql;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "校区价机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','校区价学校')",
        SCHOOL,
        TENANT,
        SCHOOL);
    for (var campus : List.of(CAMPUS, OTHER_CAMPUS))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'CAMPUS',?)",
          campus,
          TENANT,
          SCHOOL,
          campus.equals(CAMPUS) ? "城东校区" : "城西校区");
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var account : List.of(MAINTAINER, PUBLISHER, READER, SCOPED))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          account,
          TENANT,
          "campus-price-" + account,
          encoder.encode(PASSWORD));
    for (var action : new String[] {"PRODUCT_READ", "PRODUCT_MAINTAIN"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          MAINTAINER,
          SCHOOL,
          action);
    for (var action : new String[] {"PRODUCT_READ", "PRICE_PUBLISH"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
          TENANT,
          PUBLISHER,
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

  UUID curriculum(String name) {
    return asActor(
            MAINTAINER,
            () ->
                products.createCurriculum(
                    new CreateCurriculum(UUID.randomUUID(), SCHOOL, name, "常规", "英语")))
        .id();
  }

  @Test
  void campusOverrideIsDraftOnlyFreezesOnPublishAndDrivesEnrollmentSnapshot() throws Exception {
    var main = curriculum("校区价主课程");
    var second = curriculum("校区价加课");
    var product =
        asActor(
            MAINTAINER,
            () ->
                products.createProduct(
                    new CreateProduct(UUID.randomUUID(), SCHOOL, main, "校区价产品", 1)));
    asActor(
        MAINTAINER,
        () ->
            products.setProductCurricula(
                product.id(),
                new SetProductCurricula(
                    UUID.randomUUID(),
                    product.version(),
                    List.of(
                        new SetProductCurricula.CurriculumLine(main, "2", "1000"),
                        new SetProductCurricula.CurriculumLine(second, "2", "1000")))));
    var draft =
        asActor(
            MAINTAINER,
            () ->
                products.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        product.id(),
                        "2000",
                        "4",
                        "0",
                        1,
                        null,
                        "2026-01-01",
                        null)));
    var saved =
        asActor(
            MAINTAINER,
            () ->
                campusPrices.saveCampusPrices(
                    draft.id(),
                    new SaveCampusPrices(
                        UUID.randomUUID(),
                        draft.version(),
                        List.of(
                            new SaveCampusPrices.CampusPriceInput(
                                CAMPUS,
                                "1600",
                                "4",
                                "0",
                                List.of(
                                    new SaveCampusPrices.CampusCourseInput(main, "1", "400"),
                                    new SaveCampusPrices.CampusCourseInput(
                                        second, "3", "1200")))))));
    assertThat(saved).hasSize(1);
    assertThat(saved.get(0).price()).isEqualTo("1600.00");
    assertThat(saved.get(0).campusName()).isEqualTo("城东校区");
    assertThat(saved.get(0).courses())
        .extracting(PriceCourse::amount)
        .containsExactly("400.00", "1200.00");
    // 未发布时校区价只是草稿数据，价格读取仍取基准价。
    // 价格读取依赖调用方租户事务（RLS 需要 app.tenant_id）
    assertThat(
            asActor(READER, () -> tx.execute(TENANT, () -> prices.require(draft.id(), CAMPUS)))
                .campusPriceApplied())
        .isFalse();
    var published =
        asActor(
            PUBLISHER,
            () ->
                products.publishPriceVersion(
                    draft.id(), new ExpectedVersion(savedVersion(draft.id()))));
    assertThat(published.status()).isEqualTo("PUBLISHED");
    assertThat(snapshotCount(draft.id())).isEqualTo(1);
    var snapshot =
        asActor(READER, () -> tx.execute(TENANT, () -> prices.require(draft.id(), CAMPUS)));
    assertThat(snapshot.campusPriceApplied()).isTrue();
    assertThat(snapshot.campusName()).isEqualTo("城东校区");
    assertThat(snapshot.price()).isEqualTo("1600.00");
    var offered =
        asActor(READER, () -> productQueries.sellable(SCHOOL, "2026-02-01", CAMPUS)).stream()
            .filter(item -> item.priceVersionId().equals(draft.id()))
            .findFirst()
            .orElseThrow();
    assertThat(offered.price()).isEqualTo(snapshot.price());
    assertThat(offered.hours()).isEqualTo(snapshot.hours());
    assertThat(offered.serviceFee()).isEqualTo(snapshot.serviceFee());
    assertThat(offered.courses()).isEqualTo(snapshot.courses());
    assertThat(snapshot.courses())
        .extracting(PriceCourse::amount)
        .containsExactly("400.00", "1200.00");
    var base =
        asActor(READER, () -> tx.execute(TENANT, () -> prices.require(draft.id(), OTHER_CAMPUS)));
    assertThat(base.campusPriceApplied()).isFalse();
    assertThat(base.price()).isEqualTo("2000.00");

    var role = UUID.randomUUID();
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,'CAMPUS_READ','校区价只读')",
        role,
        TENANT);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        SCOPED,
        role,
        SCHOOL);
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,'PRODUCT_READ','ALLOW')",
        TENANT,
        role);
    update(
        "insert into identity.role_curriculum_scope(tenant_id,role_id,school_id,access_level,scope_mode) values (?,?,?,'READ','SELECTED')",
        TENANT,
        role,
        SCHOOL);
    for (var course : List.of(main, second))
      update(
          "insert into identity.role_curriculum_member(tenant_id,role_id,school_id,access_level,curriculum_id) values (?,?,?,'READ',?)",
          TENANT,
          role,
          SCHOOL,
          course);
    assertThat(asActor(SCOPED, () -> productQueries.priceVersions(product.id()))).hasSize(1);
    assertThat(asActor(SCOPED, () -> productQueries.sellable(SCHOOL, "2026-02-01", CAMPUS)))
        .contains(offered);
  }

  @Test
  void campusPriceMustBeDraftAndCoverTheWholeAmount() {
    var main = curriculum("校区价校验课程");
    var product =
        asActor(
            MAINTAINER,
            () ->
                products.createProduct(
                    new CreateProduct(UUID.randomUUID(), SCHOOL, main, "校区价校验产品", 1)));
    var draft =
        asActor(
            MAINTAINER,
            () ->
                products.draftPriceVersion(
                    new DraftPriceVersion(
                        UUID.randomUUID(),
                        product.id(),
                        "1000",
                        "10",
                        "0",
                        1,
                        null,
                        "2026-01-01",
                        null)));
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        campusPrices.saveCampusPrices(
                            draft.id(),
                            new SaveCampusPrices(
                                UUID.randomUUID(),
                                draft.version(),
                                List.of(
                                    new SaveCampusPrices.CampusPriceInput(
                                        CAMPUS,
                                        "1000",
                                        "10",
                                        "0",
                                        List.of(
                                            new SaveCampusPrices.CampusCourseInput(
                                                main, "10", "900"))))))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("差异价课程金额合计必须等于校区价");
    var read = asActor(READER, () -> campusQueries.campuses(SCHOOL));
    assertThat(read)
        .extracting(CampusPriceQueries.CampusOption::name)
        .containsExactlyInAnyOrder("城东校区", "城西校区");
  }

  /** 维护校区差异价会把价格版本版本号加一，发布时按数据库现值提交。 */
  long savedVersion(UUID version) {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select version from product.price_version where id=?")) {
      s.setObject(1, version);
      var rows = s.executeQuery();
      rows.next();
      return rows.getLong(1);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  long snapshotCount(UUID version) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from product.price_campus_snapshot where price_version_id=?")) {
      s.setObject(1, version);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }
}
