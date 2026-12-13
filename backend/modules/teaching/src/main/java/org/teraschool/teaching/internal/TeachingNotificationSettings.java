package org.teraschool.teaching.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuthorizationEligibility;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.NotificationSettings;
import org.teraschool.teaching.api.TeachingConflict;

/** 站内消息类型目录、模板与接收人配置；实现消息模板的读写、启停与相关人接收规则。 */
@Service
class TeachingNotificationSettings implements NotificationSettings {
  static final String READ_ACTION = "NOTIFICATION_TEMPLATE_READ";
  static final String MANAGE_ACTION = "NOTIFICATION_TEMPLATE_MANAGE";

  private static final Pattern VARIABLE = Pattern.compile("\\$\\{([a-zA-Z0-9_]+)}");

  private record EventType(
      String kind,
      String label,
      String description,
      String domain,
      String readAction,
      String title,
      String body,
      List<String> variables) {
    EventType {
      variables = List.copyOf(variables);
    }
  }

  static final List<EventType> CATALOG = catalog();

  private static final Map<String, EventType> TYPES = byKind(CATALOG);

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
  public Capabilities capabilities() {
    var permissions = actors.permissions();
    var canRead = permissions.grantedActions().contains(READ_ACTION);
    var canManage = permissions.grantedActions().contains(MANAGE_ACTION);
    if (!canRead && !canManage) return new Capabilities(false, false, List.of());
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var visible = new LinkedHashSet<UUID>();
          visible.addAll(scope(READ_ACTION));
          visible.addAll(scope(MANAGE_ACTION));
          var names = schools.names(visible);
          var options =
              visible.stream()
                  .filter(names::containsKey)
                  .sorted(
                      Comparator.comparing((UUID id) -> names.get(id))
                          .thenComparing(UUID::toString))
                  .map(id -> new SchoolOption(id, names.get(id)))
                  .toList();
          return new Capabilities(
              !scope(READ_ACTION).isEmpty(), !scope(MANAGE_ACTION).isEmpty(), options);
        });
  }

  @Override
  public List<TypeView> types(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return withRead(
        schoolId, () -> CATALOG.stream().map(type -> typeView(schoolId, type)).toList());
  }

  @Override
  public View get(UUID schoolId, String kind) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var type = event(kind);
    return withRead(schoolId, () -> view(schoolId, type));
  }

  @Override
  public List<SchoolOption> schools() {
    var permissions = actors.permissions();
    var canRead = permissions.grantedActions().contains(READ_ACTION);
    var canManage = permissions.grantedActions().contains(MANAGE_ACTION);
    if (!canRead && !canManage) throw new AccessDeniedException("无消息模板查看权限");
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var visible = new LinkedHashSet<UUID>();
          visible.addAll(scope(READ_ACTION));
          visible.addAll(scope(MANAGE_ACTION));
          var names = schools.names(visible);
          return visible.stream()
              .filter(names::containsKey)
              .sorted(
                  Comparator.comparing((UUID id) -> names.get(id)).thenComparing(UUID::toString))
              .map(id -> new SchoolOption(id, names.get(id)))
              .toList();
        });
  }

  @Override
  public List<Candidate> candidates(UUID schoolId, String kind, String search) {
    var type = event(kind);
    var text = search == null ? "" : search.strip();
    if (text.length() > 100) throw new IllegalArgumentException("检索词过长");
    return withManage(
        schoolId,
        false,
        actor -> {
          var result = new ArrayList<Candidate>();
          var roles =
              sql.fetch(
                  "select r.id,r.name from identity.permission_role r"
                      + " join identity.role_action g on g.tenant_id=r.tenant_id and g.role_id=r.id"
                      + " where r.tenant_id=? and r.active and g.action=? and g.effect='ALLOW'"
                      + " and (?='' or r.name ilike ? escape '!') order by r.name,r.id limit 100",
                  actor.tenantId(),
                  type.readAction(),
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
              if (authorization.hasActionAtSchool(accountId, type.readAction(), schoolId))
                result.add(new Candidate("ACCOUNT", accountId, row.get("login", String.class)));
            }
          }
          return List.copyOf(result);
        });
  }

  @Override
  public View saveTemplate(TemplateCommand command) {
    if (command == null
        || command.requestId() == null
        || command.schoolId() == null
        || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要请求号、学校、通知类型和版本");
    var type = event(command.kind());
    var title = text(command.titleTemplate(), 120, "标题模板");
    var body = text(command.bodyTemplate(), 500, "正文模板");
    validateVariables(title, body, type.variables());
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("模板版本无效");
    var fingerprint =
        fingerprint(
            "TEMPLATE",
            command.schoolId().toString(),
            type.kind(),
            title,
            body,
            Integer.toString(command.expectedVersion()));
    return withManage(
        command.schoolId(),
        true,
        actor -> {
          lockRequest(actor, command.requestId());
          var replay = replay(actor, command.requestId());
          if (replay != null) {
            if (!fingerprint.equals(replay)) throw new TeachingConflict("IDEMPOTENCY_KEY_REUSED");
            return view(command.schoolId(), type);
          }
          var existing =
              sql.fetchOne(
                  "select id,version from teaching.notification_template where school_id=? and kind=? for update",
                  command.schoolId(),
                  type.kind());
          UUID templateId;
          if (existing == null) {
            if (command.expectedVersion() != 0) throw new TeachingConflict("VERSION_CONFLICT");
            templateId =
                sql.fetchOne(
                        "insert into teaching.notification_template"
                            + "(tenant_id,school_id,kind,title_template,body_template,updated_by)"
                            + " values (?,?,?,?,?,?) returning id",
                        actor.tenantId(),
                        command.schoolId(),
                        type.kind(),
                        title,
                        body,
                        actor.accountId())
                    .get("id", UUID.class);
          } else {
            var version = existing.get("version", Integer.class);
            if (command.expectedVersion() != version)
              throw new TeachingConflict("VERSION_CONFLICT");
            templateId = existing.get("id", UUID.class);
            var changed =
                sql.execute(
                    "update teaching.notification_template set title_template=?,body_template=?,"
                        + "version=version+1,updated_by=?,updated_at=CURRENT_TIMESTAMP where id=? and version=?",
                    title,
                    body,
                    actor.accountId(),
                    templateId,
                    version);
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
          }
          recordCommand(
              actor, command.requestId(), fingerprint, command.schoolId(), type.kind(), "TEMPLATE");
          audit(
              actor, "NOTIFICATION_TEMPLATE_UPDATED", templateId, command.schoolId(), type.kind());
          return view(command.schoolId(), type);
        });
  }

  @Override
  public TypeView saveType(TypeCommand command) {
    if (command == null
        || command.requestId() == null
        || command.schoolId() == null
        || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要请求号、学校、消息类型和版本");
    var type = event(command.kind());
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("类型版本无效");
    var fingerprint =
        fingerprint(
            "TYPE",
            command.schoolId().toString(),
            type.kind(),
            Boolean.toString(command.active()),
            Integer.toString(command.expectedVersion()));
    return withManage(
        command.schoolId(),
        true,
        actor -> {
          lockRequest(actor, command.requestId());
          var replay =
              sql.fetchOne(
                  "select fingerprint from teaching.notification_type_command"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (replay != null) {
            if (!fingerprint.equals(replay.get("fingerprint", String.class).strip()))
              throw new TeachingConflict("IDEMPOTENCY_KEY_REUSED");
            return typeView(command.schoolId(), type);
          }
          var existing =
              sql.fetchOne(
                  "select id,version from teaching.notification_type where school_id=? and kind=? for update",
                  command.schoolId(),
                  type.kind());
          UUID typeId;
          long version;
          if (existing == null) {
            if (command.expectedVersion() != 0) throw new TeachingConflict("VERSION_CONFLICT");
            typeId =
                sql.fetchOne(
                        "insert into teaching.notification_type(school_id,tenant_id,kind,active,updated_by)"
                            + " values (?,?,?,?,?) returning id",
                        command.schoolId(),
                        actor.tenantId(),
                        type.kind(),
                        command.active(),
                        actor.accountId())
                    .get("id", UUID.class);
            version = 0;
          } else {
            var current = existing.get("version", Long.class);
            if (command.expectedVersion().longValue() != current)
              throw new TeachingConflict("VERSION_CONFLICT");
            typeId = existing.get("id", UUID.class);
            var changed =
                sql.execute(
                    "update teaching.notification_type set active=?,version=version+1,updated_by=?,"
                        + "updated_at=CURRENT_TIMESTAMP where id=? and version=?",
                    command.active(),
                    actor.accountId(),
                    typeId,
                    current);
            if (changed != 1) throw new TeachingConflict("VERSION_CONFLICT");
            version = current + 1;
          }
          sql.execute(
              "insert into teaching.notification_type_command"
                  + "(tenant_id,actor_id,request_id,fingerprint,school_id,kind,active,version)"
                  + " values (?,?,?,?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              fingerprint,
              command.schoolId(),
              type.kind(),
              command.active(),
              version);
          audit(
              actor,
              "NOTIFICATION_TYPE_UPDATED",
              typeId,
              command.schoolId(),
              type.kind() + ":" + command.active());
          return typeView(command.schoolId(), type);
        });
  }

  @Override
  public View addRecipient(RecipientCommand command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求号、学校、消息类型和接收对象");
    var type = event(command.kind());
    var targetType =
        command.targetType() == null ? "" : command.targetType().strip().toUpperCase(Locale.ROOT);
    if (!"ACCOUNT".equals(targetType)
        && !"ROLE".equals(targetType)
        && !"RELATED".equals(targetType)) throw new IllegalArgumentException("接收对象类型无效");
    if (!"RELATED".equals(targetType) && command.targetId() == null)
      throw new IllegalArgumentException("需要指定接收对象");
    var fingerprint =
        fingerprint(
            "RECIPIENT",
            command.schoolId().toString(),
            type.kind(),
            targetType,
            command.targetId() == null ? "" : command.targetId().toString());
    return withManage(
        command.schoolId(),
        true,
        actor -> {
          lockRequest(actor, command.requestId());
          var replay = replay(actor, command.requestId());
          if (replay != null) {
            if (!fingerprint.equals(replay)) throw new TeachingConflict("IDEMPOTENCY_KEY_REUSED");
            return view(command.schoolId(), type);
          }
          UUID roleId = null;
          UUID accountId = null;
          var related = "RELATED".equals(targetType);
          if (!related) {
            if ("ACCOUNT".equals(targetType)) {
              if (!authorization.hasActionAtSchool(
                  command.targetId(), type.readAction(), command.schoolId()))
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
                      type.readAction());
              if (role == null) throw new IllegalArgumentException("指定岗位没有该业务的查看权限");
              roleId = command.targetId();
            }
          }
          var created =
              sql.fetchOne(
                  "insert into teaching.notification_recipient_rule"
                      + "(tenant_id,school_id,kind,target_role_id,target_account_id,target_related,created_by)"
                      + " values (?,?,?,?,?,?,?) on conflict do nothing returning id",
                  actor.tenantId(),
                  command.schoolId(),
                  type.kind(),
                  roleId,
                  accountId,
                  related,
                  actor.accountId());
          UUID recipientId;
          if (created == null) {
            var existing =
                sql.fetchOne(
                    "select id from teaching.notification_recipient_rule where school_id=? and kind=?"
                        + " and target_role_id is not distinct from ? and target_account_id is not distinct from ?"
                        + " and target_related=?",
                    command.schoolId(),
                    type.kind(),
                    roleId,
                    accountId,
                    related);
            if (existing == null) throw new TeachingConflict("NOTIFICATION_RECIPIENT_CONFLICT");
            recipientId = existing.get("id", UUID.class);
          } else {
            recipientId = created.get("id", UUID.class);
            audit(
                actor,
                "NOTIFICATION_RECIPIENT_ADDED",
                recipientId,
                command.schoolId(),
                type.kind() + ":" + targetType);
          }
          recordCommand(
              actor,
              command.requestId(),
              fingerprint,
              command.schoolId(),
              type.kind(),
              "RECIPIENT");
          return view(command.schoolId(), type);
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
                  "select id,school_id,kind from teaching.notification_recipient_rule where id=?",
                  recipientId);
          if (rule == null) throw new TeachingConflict("NOTIFICATION_RECIPIENT_NOT_FOUND");
          var schoolId = rule.get("school_id", UUID.class);
          var type = event(rule.get("kind", String.class));
          var actor = actors.requireActionInTransaction(MANAGE_ACTION);
          if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的通知配置权限");
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE_ACTION);
          if (!verified.schools().contains(schoolId) || !schools.require(schoolId).active())
            throw new AccessDeniedException("无该学校的通知配置权限");
          sql.execute("delete from teaching.notification_recipient_rule where id=?", recipientId);
          audit(verified, "NOTIFICATION_RECIPIENT_REMOVED", recipientId, schoolId, type.kind());
          return view(schoolId, type);
        });
  }

  private <T> T withRead(UUID schoolId, Supplier<T> operation) {
    var reader = actors.requireAction(READ_ACTION);
    return tx.execute(
        reader.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(READ_ACTION);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的通知配置查看权限");
          schools.require(schoolId);
          return operation.get();
        });
  }

  private <T> T withManage(UUID schoolId, boolean lockTenant, Function<Actor, T> operation) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var manager = actors.requireAction(MANAGE_ACTION);
    return tx.execute(
        manager.tenantId(),
        () -> {
          if (lockTenant) schools.lockTenant(manager.tenantId());
          var verified = actors.requireActionInTransaction(MANAGE_ACTION);
          if (!verified.schools().contains(schoolId) || !schools.require(schoolId).active())
            throw new AccessDeniedException("无该学校的通知配置权限或学校已停用");
          return operation.apply(verified);
        });
  }

  private View view(UUID schoolId, EventType type) {
    var template =
        sql.fetchOne(
            "select title_template,body_template,version from teaching.notification_template"
                + " where school_id=? and kind=?",
            schoolId,
            type.kind());
    var recipients = recipients(schoolId, type.kind());
    return new View(
        schoolId,
        type.kind(),
        template == null ? type.title() : template.get("title_template", String.class),
        template == null ? type.body() : template.get("body_template", String.class),
        template == null ? 0 : template.get("version", Integer.class),
        type.variables(),
        recipients);
  }

  private TypeView typeView(UUID schoolId, EventType type) {
    var state =
        sql.fetchOne(
            "select active,version from teaching.notification_type where school_id=? and kind=?",
            schoolId,
            type.kind());
    var template =
        sql.fetchOne(
            "select title_template,body_template,version from teaching.notification_template"
                + " where school_id=? and kind=?",
            schoolId,
            type.kind());
    var count =
        sql.fetchOne(
            "select count(*) total from teaching.notification_recipient_rule where school_id=? and kind=?",
            schoolId,
            type.kind());
    return new TypeView(
        type.kind(),
        type.label(),
        type.description(),
        type.domain(),
        type.readAction(),
        MANAGE_ACTION,
        state == null || state.get("active", Boolean.class),
        state == null ? 0 : state.get("version", Long.class),
        template == null ? type.title() : template.get("title_template", String.class),
        template == null ? type.body() : template.get("body_template", String.class),
        template == null ? 0 : template.get("version", Integer.class),
        count == null ? 0 : count.get("total", Long.class).intValue(),
        type.variables());
  }

  private List<Recipient> recipients(UUID schoolId, String kind) {
    var rows =
        sql.fetch(
            "select r.id,r.target_role_id,r.target_account_id,r.target_related,"
                + "coalesce(p.name,a.login) name"
                + " from teaching.notification_recipient_rule r"
                + " left join identity.permission_role p on p.tenant_id=r.tenant_id and p.id=r.target_role_id"
                + " left join identity.account a on a.tenant_id=r.tenant_id and a.id=r.target_account_id"
                + " where r.school_id=? and r.kind=? order by name,r.id",
            schoolId,
            kind);
    return rows.map(
        row -> {
          var related = row.get("target_related", Boolean.class);
          if (Boolean.TRUE.equals(related))
            return new Recipient(row.get("id", UUID.class), "RELATED", null, "相关人");
          var roleId = row.get("target_role_id", UUID.class);
          return new Recipient(
              row.get("id", UUID.class),
              roleId == null ? "ACCOUNT" : "ROLE",
              roleId == null ? row.get("target_account_id", UUID.class) : roleId,
              row.get("name", String.class));
        });
  }

  private Set<UUID> scope(String action) {
    try {
      return actors.requireActionInTransaction(action).schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  private String replay(Actor actor, UUID requestId) {
    var row =
        sql.fetchOne(
            "select fingerprint from teaching.notification_config_command"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    return row == null ? null : row.get("fingerprint", String.class).strip();
  }

  private void recordCommand(
      Actor actor, UUID requestId, String fingerprint, UUID schoolId, String kind, String config) {
    sql.execute(
        "insert into teaching.notification_config_command"
            + "(tenant_id,actor_id,request_id,fingerprint,school_id,kind,config)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        requestId,
        fingerprint,
        schoolId,
        kind,
        config);
  }

  private void lockRequest(Actor actor, UUID requestId) {
    sql.execute(
        "select pg_advisory_xact_lock(hashtextextended(?,0))",
        "notification:" + actor.tenantId() + ":" + actor.accountId() + ":" + requestId);
  }

  private void audit(Actor actor, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.teaching_event"
            + "(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resourceId,
        schoolId,
        fields,
        RequestTrace.id());
  }

  private static Map<String, EventType> byKind(List<EventType> catalog) {
    var map = new LinkedHashMap<String, EventType>();
    for (var type : catalog) map.put(type.kind(), type);
    return Map.copyOf(map);
  }

  private static List<EventType> catalog() {
    var list = new ArrayList<EventType>();
    list.add(
        teaching(
            "LESSON_RESCHEDULED",
            "调课通知",
            "课次时间或教室调整后通知学员与任课教师",
            "课次调课",
            "${summary}",
            "title",
            "summary"));
    list.add(
        teaching(
            "LESSON_CANCELLED",
            "课次取消",
            "课次取消后通知学员与任课教师",
            "课次已取消",
            "${summary}",
            "title",
            "summary"));
    list.add(
        teaching(
            "TEACHER_REASSIGNED",
            "改派通知",
            "课次改派教师后通知原教师、新教师与学员",
            "教师课次改派",
            "${summary}",
            "title",
            "summary"));
    list.add(
        teaching(
            "LESSON_SWAP_BOOKED",
            "借班通知",
            "学员借班上课安排后通知学员",
            "换课已安排",
            "${summary}",
            "title",
            "summary"));
    list.add(
        teaching(
            "LESSON_MAKEUP_PUBLISHED",
            "补课通知",
            "补课安排发布后通知学员",
            "补课已发布",
            "${summary}",
            "title",
            "summary"));
    list.add(
        teaching(
            "CLASS_REMINDER",
            "上课提醒",
            "上课前提醒学员与家长按时到课",
            "上课提醒",
            "${studentName} 的 ${className} 将于 ${time} 上课",
            "studentName",
            "className",
            "time"));
    list.add(
        teaching(
            "CLASS_SUSPENDED",
            "停课通知",
            "班级停课后通知在读学员",
            "班级停课通知",
            "${className} 自 ${startDate} 起停课：${reason}",
            "className",
            "reason",
            "startDate"));
    list.add(
        new EventType(
            "RENEWAL_REMINDER",
            "续费提醒",
            "课时不足时提醒学员续费",
            "ENROLLMENT",
            "CUSTOMER_PHONE_READ",
            "续费提醒",
            "${studentName} 剩余 ${remainingLessons} 课时，请于 ${dueDate} 前续费",
            List.of("studentName", "remainingLessons", "dueDate")));
    list.add(
        approval(
            "APPROVAL_REQUESTED",
            "审批待办",
            "审批单提交后提醒当前节点审批人",
            "有新的审批待处理",
            "${action} · ${amount} · 第 ${stage} 级待处理",
            "action",
            "amount",
            "stage"));
    list.add(
        approval(
            "APPROVAL_STAGE_REASSIGNED",
            "审批转交提醒",
            "审批节点转交后提醒新的审批人",
            "审批节点已转交",
            "${action} · ${amount} · 第 ${stage} 级审批人已变更",
            "action",
            "amount",
            "stage"));
    list.add(
        approval(
            "APPROVAL_UPDATED",
            "审批结果",
            "审批通过、驳回或撤回后通知申请人",
            "审批状态已更新",
            "${action} · ${amount} · ${status}",
            "action",
            "amount",
            "stage",
            "status"));
    list.add(
        new EventType(
            "CUSTOMER_FOLLOWUP_DUE",
            "回访提醒",
            "客户回访到期提醒跟进人",
            "ENROLLMENT",
            "CUSTOMER_PHONE_READ",
            "客户回访提醒",
            "${customer} · 计划回访 ${next_contact_on}",
            List.of("customer", "next_contact_on")));
    list.add(
        new EventType(
            "CUSTOMER_RECYCLE_REMINDER",
            "公海回收提醒",
            "客户即将回到公海前提醒跟进人",
            "ENROLLMENT",
            "CUSTOMER_READ",
            "客户即将回到公海",
            "${customer} · ${reason} · 预计回收 ${due_on}",
            List.of("customer", "reason", "due_on")));
    return List.copyOf(list);
  }

  private static EventType teaching(
      String kind,
      String label,
      String description,
      String title,
      String body,
      String... variables) {
    return new EventType(
        kind, label, description, "TEACHING", "TEACHING_READ", title, body, List.of(variables));
  }

  private static EventType approval(
      String kind,
      String label,
      String description,
      String title,
      String body,
      String... variables) {
    return new EventType(
        kind, label, description, "APPROVAL", "APPROVAL_READ", title, body, List.of(variables));
  }

  private static EventType event(String kind) {
    var type = kind == null ? null : TYPES.get(kind.strip().toUpperCase(Locale.ROOT));
    if (type == null) throw new IllegalArgumentException("不支持的站内消息类型");
    return type;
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
    var matcher = VARIABLE.matcher(combined);
    var residual = new StringBuffer();
    while (matcher.find()) {
      if (!allowed.contains(matcher.group(1)))
        throw new IllegalArgumentException("该消息类型不支持此模板变量：" + matcher.group(1));
      matcher.appendReplacement(residual, "");
    }
    matcher.appendTail(residual);
    var rest = residual.toString();
    if (rest.contains("${") || rest.contains("}")) throw new IllegalArgumentException("模板变量格式无效");
  }

  private static String fingerprint(String... parts) {
    var value = String.join("\u0000", parts);
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 不可用", error);
    }
  }
}
