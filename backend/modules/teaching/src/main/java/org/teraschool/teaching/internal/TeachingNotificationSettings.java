package org.teraschool.teaching.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuthorizationEligibility;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.NotificationSettings;
import org.teraschool.teaching.api.TeachingConflict;

@Service
class TeachingNotificationSettings implements NotificationSettings {
  private record EventType(
      String manageAction,
      String requiredAction,
      String title,
      String body,
      List<String> variables) {}

  private static final Map<String, EventType> TYPES =
      Map.ofEntries(
          Map.entry("LESSON_RESCHEDULED", teaching("课次调课", "{{summary}}")),
          Map.entry("LESSON_CANCELLED", teaching("课次已取消", "{{summary}}")),
          Map.entry("TEACHER_REASSIGNED", teaching("教师课次改派", "{{summary}}")),
          Map.entry("LESSON_MAKEUP_BOOKED", teaching("借班补课已安排", "{{summary}}")),
          Map.entry("LESSON_MAKEUP_PUBLISHED", teaching("补课已发布", "{{summary}}")),
          Map.entry(
              "APPROVAL_REQUESTED",
              approval("有新的审批待处理", "{{action}} · {{amount}} · 第 {{stage}} 级待处理")),
          Map.entry(
              "APPROVAL_STAGE_REASSIGNED",
              approval("审批节点已转交", "{{action}} · {{amount}} · 第 {{stage}} 级审批人已变更")),
          Map.entry(
              "APPROVAL_UPDATED", approval("审批状态已更新", "{{action}} · {{amount}} · {{status}}")),
          Map.entry(
              "CUSTOMER_FOLLOWUP_DUE",
              new EventType(
                  "ORGANIZATION_MAINTAIN",
                  "CUSTOMER_PHONE_READ",
                  "客户回访提醒",
                  "{{customer}} · 计划回访 {{next_contact_on}}",
                  List.of("customer", "next_contact_on"))),
          Map.entry(
              "CUSTOMER_RECYCLE_REMINDER",
              new EventType(
                  "ORGANIZATION_MAINTAIN",
                  "CUSTOMER_READ",
                  "客户即将回到公海",
                  "{{customer}} · {{reason}} · 预计回收 {{due_on}}",
                  List.of("customer", "reason", "due_on"))));

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final AuthorizationEligibility authorization;

  TeachingNotificationSettings(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      AuthorizationEligibility authorization) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.authorization = authorization;
  }

  @Override
  public View get(UUID schoolId, String kind) {
    var event = event(kind);
    return withManage(schoolId, event, false, actor -> view(schoolId, kind));
  }

  @Override
  public List<SchoolOption> schools(String kind) {
    var event = event(kind);
    var manager = actors.requireAction(event.manageAction());
    return tx.execute(
        manager.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(event.manageAction());
          var names = schools.names(verified.schools());
          return verified.schools().stream()
              .filter(names::containsKey)
              .sorted(
                  java.util.Comparator.comparing((UUID id) -> names.get(id))
                      .thenComparing(UUID::toString))
              .map(id -> new SchoolOption(id, names.get(id)))
              .toList();
        });
  }

  @Override
  public List<Candidate> candidates(UUID schoolId, String kind, String search) {
    var event = event(kind);
    var text = search == null ? "" : search.strip();
    if (text.length() > 100) throw new IllegalArgumentException("检索词过长");
    return withManage(
        schoolId,
        event,
        false,
        actor -> {
          var result = new ArrayList<Candidate>();
          var roles =
              sql.fetch(
                  "select distinct r.id,r.name from identity.permission_role r"
                      + " join identity.role_action g on g.tenant_id=r.tenant_id and g.role_id=r.id"
                      + " where r.tenant_id=? and r.active and g.action=? and g.effect='ALLOW'"
                      + " and (?='' or r.name ilike ? escape '!') order by r.name,r.id limit 100",
                  actor.tenantId(),
                  event.requiredAction(),
                  text,
                  prefix(text));
          for (var row : roles)
            result.add(
                new Candidate("ROLE", row.get("id", UUID.class), row.get("name", String.class)));
          if (text.length() >= 2) {
            var accounts =
                sql.fetch(
                    "select id,login from identity.account where tenant_id=? and active"
                        + " and login ilike ? escape '!' order by login,id limit 100",
                    actor.tenantId(),
                    prefix(text));
            for (var row : accounts) {
              var accountId = row.get("id", UUID.class);
              if (authorization.hasActionAtSchool(accountId, event.requiredAction(), schoolId))
                result.add(new Candidate("ACCOUNT", accountId, row.get("login", String.class)));
            }
          }
          return List.copyOf(result);
        });
  }

  @Override
  public View saveTemplate(TemplateCommand command) {
    if (command == null || command.schoolId() == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要学校、通知类型和版本");
    var type = event(command.kind());
    var title = text(command.titleTemplate(), 120, "标题模板");
    var body = text(command.bodyTemplate(), 500, "正文模板");
    validateVariables(title, body, type.variables());
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("模板版本无效");
    return withManage(
        command.schoolId(),
        type,
        true,
        actor -> {
          var existing =
              sql.fetchOne(
                  "select id,version from teaching.notification_template where school_id=? and kind=? for update",
                  command.schoolId(),
                  command.kind());
          if (existing == null) {
            if (command.expectedVersion() != 0) throw new TeachingConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into teaching.notification_template(tenant_id,school_id,kind,title_template,body_template,updated_by)"
                    + " values (?,?,?,?,?,?)",
                actor.tenantId(),
                command.schoolId(),
                command.kind(),
                title,
                body,
                actor.accountId());
          } else {
            var version = existing.get("version", Integer.class);
            if (command.expectedVersion() != version)
              throw new TeachingConflict("VERSION_CONFLICT");
            var changed =
                sql.execute(
                    "update teaching.notification_template set title_template=?,body_template=?,"
                        + "version=version+1,updated_by=?,updated_at=CURRENT_TIMESTAMP where id=? and version=?",
                    title,
                    body,
                    actor.accountId(),
                    existing.get("id", UUID.class),
                    version);
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
          }
          return view(command.schoolId(), command.kind());
        });
  }

  @Override
  public View addRecipient(RecipientCommand command) {
    if (command == null || command.schoolId() == null || command.targetId() == null)
      throw new IllegalArgumentException("需要学校和接收对象");
    var type = event(command.kind());
    var targetType =
        command.targetType() == null ? "" : command.targetType().strip().toUpperCase(Locale.ROOT);
    if (!"ACCOUNT".equals(targetType) && !"ROLE".equals(targetType))
      throw new IllegalArgumentException("接收对象类型无效");
    return withManage(
        command.schoolId(),
        type,
        true,
        actor -> {
          UUID roleId = null;
          UUID accountId = null;
          if ("ACCOUNT".equals(targetType)) {
            if (!authorization.hasActionAtSchool(
                command.targetId(), type.requiredAction(), command.schoolId()))
              throw new IllegalArgumentException("指定账号当前没有该业务的学校权限");
            accountId = command.targetId();
          } else {
            var role =
                sql.fetchOne(
                    "select r.id from identity.permission_role r"
                        + " join identity.role_action g on g.tenant_id=r.tenant_id and g.role_id=r.id"
                        + " where r.tenant_id=? and r.id=? and r.active and g.action=? and g.effect='ALLOW'",
                    actor.tenantId(),
                    command.targetId(),
                    type.requiredAction());
            if (role == null) throw new IllegalArgumentException("指定岗位没有该业务的查看权限");
            roleId = command.targetId();
          }
          sql.execute(
              "insert into teaching.notification_recipient_rule(tenant_id,school_id,kind,target_role_id,target_account_id,created_by)"
                  + " values (?,?,?,?,?,?) on conflict do nothing",
              actor.tenantId(),
              command.schoolId(),
              command.kind(),
              roleId,
              accountId,
              actor.accountId());
          return view(command.schoolId(), command.kind());
        });
  }

  @Override
  public View removeRecipient(UUID recipientId) {
    if (recipientId == null) throw new IllegalArgumentException("需要接收规则");
    var session = actors.sessionContext();
    return tx.execute(
        session.tenantId(),
        () -> {
          var rule =
              sql.fetchOne(
                  "select school_id,kind from teaching.notification_recipient_rule where id=?",
                  recipientId);
          if (rule == null) throw new TeachingConflict("NOTIFICATION_RECIPIENT_NOT_FOUND");
          var schoolId = rule.get("school_id", UUID.class);
          var kind = rule.get("kind", String.class);
          var type = event(kind);
          var actor = actors.requireActionInTransaction(type.manageAction());
          if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的通知配置权限");
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(type.manageAction());
          if (!verified.schools().contains(schoolId) || !schools.require(schoolId).active())
            throw new AccessDeniedException("无该学校的通知配置权限");
          sql.execute("delete from teaching.notification_recipient_rule where id=?", recipientId);
          return view(schoolId, kind);
        });
  }

  private <T> T withManage(
      UUID schoolId, EventType event, boolean lockTenant, Function<Actor, T> operation) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var manager = actors.requireAction(event.manageAction());
    return tx.execute(
        manager.tenantId(),
        () -> {
          if (lockTenant) schools.lockTenant(manager.tenantId());
          var verified = actors.requireActionInTransaction(event.manageAction());
          if (!verified.schools().contains(schoolId) || !schools.require(schoolId).active())
            throw new AccessDeniedException("无该学校的通知配置权限或学校已停用");
          return operation.apply(verified);
        });
  }

  private View view(UUID schoolId, String kind) {
    var type = event(kind);
    var template =
        sql.fetchOne(
            "select title_template,body_template,version from teaching.notification_template"
                + " where school_id=? and kind=?",
            schoolId,
            kind);
    var rows =
        sql.fetch(
            "select r.id,r.target_role_id,r.target_account_id,coalesce(p.name,a.login) name"
                + " from teaching.notification_recipient_rule r"
                + " left join identity.permission_role p on p.tenant_id=r.tenant_id and p.id=r.target_role_id"
                + " left join identity.account a on a.tenant_id=r.tenant_id and a.id=r.target_account_id"
                + " where r.school_id=? and r.kind=? order by name,r.id",
            schoolId,
            kind);
    var recipients =
        rows.map(
            row ->
                new Recipient(
                    row.get("id", UUID.class),
                    row.get("target_role_id", UUID.class) == null ? "ACCOUNT" : "ROLE",
                    row.get("target_role_id", UUID.class) == null
                        ? row.get("target_account_id", UUID.class)
                        : row.get("target_role_id", UUID.class),
                    row.get("name", String.class)));
    return new View(
        schoolId,
        kind,
        template == null ? type.title() : template.get("title_template", String.class),
        template == null ? type.body() : template.get("body_template", String.class),
        template == null ? 0 : template.get("version", Integer.class),
        type.variables(),
        recipients);
  }

  private static EventType event(String kind) {
    var type = kind == null ? null : TYPES.get(kind.strip().toUpperCase(Locale.ROOT));
    if (type == null) throw new IllegalArgumentException("不支持的站内消息类型");
    return type;
  }

  private static EventType teaching(String title, String body) {
    return new EventType(
        "ORGANIZATION_MAINTAIN", "TEACHING_READ", title, body, List.of("title", "summary"));
  }

  private static EventType approval(String title, String body) {
    var variables =
        body.contains("{{status}}")
            ? List.of("action", "amount", "stage", "status")
            : List.of("action", "amount", "stage");
    return new EventType("ORGANIZATION_MAINTAIN", "APPROVAL_READ", title, body, variables);
  }

  private static String prefix(String input) {
    return input.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  private static String text(String input, int maxLength, String label) {
    var value = input == null ? "" : input.strip();
    if (value.isEmpty() || value.length() > maxLength)
      throw new IllegalArgumentException(label + "必填且不能超过 " + maxLength + " 字");
    if (value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "不能包含控制字符");
    return value;
  }

  private static void validateVariables(String title, String body, List<String> allowed) {
    var combined = title + "\n" + body;
    var matcher = java.util.regex.Pattern.compile("\\{\\{([^}]+)}}").matcher(combined);
    var residual = new StringBuffer();
    while (matcher.find()) {
      if (!allowed.contains(matcher.group(1)))
        throw new IllegalArgumentException("该消息类型不支持此模板变量");
      matcher.appendReplacement(residual, "");
    }
    matcher.appendTail(residual);
    if (residual.indexOf("{{") >= 0 || residual.indexOf("}}") >= 0)
      throw new IllegalArgumentException("模板变量格式无效");
  }
}
