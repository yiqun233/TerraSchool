package org.teraschool.identity.api;

import java.util.List;
import java.util.UUID;

/** 账号与员工档案分离；凭据从不出现在响应或审计快照中。 */
public interface AccountLifecycle {
  record AccountView(UUID id, String login, boolean active, long version) {}

  record CreateAccount(String login, String password) {
    @Override
    public String toString() {
      return "CreateAccount[login=" + login + ", password=<redacted>]";
    }
  }

  record ChangeAccountStatus(
      Long expectedVersion, Boolean active, Long expectedAuthorizationVersion) {
    public ChangeAccountStatus(Long expectedVersion, Boolean active) {
      this(expectedVersion, active, null);
    }
  }

  record AccountStatusTarget(
      UUID accountId, Long expectedVersion, Long expectedAuthorizationVersion) {}

  record PreviewAccountStatuses(Boolean active, List<UUID> accountIds) {
    public PreviewAccountStatuses {
      accountIds = accountIds == null ? List.of() : List.copyOf(accountIds);
    }
  }

  record AccountStatusPreviewItem(
      AccountView account, AuthorizationManagement.AccountAuthorization authorization) {}

  record AccountStatusPreview(Boolean active, List<AccountStatusPreviewItem> accounts) {
    public AccountStatusPreview {
      accounts = List.copyOf(accounts);
    }
  }

  record ChangeAccountStatuses(Boolean active, List<AccountStatusTarget> accounts) {
    public ChangeAccountStatuses {
      accounts = accounts == null ? List.of() : List.copyOf(accounts);
    }
  }

  record AccountStatusBatchResult(List<AccountView> accounts) {
    public AccountStatusBatchResult {
      accounts = List.copyOf(accounts);
    }
  }

  record RenameAccountLogin(Long expectedVersion, String login) {}

  record ResetAccountPassword(Long expectedVersion, String password) {
    @Override
    public String toString() {
      return "ResetAccountPassword[expectedVersion=" + expectedVersion + ", password=<redacted>]";
    }
  }

  record RevokeAccountSessions(Long expectedVersion) {}

  /**
   * 撤销账号：停用并把登录名归档为 {@code 原名#revoked-时间戳}，不物理删除；reason 可选，写入审计。
   *
   * <p>撤销后原登录名进入可复用状态，新账号可以重新使用；重复撤销返回当前状态。
   */
  record RevokeAccount(Long expectedVersion, String reason) {}

  AccountView getAccount(UUID id);

  AccountView createAccount(CreateAccount input);

  /** 创建一次性交付密码的账号，首次登录前只允许完成本人改密。 */
  AccountView createTemporaryAccount(CreateAccount input);

  AccountView changeStatus(UUID id, ChangeAccountStatus input);

  AccountStatusPreview previewStatuses(PreviewAccountStatuses input);

  AccountStatusBatchResult changeStatuses(ChangeAccountStatuses input);

  AccountView renameLogin(UUID id, RenameAccountLogin input);

  AccountView resetPassword(UUID id, ResetAccountPassword input);

  AccountView revokeSessions(UUID id, RevokeAccountSessions input);

  /** 撤销账号：停用 + 登录名归档 + 审计，原登录名可被新账号复用。 */
  AccountView revoke(UUID id, RevokeAccount input);
}
