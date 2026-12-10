package org.teraschool.admissions.internal;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerConflict;
import org.teraschool.admissions.api.CustomerFollowupCommands.FollowupCreate;
import org.teraschool.admissions.api.CustomerFollowupQueries;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessNotice;
import org.teraschool.platform.api.BusinessNotificationPublisher;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/** 跟进内容可能含敏感信息；本人或显式团队范围内成员可访问。 */
@Service
class CustomerFollowupService implements CustomerFollowupQueries {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final CustomerService customers;
  private final BusinessNotificationPublisher notifications;

  CustomerFollowupService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      CustomerService customers,
      BusinessNotificationPublisher notifications) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.customers = customers;
    this.notifications = notifications;
  }

  private UUID authorize(ResourceScope scope, UUID customerId, boolean write) {
    var customer = customers.ownCustomer(scope, customerId, write);
    var school = customer.get("school_id", UUID.class);
    if (!actors.requireActionInTransaction("CUSTOMER_PHONE_READ").schools().contains(school)
        || (write
            && (!scope.maintainableSchoolIds().contains(school)
                || !schools.require(school).active())))
      throw new AccessDeniedException("无客户跟进权限或学校已停用");
    return school;
  }

  @Override
  public FollowupPage list(UUID customerId, int page, int size) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager
        .isActualTransactionActive())
      throw new CustomerConflict("CUSTOMER_FOLLOWUP_REQUIRES_INDEPENDENT_TRANSACTION");
    if (customerId == null || page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("客户或分页无效");
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var school = authorize(verified, customerId, false);
          sql.execute(
              "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,action,trace_id) values (?,?,?,?,'FOLLOWUP_VIEWED',?)",
              verified.tenantId(),
              verified.accountId(),
              school,
              customerId,
              RequestTrace.id());
          var rows =
              sql.fetch(
                  "select id,customer_id,content,contact_outcome,duration_seconds,occurred_on,next_contact_on,created_at from admissions.customer_followup"
                      + " where customer_id=? or customer_id in (select id from admissions.customer where merged_into_id=?)"
                      + " order by created_at desc,id desc limit ? offset ?",
                  customerId,
                  customerId,
                  size + 1,
                  (long) page * size);
          return new FollowupPage(
              rows.stream().limit(size).map(this::view).toList(), page, size, rows.size() > size);
        });
  }

  @Override
  public ReminderPage reminders(UUID schoolId, String throughOn, int page, int size) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager
        .isActualTransactionActive())
      throw new CustomerConflict("CUSTOMER_REMINDERS_REQUIRE_INDEPENDENT_TRANSACTION");
    if (schoolId == null || page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("学校或分页无效");
    var through = date(throughOn, false);
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.readableSchoolIds().contains(schoolId)
              || !actors
                  .requireActionInTransaction("CUSTOMER_PHONE_READ")
                  .schools()
                  .contains(schoolId)) throw new AccessDeniedException("无该学校的客户跟进提醒查看权限");
          var owners = customers.ownerAccounts(verified, schoolId, false);
          var ownerMarks = String.join(",", java.util.Collections.nCopies(owners.size(), "?"));
          var bindings = new java.util.ArrayList<Object>();
          bindings.add(schoolId);
          bindings.addAll(owners);
          var query =
              new StringBuilder(
                  "select f.id,f.customer_id,c.name,f.content,f.occurred_on,f.next_contact_on "
                      + "from admissions.customer_followup f join admissions.customer c "
                      + "on c.id=f.customer_id and c.school_id=f.school_id "
                      + "where f.school_id=? and c.owner_id in ("
                      + ownerMarks
                      + ")");
          customers.appendCustomerDataScope(query, bindings, verified, false, "c");
          query.append(
              " and c.in_pool=false and f.next_contact_on<=? "
                  + "and not exists (select 1 from admissions.customer_followup newer "
                  + "where newer.customer_id=f.customer_id "
                  + "and (newer.created_at,newer.id)>(f.created_at,f.id)) "
                  + "order by f.next_contact_on,f.created_at,f.id limit ? offset ?");
          bindings.add(through);
          bindings.add(size + 1);
          bindings.add((long) page * size);
          var rows = sql.fetch(query.toString(), bindings.toArray());
          return new ReminderPage(
              rows.stream()
                  .limit(size)
                  .map(
                      row ->
                          new Reminder(
                              row.get("id", UUID.class),
                              row.get("customer_id", UUID.class),
                              row.get("name", String.class),
                              row.get("content", String.class),
                              row.get("occurred_on", LocalDate.class).toString(),
                              row.get("next_contact_on", LocalDate.class).toString()))
                  .toList(),
              page,
              size,
              rows.size() > size);
        });
  }

  Followup create(UUID customerId, FollowupCreate command) {
    if (customerId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要客户和请求身份");
    var content = command.content() == null ? "" : command.content().strip();
    if (content.isEmpty()
        || content.length() > 1000
        || content
            .codePoints()
            .anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t'))
      throw new IllegalArgumentException("跟进内容必填且不超过 1000 字");
    var occurred = date(command.occurredOn(), false);
    var next = date(command.nextContactOn(), true);
    var outcome = Objects.toString(command.contactOutcome(), "NOTE_ONLY").strip();
    if (!List.of("CONTACTED", "NO_ANSWER", "NOTE_ONLY").contains(outcome))
      throw new IllegalArgumentException("跟进结果无效");
    var duration = command.durationSeconds();
    if ("CONTACTED".equals(outcome)) {
      if (duration == null) throw new IllegalArgumentException("已接通必须填写通话时长");
      if (duration < 0 || duration > 86399)
        throw new IllegalArgumentException("通话时长须在 0 到 86399 秒之间");
    } else if (duration != null) {
      throw new IllegalArgumentException("只有已接通的跟进可以记录通话时长");
    }
    var fingerprint =
        CustomerService.fingerprint(
            customerId.toString(),
            content,
            outcome,
            occurred.toString(),
            Objects.toString(next, ""),
            Objects.toString(duration, ""));
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var school = authorize(verified, customerId, true);
          var previous =
              sql.fetchOne(
                  "select customer_id,followup_id,fingerprint from admissions.customer_followup_request where actor_id=? and request_id=?",
                  verified.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!customerId.equals(previous.get("customer_id", UUID.class))
                || !fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            return view(
                sql.fetchOne(
                    "select id,customer_id,content,contact_outcome,duration_seconds,occurred_on,next_contact_on,created_at from admissions.customer_followup where id=? and author_id=?",
                    previous.get("followup_id", UUID.class),
                    verified.accountId()));
          }
          var id = UUID.randomUUID();
          var row =
              sql.fetchOne(
                  "insert into admissions.customer_followup(id,tenant_id,school_id,customer_id,author_id,"
                      + "content,contact_outcome,duration_seconds,occurred_on,next_contact_on)"
                      + " values (?,?,?,?,?,?,?,?,?,?)"
                      + " returning id,customer_id,content,contact_outcome,duration_seconds,occurred_on,"
                      + "next_contact_on,created_at",
                  id,
                  verified.tenantId(),
                  school,
                  customerId,
                  verified.accountId(),
                  content,
                  outcome,
                  duration,
                  occurred,
                  next);
          // 有效咨询只记录首次达成时间：coalesce 保证后续更长的通话不会覆盖已有时间。
          if ("CONTACTED".equals(outcome)) {
            var policy =
                sql.fetchOne(
                    "select effective_seconds from admissions.customer_consult_policy"
                        + " where tenant_id=? and school_id=?",
                    verified.tenantId(),
                    school);
            var threshold = policy == null ? 30 : policy.get("effective_seconds", Integer.class);
            if (duration >= threshold)
              sql.execute(
                  "update admissions.customer set"
                      + " effective_consult_at=coalesce(effective_consult_at,CURRENT_TIMESTAMP)"
                      + " where id=? and school_id=?",
                  customerId,
                  school);
          }
          sql.execute(
              "insert into admissions.customer_followup_request(tenant_id,actor_id,request_id,customer_id,followup_id,fingerprint) values (?,?,?,?,?,?)",
              verified.tenantId(),
              verified.accountId(),
              command.requestId(),
              customerId,
              id,
              fingerprint);
          sql.execute(
              "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,trace_id) values (?,?,?,?,?,'FOLLOWUP_ADDED',?)",
              verified.tenantId(),
              verified.accountId(),
              school,
              customerId,
              command.requestId(),
              RequestTrace.id());
          notifications.closeTodo(verified.tenantId(), "customer-followup:" + customerId);
          if (next != null) {
            var customer =
                sql.fetchOne(
                    "select name,owner_id from admissions.customer where id=? and school_id=?",
                    customerId,
                    school);
            var recipients = new java.util.LinkedHashSet<UUID>();
            recipients.add(verified.accountId());
            if (customer != null && customer.get("owner_id", UUID.class) != null)
              recipients.add(customer.get("owner_id", UUID.class));
            var customerName = customer == null ? "客户" : customer.get("name", String.class);
            notifications.publish(
                new BusinessNotice(
                    verified.tenantId(),
                    school,
                    verified.accountId(),
                    "CUSTOMER_FOLLOWUP_DUE",
                    "CUSTOMER_PHONE_READ",
                    "followup:" + id,
                    "客户回访提醒",
                    "{{customer}} · 计划回访 {{next_contact_on}}",
                    "CUSTOMER",
                    customerId,
                    "/customers?schoolId=" + school + "&customerId=" + customerId,
                    "customer-followup:" + customerId,
                    List.copyOf(recipients),
                    List.of(),
                    List.of(),
                    List.copyOf(recipients),
                    List.of(),
                    java.util.Map.of(
                        "customer",
                        customerName == null ? "客户" : customerName,
                        "next_contact_on",
                        next.toString())));
          }
          return view(row);
        });
  }

  private static LocalDate date(String input, boolean optional) {
    if (optional && (input == null || input.isBlank())) return null;
    try {
      if (input == null || !input.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
        throw new IllegalArgumentException("日期格式无效");
      var value = LocalDate.parse(input);
      if (value.getYear() < 1) throw new IllegalArgumentException("日期格式无效");
      return value;
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("日期格式无效");
    }
  }

  private Followup view(Record row) {
    var next = row.get("next_contact_on", LocalDate.class);
    return new Followup(
        row.get("id", UUID.class),
        row.get("customer_id", UUID.class),
        row.get("content", String.class),
        row.get("contact_outcome", String.class),
        row.get("duration_seconds", Integer.class),
        row.get("occurred_on", LocalDate.class).toString(),
        next == null ? null : next.toString(),
        row.get("created_at").toString());
  }
}
