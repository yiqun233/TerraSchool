package org.teraschool.organization.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.AccountLifecycle;
import org.teraschool.identity.api.AccountLifecycle.CreateAccount;
import org.teraschool.identity.api.AccountLinking;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.EmployeeAccountLinks.*;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.TenantTransactions;

/** 原子创建员工账号并绑定；请求结果持久化后可安全恢复未知响应。 */
@Service
public class EmployeeAccountOnboardingService {
  private final AccountLinking linking;
  private final AccountLifecycle accounts;
  private final EmployeeAccountLinkService employeeLinks;
  private final CurrentActor actors;
  private final DSLContext sql;
  private final SchoolWriteGuard schoolGuard;
  private final TenantTransactions tx;
  private final EmployeeDepartmentAccess employeeDepartmentAccess;

  public EmployeeAccountOnboardingService(
      AccountLinking linking,
      AccountLifecycle accounts,
      EmployeeAccountLinkService employeeLinks,
      CurrentActor actors,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      TenantTransactions tx,
      EmployeeDepartmentAccess employeeDepartmentAccess) {
    this.linking = linking;
    this.accounts = accounts;
    this.employeeLinks = employeeLinks;
    this.actors = actors;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.tx = tx;
    this.employeeDepartmentAccess = employeeDepartmentAccess;
  }

  public AccountLink createAndLink(UUID employeeId, CreateEmployeeAccount input) {
    if (employeeId == null || input == null || input.requestId() == null || input.login() == null)
      throw new IllegalArgumentException("需要员工、请求号和登录名");
    String login = input.login().strip();
    if (login.isEmpty()
        || login.length() > 150
        || login.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("登录名须为1到150字符且不含控制字符");

    var identity = actors.permissions();
    return tx.execute(
        identity.tenantId(),
        () ->
            linking.withAccount(
                null,
                actor -> {
                  var scope = actors.requireResourceInTransaction("EMPLOYEE", true);
                  var employee =
                      sql.fetchOne(
                          "select tenant_id,school_id,account_id,active,version from organization.employee where id=? for update",
                          employeeId);
                  if (employee == null
                      || !actor.tenantId().equals(employee.get("tenant_id", UUID.class))
                      || !scope.schools().contains(employee.get("school_id", UUID.class)))
                    throw new AccessDeniedException("员工不可管理");
                  employeeDepartmentAccess.requireInTransaction(employeeId, true);

                  var saved =
                      sql.fetchOne(
                          "select employee_id,login,account_id from organization.employee_account_onboarding_request where tenant_id=? and actor_id=? and request_id=?",
                          actor.tenantId(),
                          actor.accountId(),
                          input.requestId());
                  if (saved != null) {
                    if (!employeeId.equals(saved.get("employee_id", UUID.class))
                        || !login.equals(saved.get("login", String.class)))
                      throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
                    if (!java.util.Objects.equals(
                        employee.get("account_id", UUID.class),
                        saved.get("account_id", UUID.class)))
                      throw new OrganizationConflict("EMPLOYEE_ACCOUNT_LINK_CHANGED");
                    return employeeLinks.get(employeeId);
                  }

                  if (employee.get("account_id", UUID.class) != null)
                    throw new OrganizationConflict("EMPLOYEE_ACCOUNT_ALREADY_LINKED");
                  if (!employee.get("active", Boolean.class))
                    throw new OrganizationConflict("EMPLOYEE_INACTIVE");

                  UUID schoolId = employee.get("school_id", UUID.class);
                  schoolGuard.requireActive(schoolId);
                  var account =
                      accounts.createTemporaryAccount(new CreateAccount(login, input.password()));
                  var linked =
                      employeeLinks.change(
                          employeeId,
                          new ChangeAccountLink(employee.get("version", Long.class), account.id()));
                  sql.execute(
                      "insert into organization.employee_account_onboarding_request(tenant_id,actor_id,request_id,employee_id,school_id,login,account_id) values (?,?,?,?,?,?,?)",
                      actor.tenantId(),
                      actor.accountId(),
                      input.requestId(),
                      employeeId,
                      schoolId,
                      login,
                      account.id());
                  return linked;
                }));
  }
}
