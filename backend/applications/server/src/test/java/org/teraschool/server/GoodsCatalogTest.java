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

/** 商品目录（C06-01）：教材/服务类商品可独立维护，编码唯一且可退规则随商品冻结。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GoodsCatalogTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      MAINTAINER = UUID.randomUUID(),
      READER = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired GoodsCommands commands;
  @Autowired GoodsQueries queries;
  @Autowired GoodsAccess access;
  @Autowired org.teraschool.platform.api.TenantTransactions tx;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    EngineeringTest.config(registry);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "商品机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL','商品学校')",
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
          "goods-" + account,
          encoder.encode(PASSWORD));
    for (var action : new String[] {"PRODUCT_READ", "GOODS_MAINTAIN"})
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

  @Test
  void goodsCatalogIsIdempotentAndCodeUnique() {
    var input =
        new CreateGoods(
            UUID.randomUUID(), SCHOOL, "book_a", "英语教材 A", "MATERIAL", "120", true, "未拆封可退", "教材");
    var created = asActor(MAINTAINER, () -> commands.createGoods(input));
    assertThat(created.code()).isEqualTo("BOOK_A");
    assertThat(created.kind()).isEqualTo("MATERIAL");
    assertThat(created.unitPrice()).isEqualTo("120.00");
    assertThat(created.refundable()).isTrue();
    assertThat(asActor(MAINTAINER, () -> commands.createGoods(input)).id()).isEqualTo(created.id());
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.createGoods(
                            new CreateGoods(
                                UUID.randomUUID(),
                                SCHOOL,
                                "BOOK_A",
                                "重复编码教材",
                                "MATERIAL",
                                "100",
                                true,
                                null,
                                null))))
        .isInstanceOf(ProductConflict.class)
        .hasMessage("DUPLICATE_GOODS_CODE");
    var updated =
        asActor(
            MAINTAINER,
            () ->
                commands.updateGoods(
                    created.id(),
                    new UpdateGoods(
                        created.version(), "英语教材 A(改)", "150", false, "售出不退", true, "调价")));
    assertThat(updated.unitPrice()).isEqualTo("150.00");
    assertThat(updated.refundable()).isFalse();
    assertThat(asActor(READER, () -> queries.goods(SCHOOL)))
        .extracting(Goods::code)
        .contains("BOOK_A");
    // 商品读取走调用方租户事务（RLS 依赖 app.tenant_id）
    var ref = tx.execute(TENANT, () -> access.require(created.id()));
    assertThat(ref.unitPrice()).isEqualTo("150.00");
    assertThat(ref.refundNote()).isEqualTo("售出不退");
  }

  @Test
  void goodsKindAndPriceAreValidated() {
    assertThatThrownBy(
            () ->
                asActor(
                    MAINTAINER,
                    () ->
                        commands.createGoods(
                            new CreateGoods(
                                UUID.randomUUID(),
                                SCHOOL,
                                "BAD_KIND",
                                "错误类型",
                                "COURSE",
                                "10",
                                true,
                                null,
                                null))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("商品类型须为 MATERIAL 或 SERVICE");
    var service =
        asActor(
            MAINTAINER,
            () ->
                commands.createGoods(
                    new CreateGoods(
                        UUID.randomUUID(),
                        SCHOOL,
                        "SVC_1",
                        "讲义打印服务",
                        "SERVICE",
                        "0",
                        true,
                        null,
                        null)));
    assertThat(service.unitPrice()).isEqualTo("0.00");
  }
}
