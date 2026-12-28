package org.teraschool.admissions.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalTime;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.*;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/** 客户范围由本人和显式团队成员组成；同校公海仍由独立动作授权访问。 */
@Service
class CustomerService implements CustomerQueries, CustomerCommands, CustomerDuplicates {
  private record CustomerActionScope(UUID tenantId, UUID accountId, boolean tenantAdmin) {}

  private static final String SOURCE_COLUMNS =
      "source_category_id,(select c.name from admissions.source_category c "
          + "where c.tenant_id=admissions.customer.tenant_id and c.id=admissions.customer.source_category_id) as source_category_name";

  private static String sourceColumns(String customerAlias) {
    return customerAlias
        + ".source_category_id,(select c.name from admissions.source_category c where c.tenant_id="
        + customerAlias
        + ".tenant_id and c.id="
        + customerAlias
        + ".source_category_id) as source_category_name";
  }

  /** 列表与详情共用的客户类型、签约状态标签列；学校级字典优先于租户默认值。 */
  private static final String PROFILE_COLUMNS =
      ",customer.customer_type_code"
          + ",(select d.label from organization.dictionary_item d"
          + " where d.tenant_id=customer.tenant_id and d.dictionary_code='CUSTOMER_TYPE'"
          + " and d.item_code=customer.customer_type_code"
          + " and (d.school_id=customer.school_id or d.school_id is null)"
          + " order by d.school_id nulls last limit 1) as customer_type_label"
          + ",customer.student_status"
          + ",(select d.label from organization.dictionary_item d"
          + " where d.tenant_id=customer.tenant_id and d.dictionary_code='CUSTOMER_NO_SIGN_REASON'"
          + " and d.item_code=customer.no_sign_reason_code"
          + " and (d.school_id=customer.school_id or d.school_id is null)"
          + " order by d.school_id nulls last limit 1) as no_sign_reason_label"
          + ",customer.no_sign_reason_code"
          + ",customer.campaign_id"
          + ",(select campaign.name from admissions.marketing_campaign campaign"
          + " where campaign.tenant_id=customer.tenant_id and campaign.id=customer.campaign_id)"
          + " as campaign_name";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final OrganizationQueries organization;
  private final CustomerDuplicateLookup duplicateLookup;

  CustomerService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      OrganizationQueries organization,
      CustomerDuplicateLookup duplicateLookup) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.organization = organization;
    this.duplicateLookup = duplicateLookup;
  }

  @Override
  public CustomerCapabilities capabilities() {
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var names = schools.names(verified.readableSchoolIds());
          Set<UUID> phones;
          try {
            phones = actors.requireActionInTransaction("CUSTOMER_PHONE_READ").schools();
          } catch (AccessDeniedException denied) {
            phones = Set.of();
          }
          var phoneSchools = phones;
          Set<UUID> poolReadable;
          Set<UUID> poolManageable;
          try {
            poolReadable = actors.requireActionInTransaction("CUSTOMER_POOL_READ").schools();
          } catch (AccessDeniedException denied) {
            poolReadable = Set.of();
          }
          Set<UUID> assignmentManageable;
          try {
            assignmentManageable = actors.requireActionInTransaction("CUSTOMER_ASSIGN").schools();
          } catch (AccessDeniedException denied) {
            assignmentManageable = Set.of();
          }
          try {
            poolManageable = actors.requireActionInTransaction("CUSTOMER_POOL_MANAGE").schools();
          } catch (AccessDeniedException denied) {
            poolManageable = Set.of();
          }
          var poolReadSchools = poolReadable;
          var poolManageSchools = poolManageable;
          var assignmentSchools = assignmentManageable;
          Set<UUID> shares;
          try {
            shares = actors.requireActionInTransaction("CUSTOMER_SHARE_APPLY").schools();
          } catch (AccessDeniedException denied) {
            shares = Set.of();
          }
          var shareSchools = shares;
          var conversionSchools = studentAssignmentSchools();
          Set<UUID> recycleSchools;
          try {
            recycleSchools =
                actors.requireActionInTransaction("CUSTOMER_RECYCLE_POLICY_MANAGE").schools();
          } catch (AccessDeniedException denied) {
            recycleSchools = Set.of();
          }
          Set<UUID> duplicateOverrideSchools;
          try {
            duplicateOverrideSchools =
                actors.requireActionInTransaction("CUSTOMER_DUPLICATE_OVERRIDE").schools();
          } catch (AccessDeniedException denied) {
            duplicateOverrideSchools = Set.of();
          }
          var recycleScope = recycleSchools;
          var duplicateOverrideScope = duplicateOverrideSchools;
          return new CustomerCapabilities(
              verified.readableSchoolIds().stream()
                  .filter(names::containsKey)
                  .sorted(Comparator.comparing((UUID id) -> names.get(id)).thenComparing(id -> id))
                  .map(
                      id ->
                          new CustomerSchoolOption(
                              id,
                              names.get(id),
                              verified.maintainableSchoolIds().contains(id)
                                  && schools.require(id).active(),
                              phoneSchools.contains(id),
                              poolReadSchools.contains(id),
                              poolManageSchools.contains(id),
                              assignmentSchools.contains(id),
                              shareSchools.contains(id),
                              conversionSchools.contains(id)
                                  && verified.maintainableSchoolIds().contains(id)
                                  && schools.require(id).active(),
                              recycleScope.contains(id)
                                  && verified.maintainableSchoolIds().contains(id)
                                  && schools.require(id).active(),
                              duplicateOverrideScope.contains(id)))
                  .toList());
        });
  }

  @Override
  public StudentConversionPolicy studentConversionPolicy(UUID schoolId) {
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          requireCustomerSchoolMaintenance(verified, schoolId);
          return loadStudentConversionPolicy(schoolId);
        });
  }

  @Override
  public StudentConversionPolicy updateStudentConversionPolicy(
      UUID schoolId, UpdateStudentConversionPolicy command) {
    if (command == null
        || command.requestId() == null
        || command.inheritOwner() == null
        || command.expectedVersion() == null
        || command.expectedVersion() < 0) throw new IllegalArgumentException("需要请求身份、继承选项和有效版本");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("CUSTOMER");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
            requireCustomerSchoolMaintenance(verified, schoolId);
            if (!studentAssignmentSchools().contains(schoolId))
              throw new AccessDeniedException("无该校学员负责人分派权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var previous = loadStudentConversionPolicy(schoolId);
            if (previous.version() != command.expectedVersion())
              throw new CustomerConflict("VERSION_CONFLICT");
            if (previous.inheritOwner() == command.inheritOwner()) return previous;
            sql.execute(
                "insert into admissions.customer_conversion_policy(tenant_id,school_id,inherit_owner,version)"
                    + " values (?,?,?,1) on conflict(tenant_id,school_id) do update"
                    + " set inherit_owner=excluded.inherit_owner,version=admissions.customer_conversion_policy.version+1",
                verified.tenantId(),
                schoolId,
                command.inheritOwner());
            sql.execute(
                "insert into audit.customer_event(tenant_id,actor_id,school_id,request_id,action,detail,trace_id)"
                    + " values (?,?,?,?,'CONVERSION_POLICY_UPDATED',?,?)",
                verified.tenantId(),
                verified.accountId(),
                schoolId,
                command.requestId(),
                "inherit_owner=" + command.inheritOwner(),
                RequestTrace.id());
            return loadStudentConversionPolicy(schoolId);
          });
    }
  }

  private StudentConversionPolicy loadStudentConversionPolicy(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select inherit_owner,version from admissions.customer_conversion_policy where school_id=?",
            schoolId);
    return row == null
        ? new StudentConversionPolicy(false, 0)
        : new StudentConversionPolicy(
            row.get("inherit_owner", Boolean.class), row.get("version", Long.class));
  }

  private Set<UUID> studentAssignmentSchools() {
    try {
      return actors.requireActionInTransaction("STUDENT_ASSIGN").schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  private void requireCustomerSchoolMaintenance(ResourceScope scope, UUID schoolId) {
    if (schoolId == null || !scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户维护权限");
  }

  @Override
  public CustomerRecyclePolicy recyclePolicy(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("CUSTOMER");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户查看权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户查看权限");
          return loadRecyclePolicy(schoolId);
        });
  }

  @Override
  public CustomerRecyclePreview previewRecyclePolicy(
      UUID schoolId, RecyclePolicyPreviewCommand command) {
    if (schoolId == null || command == null) throw new IllegalArgumentException("需要学校和回收规则");
    if (command.inactivityDays() < 1 || command.inactivityDays() > 365)
      throw new IllegalArgumentException("未跟进回收天数须在 1 到 365 天之间");
    if (command.assignmentAgeDays() < 1 || command.assignmentAgeDays() > 365)
      throw new IllegalArgumentException("负责人分派回收天数须在 1 到 365 天之间");
    LocalTime cutoff;
    try {
      cutoff = LocalTime.parse(command.firstDayCutoff());
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("首次未联系截止时间格式应为 HH:mm");
    }
    var scope = actors.requireResourceScope("CUSTOMER");
    if (!scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户维护权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.maintainableSchoolIds().contains(schoolId)
              || !actors
                  .requireActionInTransaction("CUSTOMER_RECYCLE_POLICY_MANAGE")
                  .schools()
                  .contains(schoolId)) throw new AccessDeniedException("无该学校自动回收规则预览权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          if (!command.enabled()) return new CustomerRecyclePreview(0, List.of());

          var now = java.time.OffsetDateTime.now(java.time.ZoneId.of("Asia/Shanghai"));
          var today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
          var query =
              new StringBuilder(
                  "select id,name,normalized_phone,reason,count(*) over() as affected_count from ("
                      + "select c.id,c.name,c.normalized_phone,c.owner_assigned_at,case "
                      + "when c.owner_assigned_at<=?::timestamptz and not exists(select 1 from admissions.customer_followup f where f.customer_id=c.id and f.contact_outcome='CONTACTED' and f.occurred_on>?::date) then 'INACTIVITY' "
                      + "when ? and c.owner_assigned_at<=?::timestamptz then 'ASSIGNMENT_AGE' "
                      + "else 'FIRST_DAY_NO_CONTACT' end as reason "
                      + "from admissions.customer c where c.tenant_id=? and c.school_id=? and c.owner_id is not null "
                      + "and not c.in_pool and c.merged_into_id is null "
                      + "and not exists(select 1 from admissions.customer child where child.tenant_id=c.tenant_id and child.merged_into_id=c.id) "
                      + "and not exists(select 1 from admissions.customer_student_link l where l.tenant_id=c.tenant_id and l.customer_id=c.id) "
                      + "and ((c.owner_assigned_at<=?::timestamptz and not exists(select 1 from admissions.customer_followup f where f.customer_id=c.id and f.contact_outcome='CONTACTED' and f.occurred_on>?::date)) "
                      + "or (? and c.owner_assigned_at<=?::timestamptz) "
                      + "or (? and c.owner_id<>c.creator_id and (c.owner_assigned_at at time zone 'Asia/Shanghai')::date<=?::date "
                      + "and (((c.owner_assigned_at at time zone 'Asia/Shanghai')::date<?::date) "
                      + "or ((c.owner_assigned_at at time zone 'Asia/Shanghai')::date=?::date and ?)) "
                      + "and not exists(select 1 from admissions.customer_followup f where f.customer_id=c.id and f.contact_outcome='CONTACTED' and f.created_at>=c.owner_assigned_at)))");
          var bindings = new ArrayList<Object>();
          bindings.add(now.minusDays(command.inactivityDays()));
          bindings.add(today.minusDays(command.inactivityDays()));
          bindings.add(command.assignmentAgeEnabled());
          bindings.add(now.minusDays(command.assignmentAgeDays()));
          bindings.add(verified.tenantId());
          bindings.add(schoolId);
          bindings.add(now.minusDays(command.inactivityDays()));
          bindings.add(today.minusDays(command.inactivityDays()));
          bindings.add(command.assignmentAgeEnabled());
          bindings.add(now.minusDays(command.assignmentAgeDays()));
          bindings.add(command.firstDayNoContactEnabled());
          bindings.add(today);
          bindings.add(today);
          bindings.add(today);
          bindings.add(!now.toLocalTime().isBefore(cutoff));
          appendCustomerDataScope(query, bindings, verified, false, "c");
          query.append(") eligible order by owner_assigned_at,id limit 20");
          var rows = sql.fetch(query.toString(), bindings.toArray());
          if (rows.isEmpty()) return new CustomerRecyclePreview(0, List.of());
          var examples =
              rows.stream()
                  .map(
                      row ->
                          new CustomerRecyclePreviewCustomer(
                              row.get("id", UUID.class),
                              row.get("name", String.class),
                              masked(row.get("normalized_phone", String.class)),
                              recycleReason(row.get("reason", String.class))))
                  .toList();
          return new CustomerRecyclePreview(
              rows.getFirst().get("affected_count", Long.class).intValue(), examples);
        });
  }

  private static String recycleReason(String reason) {
    return switch (reason) {
      case "INACTIVITY" -> "超过未有效联系时限";
      case "ASSIGNMENT_AGE" -> "超过负责人持有时限";
      default -> "首日未有效联系";
    };
  }

  @Override
  public CustomerRecyclePolicy updateRecyclePolicy(
      UUID schoolId, UpdateCustomerRecyclePolicy command) {
    if (schoolId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要学校和请求身份");
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("策略版本无效");
    if (command.inactivityDays() < 1 || command.inactivityDays() > 365)
      throw new IllegalArgumentException("未跟进回收天数须在 1 到 365 天之间");
    if (command.assignmentAgeDays() < 1 || command.assignmentAgeDays() > 365)
      throw new IllegalArgumentException("负责人分派回收天数须在 1 到 365 天之间");
    if (command.reminderDays() < 0 || command.reminderDays() > 30)
      throw new IllegalArgumentException("回收提醒提前天数须在 0 到 30 天之间");
    LocalTime cutoff;
    try {
      cutoff = LocalTime.parse(command.firstDayCutoff());
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("首次未联系截止时间格式应为 HH:mm");
    }
    var reason = command.reason() == null ? null : command.reason().strip();
    if (reason == null || reason.isEmpty() || reason.length() > 40)
      throw new IllegalArgumentException("修改原因必填且不能超过 40 字");
    var fingerprint =
        fingerprint(
            "RECYCLE_POLICY",
            schoolId.toString(),
            Long.toString(command.expectedVersion()),
            Boolean.toString(command.enabled()),
            Integer.toString(command.inactivityDays()),
            Boolean.toString(command.assignmentAgeEnabled()),
            Integer.toString(command.assignmentAgeDays()),
            Boolean.toString(command.firstDayNoContactEnabled()),
            cutoff.toString(),
            Integer.toString(command.reminderDays()),
            reason);
    var scope = actors.requireResourceScope("CUSTOMER");
    if (!scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户维护权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户维护权限");
          if (!actors
              .requireActionInTransaction("CUSTOMER_RECYCLE_POLICY_MANAGE")
              .schools()
              .contains(schoolId)) throw new AccessDeniedException("无该学校自动回收规则维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能修改自动回收规则");
          var previous =
              sql.fetchOne(
                  "select fingerprint from admissions.customer_recycle_policy_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  verified.tenantId(),
                  verified.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            return loadRecyclePolicy(schoolId);
          }
          var current =
              sql.fetchOne(
                  "select version from admissions.customer_recycle_policy"
                      + " where tenant_id=? and school_id=? for update",
                  verified.tenantId(),
                  schoolId);
          long currentVersion = current == null ? 0 : current.get("version", Long.class);
          if (currentVersion != command.expectedVersion())
            throw new CustomerConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into admissions.customer_recycle_policy(tenant_id,school_id,enabled,inactivity_days,"
                  + "assignment_age_enabled,assignment_age_days,first_day_no_contact_enabled,first_day_cutoff,reminder_days,"
                  + "version,updated_by,updated_at) values (?,?,?,?,?,?,?,?,?,1,?,CURRENT_TIMESTAMP)"
                  + " on conflict (tenant_id,school_id) do update set enabled=excluded.enabled,"
                  + "inactivity_days=excluded.inactivity_days,assignment_age_enabled=excluded.assignment_age_enabled,"
                  + "assignment_age_days=excluded.assignment_age_days,"
                  + "first_day_no_contact_enabled=excluded.first_day_no_contact_enabled,"
                  + "first_day_cutoff=excluded.first_day_cutoff,reminder_days=excluded.reminder_days,"
                  + "version=admissions.customer_recycle_policy.version+1,"
                  + "updated_by=excluded.updated_by,updated_at=CURRENT_TIMESTAMP",
              verified.tenantId(),
              schoolId,
              command.enabled(),
              command.inactivityDays(),
              command.assignmentAgeEnabled(),
              command.assignmentAgeDays(),
              command.firstDayNoContactEnabled(),
              cutoff,
              command.reminderDays(),
              verified.accountId());
          var updated = loadRecyclePolicy(schoolId);
          sql.execute(
              "insert into admissions.customer_recycle_policy_request(tenant_id,actor_id,request_id,"
                  + "school_id,policy_version,fingerprint) values (?,?,?,?,?,?)",
              verified.tenantId(),
              verified.accountId(),
              command.requestId(),
              schoolId,
              updated.version(),
              fingerprint);
          sql.execute(
              "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,"
                  + "action,duplicate_confirmed,detail,trace_id) values (?,?,?,null,?,'RECYCLE_POLICY_UPDATED',false,?,?)",
              verified.tenantId(),
              verified.accountId(),
              schoolId,
              command.requestId(),
              "version=" + updated.version() + ";reason=" + reason,
              RequestTrace.id());
          return updated;
        });
  }

  private CustomerRecyclePolicy loadRecyclePolicy(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select enabled,inactivity_days,assignment_age_enabled,assignment_age_days,"
                + "first_day_no_contact_enabled,first_day_cutoff,reminder_days,version"
                + " from admissions.customer_recycle_policy where school_id=?",
            schoolId);
    if (row == null)
      return new CustomerRecyclePolicy(schoolId, false, 7, false, 15, false, "23:59", 2, 0);
    return new CustomerRecyclePolicy(
        schoolId,
        row.get("enabled", Boolean.class),
        row.get("inactivity_days", Integer.class),
        row.get("assignment_age_enabled", Boolean.class),
        row.get("assignment_age_days", Integer.class),
        row.get("first_day_no_contact_enabled", Boolean.class),
        row.get("first_day_cutoff", LocalTime.class).toString(),
        row.get("reminder_days", Integer.class),
        row.get("version", Long.class));
  }

  @Override
  public CustomerConsultPolicy consultPolicy(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("CUSTOMER");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户查看权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户查看权限");
          return loadConsultPolicy(schoolId);
        });
  }

  @Override
  public CustomerConsultPolicy updateConsultPolicy(
      UUID schoolId, UpdateCustomerConsultPolicy command) {
    if (schoolId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要学校和请求身份");
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("策略版本无效");
    if (command.effectiveSeconds() < 5 || command.effectiveSeconds() > 3600)
      throw new IllegalArgumentException("有效咨询通话时长须在 5 到 3600 秒之间");
    var scope = actors.requireResourceScope("CUSTOMER");
    if (!scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户维护权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户维护权限");
          if (!actors
              .requireActionInTransaction("CUSTOMER_RECYCLE_POLICY_MANAGE")
              .schools()
              .contains(schoolId)) throw new AccessDeniedException("无该学校有效咨询阈值维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能修改有效咨询阈值");
          var fingerprint =
              fingerprint(
                  "CONSULT_POLICY",
                  schoolId.toString(),
                  Long.toString(command.expectedVersion()),
                  Integer.toString(command.effectiveSeconds()));
          var previousRequest =
              sql.fetchOne(
                  "select fingerprint from admissions.customer_consult_policy_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  verified.tenantId(),
                  verified.accountId(),
                  command.requestId());
          if (previousRequest != null) {
            if (!fingerprint.equals(previousRequest.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            return loadConsultPolicy(schoolId);
          }
          var previous = loadConsultPolicy(schoolId);
          if (previous.version() != command.expectedVersion())
            throw new CustomerConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into admissions.customer_consult_policy(tenant_id,school_id,effective_seconds,"
                  + "version,updated_by,updated_at) values (?,?,?,1,?,CURRENT_TIMESTAMP)"
                  + " on conflict(tenant_id,school_id) do update"
                  + " set effective_seconds=excluded.effective_seconds,"
                  + "version=admissions.customer_consult_policy.version+1,"
                  + "updated_by=excluded.updated_by,updated_at=CURRENT_TIMESTAMP",
              verified.tenantId(),
              schoolId,
              command.effectiveSeconds(),
              verified.accountId());
          sql.execute(
              "insert into admissions.customer_consult_policy_request(tenant_id,actor_id,request_id,"
                  + "school_id,fingerprint) values (?,?,?,?,?)",
              verified.tenantId(),
              verified.accountId(),
              command.requestId(),
              schoolId,
              fingerprint);
          sql.execute(
              "insert into audit.customer_event(tenant_id,actor_id,school_id,request_id,action,detail,"
                  + "trace_id) values (?,?,?,?,'CONSULT_POLICY_UPDATED',?,?)",
              verified.tenantId(),
              verified.accountId(),
              schoolId,
              command.requestId(),
              "effective_seconds=" + command.effectiveSeconds(),
              RequestTrace.id());
          return loadConsultPolicy(schoolId);
        });
  }

  private CustomerConsultPolicy loadConsultPolicy(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select effective_seconds,version from admissions.customer_consult_policy"
                + " where school_id=?",
            schoolId);
    return row == null
        ? new CustomerConsultPolicy(schoolId, 30, 0)
        : new CustomerConsultPolicy(
            schoolId, row.get("effective_seconds", Integer.class), row.get("version", Long.class));
  }

  @Override
  public CustomerClaimPolicy claimPolicy(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireAction("CUSTOMER_RECYCLE_POLICY_MANAGE");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校客户认领规则查看权限");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("CUSTOMER_RECYCLE_POLICY_MANAGE");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校客户认领规则查看权限");
          return loadClaimPolicy(schoolId, actor.tenantId());
        });
  }

  @Override
  public CustomerClaimPolicy updateClaimPolicy(UUID schoolId, UpdateCustomerClaimPolicy command) {
    if (schoolId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要学校和请求身份");
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("策略版本无效");
    var mode = Objects.toString(command.mode(), "").strip();
    if (!List.of("DIRECT", "APPROVAL").contains(mode)) throw new IllegalArgumentException("认领方式无效");
    if (command.maxOwned() < 0
        || command.maxOwned() > 10000
        || command.dailyClaimLimit() < 0
        || command.dailyClaimLimit() > 10000)
      throw new IllegalArgumentException("认领上限须在 0 到 10000 之间");
    var requestedRoleIds =
        command.eligibleRoleIds() == null ? List.<UUID>of() : command.eligibleRoleIds();
    if (requestedRoleIds.size() > 200 || requestedRoleIds.stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("可认领岗位无效");
    var roleIds = requestedRoleIds.stream().distinct().sorted().toList();
    var reason = command.reason() == null ? null : command.reason().strip();
    if (reason == null || reason.isEmpty() || reason.length() > 40)
      throw new IllegalArgumentException("修改原因必填且不能超过 40 字");
    var fingerprintValues = new ArrayList<String>();
    fingerprintValues.add("CLAIM_POLICY");
    fingerprintValues.add(schoolId.toString());
    fingerprintValues.add(Long.toString(command.expectedVersion()));
    fingerprintValues.add(mode);
    fingerprintValues.add(Integer.toString(command.maxOwned()));
    fingerprintValues.add(Integer.toString(command.dailyClaimLimit()));
    roleIds.forEach(roleId -> fingerprintValues.add(roleId.toString()));
    fingerprintValues.add(reason);
    var digest = fingerprint(fingerprintValues.toArray(String[]::new));
    var actor = actors.requireResourceScope("CUSTOMER");
    if (!actor.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户维护权限");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户维护权限");
          if (!actors
              .requireActionInTransaction("CUSTOMER_RECYCLE_POLICY_MANAGE")
              .schools()
              .contains(schoolId)) throw new AccessDeniedException("无该学校客户认领规则维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能修改客户认领规则");
          if (!roleIds.isEmpty()) {
            var marks = String.join(",", Collections.nCopies(roleIds.size(), "?"));
            var bindings = new ArrayList<Object>();
            bindings.add(actor.tenantId());
            bindings.addAll(roleIds);
            long available =
                sql.fetchOne(
                        "select count(*) as count from identity.permission_role where tenant_id=? and active and id in ("
                            + marks
                            + ")",
                        bindings.toArray())
                    .get("count", Long.class);
            if (available != roleIds.size()) throw new CustomerConflict("CLAIM_ROLE_UNAVAILABLE");
          }
          var previous =
              sql.fetchOne(
                  "select fingerprint from admissions.customer_claim_policy_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!digest.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            return loadClaimPolicy(schoolId, actor.tenantId());
          }
          var current =
              sql.fetchOne(
                  "select version from admissions.customer_claim_policy where tenant_id=? and school_id=? for update",
                  actor.tenantId(),
                  schoolId);
          long currentVersion = current == null ? 0 : current.get("version", Long.class);
          if (currentVersion != command.expectedVersion())
            throw new CustomerConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into admissions.customer_claim_policy(tenant_id,school_id,mode,max_owned,daily_claim_limit,version,updated_by,updated_at) values (?,?,?,?,?,1,?,CURRENT_TIMESTAMP)"
                  + " on conflict (tenant_id,school_id) do update set mode=excluded.mode,max_owned=excluded.max_owned,daily_claim_limit=excluded.daily_claim_limit,version=admissions.customer_claim_policy.version+1,updated_by=excluded.updated_by,updated_at=CURRENT_TIMESTAMP",
              actor.tenantId(),
              schoolId,
              mode,
              command.maxOwned(),
              command.dailyClaimLimit(),
              actor.accountId());
          sql.execute(
              "delete from admissions.customer_claim_role where tenant_id=? and school_id=?",
              actor.tenantId(),
              schoolId);
          for (var roleId : roleIds)
            sql.execute(
                "insert into admissions.customer_claim_role(tenant_id,school_id,role_id) values (?,?,?)",
                actor.tenantId(),
                schoolId,
                roleId);
          var updated = loadClaimPolicy(schoolId, actor.tenantId());
          sql.execute(
              "insert into admissions.customer_claim_policy_request(tenant_id,actor_id,request_id,school_id,policy_version,fingerprint) values (?,?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              schoolId,
              updated.version(),
              digest);
          sql.execute(
              "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,duplicate_confirmed,detail,trace_id) values (?,?,?,null,?,'CLAIM_POLICY_UPDATED',false,?,?)",
              actor.tenantId(),
              actor.accountId(),
              schoolId,
              command.requestId(),
              "version=" + updated.version() + ";reason=" + reason,
              RequestTrace.id());
          return updated;
        });
  }

  private CustomerClaimPolicy loadClaimPolicy(UUID schoolId, UUID tenantId) {
    var row =
        sql.fetchOne(
            "select mode,max_owned,daily_claim_limit,version from admissions.customer_claim_policy where school_id=?",
            schoolId);
    var availableRoles =
        sql.fetch(
                "select id,name from identity.permission_role where tenant_id=? and active order by name,id",
                tenantId)
            .map(
                role ->
                    new CustomerClaimPolicy.Role(
                        role.get("id", UUID.class), role.get("name", String.class)));
    var eligibleRoleIds =
        sql.fetch(
                "select role_id from admissions.customer_claim_role where school_id=? order by role_id",
                schoolId)
            .map(role -> role.get("role_id", UUID.class));
    return new CustomerClaimPolicy(
        schoolId,
        row == null ? "DIRECT" : row.get("mode", String.class),
        availableRoles,
        eligibleRoleIds,
        row == null ? 0 : row.get("max_owned", Integer.class),
        row == null ? 0 : row.get("daily_claim_limit", Integer.class),
        row == null ? 0 : row.get("version", Long.class));
  }

  private ClaimRules loadClaimRules(UUID schoolId) {
    var row =
        sql.fetchOne(
            "select mode,max_owned,daily_claim_limit from admissions.customer_claim_policy where school_id=?",
            schoolId);
    var roles =
        sql.fetch(
                "select role_id from admissions.customer_claim_role where school_id=? order by role_id",
                schoolId)
            .map(role -> role.get("role_id", UUID.class));
    return new ClaimRules(
        row == null ? "DIRECT" : row.get("mode", String.class),
        roles,
        row == null ? 0 : row.get("max_owned", Integer.class),
        row == null ? 0 : row.get("daily_claim_limit", Integer.class));
  }

  private record ClaimRules(
      String mode, List<UUID> eligibleRoleIds, int maxOwned, int dailyLimit) {}

  @Override
  public CustomerPage list(
      UUID schoolId,
      int page,
      int size,
      UUID channelId,
      UUID sourceCategoryId,
      Boolean effectiveConsult) {
    if (schoolId == null || page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("学校或分页无效");
    var scope = actors.requireResourceScope("CUSTOMER");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户查看权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户查看权限");
          requireChannelFilterAccess(schoolId, channelId);
          var showChannel = canReadChannel(schoolId);
          var owners = ownerAccounts(verified, schoolId, false);
          var rows =
              customerRows(
                  verified,
                  schoolId,
                  owners,
                  false,
                  channelId,
                  sourceCategoryId,
                  effectiveConsult,
                  size,
                  page,
                  null);
          return new CustomerPage(
              rows.stream()
                  .limit(size)
                  .map(
                      row ->
                          view(
                              row,
                              showChannel,
                              verified.accountId().equals(row.get("owner_id", UUID.class))))
                  .toList(),
              page,
              size,
              rows.size() > size);
        });
  }

  @Override
  public CustomerPage pool(
      UUID schoolId, int page, int size, UUID channelId, UUID sourceCategoryId) {
    if (schoolId == null || page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("学校或分页无效");
    var pool = actors.requireAction("CUSTOMER_POOL_READ");
    if (!pool.schools().contains(schoolId)) throw new AccessDeniedException("无该学校公海客户查看权限");
    return tx.execute(
        pool.tenantId(),
        () -> {
          schools.lockTenant(pool.tenantId());
          var verified = actors.requireActionInTransaction("CUSTOMER_POOL_READ");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校公海客户查看权限");
          requireChannelFilterAccess(schoolId, channelId);
          var showChannel = canReadChannel(schoolId);
          var rows =
              customerRows(
                  null,
                  schoolId,
                  Set.of(),
                  true,
                  channelId,
                  sourceCategoryId,
                  null,
                  size,
                  page,
                  new CustomerActionScope(
                      verified.tenantId(),
                      verified.accountId(),
                      actors.permissions().tenantAdmin()));
          return new CustomerPage(
              rows.stream().limit(size).map(row -> view(row, showChannel)).toList(),
              page,
              size,
              rows.size() > size);
        });
  }

  private void requireChannelFilterAccess(UUID schoolId, UUID channelId) {
    if (channelId == null) return;
    var channelScope = actors.requireResourceScopeInTransaction("CHANNEL");
    if (!channelScope.readableSchoolIds().contains(schoolId)
        || !actors.requireChannelEntityScopeInTransaction(schoolId, false).allows(channelId))
      throw new AccessDeniedException("渠道组合筛选需要该学校渠道查看权限");
  }

  private List<Record> customerRows(
      ResourceScope scope,
      UUID schoolId,
      Set<UUID> ownerIds,
      boolean inPool,
      UUID channelId,
      UUID sourceCategoryId,
      Boolean effectiveConsult,
      int size,
      int page,
      CustomerActionScope poolScope) {
    var query =
        new StringBuilder(
            "select id,school_id,owner_id,name,normalized_phone,channel_id,"
                + sourceColumns("customer")
                + PROFILE_COLUMNS
                + ",effective_consult_at,version from admissions.customer customer"
                + " where school_id=? and in_pool=? and merged_into_id is null");
    var bindings = new ArrayList<Object>();
    bindings.add(schoolId);
    bindings.add(inPool);
    if (!inPool) {
      // 负责人可见范围与共享只读范围取并集：共享不改变负责人，只让被共享人能看到该客户。
      var visible = new StringBuilder();
      var visibleBindings = new ArrayList<Object>();
      if (!ownerIds.isEmpty()) {
        visible.append("owner_id in (");
        visible.append(String.join(",", Collections.nCopies(ownerIds.size(), "?")));
        visible.append(')');
        visibleBindings.addAll(ownerIds);
        appendCustomerDataScope(visible, visibleBindings, scope, false, "customer");
      } else {
        visible.append("false");
      }
      // 复用列表原有负责人和来源条件，区分独立可见与仅依靠限时共享可见。
      query.insert("select ".length(), "(" + visible + ") is not true as shared_only,");
      bindings.addAll(0, visibleBindings);
      visible.insert(0, " and (").append(" or ");
      visible.append(
          "exists(select 1 from admissions.customer_share share where share.tenant_id=?"
              + " and share.customer_id=customer.id and share.employee_id=? and share.revoked_at is null"
              + " and (share.expires_at is null"
              + " or share.expires_at>=(now() at time zone 'Asia/Shanghai')::date))");
      visibleBindings.add(scope.tenantId());
      visibleBindings.add(scope.accountId());
      visible.append(')');
      query.append(visible);
      bindings.addAll(visibleBindings);
    } else if (poolScope != null) {
      appendCustomerActionSourceScope(
          query, bindings, "customer", poolScope, "CUSTOMER_POOL_READ", false);
    }
    if (channelId != null) {
      query.append(" and channel_id=?");
      bindings.add(channelId);
    }
    if (sourceCategoryId != null) {
      query.append(" and source_category_id=?");
      bindings.add(sourceCategoryId);
    }
    if (effectiveConsult != null) {
      query.append(
          effectiveConsult
              ? " and effective_consult_at is not null"
              : " and effective_consult_at is null");
    }
    query.append(inPool ? " order by created_at,id" : " order by created_at desc,id");
    query.append(" limit ? offset ?");
    bindings.add(size + 1);
    bindings.add((long) page * size);
    return sql.fetch(query.toString(), bindings.toArray());
  }

  private void appendCustomerActionSourceScope(
      StringBuilder query,
      List<Object> bindings,
      String customerAlias,
      CustomerActionScope scope,
      String poolAction,
      boolean maintenance) {
    if (scope.tenantAdmin()) return;
    query.append(" and (");
    query.append(
        "exists(select 1 from identity.active_account_permission direct_rule where direct_rule.tenant_id=? "
            + "and direct_rule.account_id=? and direct_rule.school_id=");
    query
        .append(customerAlias)
        .append(".school_id and direct_rule.action=? and direct_rule.effect='ALLOW')");
    bindings.add(scope.tenantId());
    bindings.add(scope.accountId());
    bindings.add(poolAction);
    query.append(" or exists(select 1 from identity.account_role assignment ");
    query.append(
        "join identity.permission_role role on role.tenant_id=assignment.tenant_id "
            + "and role.id=assignment.role_id and role.active ");
    query.append(
        "join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id "
            + "and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW' ");
    query.append(
        "where assignment.tenant_id=? and assignment.account_id=? and assignment.school_id=");
    query.append(customerAlias).append(".school_id and ");
    query.append(customerRoleSourceScopePredicate("assignment", customerAlias, maintenance));
    query.append(')');
    bindings.add(poolAction);
    bindings.add(scope.tenantId());
    bindings.add(scope.accountId());
    query.append(')');
  }

  /** 公海客户可见范围与公海列表同一口径，供统计等只读汇总复用。 */
  void appendPoolCustomerScope(
      StringBuilder query,
      List<Object> bindings,
      String customerAlias,
      ResourceScope scope,
      String action) {
    appendCustomerActionSourceScope(
        query,
        bindings,
        customerAlias,
        new CustomerActionScope(scope.tenantId(), scope.accountId(), scope.tenantAdmin()),
        action,
        false);
  }

  private boolean customerActionSourceScopeAllows(
      CustomerActionScope scope,
      UUID schoolId,
      UUID sourceCategoryId,
      UUID channelId,
      String poolAction,
      boolean maintenance) {
    if (scope.tenantAdmin()) return true;
    if (sql.fetchExists(
        sql.selectOne()
            .from("identity.active_account_permission")
            .where(
                "tenant_id=? and account_id=? and school_id=? and action=? and effect='ALLOW'",
                scope.tenantId(),
                scope.accountId(),
                schoolId,
                poolAction))) return true;
    var allowed =
        sql.fetchOne(
            "select exists(select 1 from (select ?::uuid as school_id,?::uuid as source_category_id,?::uuid as channel_id) target_customer "
                + "where exists(select 1 from identity.account_role assignment "
                + "join identity.permission_role role on role.tenant_id=assignment.tenant_id "
                + "and role.id=assignment.role_id and role.active "
                + "join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id "
                + "and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW' "
                + "where assignment.tenant_id=? and assignment.account_id=? and assignment.school_id=target_customer.school_id and "
                + customerRoleSourceScopePredicate("assignment", "target_customer", maintenance)
                + ")) as allowed",
            schoolId,
            sourceCategoryId,
            channelId,
            poolAction,
            scope.tenantId(),
            scope.accountId());
    return allowed != null && Boolean.TRUE.equals(allowed.get("allowed", Boolean.class));
  }

  @Override
  public List<UUID> readableSourceCategoryIds(UUID schoolId, List<UUID> categoryIds) {
    if (schoolId == null || categoryIds == null || categoryIds.size() > 5000)
      throw new IllegalArgumentException("学校或来源分类范围无效");
    if (categoryIds.stream().anyMatch(Objects::isNull)
        || new HashSet<>(categoryIds).size() != categoryIds.size())
      throw new IllegalArgumentException("来源分类缺失或重复");
    if (categoryIds.isEmpty()) return List.of();
    var scope = actors.requireResourceScope("CUSTOMER");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户来源查看权限");
    var requested = List.copyOf(categoryIds);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户来源查看权限");
          if (verified.tenantAdmin()
              || sql.fetchExists(
                  sql.selectOne()
                      .from("identity.active_account_permission")
                      .where(
                          "tenant_id=? and account_id=? and school_id=? and action='CUSTOMER_READ' and effect='ALLOW'",
                          verified.tenantId(),
                          verified.accountId(),
                          schoolId))) return requested;
          String values =
              String.join(",", Collections.nCopies(requested.size(), "(?::uuid,?::uuid,?::uuid)"));
          var bindings = new ArrayList<Object>(requested.size() * 3 + 2);
          for (var categoryId : requested) {
            bindings.add(verified.accountId());
            bindings.add(schoolId);
            bindings.add(categoryId);
          }
          bindings.add(verified.tenantId());
          bindings.add(verified.accountId());
          return sql.fetch(
                  "select target_customer.source_category_id from (values "
                      + values
                      + ") as target_customer(owner_id,school_id,source_category_id) where "
                      + customerRoleDataScopePredicate("target_customer", false, false),
                  bindings.toArray())
              .map(row -> row.get("source_category_id", UUID.class));
        });
  }

  @Override
  public boolean canAccessWithinCurrentScope(
      UUID schoolId, UUID ownerId, UUID sourceCategoryId, UUID channelId, boolean maintenance) {
    if (schoolId == null || ownerId == null) return false;
    var scope = actors.requireResourceScopeInTransaction("CUSTOMER");
    if (!scope.readableSchoolIds().contains(schoolId)
        || (maintenance && !scope.maintainableSchoolIds().contains(schoolId))) return false;
    return ownerAccounts(scope, schoolId, maintenance).contains(ownerId)
        && customerDataScopeAllows(
            scope, schoolId, ownerId, sourceCategoryId, channelId, maintenance);
  }

  @Override
  public boolean canReassignAllCustomersWithinCurrentScope(
      UUID sourceCategoryId, UUID targetCategoryId) {
    if (sourceCategoryId == null || targetCategoryId == null) return false;
    var scope = actors.requireResourceScopeInTransaction("CUSTOMER");
    if (scope.tenantAdmin())
      return !sql.fetchExists(
          sql.selectOne()
              .from("admissions.customer")
              .where(
                  "tenant_id=? and source_category_id=? and owner_id<>?",
                  scope.tenantId(),
                  sourceCategoryId,
                  scope.accountId()));
    String directScope =
        "(customer.owner_id=? and exists(select 1 from identity.active_account_permission direct_rule "
            + "where direct_rule.tenant_id=? and direct_rule.account_id=? "
            + "and direct_rule.school_id=customer.school_id "
            + "and direct_rule.action='CUSTOMER_MAINTAIN' and direct_rule.effect='ALLOW'))";
    var sqlText =
        "select exists(select 1 from admissions.customer customer "
            + "cross join lateral (select customer.owner_id,customer.school_id,?::uuid as source_category_id,customer.channel_id) target_customer "
            + "where customer.tenant_id=? and customer.source_category_id=? and not ("
            + directScope
            + " or ("
            + customerRoleDataScopePredicate("customer", true)
            + " and "
            + customerRoleDataScopePredicate("target_customer", true)
            + "))) as outside_scope";
    var result =
        sql.fetchOne(
            sqlText,
            targetCategoryId,
            scope.tenantId(),
            sourceCategoryId,
            scope.accountId(),
            scope.tenantId(),
            scope.accountId(),
            scope.tenantId(),
            scope.accountId(),
            scope.tenantId(),
            scope.accountId());
    return result != null && !Boolean.TRUE.equals(result.get("outside_scope", Boolean.class));
  }

  void appendCustomerDataScope(
      StringBuilder query,
      List<Object> bindings,
      ResourceScope scope,
      boolean maintenance,
      String customerAlias) {
    query.append(" and (");
    String action = maintenance ? "CUSTOMER_MAINTAIN" : "CUSTOMER_READ";
    if (scope.tenantAdmin()) {
      query.append(customerAlias).append(".owner_id=?");
      bindings.add(scope.accountId());
    } else {
      query
          .append("(")
          .append(customerAlias)
          .append(
              ".owner_id=? and exists(select 1 from identity.active_account_permission direct_rule")
          .append(" where direct_rule.tenant_id=? and direct_rule.account_id=?")
          .append(" and direct_rule.school_id=")
          .append(customerAlias)
          .append(".school_id and direct_rule.action='")
          .append(action)
          .append("' and direct_rule.effect='ALLOW'))");
      bindings.add(scope.accountId());
      bindings.add(scope.tenantId());
      bindings.add(scope.accountId());
    }
    query.append(" or ").append(customerRoleDataScopePredicate(customerAlias, maintenance));
    bindings.add(scope.tenantId());
    bindings.add(scope.accountId());
    query.append(')');
  }

  private String customerRoleDataScopePredicate(String customerAlias, boolean maintenance) {
    return customerRoleDataScopePredicate(customerAlias, maintenance, true);
  }

  private String customerRoleDataScopePredicate(
      String customerAlias, boolean maintenance, boolean includeChannelScope) {
    String access = maintenance ? "MAINTAIN" : "READ";
    String action = maintenance ? "CUSTOMER_MAINTAIN" : "CUSTOMER_READ";
    String sourceFilter =
        customerRoleSourceScopePredicate(
            "assignment", customerAlias, maintenance, includeChannelScope);
    return "exists(select 1 from identity.account_role assignment "
        + "join identity.permission_role role on role.tenant_id=assignment.tenant_id "
        + "and role.id=assignment.role_id and role.active "
        + "join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id "
        + "and grant_rule.role_id=role.id and grant_rule.action='"
        + action
        + "' and grant_rule.effect='ALLOW' "
        + "join lateral (select assignment.account_id as account_id union "
        + "select employee.account_id from organization.employee employee "
        + "where employee.tenant_id=assignment.tenant_id and employee.school_id=assignment.school_id "
        + "and not exists(select 1 from identity.role_team_scope configured_team "
        + "where configured_team.tenant_id=assignment.tenant_id and configured_team.role_id=assignment.role_id "
        + "and configured_team.school_id=assignment.school_id and configured_team.resource_kind='CUSTOMER' "
        + "and configured_team.access_level='"
        + access
        + "') and exists(select 1 from identity.role_department_scope configured_department "
        + "where configured_department.tenant_id=assignment.tenant_id and configured_department.role_id=assignment.role_id "
        + "and configured_department.school_id=assignment.school_id and configured_department.resource_kind='CUSTOMER' "
        + "and configured_department.access_level='"
        + access
        + "') union select team.member_account_id from identity.role_team_member team "
        + "where team.tenant_id=assignment.tenant_id and team.role_id=assignment.role_id "
        + "and team.school_id=assignment.school_id and team.resource_kind='CUSTOMER' "
        + "and team.access_level='"
        + access
        + "') candidate on candidate.account_id="
        + customerAlias
        + ".owner_id where assignment.tenant_id=? and assignment.account_id=? "
        + "and assignment.school_id="
        + customerAlias
        + ".school_id and (not exists(select 1 from identity.role_department_scope configured "
        + "where configured.tenant_id=assignment.tenant_id and configured.role_id=assignment.role_id "
        + "and configured.school_id=assignment.school_id and configured.resource_kind='CUSTOMER' "
        + "and configured.access_level='"
        + access
        + "') or exists(select 1 from identity.role_department_scope configured "
        + "where configured.tenant_id=assignment.tenant_id and configured.role_id=assignment.role_id "
        + "and configured.school_id=assignment.school_id and configured.resource_kind='CUSTOMER' "
        + "and configured.access_level='"
        + access
        + "' and exists(select 1 from organization.employee employee where employee.tenant_id=assignment.tenant_id "
        + "and employee.school_id=assignment.school_id and employee.account_id=candidate.account_id and ("
        + "(configured.scope_mode='ALL_CURRENT_AND_FUTURE' and employee.department_id is not null) "
        + "or exists(select 1 from identity.role_department_member member where member.tenant_id=configured.tenant_id "
        + "and member.role_id=configured.role_id and member.school_id=configured.school_id "
        + "and member.resource_kind=configured.resource_kind and member.access_level=configured.access_level "
        + "and (member.department_id=employee.department_id or (member.include_subdepartments and exists("
        + "with recursive ancestors(id,parent_id) as (select unit.id,unit.parent_id from organization.unit unit "
        + "where unit.tenant_id=configured.tenant_id and unit.id=employee.department_id "
        + "and unit.school_id=assignment.school_id and unit.kind='DEPARTMENT' union "
        + "select parent.id,parent.parent_id from organization.unit parent join ancestors child on child.parent_id=parent.id "
        + "where parent.tenant_id=configured.tenant_id and parent.school_id=assignment.school_id "
        + "and parent.kind='DEPARTMENT') select 1 from ancestors where ancestors.id=member.department_id)))))))) "
        + "and "
        + sourceFilter
        + ")";
  }

  private String customerRoleSourceScopePredicate(
      String assignmentAlias, String customerAlias, boolean maintenance) {
    return customerRoleSourceScopePredicate(assignmentAlias, customerAlias, maintenance, true);
  }

  private String customerRoleSourceScopePredicate(
      String assignmentAlias,
      String customerAlias,
      boolean maintenance,
      boolean includeChannelScope) {
    var sourceAccess = maintenance ? List.of("READ", "MAINTAIN") : List.of("READ");
    return sourceAccess.stream()
            .map(
                level ->
                    "(not exists(select 1 from identity.role_customer_source_scope configured_source "
                        + "where configured_source.tenant_id="
                        + assignmentAlias
                        + ".tenant_id "
                        + "and configured_source.role_id="
                        + assignmentAlias
                        + ".role_id "
                        + "and configured_source.school_id="
                        + assignmentAlias
                        + ".school_id "
                        + "and configured_source.access_level='"
                        + level
                        + "') or exists(select 1 from identity.role_customer_source_scope configured_source "
                        + "where configured_source.tenant_id="
                        + assignmentAlias
                        + ".tenant_id "
                        + "and configured_source.role_id="
                        + assignmentAlias
                        + ".role_id "
                        + "and configured_source.school_id="
                        + assignmentAlias
                        + ".school_id "
                        + "and configured_source.access_level='"
                        + level
                        + "' and (configured_source.scope_mode='ALL_AVAILABLE' "
                        + "or ("
                        + customerAlias
                        + ".source_category_id is null and configured_source.include_uncategorized) "
                        + "or exists(select 1 from identity.role_customer_source_member source_member "
                        + "where source_member.tenant_id=configured_source.tenant_id "
                        + "and source_member.role_id=configured_source.role_id "
                        + "and source_member.school_id=configured_source.school_id "
                        + "and source_member.access_level=configured_source.access_level "
                        + "and source_member.category_id="
                        + customerAlias
                        + ".source_category_id))))")
            .reduce((left, right) -> left + " and " + right)
            .orElse("true")
        + (includeChannelScope
            ? " and "
                + customerRoleChannelScopePredicate(assignmentAlias, customerAlias, maintenance)
            : "");
  }

  /** 角色配置的渠道范围与客户来源范围、团队范围按同一角色交集执行。 */
  private String customerRoleChannelScopePredicate(
      String assignmentAlias, String customerAlias, boolean maintenance) {
    var accessLevels = maintenance ? List.of("READ", "MAINTAIN") : List.of("READ");
    return accessLevels.stream()
        .map(
            level ->
                "(not exists(select 1 from identity.role_channel_scope configured_channel "
                    + "where configured_channel.tenant_id="
                    + assignmentAlias
                    + ".tenant_id and configured_channel.role_id="
                    + assignmentAlias
                    + ".role_id and configured_channel.school_id="
                    + assignmentAlias
                    + ".school_id and configured_channel.access_level='"
                    + level
                    + "') or exists(select 1 from identity.role_channel_scope configured_channel "
                    + "where configured_channel.tenant_id="
                    + assignmentAlias
                    + ".tenant_id and configured_channel.role_id="
                    + assignmentAlias
                    + ".role_id and configured_channel.school_id="
                    + assignmentAlias
                    + ".school_id and configured_channel.access_level='"
                    + level
                    + "' and (configured_channel.scope_mode='ALL_AVAILABLE' or exists("
                    + "select 1 from identity.role_channel_member channel_member where channel_member.tenant_id=configured_channel.tenant_id "
                    + "and channel_member.role_id=configured_channel.role_id and channel_member.school_id=configured_channel.school_id "
                    + "and channel_member.access_level=configured_channel.access_level and channel_member.channel_id="
                    + customerAlias
                    + ".channel_id))))")
        .reduce((left, right) -> left + " and " + right)
        .orElse("true");
  }

  @Override
  public List<CustomerAssignee> assignableEmployees(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return organization.customerAssignmentOptions(schoolId).stream()
        .map(option -> new CustomerAssignee(option.accountId(), option.name()))
        .toList();
  }

  @Override
  public DuplicateCheck check(UUID schoolId, String phoneValue) {
    if (schoolId == null) throw new IllegalArgumentException("学校无效");
    var normalized = DuplicatePhoneNormalizer.normalize(phone(phoneValue));
    var scope = actors.requireResourceScope("CUSTOMER");
    var action = actors.requireAction("CUSTOMER_PHONE_READ");
    if (!scope.maintainableSchoolIds().contains(schoolId) || !action.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校客户判重权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.maintainableSchoolIds().contains(schoolId)
              || !actors
                  .requireActionInTransaction("CUSTOMER_PHONE_READ")
                  .schools()
                  .contains(schoolId)) throw new AccessDeniedException("无该学校客户判重权限");
          return new DuplicateCheck(duplicateLookup.scope(scope.tenantId(), schoolId, normalized));
        });
  }

  private Set<UUID> reviewTeam(ResourceScope scope, UUID school) {
    if (!scope.maintainableSchoolIds().contains(school)) return Set.of();
    try {
      if (actors.requireActionInTransaction("CUSTOMER_ASSIGN").schools().contains(school))
        return ownerAccounts(scope, school, true);
    } catch (AccessDeniedException ignored) {
      return Set.of();
    }
    return Set.of();
  }

  private DuplicateReviewView reviewView(Record r, UUID actor, Set<UUID> team) {
    var applicant = r.get("applicant", UUID.class);
    var mine = actor.equals(applicant);
    return new DuplicateReviewView(
        r.get("id", UUID.class),
        r.get("school_id", UUID.class),
        applicant,
        r.get("name", String.class),
        r.get("masked_phone", String.class),
        r.get("reason", String.class),
        r.get("status", String.class),
        r.get("reviewer", UUID.class),
        r.get("decision_note", String.class),
        Objects.toString(r.get("created_at"), null),
        Objects.toString(r.get("decided_at"), null),
        Objects.toString(r.get("finished_at"), null),
        r.get("customer_id", UUID.class),
        r.get("batch_id", UUID.class),
        r.get("row_no", Integer.class),
        mine,
        !mine && team.contains(applicant) && "PENDING".equals(r.get("status")));
  }

  @Override
  public List<DuplicateReviewView> duplicateReviews(UUID school) {
    var actor = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var scope = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!scope.readableSchoolIds().contains(school) || !schools.require(school).active())
            throw new AccessDeniedException("无本校客户例外查询权限");
          var team = reviewTeam(scope, school);
          return sql
              .fetch(
                  "select id,school_id,applicant,name,masked_phone,reason,status,reviewer,decision_note,created_at,decided_at,finished_at,customer_id,batch_id,row_no from admissions.duplicate_review where school_id=? order by created_at desc,id",
                  school)
              .stream()
              .filter(
                  r ->
                      scope.accountId().equals(r.get("applicant"))
                          || team.contains(r.get("applicant", UUID.class)))
              .map(r -> reviewView(r, scope.accountId(), team))
              .toList();
        });
  }

  private String duplicateMatches(UUID school, String normalized) {
    return fingerprint(
        sql.fetch(
                "select id from admissions.customer where school_id=? and normalized_phone=? order by id",
                school,
                normalized)
            .getValues(0, UUID.class)
            .toString());
  }

  @Override
  public DuplicateReviewView handleDuplicateReview(UUID id, DuplicateReviewDecision decision) {
    if (id == null || decision == null || decision.action() == null)
      throw new IllegalArgumentException("需要例外申请与处理动作");
    var actor = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var scope = actors.requireResourceScopeInTransaction("CUSTOMER");
          var row =
              sql.fetchOne("select * from admissions.duplicate_review where id=? for update", id);
          if (row == null) throw new AccessDeniedException("无权处理该申请");
          var school = row.get("school_id", UUID.class);
          var applicant = row.get("applicant", UUID.class);
          var status = row.get("status", String.class);
          var mine = scope.accountId().equals(applicant);
          if (!scope.maintainableSchoolIds().contains(school) || !schools.require(school).active())
            throw new AccessDeniedException("无本校客户管理权限");
          var team = reviewTeam(scope, school);
          switch (decision.action()) {
            case "APPROVE", "REJECT" -> {
              if (mine || !team.contains(applicant))
                throw new AccessDeniedException("须由本校管理范围内的其他主管审批");
              var note = cleanDuplicateOverrideReason(decision.note());
              if (note == null) throw new IllegalArgumentException("请填写审批意见");
              if (!"PENDING".equals(status)) throw new CustomerConflict("DUPLICATE_REVIEW_CLOSED");
              boolean approve = "APPROVE".equals(decision.action());
              if (approve
                  && !row.get("matches")
                      .equals(
                          duplicateMatches(
                              school,
                              DuplicatePhoneNormalizer.normalize(row.get("phone", String.class)))))
                throw new CustomerConflict("DUPLICATE_REVIEW_CHANGED");
              sql.execute(
                  "update admissions.duplicate_review set status=?,reviewer=?,decision_note=?,decided_at=clock_timestamp(),phone=case when ? then phone else null end,finished_at=case when ? then null else clock_timestamp() end where id=?",
                  approve ? "APPROVED" : "REJECTED",
                  scope.accountId(),
                  note,
                  approve,
                  approve,
                  id);
            }
            case "WITHDRAW", "EXECUTE" -> {
              if (!mine) throw new AccessDeniedException("须由原申请人操作");
              if ("EXECUTE".equals(decision.action()) && "CREATED".equals(status))
                return reviewView(row, scope.accountId(), team);
              if (!Set.of("PENDING", "APPROVED").contains(status))
                throw new CustomerConflict("DUPLICATE_REVIEW_CLOSED");
              var input =
                  new CustomerCreate(
                      row.get("request_id", UUID.class),
                      school,
                      row.get("name", String.class),
                      row.get("phone", String.class),
                      row.get("channel_id", UUID.class),
                      row.get("category_id", UUID.class),
                      id,
                      row.get("reason", String.class),
                      row.get("campaign_id", UUID.class));
              if ("WITHDRAW".equals(decision.action())) cancel(input);
              else {
                if (!"APPROVED".equals(status))
                  throw new CustomerConflict("DUPLICATE_REVIEW_REQUIRED");
                if (!"CREATED".equals(create(input).status()))
                  throw new CustomerConflict("DUPLICATE_REVIEW_CHANGED");
              }
            }
            default -> throw new IllegalArgumentException("不支持的例外审批操作");
          }
          return reviewView(
              sql.fetchOne("select * from admissions.duplicate_review where id=?", id),
              scope.accountId(),
              team);
        });
  }

  @Override
  public CustomerCreateResult create(CustomerCreate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.requestId() == null || command.schoolId() == null)
        throw new IllegalArgumentException("需要请求身份和学校");
      var name = name(command.name());
      var phone = phone(command.phone());
      var normalized = DuplicatePhoneNormalizer.normalize(phone);
      var overrideReason = cleanDuplicateOverrideReason(command.duplicateOverrideReason());
      var scope = actors.requireResourceScope("CUSTOMER");
      var fingerprint = createFingerprint(command, name, phone);
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
            if (!verified.maintainableSchoolIds().contains(command.schoolId())
                || !schools.require(command.schoolId()).active())
              throw new AccessDeniedException("无该学校客户录入权限或学校已停用");
            if (!ownerAccounts(verified, command.schoolId(), true).contains(scope.accountId()))
              throw new AccessDeniedException("当前账号不在该学校客户负责人部门范围内");
            var phoneSchools = actors.requireActionInTransaction("CUSTOMER_PHONE_READ").schools();
            if (!phoneSchools.contains(command.schoolId()))
              throw new AccessDeniedException("客户录入查重需要该学校的完整电话查看权限");
            var previous =
                sql.fetchOne(
                    "select school_id,customer_id,fingerprint,status,duplicate_override_reason from admissions.customer_request where actor_id=? and request_id=?",
                    scope.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!command.schoolId().equals(previous.get("school_id", UUID.class))
                  || !fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
              if ("CANCELLED".equals(previous.get("status", String.class)))
                return new CustomerCreateResult("CANCELLED", null, null, DuplicateScope.NONE);
              var existing = ownCustomer(verified, previous.get("customer_id", UUID.class));
              var replayScope =
                  previous.get("duplicate_override_reason", String.class) != null
                      ? DuplicateScope.SAME_SCHOOL
                      : duplicateLookup.scope(scope.tenantId(), command.schoolId(), normalized);
              return new CustomerCreateResult(
                  "CREATED", view(existing, canReadChannel(command.schoolId())), null, replayScope);
            }
            if (command.channelId() != null) {
              var channelScope = actors.requireResourceScopeInTransaction("CHANNEL");
              if (!channelScope.readableSchoolIds().contains(command.schoolId()))
                throw new AccessDeniedException("无该学校渠道查看权限");
              if (!actors
                  .requireChannelEntityScopeInTransaction(command.schoolId(), false)
                  .allows(command.channelId())) throw new AccessDeniedException("当前角色不在该渠道查看范围内");
              if (!sql.fetchExists(
                  sql.selectOne()
                      .from("admissions.channel")
                      .where(
                          "id=? and school_id=? and active",
                          command.channelId(),
                          command.schoolId()))) throw new CustomerConflict("CHANNEL_UNAVAILABLE");
            }
            var sourceCategoryName =
                requireAvailableSource(command.schoolId(), command.sourceCategoryId());
            var campaignName = requireAvailableCampaign(command.schoolId(), command.campaignId());
            if (!customerDataScopeAllows(
                verified,
                command.schoolId(),
                scope.accountId(),
                command.sourceCategoryId(),
                command.channelId(),
                true)) throw new AccessDeniedException("当前角色不在该客户来源维护范围内");
            var review =
                sql.fetchOne(
                    "select * from admissions.duplicate_review where applicant=? and request_id=? for update",
                    scope.accountId(),
                    command.requestId());
            if (review != null) {
              if (!fingerprint.equals(review.get("fingerprint"))
                  || !command.schoolId().equals(review.get("school_id")))
                throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
              if (command.confirmationToken() == null)
                return new CustomerCreateResult(
                    "DUPLICATE_" + review.get("status", String.class),
                    null,
                    review.get("id", UUID.class),
                    DuplicateScope.SAME_SCHOOL);
              if (!command.confirmationToken().equals(review.get("id"))
                  || !Objects.equals(overrideReason, review.get("reason")))
                throw new CustomerConflict("DUPLICATE_CONFIRMATION_INVALID");
            }
            var priorChallenge =
                sql.fetchOne(
                    "select id,fingerprint,(used_at is null and expires_at>clock_timestamp()) as valid from admissions.customer_duplicate_challenge where actor_id=? and request_id=? order by expires_at desc limit 1",
                    scope.accountId(),
                    command.requestId());
            if (priorChallenge != null
                && !fingerprint.equals(priorChallenge.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            var duplicateId = findDuplicate(command.schoolId(), normalized);
            var duplicateScope =
                duplicateId != null
                    ? DuplicateScope.SAME_SCHOOL
                    : duplicateLookup.scope(scope.tenantId(), command.schoolId(), normalized);
            if (duplicateId != null && command.confirmationToken() == null) {
              if (priorChallenge != null) {
                if (Boolean.TRUE.equals(priorChallenge.get("valid", Boolean.class)))
                  return new CustomerCreateResult(
                      "DUPLICATE_CONFIRMATION_REQUIRED",
                      null,
                      priorChallenge.get("id", UUID.class),
                      duplicateScope);
              }
              var token = UUID.randomUUID();
              sql.execute(
                  "insert into admissions.customer_duplicate_challenge(id,tenant_id,actor_id,school_id,request_id,fingerprint) values (?,?,?,?,?,?)",
                  token,
                  scope.tenantId(),
                  scope.accountId(),
                  command.schoolId(),
                  command.requestId(),
                  fingerprint);
              audit(
                  verified,
                  command.schoolId(),
                  null,
                  command.requestId(),
                  "DUPLICATE_DETECTED",
                  false);
              return new CustomerCreateResult(
                  "DUPLICATE_CONFIRMATION_REQUIRED", null, token, duplicateScope);
            }
            if (duplicateId != null) {
              if (review == null
                  && (priorChallenge == null
                      || !command.confirmationToken().equals(priorChallenge.get("id"))
                      || !Boolean.TRUE.equals(priorChallenge.get("valid"))))
                throw new CustomerConflict("DUPLICATE_CONFIRMATION_INVALID");
              if (!actors
                  .requireActionInTransaction("CUSTOMER_DUPLICATE_OVERRIDE")
                  .schools()
                  .contains(command.schoolId())) throw new AccessDeniedException("无该学校客户重复录入例外权限");
              if (overrideReason == null) throw new IllegalArgumentException("重复客户例外录入必须填写原因");
              if (review == null) {
                int consumed =
                    sql.execute(
                        "update admissions.customer_duplicate_challenge set used_at=clock_timestamp() where id=? and actor_id=? and school_id=? and request_id=? and fingerprint=? and used_at is null and expires_at>clock_timestamp()",
                        command.confirmationToken(),
                        scope.accountId(),
                        command.schoolId(),
                        command.requestId(),
                        fingerprint);
                if (consumed != 1) throw new CustomerConflict("DUPLICATE_CONFIRMATION_INVALID");
                sql.execute(
                    """
 insert into admissions.duplicate_review(tenant_id,id,school_id,applicant,request_id,fingerprint,matches,name,phone,masked_phone,channel_id,category_id,campaign_id,reason)
 values(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
 """,
                    scope.tenantId(),
                    command.confirmationToken(),
                    command.schoolId(),
                    scope.accountId(),
                    command.requestId(),
                    fingerprint,
                    duplicateMatches(command.schoolId(), normalized),
                    name,
                    phone,
                    masked(normalized),
                    command.channelId(),
                    command.sourceCategoryId(),
                    command.campaignId(),
                    overrideReason);
                return new CustomerCreateResult(
                    "DUPLICATE_PENDING", null, command.confirmationToken(), duplicateScope);
              }
              if (!"APPROVED".equals(review.get("status")))
                return new CustomerCreateResult(
                    "DUPLICATE_" + review.get("status", String.class),
                    null,
                    command.confirmationToken(),
                    duplicateScope);
              if (!review.get("matches").equals(duplicateMatches(command.schoolId(), normalized)))
                throw new CustomerConflict("DUPLICATE_REVIEW_CHANGED");
              if (review.get("batch_id") != null
                  && !actors
                      .requireActionInTransaction("CUSTOMER_IMPORT")
                      .schools()
                      .contains(command.schoolId())) throw new AccessDeniedException("无本校客户导入权限");
            } else if (command.confirmationToken() != null || overrideReason != null) {
              throw new CustomerConflict("DUPLICATE_CONFIRMATION_INVALID");
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into admissions.customer(id,tenant_id,school_id,creator_id,owner_id,name,phone,normalized_phone,channel_id,source_category_id,campaign_id) values (?,?,?,?,?,?,?,?,?,?,?)",
                id,
                scope.tenantId(),
                command.schoolId(),
                scope.accountId(),
                scope.accountId(),
                name,
                phone,
                normalized,
                command.channelId(),
                command.sourceCategoryId(),
                command.campaignId());
            sql.execute(
                "insert into admissions.customer_request(tenant_id,actor_id,request_id,school_id,customer_id,fingerprint,status,duplicate_override_reason) values (?,?,?,?,?,?,'CREATED',?)",
                scope.tenantId(),
                scope.accountId(),
                command.requestId(),
                command.schoolId(),
                id,
                fingerprint,
                overrideReason);
            if (review != null) {
              var owner = review.get("owner_id", UUID.class);
              if (owner != null && !owner.equals(scope.accountId())) {
                if (!ownerAccounts(verified, command.schoolId(), true).contains(owner)
                    || CustomerImportService.ownerAccount(sql, command.schoolId(), null, owner)
                        == null) throw new AccessDeniedException("原导入负责人已不在可管理范围");
                sql.execute(
                    "update admissions.customer set owner_id=?,owner_assigned_at=now(),version=version+1 where id=?",
                    owner,
                    id);
                audit(
                    verified, command.schoolId(), id, command.requestId(), "OWNER_ASSIGNED", false);
              }
              sql.execute(
                  "update admissions.duplicate_review set status='CREATED',phone=null,customer_id=?,finished_at=clock_timestamp() where id=?",
                  id,
                  command.confirmationToken());
            }
            if (duplicateId != null)
              sql.execute(
                  "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,duplicate_confirmed,detail,trace_id) values (?,?,?,?,?,'DUPLICATE_OVERRIDE',true,?,?)",
                  verified.tenantId(),
                  verified.accountId(),
                  command.schoolId(),
                  id,
                  command.requestId(),
                  overrideReason,
                  RequestTrace.id());
            audit(
                verified,
                command.schoolId(),
                id,
                command.requestId(),
                "CREATED",
                duplicateId != null);
            return new CustomerCreateResult(
                "CREATED",
                new Customer(
                    id,
                    command.schoolId(),
                    name,
                    masked(normalized),
                    command.channelId(),
                    command.sourceCategoryId(),
                    sourceCategoryName,
                    null,
                    null,
                    0,
                    CustomerStudentStatuses.label(0),
                    null,
                    null,
                    0,
                    null,
                    command.campaignId(),
                    campaignName,
                    true,
                    false),
                null,
                duplicateScope);
          });
    }
  }

  @Override
  public Customer updateBasics(UUID id, BasicsUpdate command) {
    if (id == null
        || command == null
        || command.requestId() == null
        || command.expectedVersion() == null
        || command.expectedVersion() < 0) throw new IllegalArgumentException("客户资料请求不完整");
    var newName = name(command.name());
    var newPhone = command.phone() == null ? null : phone(command.phone());
    var digest =
        fingerprint(
            id.toString(),
            command.expectedVersion().toString(),
            newName,
            Objects.toString(newPhone, ""));
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var row = ownCustomer(verified, id, true);
          var school = row.get("school_id", UUID.class);
          if (!scope.accountId().equals(row.get("owner_id", UUID.class))
              || !schools.require(school).active()
              || !actors
                  .requireActionInTransaction("CUSTOMER_PHONE_READ")
                  .schools()
                  .contains(school)) throw new AccessDeniedException("仅可维护本人负责的在用学校客户");
          var previous =
              sql.fetchOne(
                  "select fingerprint from admissions.customer_basics_request where tenant_id=? and actor_id=? and request_id=?",
                  scope.tenantId(),
                  scope.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!digest.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            return view(row, canReadChannel(school));
          }
          if (!command.expectedVersion().equals(row.get("version", Long.class)))
            throw new CustomerConflict("VERSION_CONFLICT");
          var phoneValue = newPhone == null ? row.get("phone", String.class) : newPhone;
          var normalized =
              newPhone == null
                  ? row.get("normalized_phone", String.class)
                  : DuplicatePhoneNormalizer.normalize(newPhone);
          if (newPhone != null
              && !Objects.equals(normalized, row.get("normalized_phone"))
              && duplicateLookup.scope(scope.tenantId(), school, normalized) != DuplicateScope.NONE)
            throw new CustomerConflict("DUPLICATE_PHONE");
          boolean phoneChanged = !Objects.equals(phoneValue, row.get("phone"));
          boolean nameChanged = !Objects.equals(newName, row.get("name"));
          if (!phoneChanged && !nameChanged) throw new IllegalArgumentException("客户资料没有变化");
          if (sql.execute(
                  "update admissions.customer set name=?,phone=?,normalized_phone=?,version=version+1 where id=? and owner_id=? and version=? and not in_pool and merged_into_id is null",
                  newName,
                  phoneValue,
                  normalized,
                  id,
                  scope.accountId(),
                  command.expectedVersion())
              != 1) throw new CustomerConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into admissions.customer_basics_request(id,tenant_id,actor_id,request_id,customer_id,fingerprint) values (?,?,?,?,?,?)",
              UUID.randomUUID(),
              scope.tenantId(),
              scope.accountId(),
              command.requestId(),
              id,
              digest);
          auditCustomerEvent(
              scope.tenantId(),
              scope.accountId(),
              school,
              id,
              command.requestId(),
              "BASICS_UPDATED",
              phoneChanged ? (nameChanged ? "姓名、电话" : "电话") : "姓名");
          return view(ownCustomer(verified, id, true), canReadChannel(school));
        });
  }

  @Override
  public Customer updateCampaign(UUID id, CustomerCampaignUpdate command) {
    if (id == null
        || command == null
        || command.requestId() == null
        || command.expectedVersion() < 0) throw new IllegalArgumentException("客户活动关联请求不完整");
    var scope = actors.requireResourceScope("CUSTOMER");
    var digest =
        fingerprint(
            id.toString(),
            Objects.toString(command.campaignId(), ""),
            Long.toString(command.expectedVersion()));
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          sql.execute(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              scope.accountId() + ":" + command.requestId());
          var previous =
              sql.fetchOne(
                  "select customer_id,fingerprint from admissions.customer_campaign_request where tenant_id=? and actor_id=? and request_id=?",
                  scope.tenantId(),
                  scope.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!id.equals(previous.get("customer_id", UUID.class))
                || !digest.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            var replay = ownCustomer(verified, id, true);
            return view(replay, canReadChannel(replay.get("school_id", UUID.class)));
          }
          var row =
              sql.fetchOne(
                  "select id,school_id,owner_id,version,campaign_id from admissions.customer where id=? and in_pool=false and merged_into_id is null for update",
                  id);
          if (row == null) throw new CustomerConflict("CUSTOMER_UNAVAILABLE");
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户维护权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          if (!ownerAccounts(verified, schoolId, true).contains(row.get("owner_id", UUID.class)))
            throw new AccessDeniedException("当前账号不在该客户负责人维护范围内");
          if (row.get("version", Long.class) != command.expectedVersion())
            throw new CustomerConflict("VERSION_CONFLICT");
          var campaignName = requireAvailableCampaign(schoolId, command.campaignId());
          if (!Objects.equals(row.get("campaign_id", UUID.class), command.campaignId())) {
            int changed =
                sql.execute(
                    "update admissions.customer set campaign_id=?,version=version+1 where id=? and version=? and in_pool=false and merged_into_id is null",
                    command.campaignId(),
                    id,
                    command.expectedVersion());
            if (changed != 1) throw new CustomerConflict("VERSION_CONFLICT");
          }
          sql.execute(
              "insert into admissions.customer_campaign_request(id,tenant_id,actor_id,request_id,customer_id,campaign_id,fingerprint) values (?,?,?,?,?,?,?)",
              UUID.randomUUID(),
              scope.tenantId(),
              scope.accountId(),
              command.requestId(),
              id,
              command.campaignId(),
              digest);
          auditCustomerEvent(
              scope.tenantId(),
              scope.accountId(),
              schoolId,
              id,
              command.requestId(),
              "CAMPAIGN_ASSIGNED",
              campaignName == null ? "解除活动关联" : "活动=" + campaignName);
          var updated = ownCustomer(verified, id, true);
          return view(updated, canReadChannel(schoolId));
        });
  }

  @Override
  public CustomerCreateResult cancel(CustomerCreate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.requestId() == null || command.schoolId() == null)
        throw new IllegalArgumentException("需要请求身份和学校");
      var name = name(command.name());
      var phone = phone(command.phone());
      var normalized = DuplicatePhoneNormalizer.normalize(phone);
      var fingerprint = createFingerprint(command, name, phone);
      var scope = actors.requireResourceScope("CUSTOMER");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
            if (!verified.maintainableSchoolIds().contains(command.schoolId())
                || !actors
                    .requireActionInTransaction("CUSTOMER_PHONE_READ")
                    .schools()
                    .contains(command.schoolId())) throw new AccessDeniedException("无该学校客户操作权限");
            var previous =
                sql.fetchOne(
                    "select school_id,customer_id,fingerprint,status,duplicate_override_reason from admissions.customer_request where actor_id=? and request_id=?",
                    scope.accountId(),
                    command.requestId());
            if (previous != null) {
              if (!command.schoolId().equals(previous.get("school_id", UUID.class))
                  || !fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
              if ("CREATED".equals(previous.get("status", String.class)))
                return new CustomerCreateResult(
                    "CREATED",
                    view(
                        ownCustomer(verified, previous.get("customer_id", UUID.class)),
                        canReadChannel(command.schoolId())),
                    null,
                    duplicateLookup.scope(scope.tenantId(), command.schoolId(), normalized));
              return new CustomerCreateResult("CANCELLED", null, null, DuplicateScope.NONE);
            }
            var challenge =
                sql.fetchOne(
                    "select fingerprint from admissions.customer_duplicate_challenge where actor_id=? and request_id=? order by expires_at desc limit 1",
                    scope.accountId(),
                    command.requestId());
            if (challenge != null
                && !fingerprint.equals(challenge.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            sql.execute(
                "insert into admissions.customer_request(tenant_id,actor_id,request_id,school_id,customer_id,fingerprint,status) values (?,?,?,?,null,?,'CANCELLED')",
                scope.tenantId(),
                scope.accountId(),
                command.requestId(),
                command.schoolId(),
                fingerprint);
            sql.execute(
                "update admissions.duplicate_review set status='CANCELLED',phone=null,finished_at=clock_timestamp() where applicant=? and request_id=? and status in ('PENDING','APPROVED')",
                scope.accountId(),
                command.requestId());
            audit(verified, command.schoolId(), null, command.requestId(), "CANCELLED", false);
            return new CustomerCreateResult("CANCELLED", null, null, DuplicateScope.NONE);
          });
    }
  }

  @Override
  public CustomerPhone revealPhone(UUID id) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (org.springframework.transaction.support.TransactionSynchronizationManager
          .isActualTransactionActive())
        throw new CustomerConflict("CUSTOMER_PHONE_REQUIRES_INDEPENDENT_TRANSACTION");
      if (id == null) throw new IllegalArgumentException("需要客户");
      var scope = actors.requireResourceScope("CUSTOMER");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
            var row = ownCustomer(verified, id);
            var schoolId = row.get("school_id", UUID.class);
            if (!actors
                .requireActionInTransaction("CUSTOMER_PHONE_READ")
                .schools()
                .contains(schoolId)) throw new AccessDeniedException("无完整电话查看权限");
            audit(verified, schoolId, id, null, "PHONE_VIEWED", false);
            return new CustomerPhone(row.get("phone", String.class));
          });
    }
  }

  @Override
  public Customer releaseToPool(UUID id, long expectedVersion) {
    if (id == null || expectedVersion < 0) throw new IllegalArgumentException("需要客户和版本");
    var manager = actors.requireAction("CUSTOMER_POOL_MANAGE");
    return tx.execute(
        manager.tenantId(),
        () -> {
          schools.lockTenant(manager.tenantId());
          var verified = actors.requireActionInTransaction("CUSTOMER_POOL_MANAGE");
          var actionScope =
              new CustomerActionScope(
                  verified.tenantId(), verified.accountId(), actors.permissions().tenantAdmin());
          var row =
              sql.fetchOne(
                  "select id,school_id,name,phone,normalized_phone,channel_id,"
                      + SOURCE_COLUMNS
                      + ",owner_id,in_pool,effective_consult_at,version from admissions.customer where id=? for update",
                  id);
          if (row == null || !verified.schools().contains(row.get("school_id", UUID.class)))
            throw new AccessDeniedException("客户不存在或无公海管理权限");
          var schoolId = row.get("school_id", UUID.class);
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          checkSharedMutation(actionScope, id);
          if (!customerActionSourceScopeAllows(
              actionScope,
              schoolId,
              row.get("source_category_id", UUID.class),
              row.get("channel_id", UUID.class),
              "CUSTOMER_POOL_MANAGE",
              true)) throw new AccessDeniedException("当前账号不在该客户来源公海管理范围内");
          if (Boolean.TRUE.equals(row.get("in_pool", Boolean.class)))
            throw new CustomerConflict("CUSTOMER_ALREADY_IN_POOL");
          var mergedChildren =
              sql.fetchOne(
                  "select exists(select 1 from admissions.customer where merged_into_id=?) as has_children",
                  id);
          if (Boolean.TRUE.equals(mergedChildren.get("has_children", Boolean.class)))
            throw new CustomerConflict("CUSTOMER_HAS_MERGED_RECORDS");
          if (!row.get("version", Long.class).equals(expectedVersion))
            throw new CustomerConflict("VERSION_CONFLICT");
          int changed =
              sql.execute(
                  "update admissions.customer set owner_id=null,in_pool=true,version=version+1 where id=? and version=? and in_pool=false",
                  id,
                  expectedVersion);
          if (changed != 1) throw new CustomerConflict("VERSION_CONFLICT");
          audit(
              verified,
              schoolId,
              id,
              null,
              "POOL_RELEASED",
              false,
              AuditChangeJson.create()
                  .field("owner_id", ownerDisplay(row.get("owner_id", UUID.class)), "（未分配）")
                  .field("in_pool", false, true)
                  .json());
          return view(
              sql.fetchOne(
                  "select id,school_id,name,phone,normalized_phone,channel_id,"
                      + sourceColumns("customer")
                      + PROFILE_COLUMNS
                      + ",effective_consult_at,version from admissions.customer customer where customer.id=?",
                  id),
              canReadChannel(schoolId));
        });
  }

  @Override
  public CustomerClaimRequest.CustomerClaimRequestPage pendingClaims(
      UUID schoolId, int page, int size) {
    if (schoolId == null || page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("学校或分页无效");
    var manager = actors.requireAction("CUSTOMER_POOL_MANAGE");
    var pool = actors.requireAction("CUSTOMER_POOL_READ");
    if (!manager.schools().contains(schoolId) || !pool.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校待处理认领申请查看权限");
    return tx.execute(
        manager.tenantId(),
        () -> {
          schools.lockTenant(manager.tenantId());
          var verifiedManager = actors.requireActionInTransaction("CUSTOMER_POOL_MANAGE");
          var verifiedPool = actors.requireActionInTransaction("CUSTOMER_POOL_READ");
          if (!verifiedManager.schools().contains(schoolId)
              || !verifiedPool.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校待处理认领申请查看权限");
          var query =
              new StringBuilder(
                  "select r.id,r.customer_id,c.name,c.normalized_phone,r.claimant_id,a.login,r.created_at,r.version "
                      + "from admissions.customer_claim_request r "
                      + "join admissions.customer c on c.tenant_id=r.tenant_id and c.id=r.customer_id "
                      + "join identity.account a on a.tenant_id=r.tenant_id and a.id=r.claimant_id "
                      + "where r.school_id=? and r.status='PENDING'");
          var bindings = new ArrayList<Object>();
          bindings.add(schoolId);
          appendCustomerActionSourceScope(
              query,
              bindings,
              "c",
              new CustomerActionScope(
                  verifiedManager.tenantId(),
                  verifiedManager.accountId(),
                  actors.permissions().tenantAdmin()),
              "CUSTOMER_POOL_MANAGE",
              false);
          query.append(" order by r.created_at,r.id limit ? offset ?");
          bindings.add(size + 1);
          bindings.add((long) page * size);
          var rows = sql.fetch(query.toString(), bindings.toArray());
          return new CustomerClaimRequest.CustomerClaimRequestPage(
              rows.stream()
                  .limit(size)
                  .map(
                      row ->
                          new CustomerClaimRequest(
                              row.get("id", UUID.class),
                              row.get("customer_id", UUID.class),
                              row.get("name", String.class),
                              masked(row.get("normalized_phone", String.class)),
                              row.get("claimant_id", UUID.class),
                              row.get("login", String.class),
                              row.get("created_at").toString(),
                              row.get("version", Long.class)))
                  .toList(),
              page,
              size,
              rows.size() > size);
        });
  }

  @Override
  public Customer assignOwner(UUID id, CustomerAssign command) {
    if (id == null
        || command == null
        || command.requestId() == null
        || command.ownerAccountId() == null
        || command.expectedVersion() < 0) throw new IllegalArgumentException("客户转派请求不完整");
    var reason = Objects.toString(command.reason(), "").strip();
    if (reason.isEmpty() || reason.length() > 300)
      throw new IllegalArgumentException("请填写不超过300字的转派原因");
    var actor = actors.requireAction("CUSTOMER_ASSIGN");
    var digest =
        fingerprint(
            id.toString(),
            command.ownerAccountId().toString(),
            Long.toString(command.expectedVersion()),
            reason);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("CUSTOMER_ASSIGN");
          var actionScope =
              new CustomerActionScope(
                  verified.tenantId(), verified.accountId(), actors.permissions().tenantAdmin());
          sql.execute(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              actor.accountId() + ":" + command.requestId());
          var previous =
              sql.fetchOne(
                  "select customer_id,fingerprint from admissions.customer_assignment_request where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!id.equals(previous.get("customer_id", UUID.class))
                || !digest.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            var replay =
                sql.fetchOne(
                    "select id,school_id,name,phone,normalized_phone,channel_id,"
                        + sourceColumns("customer")
                        + PROFILE_COLUMNS
                        + ",effective_consult_at,version from admissions.customer customer where customer.id=?",
                    id);
            if (replay == null || !verified.schools().contains(replay.get("school_id", UUID.class)))
              throw new CustomerConflict("CUSTOMER_UNAVAILABLE");
            if (!customerActionSourceScopeAllows(
                actionScope,
                replay.get("school_id", UUID.class),
                replay.get("source_category_id", UUID.class),
                replay.get("channel_id", UUID.class),
                "CUSTOMER_ASSIGN",
                true)) throw new AccessDeniedException("当前账号不在该客户来源转派范围内");
            return view(replay, canReadChannel(replay.get("school_id", UUID.class)));
          }
          var row =
              sql.fetchOne(
                  "select id,school_id,name,phone,normalized_phone,channel_id,"
                      + SOURCE_COLUMNS
                      + ",owner_id,in_pool,version,merged_into_id from admissions.customer where id=? for update",
                  id);
          if (row == null) throw new CustomerConflict("CUSTOMER_UNAVAILABLE");
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该校客户转派权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          checkSharedMutation(actionScope, id);
          if (!customerActionSourceScopeAllows(
              actionScope,
              schoolId,
              row.get("source_category_id", UUID.class),
              row.get("channel_id", UUID.class),
              "CUSTOMER_ASSIGN",
              true)) throw new AccessDeniedException("当前账号不在该客户来源转派范围内");
          if (Boolean.TRUE.equals(row.get("in_pool", Boolean.class))
              || row.get("merged_into_id", UUID.class) != null)
            throw new CustomerConflict("CUSTOMER_NOT_ASSIGNABLE");
          if (sql.fetchExists(
              sql.selectOne().from("admissions.customer").where("merged_into_id=?", id)))
            throw new CustomerConflict("CUSTOMER_HAS_MERGED_RECORDS");
          if (row.get("version", Long.class) != command.expectedVersion())
            throw new CustomerConflict("VERSION_CONFLICT");
          var eligible = organization.isActiveCustomerAssignee(schoolId, command.ownerAccountId());
          if (!eligible) throw new CustomerConflict("CUSTOMER_ASSIGNEE_UNAVAILABLE");
          if (command.ownerAccountId().equals(row.get("owner_id", UUID.class)))
            throw new CustomerConflict("CUSTOMER_ALREADY_ASSIGNED");
          int changed =
              sql.execute(
                  "update admissions.customer set owner_id=?,owner_assigned_at=CURRENT_TIMESTAMP,version=version+1 where id=? and version=? and in_pool=false and merged_into_id is null",
                  command.ownerAccountId(),
                  id,
                  command.expectedVersion());
          if (changed != 1) throw new CustomerConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into admissions.customer_assignment_request(tenant_id,actor_id,request_id,customer_id,fingerprint,reason) values (?,?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              id,
              digest,
              reason);
          var ownerBefore = row.get("owner_id", UUID.class);
          audit(
              actor.tenantId(),
              actor.accountId(),
              schoolId,
              id,
              command.requestId(),
              "OWNER_ASSIGNED",
              false,
              AuditChangeJson.create()
                  .field(
                      "owner_id", ownerDisplay(ownerBefore), ownerDisplay(command.ownerAccountId()))
                  .json());
          return view(
              sql.fetchOne(
                  "select id,school_id,name,phone,normalized_phone,channel_id,"
                      + sourceColumns("customer")
                      + PROFILE_COLUMNS
                      + ",effective_consult_at,version from admissions.customer customer where customer.id=?",
                  id),
              canReadChannel(schoolId));
        });
  }

  @Override
  public CustomerBatchAssignResult assignOwners(CustomerBatchAssign command) {
    if (command == null
        || command.requestId() == null
        || command.schoolId() == null
        || command.ownerAccountId() == null
        || command.targets() == null
        || command.targets().isEmpty()
        || command.targets().size() > 100)
      throw new IllegalArgumentException("批量转派请求须包含 1 到 100 条客户");
    var reason = Objects.toString(command.reason(), "").strip();
    if (reason.isEmpty() || reason.length() > 300)
      throw new IllegalArgumentException("请填写不超过 300 字的批量转派原因");
    var targets = command.targets();
    if (targets.stream()
        .anyMatch(
            target ->
                target == null || target.customerId() == null || target.expectedVersion() < 0))
      throw new IllegalArgumentException("批量转派客户或版本无效");
    var sortedTargets =
        targets.stream().sorted(Comparator.comparing(CustomerVersion::customerId)).toList();
    if (sortedTargets.stream().map(CustomerVersion::customerId).distinct().count()
        != sortedTargets.size()) throw new IllegalArgumentException("批量转派不能重复选择客户");
    var fingerprintValues = new ArrayList<String>();
    fingerprintValues.add("BATCH_ASSIGN");
    fingerprintValues.add(command.schoolId().toString());
    fingerprintValues.add(command.ownerAccountId().toString());
    fingerprintValues.add(reason);
    for (var target : sortedTargets) {
      fingerprintValues.add(target.customerId().toString());
      fingerprintValues.add(Long.toString(target.expectedVersion()));
    }
    var digest = fingerprint(fingerprintValues.toArray(String[]::new));
    var actor = actors.requireAction("CUSTOMER_ASSIGN");
    if (!actor.schools().contains(command.schoolId()))
      throw new AccessDeniedException("无该学校客户批量转派权限");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("CUSTOMER_ASSIGN");
          var actionScope =
              new CustomerActionScope(
                  verified.tenantId(), verified.accountId(), actors.permissions().tenantAdmin());
          if (!verified.schools().contains(command.schoolId()))
            throw new AccessDeniedException("无该学校客户批量转派权限");
          if (!schools.require(command.schoolId()).active())
            throw new AccessDeniedException("学校已停用");
          var previous =
              sql.fetchOne(
                  "select fingerprint,assigned_count from admissions.customer_assignment_batch_request where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!digest.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            return new CustomerBatchAssignResult(
                previous.get("assigned_count", Integer.class),
                targets.stream().map(CustomerVersion::customerId).toList());
          }
          if (!organization.isActiveCustomerAssignee(command.schoolId(), command.ownerAccountId()))
            throw new CustomerConflict("CUSTOMER_ASSIGNEE_UNAVAILABLE");
          var marks = String.join(",", Collections.nCopies(sortedTargets.size(), "?"));
          var bindings = new ArrayList<Object>();
          sortedTargets.forEach(target -> bindings.add(target.customerId()));
          var rows =
              sql.fetch(
                  "select id,school_id,owner_id,source_category_id,channel_id,in_pool,version,merged_into_id from admissions.customer where id in ("
                      + marks
                      + ") order by id for update",
                  bindings.toArray());
          if (rows.size() != sortedTargets.size())
            throw new CustomerConflict("CUSTOMER_UNAVAILABLE");
          var versions = new HashMap<UUID, Long>();
          sortedTargets.forEach(
              target -> versions.put(target.customerId(), target.expectedVersion()));
          var ownersBefore = new HashMap<UUID, UUID>();
          for (var row : rows) {
            var customerId = row.get("id", UUID.class);
            if (!command.schoolId().equals(row.get("school_id", UUID.class)))
              throw new AccessDeniedException("批量转派客户必须属于同一所学校");
            checkSharedMutation(actionScope, customerId);
            if (!customerActionSourceScopeAllows(
                actionScope,
                command.schoolId(),
                row.get("source_category_id", UUID.class),
                row.get("channel_id", UUID.class),
                "CUSTOMER_ASSIGN",
                true)) throw new AccessDeniedException("批量转派包含当前角色来源范围外客户");
            if (Boolean.TRUE.equals(row.get("in_pool", Boolean.class))
                || row.get("merged_into_id", UUID.class) != null)
              throw new CustomerConflict("CUSTOMER_NOT_ASSIGNABLE");
            if (!Objects.equals(row.get("version", Long.class), versions.get(customerId)))
              throw new CustomerConflict("VERSION_CONFLICT");
            if (command.ownerAccountId().equals(row.get("owner_id", UUID.class)))
              throw new CustomerConflict("CUSTOMER_ALREADY_ASSIGNED");
            ownersBefore.put(customerId, row.get("owner_id", UUID.class));
            if (sql.fetchExists(
                sql.selectOne().from("admissions.customer").where("merged_into_id=?", customerId)))
              throw new CustomerConflict("CUSTOMER_HAS_MERGED_RECORDS");
          }
          for (var target : sortedTargets) {
            int changed =
                sql.execute(
                    "update admissions.customer set owner_id=?,owner_assigned_at=CURRENT_TIMESTAMP,version=version+1 where tenant_id=? and id=? and version=? and in_pool=false and merged_into_id is null",
                    command.ownerAccountId(),
                    actor.tenantId(),
                    target.customerId(),
                    target.expectedVersion());
            if (changed != 1) throw new CustomerConflict("VERSION_CONFLICT");
          }
          sql.execute(
              "insert into admissions.customer_assignment_batch_request(tenant_id,actor_id,request_id,school_id,owner_account_id,fingerprint,assigned_count,reason) values (?,?,?,?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              command.schoolId(),
              command.ownerAccountId(),
              digest,
              sortedTargets.size(),
              reason);
          var assignedOwner = ownerDisplay(command.ownerAccountId());
          for (var target : sortedTargets)
            auditCustomerEvent(
                actor.tenantId(),
                actor.accountId(),
                command.schoolId(),
                target.customerId(),
                command.requestId(),
                "BATCH_OWNER_ASSIGNED",
                "批次=" + command.requestId(),
                AuditChangeJson.create()
                    .field(
                        "owner_id",
                        ownerDisplay(ownersBefore.get(target.customerId())),
                        assignedOwner)
                    .json());
          return new CustomerBatchAssignResult(
              sortedTargets.size(), targets.stream().map(CustomerVersion::customerId).toList());
        });
  }

  @Override
  public Customer claim(UUID id, long expectedVersion) {
    var result = claim(id, new CustomerClaim(UUID.randomUUID(), expectedVersion));
    if (!"CLAIMED".equals(result.status()) || result.customer() == null)
      throw new CustomerConflict("CLAIM_APPROVAL_REQUIRED");
    return result.customer();
  }

  @Override
  public CustomerClaimResult claim(UUID id, CustomerClaim command) {
    if (id == null
        || command == null
        || command.requestId() == null
        || command.expectedVersion() < 0) throw new IllegalArgumentException("需要客户、请求身份和版本");
    var pool = actors.requireAction("CUSTOMER_POOL_READ");
    var customerScope = actors.requireResourceScope("CUSTOMER");
    if (!pool.tenantId().equals(customerScope.tenantId()))
      throw new AccessDeniedException("客户公海组织范围不一致");
    var digest = fingerprint(id.toString(), Long.toString(command.expectedVersion()));
    return tx.execute(
        pool.tenantId(),
        () -> {
          schools.lockTenant(pool.tenantId());
          var verifiedPool = actors.requireActionInTransaction("CUSTOMER_POOL_READ");
          var verifiedCustomer = actors.requireResourceScopeInTransaction("CUSTOMER");
          var previous =
              sql.fetchOne(
                  "select id,customer_id,fingerprint,status from admissions.customer_claim_request where tenant_id=? and claimant_id=? and request_id=?",
                  pool.tenantId(),
                  verifiedCustomer.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!id.equals(previous.get("customer_id", UUID.class))
                || !digest.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            var status = previous.get("status", String.class);
            if ("PENDING".equals(status)) {
              var pendingCustomer =
                  sql.fetchOne(
                      "select school_id,source_category_id,channel_id from admissions.customer where tenant_id=? and id=?",
                      pool.tenantId(),
                      id);
              if (pendingCustomer == null) throw new AccessDeniedException("公海客户不存在或不可访问");
              requireCustomerClaimSourceScope(
                  verifiedCustomer,
                  pendingCustomer.get("school_id", UUID.class),
                  pendingCustomer.get("source_category_id", UUID.class),
                  pendingCustomer.get("channel_id", UUID.class));
              return new CustomerClaimResult("PENDING", null, previous.get("id", UUID.class));
            }
            var current =
                sql.fetchOne(
                    "select id,school_id,name,phone,normalized_phone,channel_id,"
                        + sourceColumns("customer")
                        + PROFILE_COLUMNS
                        + ",owner_id,effective_consult_at,version from admissions.customer customer where customer.id=?",
                    id);
            var resultCustomer =
                current != null
                        && verifiedCustomer.accountId().equals(current.get("owner_id", UUID.class))
                    ? view(current, canReadChannel(current.get("school_id", UUID.class)))
                    : null;
            if (resultCustomer != null)
              requireCustomerClaimSourceScope(
                  verifiedCustomer,
                  current.get("school_id", UUID.class),
                  current.get("source_category_id", UUID.class),
                  current.get("channel_id", UUID.class));
            return new CustomerClaimResult(
                status.equals("APPROVED") ? "CLAIMED" : status,
                resultCustomer,
                previous.get("id", UUID.class));
          }
          var row =
              sql.fetchOne(
                  "select id,school_id,name,phone,normalized_phone,channel_id,"
                      + SOURCE_COLUMNS
                      + ",owner_id,in_pool,version,merged_into_id from admissions.customer where id=? for update",
                  id);
          if (row == null) throw new AccessDeniedException("公海客户不存在或不可访问");
          var schoolId = row.get("school_id", UUID.class);
          if (!verifiedPool.schools().contains(schoolId)
              || !verifiedCustomer.maintainableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校公海认领权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          if (row.get("merged_into_id", UUID.class) != null
              || sql.fetchExists(
                  sql.selectOne()
                      .from("admissions.customer_student_link")
                      .where("customer_id=?", id)))
            throw new CustomerConflict("CUSTOMER_NOT_ASSIGNABLE");
          if (!Boolean.TRUE.equals(row.get("in_pool", Boolean.class)))
            throw new CustomerConflict("CUSTOMER_NOT_IN_POOL");
          requireCustomerClaimSourceScope(
              verifiedCustomer,
              schoolId,
              row.get("source_category_id", UUID.class),
              row.get("channel_id", UUID.class));
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new CustomerConflict("VERSION_CONFLICT");
          var rules = loadClaimRules(schoolId);
          requireClaimRole(pool.tenantId(), schoolId, verifiedCustomer.accountId(), rules);
          enforceClaimLimits(pool.tenantId(), schoolId, verifiedCustomer.accountId(), rules, null);
          var claimRequestId = UUID.randomUUID();
          if ("APPROVAL".equals(rules.mode())) {
            var pendingClaim =
                sql.fetchOne(
                    "select id,claimant_id from admissions.customer_claim_request where tenant_id=? and customer_id=? and status='PENDING'",
                    pool.tenantId(),
                    id);
            if (pendingClaim != null) {
              if (!verifiedCustomer.accountId().equals(pendingClaim.get("claimant_id", UUID.class)))
                throw new CustomerConflict("CUSTOMER_CLAIM_PENDING");
              return new CustomerClaimResult("PENDING", null, pendingClaim.get("id", UUID.class));
            }
            sql.execute(
                "insert into admissions.customer_claim_request(id,tenant_id,school_id,customer_id,claimant_id,request_id,customer_version,fingerprint,status) values (?,?,?,?,?,?,?,?,'PENDING')",
                claimRequestId,
                pool.tenantId(),
                schoolId,
                id,
                verifiedCustomer.accountId(),
                command.requestId(),
                command.expectedVersion(),
                digest);
            auditCustomerEvent(
                pool.tenantId(),
                verifiedCustomer.accountId(),
                schoolId,
                id,
                command.requestId(),
                "POOL_CLAIM_REQUESTED",
                "待主管审批");
            return new CustomerClaimResult("PENDING", null, claimRequestId);
          }
          return claimDirectly(
              id,
              schoolId,
              command,
              digest,
              claimRequestId,
              pool.tenantId(),
              verifiedCustomer.accountId());
        });
  }

  private CustomerClaimResult claimDirectly(
      UUID customerId,
      UUID schoolId,
      CustomerClaim command,
      String digest,
      UUID claimRequestId,
      UUID tenantId,
      UUID claimantId) {
    int changed =
        sql.execute(
            "update admissions.customer set owner_id=?,in_pool=false,owner_assigned_at=CURRENT_TIMESTAMP,version=version+1 where tenant_id=? and id=? and version=? and in_pool=true",
            claimantId,
            tenantId,
            customerId,
            command.expectedVersion());
    if (changed != 1) throw new CustomerConflict("VERSION_CONFLICT");
    var priorRequests =
        sql.fetch(
            "select claimant_id,request_id from admissions.customer_claim_request where tenant_id=? and customer_id=? and status='PENDING'",
            tenantId,
            customerId);
    sql.execute(
        "update admissions.customer_claim_request set status='REJECTED',decision_reason='客户已被其他人认领',decided_by=?,decided_at=CURRENT_TIMESTAMP,version=version+1 where tenant_id=? and customer_id=? and status='PENDING'",
        claimantId,
        tenantId,
        customerId);
    for (var prior : priorRequests)
      auditCustomerEvent(
          tenantId,
          claimantId,
          schoolId,
          customerId,
          prior.get("request_id", UUID.class),
          "POOL_CLAIM_REJECTED",
          "客户已被其他人认领；申请人=" + prior.get("claimant_id", UUID.class));
    sql.execute(
        "insert into admissions.customer_claim_request(id,tenant_id,school_id,customer_id,claimant_id,request_id,customer_version,fingerprint,status,decided_at) values (?,?,?,?,?,?,?,?, 'CLAIMED',CURRENT_TIMESTAMP)",
        claimRequestId,
        tenantId,
        schoolId,
        customerId,
        claimantId,
        command.requestId(),
        command.expectedVersion(),
        digest);
    auditCustomerEvent(
        tenantId, claimantId, schoolId, customerId, command.requestId(), "POOL_CLAIMED", null);
    var customer =
        sql.fetchOne(
            "select id,school_id,name,phone,normalized_phone,channel_id,"
                + sourceColumns("customer")
                + PROFILE_COLUMNS
                + ",effective_consult_at,version from admissions.customer customer where customer.id=?",
            customerId);
    return new CustomerClaimResult(
        "CLAIMED", view(customer, canReadChannel(schoolId)), claimRequestId);
  }

  private void requireClaimRole(UUID tenantId, UUID schoolId, UUID accountId, ClaimRules rules) {
    if (rules.eligibleRoleIds().isEmpty()) return;
    var marks = String.join(",", Collections.nCopies(rules.eligibleRoleIds().size(), "?"));
    var bindings = new ArrayList<Object>();
    bindings.add(tenantId);
    bindings.add(accountId);
    bindings.add(schoolId);
    bindings.addAll(rules.eligibleRoleIds());
    if (!sql.fetchExists(
        sql.selectOne()
            .from("identity.account_role")
            .where(
                "tenant_id=? and account_id=? and school_id=? and role_id in (" + marks + ")",
                bindings.toArray()))) throw new AccessDeniedException("当前账号岗位不在本校公海认领范围");
  }

  private void enforceClaimLimits(
      UUID tenantId, UUID schoolId, UUID accountId, ClaimRules rules, UUID excludedRequestId) {
    if (rules.maxOwned() > 0) {
      long owned =
          sql.fetchOne(
                  "select count(*) as count from admissions.customer where tenant_id=? and school_id=? and owner_id=? and not in_pool and merged_into_id is null and not exists (select 1 from admissions.customer_student_link l where l.customer_id=admissions.customer.id)",
                  tenantId,
                  schoolId,
                  accountId)
              .get("count", Long.class);
      long pending =
          excludedRequestId == null
              ? sql.fetchOne(
                      "select count(*) as count from admissions.customer_claim_request where tenant_id=? and school_id=? and claimant_id=? and status='PENDING'",
                      tenantId,
                      schoolId,
                      accountId)
                  .get("count", Long.class)
              : sql.fetchOne(
                      "select count(*) as count from admissions.customer_claim_request where tenant_id=? and school_id=? and claimant_id=? and status='PENDING' and id<>?",
                      tenantId,
                      schoolId,
                      accountId,
                      excludedRequestId)
                  .get("count", Long.class);
      if (owned + pending >= rules.maxOwned()) throw new CustomerConflict("CUSTOMER_HOLDING_LIMIT");
    }
    if (rules.dailyLimit() > 0) {
      var start =
          java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
              .atStartOfDay(java.time.ZoneId.of("Asia/Shanghai"))
              .toOffsetDateTime();
      var query =
          "select count(*) as count from admissions.customer_claim_request where tenant_id=? and school_id=? and claimant_id=? and ((status='CLAIMED' and created_at>=?::timestamptz) or (status='APPROVED' and decided_at>=?::timestamptz) or (status='PENDING' and created_at>=?::timestamptz))";
      var bindings =
          new ArrayList<Object>(List.of(tenantId, schoolId, accountId, start, start, start));
      if (excludedRequestId != null) {
        query += " and id<>?";
        bindings.add(excludedRequestId);
      }
      long count = sql.fetchOne(query, bindings.toArray()).get("count", Long.class);
      if (count >= rules.dailyLimit()) throw new CustomerConflict("CUSTOMER_DAILY_CLAIM_LIMIT");
    }
  }

  @Override
  public CustomerClaimResult decideClaim(UUID claimRequestId, CustomerClaimDecision command) {
    if (claimRequestId == null || command == null || command.expectedVersion() < 0)
      throw new IllegalArgumentException("认领审批请求无效");
    var reason = command.reason() == null ? "" : command.reason().strip();
    if (reason.length() > 240 || reason.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("审批原因不能超过 240 字");
    if (!command.approve() && reason.isEmpty()) throw new IllegalArgumentException("驳回时必须填写原因");
    var manager = actors.requireAction("CUSTOMER_POOL_MANAGE");
    return tx.execute(
        manager.tenantId(),
        () -> {
          schools.lockTenant(manager.tenantId());
          var verified = actors.requireActionInTransaction("CUSTOMER_POOL_MANAGE");
          var claim =
              sql.fetchOne(
                  "select id,school_id,customer_id,claimant_id,customer_version,status,decision_reason,version from admissions.customer_claim_request where id=? for update",
                  claimRequestId);
          if (claim == null || !verified.schools().contains(claim.get("school_id", UUID.class)))
            throw new AccessDeniedException("认领申请不存在或不可审批");
          var schoolId = claim.get("school_id", UUID.class);
          var customerId = claim.get("customer_id", UUID.class);
          var claimCustomer =
              sql.fetchOne(
                  "select source_category_id,channel_id from admissions.customer where tenant_id=? and id=?",
                  manager.tenantId(),
                  customerId);
          if (claimCustomer == null
              || !customerActionSourceScopeAllows(
                  new CustomerActionScope(
                      verified.tenantId(),
                      verified.accountId(),
                      actors.permissions().tenantAdmin()),
                  schoolId,
                  claimCustomer.get("source_category_id", UUID.class),
                  claimCustomer.get("channel_id", UUID.class),
                  "CUSTOMER_POOL_MANAGE",
                  command.approve())) throw new AccessDeniedException("当前账号不在该客户来源公海管理范围内");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          var claimantId = claim.get("claimant_id", UUID.class);
          if (verified.accountId().equals(claimantId))
            throw new AccessDeniedException("不能审批本人提交的公海认领申请");
          var status = claim.get("status", String.class);
          var targetStatus = command.approve() ? "APPROVED" : "REJECTED";
          if (!"PENDING".equals(status)) {
            if (targetStatus.equals(status)
                && Objects.equals(
                    Objects.toString(claim.get("decision_reason", String.class), ""), reason))
              return new CustomerClaimResult(
                  command.approve() ? "APPROVED" : "REJECTED", null, claimRequestId);
            throw new CustomerConflict("CLAIM_REQUEST_ALREADY_DECIDED");
          }
          if (claim.get("version", Long.class) != command.expectedVersion())
            throw new CustomerConflict("VERSION_CONFLICT");
          if (command.approve()) {
            if (!customerDataScopeAllows(
                manager.tenantId(),
                claimantId,
                schoolId,
                claimantId,
                claimCustomer.get("source_category_id", UUID.class),
                claimCustomer.get("channel_id", UUID.class),
                true)) throw new AccessDeniedException("认领人当前不在该客户来源维护范围内");
            var customer =
                sql.fetchOne(
                    "select id,school_id,version,in_pool,merged_into_id,channel_id from admissions.customer where id=? for update",
                    customerId);
            if (customer == null
                || !Boolean.TRUE.equals(customer.get("in_pool", Boolean.class))
                || customer.get("merged_into_id", UUID.class) != null
                || customer.get("version", Long.class) != claim.get("customer_version", Long.class))
              throw new CustomerConflict("CLAIM_CUSTOMER_CHANGED");
            if (sql.fetchExists(
                sql.selectOne()
                    .from("admissions.customer_student_link")
                    .where("customer_id=?", customerId)))
              throw new CustomerConflict("CUSTOMER_NOT_ASSIGNABLE");
            var rules = loadClaimRules(schoolId);
            requireClaimRole(manager.tenantId(), schoolId, claimantId, rules);
            enforceClaimLimits(manager.tenantId(), schoolId, claimantId, rules, claimRequestId);
            int updated =
                sql.execute(
                    "update admissions.customer set owner_id=?,in_pool=false,owner_assigned_at=CURRENT_TIMESTAMP,version=version+1 where tenant_id=? and id=? and version=? and in_pool=true",
                    claimantId,
                    manager.tenantId(),
                    customerId,
                    claim.get("customer_version", Long.class));
            if (updated != 1) throw new CustomerConflict("CLAIM_CUSTOMER_CHANGED");
          }
          var persistedReason = reason.isEmpty() ? null : reason;
          int updated =
              sql.execute(
                  "update admissions.customer_claim_request set status=?,decision_reason=?,decided_by=?,decided_at=CURRENT_TIMESTAMP,version=version+1 where id=? and version=? and status='PENDING'",
                  targetStatus,
                  persistedReason,
                  verified.accountId(),
                  claimRequestId,
                  command.expectedVersion());
          if (updated != 1) throw new CustomerConflict("VERSION_CONFLICT");
          auditCustomerEvent(
              manager.tenantId(),
              verified.accountId(),
              schoolId,
              customerId,
              claimRequestId,
              command.approve() ? "POOL_CLAIM_APPROVED" : "POOL_CLAIM_REJECTED",
              (command.approve() ? "批准" : "驳回") + "申请人=" + claimantId + ";" + reason);
          return new CustomerClaimResult(targetStatus, null, claimRequestId);
        });
  }

  @Override
  public CustomerMergeResult merge(
      UUID sourceId, UUID primaryId, long expectedSourceVersion, long expectedPrimaryVersion) {
    if (sourceId == null || primaryId == null || sourceId.equals(primaryId))
      throw new IllegalArgumentException("请选择两个不同客户");
    if (expectedSourceVersion < 0 || expectedPrimaryVersion < 0)
      throw new IllegalArgumentException("客户版本无效");
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var locked =
              sql.fetch(
                  "select id,school_id,owner_id,source_category_id,channel_id,in_pool,version,merged_into_id from admissions.customer"
                      + " where id in (?,?) order by id for update",
                  sourceId,
                  primaryId);
          if (locked.size() != 2) throw new AccessDeniedException("客户不存在或不可访问");
          var source =
              locked.stream()
                  .filter(row -> sourceId.equals(row.get("id", UUID.class)))
                  .findFirst()
                  .orElseThrow();
          var primary =
              locked.stream()
                  .filter(row -> primaryId.equals(row.get("id", UUID.class)))
                  .findFirst()
                  .orElseThrow();
          var schoolId = source.get("school_id", UUID.class);
          var owners = ownerAccounts(verified, schoolId, true);
          if (!verified.maintainableSchoolIds().contains(schoolId)
              || !schoolId.equals(primary.get("school_id", UUID.class))
              || !Objects.equals(
                  source.get("owner_id", UUID.class), primary.get("owner_id", UUID.class))
              || !owners.contains(source.get("owner_id", UUID.class))
              || !customerDataScopeAllows(
                  verified,
                  schoolId,
                  source.get("owner_id", UUID.class),
                  source.get("source_category_id", UUID.class),
                  source.get("channel_id", UUID.class),
                  true)
              || !customerDataScopeAllows(
                  verified,
                  schoolId,
                  primary.get("owner_id", UUID.class),
                  primary.get("source_category_id", UUID.class),
                  primary.get("channel_id", UUID.class),
                  true)) throw new AccessDeniedException("仅可合并团队范围内同校同负责人的客户");
          if (source.get("version", Long.class) != expectedSourceVersion
              || primary.get("version", Long.class) != expectedPrimaryVersion)
            throw new CustomerConflict("VERSION_CONFLICT");
          if (Boolean.TRUE.equals(source.get("in_pool", Boolean.class))
              || Boolean.TRUE.equals(primary.get("in_pool", Boolean.class))
              || source.get("merged_into_id", UUID.class) != null
              || primary.get("merged_into_id", UUID.class) != null)
            throw new CustomerConflict("CUSTOMER_NOT_MERGEABLE");
          var children =
              sql.fetchOne(
                  "select exists(select 1 from admissions.customer where merged_into_id=?) as has_children",
                  sourceId);
          if (Boolean.TRUE.equals(children.get("has_children", Boolean.class)))
            throw new CustomerConflict("CUSTOMER_HAS_MERGED_RECORDS");
          int changed =
              sql.execute(
                  "update admissions.customer set merged_into_id=?,merged_at=clock_timestamp(),version=version+1"
                      + " where id=? and version=? and merged_into_id is null and in_pool=false",
                  primaryId,
                  sourceId,
                  expectedSourceVersion);
          if (changed != 1) throw new CustomerConflict("VERSION_CONFLICT");
          int primaryChanged =
              sql.execute(
                  "update admissions.customer set version=version+1"
                      + " where id=? and version=? and merged_into_id is null and in_pool=false",
                  primaryId,
                  expectedPrimaryVersion);
          if (primaryChanged != 1) throw new CustomerConflict("VERSION_CONFLICT");
          audit(verified, schoolId, sourceId, null, "MERGED", false);
          return new CustomerMergeResult(
              sourceId, primaryId, expectedSourceVersion + 1, expectedPrimaryVersion + 1);
        });
  }

  @Override
  public CustomerMergeResult reverseMerge(UUID sourceId, long expectedSourceVersion) {
    if (sourceId == null || expectedSourceVersion < 0)
      throw new IllegalArgumentException("需要客户和版本");
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var sourceLink =
              sql.fetchOne(
                  "select school_id,owner_id,source_category_id,channel_id,version,merged_into_id from admissions.customer where id=?",
                  sourceId);
          if (sourceLink == null
              || !verified.readableSchoolIds().contains(sourceLink.get("school_id", UUID.class))
              || !ownerAccounts(verified, sourceLink.get("school_id", UUID.class), false)
                  .contains(sourceLink.get("owner_id", UUID.class))
              || !customerDataScopeAllows(
                  verified,
                  sourceLink.get("school_id", UUID.class),
                  sourceLink.get("owner_id", UUID.class),
                  sourceLink.get("source_category_id", UUID.class),
                  sourceLink.get("channel_id", UUID.class),
                  false)) throw new AccessDeniedException("客户不存在或不可访问");
          var primaryId = sourceLink.get("merged_into_id", UUID.class);
          if (primaryId == null) throw new CustomerConflict("CUSTOMER_NOT_MERGED");
          if (!verified.maintainableSchoolIds().contains(sourceLink.get("school_id", UUID.class)))
            throw new AccessDeniedException("无该学校客户维护权限");
          var owners = ownerAccounts(verified, sourceLink.get("school_id", UUID.class), true);
          if (!owners.contains(sourceLink.get("owner_id", UUID.class)))
            throw new AccessDeniedException("客户不存在或不可访问");
          var locked =
              sql.fetch(
                  "select id,school_id,owner_id,source_category_id,channel_id,version,merged_into_id,in_pool from admissions.customer"
                      + " where id in (?,?) order by id for update",
                  sourceId,
                  primaryId);
          if (locked.size() != 2) throw new CustomerConflict("CUSTOMER_PRIMARY_NOT_AVAILABLE");
          var source =
              locked.stream()
                  .filter(row -> sourceId.equals(row.get("id", UUID.class)))
                  .findFirst()
                  .orElseThrow();
          var primary =
              locked.stream()
                  .filter(row -> primaryId.equals(row.get("id", UUID.class)))
                  .findFirst()
                  .orElseThrow();
          if (!primaryId.equals(source.get("merged_into_id", UUID.class)))
            throw new CustomerConflict("VERSION_CONFLICT");
          if (source.get("version", Long.class) != expectedSourceVersion)
            throw new CustomerConflict("VERSION_CONFLICT");
          if (primary == null
              || !owners.contains(primary.get("owner_id", UUID.class))
              || !source.get("school_id", UUID.class).equals(primary.get("school_id", UUID.class))
              || !customerDataScopeAllows(
                  verified,
                  source.get("school_id", UUID.class),
                  source.get("owner_id", UUID.class),
                  source.get("source_category_id", UUID.class),
                  source.get("channel_id", UUID.class),
                  true)
              || !customerDataScopeAllows(
                  verified,
                  primary.get("school_id", UUID.class),
                  primary.get("owner_id", UUID.class),
                  primary.get("source_category_id", UUID.class),
                  primary.get("channel_id", UUID.class),
                  true)) throw new AccessDeniedException("主档客户不存在或不可访问");
          if (primary.get("merged_into_id", UUID.class) != null
              || Boolean.TRUE.equals(primary.get("in_pool", Boolean.class)))
            throw new CustomerConflict("CUSTOMER_PRIMARY_NOT_AVAILABLE");
          int changed =
              sql.execute(
                  "update admissions.customer set merged_into_id=null,merged_at=null,version=version+1"
                      + " where id=? and version=? and merged_into_id=?",
                  sourceId,
                  expectedSourceVersion,
                  primaryId);
          if (changed != 1) throw new CustomerConflict("VERSION_CONFLICT");
          int primaryChanged =
              sql.execute(
                  "update admissions.customer set version=version+1 where id=? and version=?"
                      + " and merged_into_id is null and in_pool=false",
                  primaryId,
                  primary.get("version", Long.class));
          if (primaryChanged != 1) throw new CustomerConflict("VERSION_CONFLICT");
          audit(
              verified,
              source.get("school_id", UUID.class),
              sourceId,
              null,
              "MERGE_REVERSED",
              false);
          return new CustomerMergeResult(
              sourceId,
              primaryId,
              expectedSourceVersion + 1,
              primary.get("version", Long.class) + 1);
        });
  }

  @Override
  public List<CustomerQueries.MergedCustomer> mergedInto(UUID primaryId) {
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var primary = ownCustomer(verified, primaryId, true);
          if (!verified.maintainableSchoolIds().contains(primary.get("school_id", UUID.class)))
            throw new AccessDeniedException("无该学校客户维护权限");
          var owners = ownerAccounts(verified, primary.get("school_id", UUID.class), true);
          var ownerMarks = String.join(",", Collections.nCopies(owners.size(), "?"));
          var query =
              new StringBuilder(
                  "select id,name,version,merged_at from admissions.customer merged_customer where merged_into_id=?"
                      + " and owner_id in ("
                      + ownerMarks
                      + ")");
          var bindings = new ArrayList<Object>();
          bindings.add(primaryId);
          bindings.addAll(owners);
          appendCustomerDataScope(query, bindings, verified, true, "merged_customer");
          query.append(" order by merged_at,id");
          return sql.fetch(query.toString(), bindings.toArray())
              .map(
                  row ->
                      new CustomerQueries.MergedCustomer(
                          row.get("id", UUID.class),
                          row.get("name", String.class),
                          row.get("version", Long.class),
                          row.get("merged_at", java.time.OffsetDateTime.class).toString()));
        });
  }

  Record ownCustomer(ResourceScope scope, UUID id) {
    return ownCustomer(scope, id, false);
  }

  Record ownCustomer(ResourceScope scope, UUID id, boolean maintenance) {
    var row =
        sql.fetchOne(
            "select id,school_id,owner_id,name,phone,normalized_phone,channel_id,"
                + sourceColumns("customer")
                + PROFILE_COLUMNS
                + ",effective_consult_at,version from admissions.customer customer where customer.id=? and in_pool=false and merged_into_id is null",
            id);
    if (row == null) throw new AccessDeniedException("客户不存在或不可访问");
    var schoolId = row.get("school_id", UUID.class);
    if (!scope.readableSchoolIds().contains(schoolId)
        || (maintenance && !scope.maintainableSchoolIds().contains(schoolId)))
      throw new AccessDeniedException("客户不存在或不可访问");
    // 共享只授予查看：被共享人可读客户与跟进，但不能新增跟进或修改客户。
    if (!maintenance && sharedWith(scope, id)) return row;
    if (!ownerAccounts(scope, schoolId, maintenance).contains(row.get("owner_id", UUID.class))
        || !customerDataScopeAllows(
            scope,
            schoolId,
            row.get("owner_id", UUID.class),
            row.get("source_category_id", UUID.class),
            row.get("channel_id", UUID.class),
            maintenance)) throw new AccessDeniedException("客户不存在或不可访问");
    return row;
  }

  private void checkSharedMutation(CustomerActionScope actor, UUID id) {
    if (hasShare(actor.tenantId(), actor.accountId(), id)) {
      ownCustomer(actors.requireResourceScopeInTransaction("CUSTOMER"), id, true);
    }
  }

  private boolean sharedWith(ResourceScope scope, UUID customerId) {
    return hasShare(scope.tenantId(), scope.accountId(), customerId);
  }

  private boolean hasShare(UUID tenant, UUID account, UUID customerId) {
    return sql.fetchExists(
        sql.selectOne()
            .from("admissions.customer_share")
            .where(
                "tenant_id=? and customer_id=? and employee_id=? and revoked_at is null"
                    + " and (expires_at is null or expires_at>=(now() at time zone 'Asia/Shanghai')::date)",
                tenant,
                customerId,
                account));
  }

  private boolean customerDataScopeAllows(
      ResourceScope scope,
      UUID schoolId,
      UUID ownerId,
      UUID sourceCategoryId,
      UUID channelId,
      boolean maintenance) {
    return customerDataScopeAllows(
        scope.tenantId(),
        scope.accountId(),
        schoolId,
        ownerId,
        sourceCategoryId,
        channelId,
        maintenance);
  }

  private boolean customerDataScopeAllows(
      UUID tenantId,
      UUID accountId,
      UUID schoolId,
      UUID ownerId,
      UUID sourceCategoryId,
      UUID channelId,
      boolean maintenance) {
    String action = maintenance ? "CUSTOMER_MAINTAIN" : "CUSTOMER_READ";
    if (Objects.equals(ownerId, accountId)
        && (sql.fetchExists(
            sql.selectOne()
                .from("identity.active_account_permission")
                .where(
                    "tenant_id=? and account_id=? and school_id=? and action=? and effect='ALLOW'",
                    tenantId,
                    accountId,
                    schoolId,
                    action)))) return true;
    String rolePredicate = customerRoleDataScopePredicate("target_customer", maintenance);
    var result =
        sql.fetchOne(
            "select exists(select 1 from (select ?::uuid as owner_id,?::uuid as school_id,?::uuid as source_category_id,?::uuid as channel_id) target_customer where "
                + rolePredicate
                + ")",
            ownerId,
            schoolId,
            sourceCategoryId,
            channelId,
            tenantId,
            accountId);
    return result != null && Boolean.TRUE.equals(result.get(0, Boolean.class));
  }

  private void requireCustomerClaimSourceScope(
      ResourceScope scope, UUID schoolId, UUID sourceCategoryId, UUID channelId) {
    if (schoolId == null
        || !scope.maintainableSchoolIds().contains(schoolId)
        || !customerDataScopeAllows(
            scope, schoolId, scope.accountId(), sourceCategoryId, channelId, true))
      throw new AccessDeniedException("当前角色不在该客户来源/渠道维护范围内");
  }

  Set<UUID> ownerAccounts(ResourceScope scope, UUID schoolId, boolean maintenance) {
    if (!scope.readableSchoolIds().contains(schoolId)
        || (maintenance && !scope.maintainableSchoolIds().contains(schoolId)))
      throw new AccessDeniedException("无该学校客户操作权限");
    var owners = new LinkedHashSet<UUID>();
    var action = "CUSTOMER_" + (maintenance ? "MAINTAIN" : "READ");
    var accessLevel = maintenance ? "MAINTAIN" : "READ";
    if (scope.tenantAdmin()
        || sql.fetchExists(
            sql.selectOne()
                .from("identity.active_account_permission")
                .where(
                    "tenant_id=? and account_id=? and school_id=? and action=? and effect='ALLOW'",
                    scope.tenantId(),
                    scope.accountId(),
                    schoolId,
                    action))) owners.add(scope.accountId());
    owners.addAll(
        sql.fetch(
                """
                select distinct candidate.account_id
                from identity.account_role assignment
                join identity.permission_role role on role.tenant_id=assignment.tenant_id
                  and role.id=assignment.role_id and role.active
                join identity.role_action grant_rule on grant_rule.tenant_id=role.tenant_id
                  and grant_rule.role_id=role.id and grant_rule.action=? and grant_rule.effect='ALLOW'
                join lateral (
                  select cast(? as uuid) as account_id
                  union
                  select employee.account_id
                  from organization.employee employee
                  where employee.tenant_id=assignment.tenant_id
                    and employee.school_id=assignment.school_id
                    and not exists (select 1 from identity.role_team_scope configured_team
                      where configured_team.tenant_id=assignment.tenant_id
                        and configured_team.role_id=assignment.role_id
                        and configured_team.school_id=assignment.school_id
                        and configured_team.resource_kind='CUSTOMER'
                        and configured_team.access_level=?)
                    and exists (select 1 from identity.role_department_scope configured_department
                      where configured_department.tenant_id=assignment.tenant_id
                        and configured_department.role_id=assignment.role_id
                        and configured_department.school_id=assignment.school_id
                        and configured_department.resource_kind='CUSTOMER'
                        and configured_department.access_level=?)
                  union
                  select team.member_account_id
                  from identity.role_team_member team
                  where team.tenant_id=assignment.tenant_id
                    and team.role_id=assignment.role_id
                    and team.school_id=assignment.school_id
                    and team.resource_kind='CUSTOMER'
                    and team.access_level=?
                ) candidate on true
                where assignment.tenant_id=? and assignment.account_id=? and assignment.school_id=?
                  and (
                    not exists (select 1 from identity.role_department_scope configured
                      where configured.tenant_id=assignment.tenant_id
                        and configured.role_id=assignment.role_id
                        and configured.school_id=assignment.school_id
                        and configured.resource_kind='CUSTOMER' and configured.access_level=?)
                    or exists (select 1 from identity.role_department_scope configured
                      where configured.tenant_id=assignment.tenant_id
                        and configured.role_id=assignment.role_id
                        and configured.school_id=assignment.school_id
                        and configured.resource_kind='CUSTOMER' and configured.access_level=?
                        and exists (select 1 from organization.employee employee
                          where employee.tenant_id=assignment.tenant_id
                            and employee.school_id=assignment.school_id
                            and employee.account_id=candidate.account_id
                            and (
                              (configured.scope_mode='ALL_CURRENT_AND_FUTURE'
                                and employee.department_id is not null)
                              or exists (select 1 from identity.role_department_member member
                                where member.tenant_id=configured.tenant_id
                                  and member.role_id=configured.role_id
                                  and member.school_id=configured.school_id
                                  and member.resource_kind=configured.resource_kind
                                  and member.access_level=configured.access_level
                                  and (
                                    member.department_id=employee.department_id
                                    or (member.include_subdepartments and exists (
                                      with recursive ancestors(id,parent_id) as (
                                        select unit.id,unit.parent_id from organization.unit unit
                                          where unit.tenant_id=configured.tenant_id
                                            and unit.id=employee.department_id
                                            and unit.school_id=assignment.school_id
                                            and unit.kind='DEPARTMENT'
                                        union
                                        select parent.id,parent.parent_id
                                        from organization.unit parent
                                          join ancestors child on child.parent_id=parent.id
                                        where parent.tenant_id=configured.tenant_id
                                          and parent.school_id=assignment.school_id
                                          and parent.kind='DEPARTMENT'
                                      )
                                      select 1 from ancestors where ancestors.id=member.department_id
                                    ))
                                  )
                              )
                            )
                        )
                    )
                  )
                """,
                action,
                scope.accountId(),
                accessLevel,
                accessLevel,
                accessLevel,
                scope.tenantId(),
                scope.accountId(),
                schoolId,
                accessLevel,
                accessLevel)
            .map(row -> row.get("account_id", UUID.class)));
    return owners;
  }

  /** 同校匿名查重只返回是否重复，不泄露客户身份，也不跨学校关联手机号。 */
  private UUID findDuplicate(UUID schoolId, String normalized) {
    var found =
        sql.fetchOne(
            "select id from admissions.customer where normalized_phone=? and school_id=? limit 1",
            normalized,
            schoolId);
    return found == null ? null : found.get("id", UUID.class);
  }

  private static String cleanDuplicateOverrideReason(String input) {
    if (input == null) return null;
    var value = input.strip();
    if (value.isEmpty()) return null;
    if (value.length() > 300 || value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("重复客户例外原因不能超过 300 字");
    return value;
  }

  private static String name(String input) {
    var value = input == null ? "" : input.strip();
    if (value.isEmpty()
        || value.length() > 50
        || value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("客户姓名必填且不超过 50 字");
    return value;
  }

  private static String phone(String input) {
    var value = input == null ? "" : input.strip();
    if (!value.matches("[+0-9() -]{5,30}")) throw new IllegalArgumentException("联系电话格式无效");
    var normalized = DuplicatePhoneNormalizer.normalize(value);
    if (normalized == null || !normalized.replace("-", "").matches("\\+?[0-9]{5,20}"))
      throw new IllegalArgumentException("联系电话格式无效");
    return value;
  }

  static String masked(String value) {
    return "****" + value.substring(Math.max(0, value.length() - 4));
  }

  private Customer view(Record row, boolean showChannel) {
    return view(
        row,
        showChannel,
        row.field("owner_id") != null
            && actors
                .requireIdentityInTransaction()
                .accountId()
                .equals(row.get("owner_id", UUID.class)));
  }

  private Customer view(Record row, boolean showChannel, boolean ownedByMe) {
    var effectiveConsultAt = row.get("effective_consult_at", java.time.OffsetDateTime.class);
    return new Customer(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        masked(row.get("normalized_phone", String.class)),
        showChannel
                && canReadChannel(
                    row.get("school_id", UUID.class), row.get("channel_id", UUID.class))
            ? row.get("channel_id", UUID.class)
            : null,
        row.get("source_category_id", UUID.class),
        row.get("source_category_name", String.class),
        row.get("customer_type_code", String.class),
        row.get("customer_type_label", String.class),
        row.get("student_status", Integer.class),
        CustomerStudentStatuses.label(row.get("student_status", Integer.class)),
        row.get("no_sign_reason_code", String.class),
        row.get("no_sign_reason_label", String.class),
        row.get("version", Long.class),
        effectiveConsultAt == null ? null : effectiveConsultAt.toString(),
        row.get("campaign_id", UUID.class),
        row.get("campaign_name", String.class),
        ownedByMe,
        row.field("shared_only") != null
            && Boolean.TRUE.equals(row.get("shared_only", Boolean.class)));
  }

  private String requireAvailableSource(UUID schoolId, UUID sourceCategoryId) {
    if (sourceCategoryId == null) return null;
    var row =
        sql.fetchOne(
            "select c.name from admissions.source_category c join admissions.school_source_option o "
                + "on o.tenant_id=c.tenant_id and o.category_id=c.id "
                + "where o.school_id=? and c.id=? and c.active",
            schoolId,
            sourceCategoryId);
    if (row == null) throw new CustomerConflict("SOURCE_UNAVAILABLE");
    return row.get("name", String.class);
  }

  /** 客户只能关联同校计划中或进行中的市场活动；空值表示不关联。 */
  private String requireAvailableCampaign(UUID schoolId, UUID campaignId) {
    if (campaignId == null) return null;
    var row =
        sql.fetchOne(
            "select name from admissions.marketing_campaign where school_id=? and id=? and status in ('PLANNED','ACTIVE')",
            schoolId,
            campaignId);
    if (row == null) throw new CustomerConflict("CAMPAIGN_UNAVAILABLE");
    return row.get("name", String.class);
  }

  private String createFingerprint(CustomerCreate command, String name, String phone) {
    var values =
        new ArrayList<>(
            List.of(
                command.schoolId().toString(),
                name,
                phone,
                Objects.toString(command.channelId(), "")));
    if (command.sourceCategoryId() != null) values.add(command.sourceCategoryId().toString());
    values.add(Objects.toString(command.campaignId(), ""));
    return fingerprint(values.toArray(String[]::new));
  }

  private boolean canReadChannel(UUID schoolId) {
    try {
      return actors
          .requireResourceScopeInTransaction("CHANNEL")
          .readableSchoolIds()
          .contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private boolean canReadChannel(UUID schoolId, UUID channelId) {
    if (channelId == null || !canReadChannel(schoolId)) return false;
    try {
      return actors.requireChannelEntityScopeInTransaction(schoolId, false).allows(channelId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  static String fingerprint(String... values) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var value : values) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private void audit(
      ResourceScope scope, UUID school, UUID id, UUID request, String action, boolean duplicate) {
    audit(scope.tenantId(), scope.accountId(), school, id, request, action, duplicate);
  }

  private void audit(
      Actor actor, UUID school, UUID id, UUID request, String action, boolean duplicate) {
    audit(actor.tenantId(), actor.accountId(), school, id, request, action, duplicate);
  }

  private void audit(
      UUID tenantId,
      UUID actorId,
      UUID school,
      UUID id,
      UUID request,
      String action,
      boolean duplicate) {
    sql.execute(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,duplicate_confirmed,trace_id) values (?,?,?,?,?,?,?,?)",
        tenantId,
        actorId,
        school,
        id,
        request,
        action,
        duplicate,
        RequestTrace.id());
  }

  private void auditCustomerEvent(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID customerId,
      UUID requestId,
      String action,
      String detail) {
    sql.execute(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,detail,trace_id) values (?,?,?,?,?,?,?,?)",
        tenantId,
        actorId,
        schoolId,
        customerId,
        requestId,
        action,
        detail,
        RequestTrace.id());
  }

  /** 带字段级变前变后的审计写入；change_detail 只含真正变化的字段。 */
  private void audit(
      Actor actor,
      UUID school,
      UUID id,
      UUID request,
      String action,
      boolean duplicate,
      String changeDetail) {
    audit(
        actor.tenantId(), actor.accountId(), school, id, request, action, duplicate, changeDetail);
  }

  private void audit(
      UUID tenantId,
      UUID actorId,
      UUID school,
      UUID id,
      UUID request,
      String action,
      boolean duplicate,
      String changeDetail) {
    sql.execute(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,duplicate_confirmed,change_detail,trace_id) values (?,?,?,?,?,?,?,cast(? as jsonb),?)",
        tenantId,
        actorId,
        school,
        id,
        request,
        action,
        duplicate,
        changeDetail,
        RequestTrace.id());
  }

  private void auditCustomerEvent(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID customerId,
      UUID requestId,
      String action,
      String detail,
      String changeDetail) {
    sql.execute(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,detail,change_detail,trace_id) values (?,?,?,?,?,?,?,cast(? as jsonb),?)",
        tenantId,
        actorId,
        schoolId,
        customerId,
        requestId,
        action,
        detail,
        changeDetail,
        RequestTrace.id());
  }

  /** 审计展示用的负责人名称；未分配显示占位，查不到姓名时退回账号标识。 */
  private String ownerDisplay(UUID accountId) {
    if (accountId == null) return "（未分配）";
    var name = organization.employeeDisplayName(accountId);
    return name == null || name.isBlank() ? accountId.toString() : name;
  }
}
