package org.teraschool.admissions.internal;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerAccessRequest;
import org.teraschool.admissions.api.CustomerAccessRequestCommands;
import org.teraschool.admissions.api.CustomerAccessRequestQueries;
import org.teraschool.admissions.api.CustomerConflict;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/** 公转私（客户归属变更申请）与共享申请；申请可由本人撤回，审批与撤销共享需要审核动作。 */
@Service
class CustomerAccessRequestService
    implements CustomerAccessRequestQueries, CustomerAccessRequestCommands {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private static final int DEFAULT_VALID_DAYS = 7;
  private static final String SELECT_COLUMNS =
      "r.id,r.school_id,r.customer_id,r.applicant_id,r.reason,r.status,r.decision_reason,"
          + "r.created_at,r.decided_at,r.requested_until,r.version,"
          + "c.name as customer_name,c.normalized_phone,"
          + "(select e.name from organization.employee e where e.tenant_id=r.tenant_id"
          + " and e.account_id=r.applicant_id order by e.active desc,e.id limit 1) as applicant_name,"
          + "(select e.name from organization.employee e where e.tenant_id=r.tenant_id"
          + " and e.account_id=r.decided_by order by e.active desc,e.id limit 1) as decided_by_name";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final OrganizationQueries organization;

  CustomerAccessRequestService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      OrganizationQueries organization) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.organization = organization;
  }

  // ---------- 查询 ----------

  @Override
  public CustomerAccessRequest.CustomerAccessRequestPage transferRequests(
      UUID schoolId, String status, int page, int size) {
    return listRequests("transfer", schoolId, status, page, size);
  }

  @Override
  public CustomerAccessRequest.CustomerAccessRequestPage shareRequests(
      UUID schoolId, String status, int page, int size) {
    return listRequests("share", schoolId, status, page, size);
  }

  private CustomerAccessRequest.CustomerAccessRequestPage listRequests(
      String kind, UUID schoolId, String status, int page, int size) {
    if (schoolId == null) throw new IllegalArgumentException("需要指定学校");
    var safePage = Math.max(1, page);
    var safeSize = Math.min(100, Math.max(1, size));
    var normalizedStatus = normalizeStatusFilter(status);
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户查看权限");
          var audit = hasAction("CUSTOMER_ACCESS_AUDIT", schoolId);
          var table = table(kind);
          var where = new StringBuilder(" where r.tenant_id=? and r.school_id=?");
          var bindings = new ArrayList<Object>(List.of(scope.tenantId(), schoolId));
          if (normalizedStatus != null) {
            where.append(" and r.status=?");
            bindings.add(normalizedStatus);
          }
          if (!audit) {
            where.append(" and r.applicant_id=?");
            bindings.add(verified.accountId());
          }
          var count =
              sql.fetchOne(
                      "select count(*) as count from admissions." + table + " r" + where,
                      bindings.toArray())
                  .get("count", Long.class);
          var offset = (long) (safePage - 1) * safeSize;
          var pageBindings = new ArrayList<>(bindings);
          pageBindings.add(safeSize + 1);
          pageBindings.add(offset);
          var rows =
              sql.fetch(
                  "select "
                      + SELECT_COLUMNS
                      + targetColumns(kind)
                      + " from admissions."
                      + table
                      + " r join admissions.customer c on c.tenant_id=r.tenant_id and c.id=r.customer_id"
                      + where
                      + " order by r.created_at desc,r.id desc limit ? offset ?",
                  pageBindings.toArray());
          var items = new ArrayList<CustomerAccessRequest>();
          for (var row : rows) items.add(view(kind, row));
          var hasMore = items.size() > safeSize;
          if (hasMore) items = new ArrayList<>(items.subList(0, safeSize));
          return new CustomerAccessRequest.CustomerAccessRequestPage(
              items, safePage, safeSize, hasMore);
        });
  }

  private static String shareTargetColumns(String kind) {
    if (!"share".equals(kind)) return "";
    return ",(select string_agg(t.employee_id::text||'|'||e.name, '、' order by t.employee_id)"
        + " from admissions.customer_share_request_target t"
        + " join organization.employee e on e.tenant_id=t.tenant_id and e.account_id=t.employee_id"
        + " where t.tenant_id=r.tenant_id and t.request_id=r.id) as share_target_names";
  }

  @Override
  public List<CustomerAccessRequest.ShareGrant> shares(UUID customerId) {
    if (customerId == null) throw new IllegalArgumentException("需要客户");
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var customer =
              sql.fetchOne(
                  "select school_id,owner_id,in_pool,merged_into_id from admissions.customer where tenant_id=? and id=?",
                  scope.tenantId(),
                  customerId);
          if (customer == null
              || !verified.readableSchoolIds().contains(customer.get("school_id", UUID.class)))
            throw new AccessDeniedException("客户不存在或不可访问");
          var rows =
              sql.fetch(
                  "select s.id,s.customer_id,s.employee_id,s.created_at,s.version,c.name as customer_name,"
                      + "(select e.name from organization.employee e where e.tenant_id=s.tenant_id"
                      + " and e.account_id=s.employee_id order by e.active desc,e.id limit 1) as employee_name,"
                      + "(select e.name from organization.employee e where e.tenant_id=s.tenant_id"
                      + " and e.account_id=s.granted_by order by e.active desc,e.id limit 1) as granted_by_name"
                      + " from admissions.customer_share s join admissions.customer c"
                      + " on c.tenant_id=s.tenant_id and c.id=s.customer_id"
                      + " where s.tenant_id=? and s.customer_id=? and s.revoked_at is null"
                      + " order by s.created_at,s.id",
                  scope.tenantId(),
                  customerId);
          var result = new ArrayList<CustomerAccessRequest.ShareGrant>();
          for (var row : rows)
            result.add(
                new CustomerAccessRequest.ShareGrant(
                    row.get("id", UUID.class),
                    row.get("customer_id", UUID.class),
                    row.get("customer_name", String.class),
                    row.get("employee_id", UUID.class),
                    row.get("employee_name", String.class),
                    row.get("granted_by_name", String.class),
                    text(row.get("created_at", OffsetDateTime.class)),
                    row.get("version", Long.class)));
          return List.copyOf(result);
        });
  }

  // ---------- 公转私申请 ----------

  @Override
  public CustomerAccessRequest createTransfer(TransferCreate command) {
    if (command == null
        || command.requestId() == null
        || command.customerId() == null
        || command.targetOwnerId() == null) throw new IllegalArgumentException("需要客户、目标负责人和请求身份");
    var reason = requireReason(command.reason());
    var until = requestedUntil(command.requestedUntil());
    var verified = actors.requireAction("CUSTOMER_TRANSFER_APPLY");
    return tx.execute(
        verified.tenantId(),
        () -> {
          schools.lockTenant(verified.tenantId());
          var actor = actors.requireActionInTransaction("CUSTOMER_TRANSFER_APPLY");
          var digest =
              CustomerService.fingerprint(
                  "TRANSFER",
                  command.customerId().toString(),
                  command.targetOwnerId().toString(),
                  reason,
                  until.toString());
          var previous =
              sql.fetchOne(
                  "select id,customer_id,fingerprint,target_owner_id,status,version from admissions.customer_transfer_request where tenant_id=? and applicant_id=? and request_id=?",
                  verified.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!command.customerId().equals(previous.get("customer_id", UUID.class))
                || !command.targetOwnerId().equals(previous.get("target_owner_id", UUID.class))
                || !digest.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            return loadTransfer(verified.tenantId(), previous.get("id", UUID.class));
          }
          var customer =
              requireApplicableCustomer(
                  verified.tenantId(), actor.accountId(), command.customerId(), true);
          var schoolId = customer.get("school_id", UUID.class);
          if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校公转私申请权限");
          if (!organization.isActiveCustomerOwner(schoolId, command.targetOwnerId()))
            throw new IllegalArgumentException("目标负责人不在本校可归属员工范围内");
          if (command.targetOwnerId().equals(customer.get("owner_id", UUID.class)))
            throw new CustomerConflict("CUSTOMER_ALREADY_OWNED_BY_TARGET");
          if (sql.fetchExists(
              sql.selectOne()
                  .from("admissions.customer_transfer_request")
                  .where(
                      "tenant_id=? and customer_id=? and status='PENDING'",
                      verified.tenantId(),
                      command.customerId())))
            throw new CustomerConflict("TRANSFER_REQUEST_PENDING");
          var id = UUID.randomUUID();
          sql.execute(
              "insert into admissions.customer_transfer_request(id,tenant_id,school_id,customer_id,applicant_id,target_owner_id,request_id,customer_version,fingerprint,reason,requested_until,status) values (?,?,?,?,?,?,?,?,?,?,?,'PENDING')",
              id,
              verified.tenantId(),
              schoolId,
              command.customerId(),
              actor.accountId(),
              command.targetOwnerId(),
              command.requestId(),
              customer.get("version", Long.class),
              digest,
              reason,
              until);
          audit(
              verified.tenantId(),
              actor.accountId(),
              schoolId,
              command.customerId(),
              id,
              "TRANSFER_REQUESTED",
              "目标负责人=" + command.targetOwnerId());
          return loadTransfer(verified.tenantId(), id);
        });
  }

  @Override
  public CustomerAccessRequest decideTransfer(UUID requestId, Decision command) {
    var decision = validateDecision(command);
    var verified = actors.requireAction("CUSTOMER_ACCESS_AUDIT");
    return tx.execute(
        verified.tenantId(),
        () -> {
          schools.lockTenant(verified.tenantId());
          var actor = actors.requireActionInTransaction("CUSTOMER_ACCESS_AUDIT");
          var row = lockRequest("transfer", requestId, actor.schools());
          var status = row.get("status", String.class);
          var targetStatus = decision.approve() ? "APPROVED" : "REJECTED";
          if (!"PENDING".equals(status)) {
            if (targetStatus.equals(status)) return loadTransfer(verified.tenantId(), requestId);
            throw new CustomerConflict("ACCESS_REQUEST_ALREADY_DECIDED");
          }
          if (isDue(row)) {
            expire("transfer", row);
            throw new CustomerConflict("ACCESS_REQUEST_EXPIRED");
          }
          var schoolId = row.get("school_id", UUID.class);
          if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校审批权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          var applicantId = row.get("applicant_id", UUID.class);
          if (actor.accountId().equals(applicantId)) throw new AccessDeniedException("不能审批本人提交的申请");
          if (row.get("version", Long.class) != decision.expectedVersion())
            throw new CustomerConflict("VERSION_CONFLICT");
          if (decision.approve()) {
            var customerId = row.get("customer_id", UUID.class);
            var targetOwnerId = row.get("target_owner_id", UUID.class);
            var customer =
                sql.fetchOne(
                    "select id,school_id,owner_id,in_pool,version,merged_into_id from admissions.customer where tenant_id=? and id=? for update",
                    verified.tenantId(),
                    customerId);
            if (customer == null
                || customer.get("merged_into_id", UUID.class) != null
                || sql.fetchExists(
                    sql.selectOne()
                        .from("admissions.customer_student_link")
                        .where("customer_id=?", customerId)))
              throw new CustomerConflict("CUSTOMER_NOT_ASSIGNABLE");
            if (!organization.isActiveCustomerOwner(schoolId, targetOwnerId))
              throw new IllegalArgumentException("目标负责人已不在本校可归属员工范围内");
            if (Boolean.TRUE.equals(customer.get("in_pool", Boolean.class))) {
              var updated =
                  sql.execute(
                      "update admissions.customer set owner_id=?,in_pool=false,owner_assigned_at=CURRENT_TIMESTAMP,version=version+1 where tenant_id=? and id=? and in_pool=true and version=?",
                      targetOwnerId,
                      verified.tenantId(),
                      customerId,
                      row.get("customer_version", Long.class));
              if (updated != 1) throw new CustomerConflict("TRANSFER_CUSTOMER_CHANGED");
            } else {
              if (customer.get("version", Long.class) != row.get("customer_version", Long.class))
                throw new CustomerConflict("TRANSFER_CUSTOMER_CHANGED");
              var updated =
                  sql.execute(
                      "update admissions.customer set owner_id=?,owner_assigned_at=CURRENT_TIMESTAMP,version=version+1 where tenant_id=? and id=? and version=? and in_pool=false",
                      targetOwnerId,
                      verified.tenantId(),
                      customerId,
                      row.get("customer_version", Long.class));
              if (updated != 1) throw new CustomerConflict("TRANSFER_CUSTOMER_CHANGED");
            }
          }
          var persistedReason = decision.reason().isEmpty() ? null : decision.reason();
          var updated =
              sql.execute(
                  "update admissions.customer_transfer_request set status=?,decision_reason=?,decided_by=?,decided_at=CURRENT_TIMESTAMP,version=version+1 where id=? and version=? and status='PENDING'",
                  targetStatus,
                  persistedReason,
                  actor.accountId(),
                  requestId,
                  decision.expectedVersion());
          if (updated != 1) throw new CustomerConflict("VERSION_CONFLICT");
          audit(
              verified.tenantId(),
              actor.accountId(),
              schoolId,
              row.get("customer_id", UUID.class),
              requestId,
              decision.approve() ? "TRANSFER_APPROVED" : "TRANSFER_REJECTED",
              (decision.reason().isEmpty() ? "" : decision.reason()));
          return loadTransfer(verified.tenantId(), requestId);
        });
  }

  @Override
  public CustomerAccessRequest withdrawTransfer(UUID requestId, long expectedVersion) {
    var verified = actors.requireAction("CUSTOMER_TRANSFER_APPLY");
    return tx.execute(
        verified.tenantId(),
        () -> {
          schools.lockTenant(verified.tenantId());
          var actor = actors.requireActionInTransaction("CUSTOMER_TRANSFER_APPLY");
          var row = lockRequest("transfer", requestId, null);
          if (!actor.accountId().equals(row.get("applicant_id", UUID.class)))
            throw new AccessDeniedException("只能撤回本人提交的申请");
          if (!"PENDING".equals(row.get("status", String.class)))
            throw new CustomerConflict("ACCESS_REQUEST_ALREADY_DECIDED");
          if (row.get("version", Long.class) != expectedVersion)
            throw new CustomerConflict("VERSION_CONFLICT");
          sql.execute(
              "update admissions.customer_transfer_request set status='WITHDRAWN',decided_at=CURRENT_TIMESTAMP,version=version+1 where id=? and version=? and status='PENDING'",
              requestId,
              expectedVersion);
          audit(
              verified.tenantId(),
              actor.accountId(),
              row.get("school_id", UUID.class),
              row.get("customer_id", UUID.class),
              requestId,
              "TRANSFER_WITHDRAWN",
              null);
          return loadTransfer(verified.tenantId(), requestId);
        });
  }

  // ---------- 共享申请 ----------

  @Override
  public CustomerAccessRequest createShare(ShareCreate command) {
    if (command == null || command.requestId() == null || command.customerId() == null)
      throw new IllegalArgumentException("需要客户和请求身份");
    var reason = requireReason(command.reason());
    var until = requestedUntil(command.requestedUntil());
    var employees = normalizeTargets(command.employeeIds());
    var verified = actors.requireAction("CUSTOMER_SHARE_APPLY");
    return tx.execute(
        verified.tenantId(),
        () -> {
          schools.lockTenant(verified.tenantId());
          var actor = actors.requireActionInTransaction("CUSTOMER_SHARE_APPLY");
          var digest =
              CustomerService.fingerprint(
                  "SHARE",
                  command.customerId().toString(),
                  employees.stream()
                      .map(UUID::toString)
                      .reduce("", (left, right) -> left + "," + right),
                  reason,
                  until.toString());
          var previous =
              sql.fetchOne(
                  "select id,customer_id,fingerprint,status from admissions.customer_share_request where tenant_id=? and applicant_id=? and request_id=?",
                  verified.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!command.customerId().equals(previous.get("customer_id", UUID.class))
                || !digest.equals(previous.get("fingerprint", String.class)))
              throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
            return loadShare(verified.tenantId(), previous.get("id", UUID.class));
          }
          var customer =
              requireApplicableCustomer(
                  verified.tenantId(), actor.accountId(), command.customerId(), false);
          var schoolId = customer.get("school_id", UUID.class);
          if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校共享申请权限");
          if (!actor.accountId().equals(customer.get("owner_id", UUID.class)))
            throw new AccessDeniedException("只能共享本人负责的客户");
          for (var employeeId : employees) {
            if (employeeId.equals(actor.accountId()))
              throw new IllegalArgumentException("共享对象不能包含负责人本人");
            if (!organization.isActiveCustomerOwner(schoolId, employeeId))
              throw new IllegalArgumentException("共享对象不在本校可归属员工范围内");
          }
          if (sql.fetchExists(
              sql.selectOne()
                  .from("admissions.customer_share_request")
                  .where(
                      "tenant_id=? and customer_id=? and status='PENDING'",
                      verified.tenantId(),
                      command.customerId()))) throw new CustomerConflict("SHARE_REQUEST_PENDING");
          var id = UUID.randomUUID();
          sql.execute(
              "insert into admissions.customer_share_request(id,tenant_id,school_id,customer_id,applicant_id,request_id,fingerprint,reason,requested_until,status) values (?,?,?,?,?,?,?,?,?,'PENDING')",
              id,
              verified.tenantId(),
              schoolId,
              command.customerId(),
              actor.accountId(),
              command.requestId(),
              digest,
              reason,
              until);
          for (var employeeId : employees)
            sql.execute(
                "insert into admissions.customer_share_request_target(tenant_id,request_id,employee_id) values (?,?,?)",
                verified.tenantId(),
                id,
                employeeId);
          audit(
              verified.tenantId(),
              actor.accountId(),
              schoolId,
              command.customerId(),
              id,
              "SHARE_REQUESTED",
              "共享对象=" + employees);
          return loadShare(verified.tenantId(), id);
        });
  }

  @Override
  public CustomerAccessRequest decideShare(UUID requestId, Decision command) {
    var decision = validateDecision(command);
    var verified = actors.requireAction("CUSTOMER_ACCESS_AUDIT");
    return tx.execute(
        verified.tenantId(),
        () -> {
          schools.lockTenant(verified.tenantId());
          var actor = actors.requireActionInTransaction("CUSTOMER_ACCESS_AUDIT");
          var row = lockRequest("share", requestId, actor.schools());
          var status = row.get("status", String.class);
          var targetStatus = decision.approve() ? "APPROVED" : "REJECTED";
          if (!"PENDING".equals(status)) {
            if (targetStatus.equals(status)) return loadShare(verified.tenantId(), requestId);
            throw new CustomerConflict("ACCESS_REQUEST_ALREADY_DECIDED");
          }
          if (isDue(row)) {
            expire("share", row);
            throw new CustomerConflict("ACCESS_REQUEST_EXPIRED");
          }
          var schoolId = row.get("school_id", UUID.class);
          if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校审批权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
          var applicantId = row.get("applicant_id", UUID.class);
          if (actor.accountId().equals(applicantId)) throw new AccessDeniedException("不能审批本人提交的申请");
          if (row.get("version", Long.class) != decision.expectedVersion())
            throw new CustomerConflict("VERSION_CONFLICT");
          var customerId = row.get("customer_id", UUID.class);
          if (decision.approve()) {
            var customer =
                sql.fetchOne(
                    "select id,owner_id,in_pool,version,merged_into_id from admissions.customer where tenant_id=? and id=? for update",
                    verified.tenantId(),
                    customerId);
            if (customer == null
                || customer.get("merged_into_id", UUID.class) != null
                || Boolean.TRUE.equals(customer.get("in_pool", Boolean.class))
                || !applicantId.equals(customer.get("owner_id", UUID.class)))
              throw new CustomerConflict("SHARE_CUSTOMER_CHANGED");
            var targets =
                sql.fetch(
                    "select employee_id from admissions.customer_share_request_target where tenant_id=? and request_id=?",
                    verified.tenantId(),
                    requestId);
            for (var target : targets) {
              var employeeId = target.get("employee_id", UUID.class);
              if (!organization.isActiveCustomerOwner(schoolId, employeeId)) continue;
              sql.execute(
                  "insert into admissions.customer_share(id,tenant_id,school_id,customer_id,employee_id,granted_by,request_id,expires_at) values (?,?,?,?,?,?,?,?) on conflict (tenant_id,customer_id,employee_id) where revoked_at is null do nothing",
                  UUID.randomUUID(),
                  verified.tenantId(),
                  schoolId,
                  customerId,
                  employeeId,
                  actor.accountId(),
                  requestId,
                  row.get("requested_until", LocalDate.class));
            }
          }
          var persistedReason = decision.reason().isEmpty() ? null : decision.reason();
          var updated =
              sql.execute(
                  "update admissions.customer_share_request set status=?,decision_reason=?,decided_by=?,decided_at=CURRENT_TIMESTAMP,version=version+1 where id=? and version=? and status='PENDING'",
                  targetStatus,
                  persistedReason,
                  actor.accountId(),
                  requestId,
                  decision.expectedVersion());
          if (updated != 1) throw new CustomerConflict("VERSION_CONFLICT");
          audit(
              verified.tenantId(),
              actor.accountId(),
              schoolId,
              customerId,
              requestId,
              decision.approve() ? "SHARE_APPROVED" : "SHARE_REJECTED",
              decision.reason());
          return loadShare(verified.tenantId(), requestId);
        });
  }

  @Override
  public CustomerAccessRequest withdrawShare(UUID requestId, long expectedVersion) {
    var verified = actors.requireAction("CUSTOMER_SHARE_APPLY");
    return tx.execute(
        verified.tenantId(),
        () -> {
          schools.lockTenant(verified.tenantId());
          var actor = actors.requireActionInTransaction("CUSTOMER_SHARE_APPLY");
          var row = lockRequest("share", requestId, null);
          if (!actor.accountId().equals(row.get("applicant_id", UUID.class)))
            throw new AccessDeniedException("只能撤回本人提交的申请");
          if (!"PENDING".equals(row.get("status", String.class)))
            throw new CustomerConflict("ACCESS_REQUEST_ALREADY_DECIDED");
          if (row.get("version", Long.class) != expectedVersion)
            throw new CustomerConflict("VERSION_CONFLICT");
          sql.execute(
              "update admissions.customer_share_request set status='WITHDRAWN',decided_at=CURRENT_TIMESTAMP,version=version+1 where id=? and version=? and status='PENDING'",
              requestId,
              expectedVersion);
          audit(
              verified.tenantId(),
              actor.accountId(),
              row.get("school_id", UUID.class),
              row.get("customer_id", UUID.class),
              requestId,
              "SHARE_WITHDRAWN",
              null);
          return loadShare(verified.tenantId(), requestId);
        });
  }

  @Override
  public void revokeShare(UUID customerId, UUID employeeId) {
    if (customerId == null || employeeId == null) throw new IllegalArgumentException("需要客户和共享对象");
    var scope = actors.requireResourceScope("CUSTOMER");
    tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var share =
              sql.fetchOne(
                  "select s.id,s.school_id,c.owner_id,s.request_id from admissions.customer_share s join admissions.customer c on c.tenant_id=s.tenant_id and c.id=s.customer_id where s.tenant_id=? and s.customer_id=? and s.employee_id=? and s.revoked_at is null",
                  verified.tenantId(),
                  customerId,
                  employeeId);
          if (share == null) throw new CustomerConflict("SHARE_NOT_FOUND");
          var schoolId = share.get("school_id", UUID.class);
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("客户不存在或不可访问");
          var isOwner = verified.accountId().equals(share.get("owner_id", UUID.class));
          if (!isOwner && !hasAction("CUSTOMER_ACCESS_AUDIT", schoolId))
            throw new AccessDeniedException("只有负责人或审核人可以撤销共享");
          var updated =
              sql.execute(
                  "update admissions.customer_share set revoked_at=CURRENT_TIMESTAMP,revoked_by=?,version=version+1 where tenant_id=? and customer_id=? and employee_id=? and revoked_at is null",
                  verified.accountId(),
                  verified.tenantId(),
                  customerId,
                  employeeId);
          if (updated != 1) throw new CustomerConflict("SHARE_NOT_FOUND");
          audit(
              verified.tenantId(),
              verified.accountId(),
              schoolId,
              customerId,
              share.get("request_id", UUID.class),
              "SHARE_REVOKED",
              "共享对象=" + employeeId);
          return null;
        });
  }

  // ---------- 辅助 ----------

  private CustomerAccessRequest loadTransfer(UUID tenantId, UUID id) {
    var row =
        sql.fetchOne(
            "select "
                + SELECT_COLUMNS
                + targetColumns("transfer")
                + " from admissions.customer_transfer_request r join admissions.customer c"
                + " on c.tenant_id=r.tenant_id and c.id=r.customer_id where r.tenant_id=? and r.id=?",
            tenantId,
            id);
    if (row == null) throw new AccessDeniedException("申请不存在或不可访问");
    return view("transfer", row);
  }

  private CustomerAccessRequest loadShare(UUID tenantId, UUID id) {
    var row =
        sql.fetchOne(
            "select "
                + SELECT_COLUMNS
                + shareTargetColumns("share")
                + " from admissions.customer_share_request r join admissions.customer c"
                + " on c.tenant_id=r.tenant_id and c.id=r.customer_id where r.tenant_id=? and r.id=?",
            tenantId,
            id);
    if (row == null) throw new AccessDeniedException("申请不存在或不可访问");
    return view("share", row);
  }

  private static String targetColumns(String kind) {
    if ("transfer".equals(kind))
      return ",r.target_owner_id,(select e.name from organization.employee e"
          + " where e.tenant_id=r.tenant_id and e.account_id=r.target_owner_id order by e.active desc,e.id limit 1) as target_owner_name";
    return shareTargetColumns(kind);
  }

  private Record lockRequest(String kind, UUID id, java.util.Set<UUID> allowedSchools) {
    var row =
        sql.fetchOne(
            "select id,school_id,customer_id,applicant_id,status,version,requested_until"
                + ("transfer".equals(kind) ? ",target_owner_id,customer_version" : "")
                + " from admissions."
                + table(kind)
                + " where tenant_id=? and id=? for update",
            actors.permissions().tenantId(),
            id);
    if (row == null) throw new AccessDeniedException("申请不存在或不可访问");
    if (allowedSchools != null && !allowedSchools.contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("无该学校审批权限");
    return row;
  }

  private void expire(String kind, Record row) {
    sql.execute(
        "update admissions."
            + table(kind)
            + " set status='EXPIRED',decided_at=CURRENT_TIMESTAMP,version=version+1 where tenant_id=? and id=? and status='PENDING'",
        actors.permissions().tenantId(),
        row.get("id", UUID.class));
    audit(
        actors.permissions().tenantId(),
        row.get("applicant_id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("customer_id", UUID.class),
        row.get("id", UUID.class),
        "transfer".equals(kind) ? "TRANSFER_EXPIRED" : "SHARE_EXPIRED",
        "有效期至=" + row.get("requested_until", LocalDate.class));
  }

  private boolean hasAction(String action, UUID schoolId) {
    try {
      var scope = actors.requireActionInTransaction(action);
      return scope.schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private Record requireApplicableCustomer(
      UUID tenantId, UUID applicantId, UUID customerId, boolean forTransfer) {
    var customer =
        sql.fetchOne(
            "select id,school_id,owner_id,in_pool,version,merged_into_id from admissions.customer where tenant_id=? and id=?",
            tenantId,
            customerId);
    if (customer == null) throw new AccessDeniedException("客户不存在或不可访问");
    var schoolId = customer.get("school_id", UUID.class);
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
    if (customer.get("merged_into_id", UUID.class) != null
        || sql.fetchExists(
            sql.selectOne()
                .from("admissions.customer_student_link")
                .where("customer_id=?", customerId)))
      throw new CustomerConflict("CUSTOMER_NOT_ASSIGNABLE");
    var inPool = Boolean.TRUE.equals(customer.get("in_pool", Boolean.class));
    if (inPool) {
      if (forTransfer) {
        if (!hasAction("CUSTOMER_POOL_READ", schoolId))
          throw new AccessDeniedException("无该学校公海查看权限");
      } else {
        throw new CustomerConflict("CUSTOMER_NOT_OWNED");
      }
    } else {
      var visible = applicantId.equals(customer.get("owner_id", UUID.class));
      if (!visible)
        visible =
            sql.fetchExists(
                sql.selectOne()
                    .from("admissions.customer_share")
                    .where(
                        "tenant_id=? and customer_id=? and employee_id=? and revoked_at is null"
                            + " and (expires_at is null or expires_at>=(now() at time zone 'Asia/Shanghai')::date)",
                        tenantId,
                        customerId,
                        applicantId));
      if (!visible) throw new AccessDeniedException("客户不存在或不可访问");
    }
    return customer;
  }

  private static List<UUID> normalizeTargets(List<UUID> employeeIds) {
    if (employeeIds == null || employeeIds.isEmpty()) throw new IllegalArgumentException("请选择共享对象");
    var unique = new LinkedHashSet<>(employeeIds);
    if (unique.contains(null)) throw new IllegalArgumentException("共享对象无效");
    if (unique.size() > 10) throw new IllegalArgumentException("单次共享对象不能超过 10 人");
    return List.copyOf(unique);
  }

  private static String requireReason(String reason) {
    var value = reason == null ? "" : reason.strip();
    if (value.isEmpty()) throw new IllegalArgumentException("必须填写申请原因");
    if (value.length() > 240 || value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("申请原因不能超过 240 字");
    return value;
  }

  private static LocalDate requestedUntil(LocalDate value) {
    var today = LocalDate.now(ZONE);
    var until = value == null ? today.plusDays(DEFAULT_VALID_DAYS) : value;
    if (until.isBefore(today)) throw new IllegalArgumentException("有效期不能早于今天");
    if (until.isAfter(today.plusDays(30))) throw new IllegalArgumentException("有效期不能超过 30 天");
    return until;
  }

  private static Decision validateDecision(Decision command) {
    if (command == null || command.expectedVersion() < 0)
      throw new IllegalArgumentException("审批请求无效");
    var reason = command.reason() == null ? "" : command.reason().strip();
    if (reason.length() > 240 || reason.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("审批原因不能超过 240 字");
    if (!command.approve() && reason.isEmpty()) throw new IllegalArgumentException("驳回时必须填写原因");
    return new Decision(command.expectedVersion(), command.approve(), reason);
  }

  private static boolean isDue(Record row) {
    var until = row.get("requested_until", LocalDate.class);
    return until != null && until.isBefore(LocalDate.now(ZONE));
  }

  private static String table(String kind) {
    return "transfer".equals(kind)
        ? "customer_transfer_request"
        : "share".equals(kind) ? "customer_share_request" : "";
  }

  private static String normalizeStatusFilter(String status) {
    if (status == null || status.isBlank()) return null;
    var value = status.strip().toUpperCase(java.util.Locale.ROOT);
    if (!List.of("PENDING", "APPROVED", "REJECTED", "WITHDRAWN", "EXPIRED").contains(value))
      throw new IllegalArgumentException("未知的申请状态");
    return value;
  }

  private static CustomerAccessRequest view(String kind, Record row) {
    var status = row.get("status", String.class);
    if ("PENDING".equals(status) && isDue(row)) status = "EXPIRED";
    var phone = Objects.toString(row.get("normalized_phone", String.class), "");
    var shareTargets = new ArrayList<CustomerAccessRequest.ShareTarget>();
    var names =
        row.field("share_target_names") == null
            ? null
            : row.get("share_target_names", String.class);
    if (names != null)
      for (var entry : names.split("、")) {
        if (entry.isBlank()) continue;
        var separator = entry.indexOf('|');
        shareTargets.add(
            separator < 0
                ? new CustomerAccessRequest.ShareTarget(null, entry.strip())
                : new CustomerAccessRequest.ShareTarget(
                    UUID.fromString(entry.substring(0, separator)),
                    entry.substring(separator + 1)));
      }
    return new CustomerAccessRequest(
        row.get("id", UUID.class),
        kind.toUpperCase(java.util.Locale.ROOT),
        row.get("school_id", UUID.class),
        row.get("customer_id", UUID.class),
        row.get("customer_name", String.class),
        phone.length() >= 4 ? "****" + phone.substring(phone.length() - 4) : phone,
        row.get("applicant_id", UUID.class),
        row.get("applicant_name", String.class),
        "transfer".equals(kind) ? row.get("target_owner_id", UUID.class) : null,
        "transfer".equals(kind) ? row.get("target_owner_name", String.class) : null,
        shareTargets,
        row.get("reason", String.class),
        status,
        row.get("decision_reason", String.class),
        row.get("decided_by_name", String.class),
        text(row.get("created_at", OffsetDateTime.class)),
        text(row.get("decided_at", OffsetDateTime.class)),
        Objects.toString(row.get("requested_until", LocalDate.class), null),
        row.get("version", Long.class));
  }

  private static String text(OffsetDateTime value) {
    return value == null ? null : value.toString();
  }

  private void audit(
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
}
