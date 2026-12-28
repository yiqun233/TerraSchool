package org.teraschool.organization.internal;

import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.*;
import org.teraschool.organization.api.EmployeeAccountLinks.*;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

@Service
public class EmployeeAccountLinkService {
  private final AccountLinking linking;
  private final CurrentActor actors;
  private final DSLContext sql;
  private final SchoolWriteGuard guard;
  private final TenantTransactions tx;
  private final EmployeeDepartmentAccess employeeDepartmentAccess;
  private final JsonMapper json = JsonMapper.builder().build();

  public EmployeeAccountLinkService(
      AccountLinking linking,
      CurrentActor actors,
      DSLContext sql,
      SchoolWriteGuard guard,
      TenantTransactions tx,
      EmployeeDepartmentAccess employeeDepartmentAccess) {
    this.linking = linking;
    this.actors = actors;
    this.sql = sql;
    this.guard = guard;
    this.tx = tx;
    this.employeeDepartmentAccess = employeeDepartmentAccess;
  }

  public java.util.List<
          org.teraschool.organization.api.OrganizationQueries.EmployeeAssignmentOption>
      customerAssignmentOptions(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    // 同校候选名单可用于共享或转派。实际转派仍独立复核 CUSTOMER_ASSIGN。
    var action =
        actors.actionGrants().stream()
                .anyMatch(
                    grant ->
                        grant.action().equals("CUSTOMER_SHARE_APPLY")
                            && grant.schoolIds().contains(schoolId))
            ? "CUSTOMER_SHARE_APPLY"
            : "CUSTOMER_ASSIGN";
    var actor = actors.requireAction(action);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该校客户共享或转派权限");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction(action);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该校客户共享或转派权限");
          return sql.fetch(
                  "select e.account_id,e.name from organization.employee e"
                      + " join identity.account a on a.id=e.account_id and a.tenant_id=e.tenant_id"
                      + " join organization.unit s on s.id=? and s.tenant_id=e.tenant_id and s.active"
                      + " where e.tenant_id=? and (e.school_id=s.id or exists"
                      + " (select 1 from organization.employee_school_share sh where sh.tenant_id=e.tenant_id"
                      + " and sh.employee_id=e.id and sh.target_school_id=s.id))"
                      + " and e.active and e.account_id is not null and a.active order by e.name,e.id limit 200",
                  schoolId,
                  actor.tenantId())
              .map(
                  row ->
                      new org.teraschool.organization.api.OrganizationQueries
                          .EmployeeAssignmentOption(
                          row.get("account_id", UUID.class), row.get("name", String.class)));
        });
  }

  public boolean isActiveCustomerAssignee(UUID schoolId, UUID accountId) {
    if (schoolId == null || accountId == null) return false;
    var actor = actors.requireActionInTransaction("CUSTOMER_ASSIGN");
    return actor.schools().contains(schoolId)
        && isActiveEmployeeAccount(actor.tenantId(), schoolId, accountId);
  }

  public java.util.List<
          org.teraschool.organization.api.OrganizationQueries.EmployeeAssignmentOption>
      studentAssignmentOptions(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireAction("STUDENT_ASSIGN");
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该校学员分派权限");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("STUDENT_ASSIGN");
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该校学员分派权限");
          return sql.fetch(
                  "select e.account_id,e.name from organization.employee e"
                      + " join identity.account a on a.id=e.account_id and a.tenant_id=e.tenant_id"
                      + " join organization.unit s on s.id=? and s.tenant_id=e.tenant_id and s.active"
                      + " where e.tenant_id=? and (e.school_id=s.id or exists"
                      + " (select 1 from organization.employee_school_share sh where sh.tenant_id=e.tenant_id"
                      + " and sh.employee_id=e.id and sh.target_school_id=s.id))"
                      + " and e.active and e.account_id is not null and a.active order by e.name,e.id limit 200",
                  schoolId,
                  actor.tenantId())
              .map(
                  row ->
                      new org.teraschool.organization.api.OrganizationQueries
                          .EmployeeAssignmentOption(
                          row.get("account_id", UUID.class), row.get("name", String.class)));
        });
  }

  public boolean isActiveCustomerOwner(UUID schoolId, UUID accountId) {
    if (schoolId == null || accountId == null) return false;
    var tenantId = actors.permissions().tenantId();
    if (!sql.fetchExists(
        sql.selectOne()
            .from("organization.unit")
            .where("tenant_id=? and id=? and active", tenantId, schoolId))) return false;
    return isActiveEmployeeAccount(tenantId, schoolId, accountId);
  }

  /** 只按员工与学校状态校验，不再要求调用方持有分派动作；调用方已完成自身授权。 */
  public boolean isActiveSchoolEmployee(UUID schoolId, UUID accountId) {
    if (schoolId == null || accountId == null) return false;
    var tenantId = actors.permissions().tenantId();
    if (!sql.fetchExists(
        sql.selectOne()
            .from("organization.unit")
            .where("tenant_id=? and id=? and active", tenantId, schoolId))) return false;
    return isActiveEmployeeAccount(tenantId, schoolId, accountId);
  }

  public boolean isActiveStudentAssignee(UUID schoolId, UUID accountId) {
    if (schoolId == null || accountId == null) return false;
    var actor = actors.requireActionInTransaction("STUDENT_ASSIGN");
    return actor.schools().contains(schoolId)
        && isActiveEmployeeAccount(actor.tenantId(), schoolId, accountId);
  }

  public boolean isActiveCustomerConversionOwner(UUID schoolId) {
    var scope = actors.requireResourceScopeInTransaction("CUSTOMER");
    return schoolId != null
        && scope.maintainableSchoolIds().contains(schoolId)
        && isActiveEmployeeAccount(scope.tenantId(), schoolId, scope.accountId());
  }

  private boolean isActiveEmployeeAccount(UUID tenantId, UUID schoolId, UUID accountId) {
    var employee =
        sql.fetchOne(
            "select e.id,e.school_id from organization.employee e"
                + " join identity.account a on a.id=e.account_id and a.tenant_id=e.tenant_id"
                + " join organization.unit s on s.id=? and s.tenant_id=e.tenant_id and s.active"
                + " where e.tenant_id=? and e.account_id=? and e.active and a.active"
                + " for key share of e",
            schoolId,
            tenantId,
            accountId);
    if (employee == null) return false;
    if (schoolId.equals(employee.get("school_id", UUID.class))) return true;
    // 先锁员工再检查共享。撤销共享也会锁同一员工，分开的第二条语句可在等待后读取新快照。
    return sql.fetchExists(
        sql.selectOne()
            .from("organization.employee_school_share")
            .where(
                "tenant_id=? and employee_id=? and target_school_id=?",
                tenantId,
                employee.get("id", UUID.class),
                schoolId));
  }

  public AccountLink get(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要员工身份");
    return linking.withAccount(
        null,
        actor -> {
          var employee =
              sql.fetchOne(
                  "select school_id,account_id,version from organization.employee where id=?", id);
          if (employee == null
              || !actor.schools().contains(employee.get("school_id", UUID.class))
              || !actors
                  .requireResourceInTransaction("EMPLOYEE", true)
                  .schools()
                  .contains(employee.get("school_id", UUID.class)))
            throw new AccessDeniedException("员工不可管理");
          employeeDepartmentAccess.requireInTransaction(id, true);
          UUID account = employee.get("account_id", UUID.class);
          return linking.withAccount(
              account,
              unused ->
                  new AccountLink(
                      id,
                      employee.get("school_id", UUID.class),
                      account,
                      login(account),
                      employee.get("version", Long.class)));
        });
  }

  public AccountLink change(UUID id, ChangeAccountLink input) {
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0) throw new IllegalArgumentException("需要员工身份和版本");
    try {
      return linking.withAccount(
          input.accountId(),
          actor -> {
            var employee =
                sql.fetchOne(
                    "select school_id,account_id,version from organization.employee where id=? for update",
                    id);
            if (employee == null
                || !actor.schools().contains(employee.get("school_id", UUID.class))
                || !actors
                    .requireResourceInTransaction("EMPLOYEE", true)
                    .schools()
                    .contains(employee.get("school_id", UUID.class)))
              throw new AccessDeniedException("员工不可管理");
            employeeDepartmentAccess.requireInTransaction(id, true);
            UUID school = employee.get("school_id", UUID.class);
            guard.requireActive(school);
            UUID old = employee.get("account_id", UUID.class);
            return linking.withAccount(
                old,
                ignored -> {
                  long version = employee.get("version", Long.class);
                  if (version != input.expectedVersion())
                    throw new OrganizationConflict("VERSION_CONFLICT");
                  if (!java.util.Objects.equals(old, input.accountId()))
                    sql.execute(
                        "update organization.employee_email_config set credential_nonce=null,credential_ciphertext=null,credential_key_version=null where employee_id=?",
                        id);
                  sql.execute(
                      "update organization.employee set account_id=?,version=version+1 where id=? and version=?",
                      input.accountId(),
                      id,
                      version);
                  sql.execute(
                      "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,'EMPLOYEE','UPDATE',?::jsonb,?::jsonb,?)",
                      actor.tenantId(),
                      actor.accountId(),
                      school,
                      id,
                      json.writeValueAsString(
                          Map.of(
                              "accountId", old == null ? "" : old.toString(), "version", version)),
                      json.writeValueAsString(
                          Map.of(
                              "accountId",
                              input.accountId() == null ? "" : input.accountId().toString(),
                              "version",
                              version + 1)),
                      RequestTrace.id());
                  return new AccountLink(
                      id, school, input.accountId(), login(input.accountId()), version + 1);
                });
          });
    } catch (DuplicateKeyException duplicate) {
      throw new OrganizationConflict("ACCOUNT_ALREADY_LINKED");
    }
  }

  private String login(UUID account) {
    return account == null
        ? null
        : sql.fetchOne("select login from identity.account where id=?", account)
            .get("login", String.class);
  }
}
