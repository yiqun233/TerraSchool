package org.teraschool.organization.api;

import java.util.UUID;

public interface EmployeeAccountLinks {
  record AccountLink(
      UUID employeeId, UUID schoolId, UUID accountId, String accountLogin, long version) {}

  record ChangeAccountLink(Long expectedVersion, UUID accountId) {}

  /** 员工专用的原子开户请求；密码只在本次调用中使用。 */
  record CreateEmployeeAccount(UUID requestId, String login, String password) {
    @Override
    public String toString() {
      return "CreateEmployeeAccount[requestId="
          + requestId
          + ", login="
          + login
          + ", password=<redacted>]";
    }
  }

  AccountLink getLink(UUID employeeId);

  AccountLink changeLink(UUID employeeId, ChangeAccountLink input);

  /** 在同一事务内创建账号并绑定员工；同一请求号重放返回原账号。 */
  AccountLink createAndLink(UUID employeeId, CreateEmployeeAccount input);
}
