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
import org.teraschool.platform.api.BusinessNotice;
import org.teraschool.platform.api.BusinessNotificationPublisher;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.NotificationSettings;
import org.teraschool.teaching.api.TeachingConflict;

/** 消息类型目录、模板变量、接收人解析与启停配置。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NotificationTemplateSettingsTest {
  static final UUID TENANT = UUID.randomUUID(),
      SCHOOL = UUID.randomUUID(),
      MANAGER = UUID.randomUUID(),
      READER = UUID.randomUUID(),
      ACTOR = UUID.randomUUID(),
      ROLE_MEMBER = UUID.randomUUID(),
      ACCOUNT_TARGET = UUID.randomUUID(),
      OUTSIDER = UUID.randomUUID(),
      ROLE = UUID.randomUUID();
  static final String PASSWORD = UUID.randomUUID().toString();

  @Autowired NotificationSettings settings;
  @Autowired BusinessNotificationPublisher publisher;
  @Autowired TenantTransactions tx;
  @Autowired org.jooq.DSLContext sql;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeAll
  static void seed() throws Exception {
    update("insert into identity.tenant(id,name) values (?,?)", TENANT, "消息模板机构");
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name)"
            + " values (?,?,?,'SCHOOL',?)",
        SCHOOL,
        TENANT,
        SCHOOL,
        "消息模板学校");
    var encoder =
        org.springframework.security.crypto.factory.PasswordEncoderFactories
            .createDelegatingPasswordEncoder();
    for (var entry :
        Map.of(
                MANAGER,
                "notification-template-manager",
                READER,
                "notification-template-reader",
                ACTOR,
                "notification-template-actor",
                ROLE_MEMBER,
                "notification-template-role-member",
                ACCOUNT_TARGET,
                "notification-template-account-target",
                OUTSIDER,
                "notification-template-outsider")
            .entrySet())
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          entry.getKey(),
          TENANT,
          entry.getValue(),
          encoder.encode(PASSWORD));
    for (var action : new String[] {"NOTIFICATION_TEMPLATE_READ", "NOTIFICATION_TEMPLATE_MANAGE"})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,?,'ALLOW')",
          TENANT,
          MANAGER,
          SCHOOL,
          action);
    update(
        "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
            + " values (?,?,?,'NOTIFICATION_TEMPLATE_READ','ALLOW')",
        TENANT,
        READER,
        SCHOOL);
    for (var account : new UUID[] {ROLE_MEMBER, ACCOUNT_TARGET})
      update(
          "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect)"
              + " values (?,?,?,'TEACHING_READ','ALLOW')",
          TENANT,
          account,
          SCHOOL);
    update(
        "insert into identity.permission_role(id,tenant_id,code,name) values (?,?,'TEMPLATE_ROLE','模板角色')",
        ROLE,
        TENANT);
    update(
        "insert into identity.role_action(tenant_id,role_id,action,effect) values (?,?,'TEACHING_READ','ALLOW')",
        TENANT,
        ROLE);
    update(
        "insert into identity.account_role(tenant_id,account_id,role_id,school_id) values (?,?,?,?)",
        TENANT,
        ROLE_MEMBER,
        ROLE,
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
      try (var trace =
          org.teraschool.platform.api.RequestTrace.open(
              org.teraschool.platform.api.RequestTrace.Source.APPLICATION)) {
        return work.get();
      }
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  void publish(String kind, String eventKey, Map<String, String> variables, UUID... accounts) {
    tx.execute(
        TENANT,
        () -> {
          publisher.publish(
              new BusinessNotice(
                  TENANT,
                  SCHOOL,
                  ACTOR,
                  kind,
                  "TEACHING_READ",
                  eventKey,
                  "默认标题",
                  "默认正文",
                  "TEST",
                  UUID.randomUUID(),
                  null,
                  null,
                  null,
                  null,
                  null,
                  List.of(accounts),
                  null,
                  variables));
          return Boolean.TRUE;
        });
  }

  Set<UUID> recipients(String kind, String eventKey) {
    return tx.execute(
        TENANT,
        () ->
            new HashSet<>(
                sql.fetch(
                        "select recipient_account_id from teaching.notification"
                            + " where tenant_id=? and school_id=? and kind=? and event_key=?",
                        TENANT,
                        SCHOOL,
                        kind,
                        eventKey)
                    .map(row -> row.get("recipient_account_id", UUID.class))));
  }

  @Test
  @Order(1)
  void catalogListsBuiltInTypesWithVariablesAndCapabilities() {
    var capabilities = asActor(MANAGER, settings::capabilities);
    assertThat(capabilities.canRead()).isTrue();
    assertThat(capabilities.canManage()).isTrue();
    assertThat(capabilities.schools())
        .extracting(NotificationSettings.SchoolOption::name)
        .contains("消息模板学校");

    var reader = asActor(READER, settings::capabilities);
    assertThat(reader.canRead()).isTrue();
    assertThat(reader.canManage()).isFalse();

    var types = asActor(MANAGER, () -> settings.types(SCHOOL));
    assertThat(types)
        .extracting(NotificationSettings.TypeView::label)
        .contains("调课通知", "改派通知", "课次取消", "补课通知", "借班通知", "上课提醒", "回访提醒", "续费提醒", "审批结果", "停课通知");
    var reminder =
        types.stream()
            .filter(type -> type.kind().equals("CLASS_REMINDER"))
            .findFirst()
            .orElseThrow();
    assertThat(reminder.variables()).containsExactly("studentName", "className", "time");
    assertThat(reminder.active()).isTrue();
    assertThat(reminder.version()).isZero();
    assertThat(reminder.templateVersion()).isZero();
  }

  @Test
  @Order(2)
  void templateRendersVariablesAndRejectsUnknownOnes() {
    assertThat(asActor(READER, () -> settings.get(SCHOOL, "CLASS_REMINDER")).kind())
        .isEqualTo("CLASS_REMINDER");
    assertThatThrownBy(
            () ->
                asActor(
                    READER,
                    () ->
                        settings.saveTemplate(
                            new NotificationSettings.TemplateCommand(
                                UUID.randomUUID(), SCHOOL, "CLASS_REMINDER", "提醒", "正文", 0))))
        .isInstanceOf(AccessDeniedException.class);

    var requestId = UUID.randomUUID();
    var command =
        new NotificationSettings.TemplateCommand(
            requestId,
            SCHOOL,
            "CLASS_REMINDER",
            "提醒：${studentName}",
            "${className} 于 ${time} 上课",
            0);
    var saved = asActor(MANAGER, () -> settings.saveTemplate(command));
    assertThat(saved.version()).isEqualTo(1);
    assertThat(saved.titleTemplate()).isEqualTo("提醒：${studentName}");
    assertThat(asActor(MANAGER, () -> settings.saveTemplate(command)).version()).isEqualTo(1);

    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        settings.saveTemplate(
                            new NotificationSettings.TemplateCommand(
                                UUID.randomUUID(),
                                SCHOOL,
                                "CLASS_REMINDER",
                                "提醒：${customer}",
                                "正文",
                                1))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("该消息类型不支持此模板变量：customer");

    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        settings.saveTemplate(
                            new NotificationSettings.TemplateCommand(
                                UUID.randomUUID(),
                                SCHOOL,
                                "CLASS_REMINDER",
                                "提醒：${title",
                                "正文",
                                1))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("模板变量格式无效");

    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        settings.saveTemplate(
                            new NotificationSettings.TemplateCommand(
                                UUID.randomUUID(),
                                SCHOOL,
                                "CLASS_REMINDER",
                                "提醒：${studentName}",
                                "${className} 于 ${time} 上课",
                                0))))
        .isInstanceOf(TeachingConflict.class)
        .satisfies(
            error -> assertThat(((TeachingConflict) error).code()).isEqualTo("VERSION_CONFLICT"));

    var eventKey = "notification-template:" + UUID.randomUUID();
    publish(
        "CLASS_REMINDER",
        eventKey,
        Map.of("studentName", "小明", "className", "数学一班", "time", "2031-07-18 11:00"),
        ACCOUNT_TARGET);
    var notice =
        tx.execute(
            TENANT,
            () ->
                sql.fetchOne(
                    "select title,body from teaching.notification where tenant_id=? and school_id=?"
                        + " and kind='CLASS_REMINDER' and event_key=? and recipient_account_id=?",
                    TENANT,
                    SCHOOL,
                    eventKey,
                    ACCOUNT_TARGET));
    assertThat(notice.get("title", String.class)).isEqualTo("提醒：小明");
    assertThat(notice.get("body", String.class)).isEqualTo("数学一班 于 2031-07-18 11:00 上课");
  }

  @Test
  @Order(3)
  void recipientsResolveByRoleAccountAndRelatedPerson() {
    var view =
        asActor(
            MANAGER,
            () ->
                settings.addRecipient(
                    new NotificationSettings.RecipientCommand(
                        UUID.randomUUID(), SCHOOL, "LESSON_CANCELLED", "RELATED", null)));
    asActor(
        MANAGER,
        () ->
            settings.addRecipient(
                new NotificationSettings.RecipientCommand(
                    UUID.randomUUID(), SCHOOL, "LESSON_CANCELLED", "ROLE", ROLE)));
    asActor(
        MANAGER,
        () ->
            settings.addRecipient(
                new NotificationSettings.RecipientCommand(
                    UUID.randomUUID(), SCHOOL, "LESSON_CANCELLED", "ACCOUNT", ACCOUNT_TARGET)));

    var eventKey = "notification-recipients:" + UUID.randomUUID();
    publish("LESSON_CANCELLED", eventKey, Map.of());
    assertThat(recipients("LESSON_CANCELLED", eventKey))
        .containsExactlyInAnyOrder(ACTOR, ROLE_MEMBER, ACCOUNT_TARGET);
    assertThat(recipients("LESSON_CANCELLED", eventKey)).doesNotContain(OUTSIDER);

    var related =
        view.additionalRecipients().stream()
            .filter(recipient -> recipient.targetType().equals("RELATED"))
            .findFirst()
            .orElseThrow();
    var afterRemove = asActor(MANAGER, () -> settings.removeRecipient(related.id()));
    assertThat(afterRemove.additionalRecipients()).hasSize(2);
    var nextKey = "notification-recipients:" + UUID.randomUUID();
    publish("LESSON_CANCELLED", nextKey, Map.of());
    assertThat(recipients("LESSON_CANCELLED", nextKey))
        .containsExactlyInAnyOrder(ROLE_MEMBER, ACCOUNT_TARGET);
  }

  @Test
  @Order(4)
  void disabledTypeStopsDeliveryAndBumpsVersion() {
    var command =
        new NotificationSettings.TypeCommand(
            UUID.randomUUID(), SCHOOL, "LESSON_MAKEUP_PUBLISHED", false, 0);
    var disabled = asActor(MANAGER, () -> settings.saveType(command));
    assertThat(disabled.active()).isFalse();
    assertThat(disabled.version()).isZero();
    assertThat(asActor(MANAGER, () -> settings.saveType(command)).version()).isZero();

    var eventKey = "notification-disabled:" + UUID.randomUUID();
    publish("LESSON_MAKEUP_PUBLISHED", eventKey, Map.of(), ACCOUNT_TARGET);
    assertThat(recipients("LESSON_MAKEUP_PUBLISHED", eventKey)).isEmpty();

    assertThatThrownBy(
            () ->
                asActor(
                    MANAGER,
                    () ->
                        settings.saveType(
                            new NotificationSettings.TypeCommand(
                                UUID.randomUUID(), SCHOOL, "LESSON_MAKEUP_PUBLISHED", true, 5))))
        .isInstanceOf(TeachingConflict.class)
        .satisfies(
            error -> assertThat(((TeachingConflict) error).code()).isEqualTo("VERSION_CONFLICT"));

    var enabled =
        asActor(
            MANAGER,
            () ->
                settings.saveType(
                    new NotificationSettings.TypeCommand(
                        UUID.randomUUID(), SCHOOL, "LESSON_MAKEUP_PUBLISHED", true, 0)));
    assertThat(enabled.active()).isTrue();
    assertThat(enabled.version()).isEqualTo(1);
  }
}
