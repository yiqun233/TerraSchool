package org.teraschool.teaching.internal;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuthorizationEligibility;
import org.teraschool.platform.api.BusinessNotice;
import org.teraschool.platform.api.BusinessNotificationPublisher;
import org.teraschool.platform.api.RequestTrace;

/** 按有权收件人持久化站内事件，业务通知和系统通知均参与所在事务。 */
@Component
class TeachingNotices implements BusinessNotificationPublisher {
  private final DSLContext sql;
  private final AuthorizationEligibility authorization;

  TeachingNotices(DSLContext sql, AuthorizationEligibility authorization) {
    this.sql = sql;
    this.authorization = authorization;
  }

  void send(
      Actor actor,
      UUID school,
      String kind,
      String title,
      String body,
      UUID lesson,
      String operationKey) {
    send(actor, school, kind, title, body, lesson, operationKey, null);
  }

  void send(
      Actor actor,
      UUID school,
      String kind,
      String title,
      String body,
      UUID lesson,
      String operationKey,
      UUID previousTeacherId) {
    var accounts = new LinkedHashSet<UUID>();
    var teachers = new LinkedHashSet<UUID>();
    accounts.add(actor.accountId());
    var teacherAccount =
        sql.fetchOne(
            "select e.account_id from teaching.lesson l"
                + " join organization.teacher t on t.tenant_id=l.tenant_id and t.id=l.teacher_id"
                + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                + " where l.id=?",
            lesson);
    if (teacherAccount != null && teacherAccount.get("account_id", UUID.class) != null)
      teachers.add(teacherAccount.get("account_id", UUID.class));
    if (previousTeacherId != null) {
      var previousTeacher =
          sql.fetchOne(
              "select e.account_id from organization.teacher t"
                  + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                  + " where t.tenant_id=? and t.id=?",
              actor.tenantId(),
              previousTeacherId);
      if (previousTeacher != null && previousTeacher.get("account_id", UUID.class) != null)
        teachers.add(previousTeacher.get("account_id", UUID.class));
    }
    accounts.addAll(teachers);
    publish(
        new BusinessNotice(
            actor.tenantId(),
            school,
            actor.accountId(),
            kind,
            "TEACHING_READ",
            "teaching:" + kind + ":" + actor.accountId() + ":" + lesson + ":" + operationKey,
            title,
            body,
            "LESSON",
            lesson,
            "/timetable?schoolId=" + school + "&lessonId=" + lesson,
            null,
            List.of(),
            List.of(),
            List.copyOf(teachers),
            List.copyOf(accounts),
            List.of(),
            Map.of("title", title, "summary", body)));
  }

  /** 学校教务通知：投递给该学校拥有 TEACHING_READ 的账号（最多 200 个，去重）， 并额外覆盖操作人与课次教师。事件键含课次与操作键，重复执行不会重复投递。 */
  void sendToSchoolStaff(
      Actor actor,
      UUID school,
      String kind,
      String title,
      String body,
      UUID lesson,
      String operationKey) {
    sendToSchoolStaff(actor, school, kind, title, body, lesson, operationKey, null);
  }

  /** 学校教务通知（可携带原教师）：一次投递完成「操作人 + 课次教师 + 原教师 + 校内教务」， 收件人先去重再落库，避免同一事件对同一个人重复生成消息。 */
  void sendToSchoolStaff(
      Actor actor,
      UUID school,
      String kind,
      String title,
      String body,
      UUID lesson,
      String operationKey,
      UUID previousTeacherId) {
    var accounts = new LinkedHashSet<UUID>();
    accounts.add(actor.accountId());
    sql.fetch(
            "select distinct a.id from identity.account_role ar"
                + " join identity.role_action ra on ra.role_id=ar.role_id and ra.tenant_id=ar.tenant_id"
                + " join identity.account a on a.tenant_id=ar.tenant_id and a.id=ar.account_id"
                + " where ar.tenant_id=? and ar.school_id=? and ra.action='TEACHING_READ'"
                + " and ra.effect='ALLOW' and a.active order by a.id limit 200",
            actor.tenantId(),
            school)
        .forEach(row -> accounts.add(row.get("id", UUID.class)));
    // 课次教师通常只有 TEACHING_SELF_READ，必须放进 selfReadRecipients 才不会被权限过滤掉。
    var teachers = new LinkedHashSet<UUID>();
    var teacherAccount =
        lesson == null
            ? null
            : sql.fetchOne(
                "select e.account_id from teaching.lesson l"
                    + " join organization.teacher t on t.tenant_id=l.tenant_id and t.id=l.teacher_id"
                    + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                    + " where l.id=?",
                lesson);
    if (teacherAccount != null && teacherAccount.get("account_id", UUID.class) != null)
      teachers.add(teacherAccount.get("account_id", UUID.class));
    if (previousTeacherId != null) {
      var previous =
          sql.fetchOne(
              "select e.account_id from organization.teacher t"
                  + " join organization.employee e on e.tenant_id=t.tenant_id and e.id=t.employee_id"
                  + " where t.tenant_id=? and t.id=?",
              actor.tenantId(),
              previousTeacherId);
      if (previous != null && previous.get("account_id", UUID.class) != null)
        teachers.add(previous.get("account_id", UUID.class));
    }
    accounts.addAll(teachers);
    publish(
        new BusinessNotice(
            actor.tenantId(),
            school,
            actor.accountId(),
            kind,
            "TEACHING_READ",
            "teaching:school:" + kind + ":" + lesson + ":" + operationKey,
            title,
            body,
            "LESSON",
            lesson,
            "/timetable?schoolId=" + school + "&lessonId=" + lesson,
            null,
            List.of(),
            List.of(),
            List.copyOf(teachers),
            List.copyOf(accounts),
            List.of(),
            Map.of("title", title, "summary", body)));
  }

  @Override
  public void publish(BusinessNotice notice) {
    publish(notice, false);
  }

  @Override
  public void publishSystem(BusinessNotice notice) {
    if (notice == null
        || !("CUSTOMER_RECYCLE_REMINDER".equals(notice.kind())
            || "TEACHER_DAILY_DIGEST".equals(notice.kind())
            || "RENEWAL_INTENT_DUE_REMINDER".equals(notice.kind())))
      throw new IllegalArgumentException("系统通知类型不受支持");
    publish(notice, true);
  }

  private void publish(BusinessNotice notice, boolean system) {
    if (notice == null
        || notice.tenantId() == null
        || notice.schoolId() == null
        || (!system && notice.actorId() == null)
        || notice.kind() == null
        || notice.requiredAction() == null
        || notice.eventKey() == null
        || notice.eventKey().isBlank()
        || notice.eventKey().length() > 200) throw new IllegalArgumentException("站内消息事件缺少必要身份");
    if (!enabled(notice.schoolId(), notice.kind())) return;
    var recipients = recipients(notice);
    var template =
        sql.fetchOne(
            "select title_template,body_template,version from teaching.notification_template"
                + " where school_id=? and kind=?",
            notice.schoolId(),
            notice.kind());
    var titleTemplate =
        template == null ? notice.title() : template.get("title_template", String.class);
    var bodyTemplate =
        template == null ? notice.body() : template.get("body_template", String.class);
    if (titleTemplate == null || bodyTemplate == null)
      throw new IllegalArgumentException("站内消息模板不能为空");
    var title = render(titleTemplate, notice.variables(), 120);
    var body = render(bodyTemplate, notice.variables(), 500);
    if (notice.businessUrl() != null
        && (!notice.businessUrl().startsWith("/") || notice.businessUrl().startsWith("//")))
      throw new IllegalArgumentException("站内消息业务入口无效");

    var inserted = 0;
    for (var recipient : recipients.entrySet()) {
      var accountId = recipient.getKey();
      var hasTodo = notice.todoKey() != null && recipient.getValue();
      inserted +=
          sql.execute(
              "insert into teaching.notification(id,tenant_id,school_id,kind,title,body,ref_type,ref_id,"
                  + "recipient_account_id,event_key,business_url,template_version,todo_key,todo_status)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                  + " on conflict (tenant_id,event_key,recipient_account_id)"
                  + " where event_key is not null and recipient_account_id is not null do nothing",
              UUID.randomUUID(),
              notice.tenantId(),
              notice.schoolId(),
              notice.kind(),
              title,
              body,
              notice.refType(),
              notice.refId(),
              accountId,
              notice.eventKey(),
              notice.businessUrl(),
              template == null ? null : template.get("version", Integer.class),
              hasTodo ? notice.todoKey() : null,
              hasTodo ? "OPEN" : null);
    }
    if (inserted > 0)
      sql.execute(
          "insert into audit.business_notification_event(tenant_id,actor_id,school_id,event_key,kind,ref_type,ref_id,trace_id)"
              + " values (?,?,?,?,?,?,?,?) on conflict(tenant_id,event_key) do nothing",
          notice.tenantId(),
          notice.actorId(),
          notice.schoolId(),
          notice.eventKey(),
          notice.kind(),
          notice.refType(),
          notice.refId(),
          RequestTrace.id());
  }

  @Override
  public void closeTodo(UUID tenantId, String todoKey) {
    if (tenantId == null || todoKey == null || todoKey.isBlank()) return;
    sql.execute(
        "update teaching.notification set todo_status='CLOSED'"
            + " where tenant_id=? and todo_key=? and todo_status='OPEN'",
        tenantId,
        todoKey);
  }

  /** 类型停用后不再投递：缺行视为内置默认启用。 */
  private boolean enabled(UUID schoolId, String kind) {
    var row =
        sql.fetchOne(
            "select active from teaching.notification_type where school_id=? and kind=?",
            schoolId,
            kind);
    return row == null || row.get("active", Boolean.class);
  }

  private LinkedHashMap<UUID, Boolean> recipients(BusinessNotice notice) {
    var candidates = new LinkedHashMap<UUID, Boolean>();
    notice.accountRecipients().stream()
        .filter(id -> id != null)
        .forEach(id -> candidates.putIfAbsent(id, false));
    notice.todoAccountRecipients().stream()
        .filter(id -> id != null)
        .forEach(id -> candidates.put(id, true));
    // 相关人规则：消息关联账号（操作人与自定义关联人）不受业务查看权限过滤。
    var related = new LinkedHashSet<UUID>();
    if (notice.actorId() != null) related.add(notice.actorId());
    notice.selfReadRecipients().stream().filter(id -> id != null).forEach(related::add);
    var roles = new LinkedHashSet<UUID>();
    var todoRoles = new LinkedHashSet<UUID>();
    notice.roleRecipients().stream().filter(id -> id != null).forEach(roles::add);
    notice.todoRoleRecipients().stream()
        .filter(id -> id != null)
        .forEach(
            id -> {
              roles.add(id);
              todoRoles.add(id);
            });
    sql.fetch(
            "select target_role_id,target_account_id,target_related"
                + " from teaching.notification_recipient_rule where school_id=? and kind=?",
            notice.schoolId(),
            notice.kind())
        .forEach(
            row -> {
              if (Boolean.TRUE.equals(row.get("target_related", Boolean.class)))
                related.forEach(id -> candidates.putIfAbsent(id, false));
              var roleId = row.get("target_role_id", UUID.class);
              var accountId = row.get("target_account_id", UUID.class);
              if (roleId != null) roles.add(roleId);
              if (accountId != null) candidates.putIfAbsent(accountId, false);
            });
    if (!roles.isEmpty())
      sql.fetch(
              "select distinct a.id,ar.role_id from identity.account_role ar"
                  + " join identity.account a on a.tenant_id=ar.tenant_id and a.id=ar.account_id"
                  + " where ar.tenant_id=? and ar.school_id=? and ar.role_id=any(cast(? as uuid[])) and a.active",
              notice.tenantId(),
              notice.schoolId(),
              (Object) roles.toArray(UUID[]::new))
          .forEach(
              row -> {
                var accountId = row.get("id", UUID.class);
                var roleId = row.get("role_id", UUID.class);
                candidates.merge(accountId, todoRoles.contains(roleId), Boolean::logicalOr);
              });
    var selfReadRecipients = new LinkedHashSet<>(notice.selfReadRecipients());
    if ("TEACHER_DAILY_DIGEST".equals(notice.kind())) {
      candidates.keySet().retainAll(notice.accountRecipients());
      related.clear();
    }
    candidates
        .keySet()
        .removeIf(
            accountId ->
                !related.contains(accountId)
                    && !authorization.hasActionAtSchool(
                        accountId, notice.requiredAction(), notice.schoolId())
                    && !(selfReadRecipients.contains(accountId)
                        && authorization.hasActionAtSchool(
                            accountId, "TEACHING_SELF_READ", notice.schoolId())));
    return candidates;
  }

  private static String render(String template, Map<String, String> variables, int maxLength) {
    var value = template;
    for (var entry : variables.entrySet()) {
      if (entry.getKey() == null || !entry.getKey().matches("[a-zA-Z][a-zA-Z0-9_]{0,39}")) continue;
      value =
          value.replace(
              "${" + entry.getKey() + "}", entry.getValue() == null ? "" : entry.getValue());
    }
    // 白名单内未提供的变量渲染为空，保留模板里未知占位符不会泄露到消息正文。
    value = value.replaceAll("\\$\\{[a-zA-Z0-9_]+}", "");
    return value.length() <= maxLength ? value : value.substring(0, maxLength);
  }
}
