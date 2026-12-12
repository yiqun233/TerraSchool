package org.teraschool.archive.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 学员门户账号、家长档案与监护关系（学员档案域）。
 *
 * <p>账号本身由身份域承载：这里的每次开通/重置/停用都调用 {@link
 * org.teraschool.identity.api.PortalAccountCommands}，档案域只负责“哪个账号绑定了哪个学员”。
 * 解绑按默认口径只停用关联并停用账号，不删除账号与登录历史。
 */
public interface StudentPortalAccounts {
  /** 学员档案「账号与家长」区块：当前有效账号（可为空）与未解除的监护关系。 */
  StudentPortalView portal(UUID studentId);

  /** 为学员开通门户账号：创建 STUDENT 类型账号并写入有效绑定。 */
  StudentAccountView openAccount(UUID studentId, OpenStudentAccount command);

  /** 重置学员门户账号密码：按账号凭据版本乐观锁，重置后强制下次登录改密。 */
  StudentAccountView resetPassword(UUID studentId, ResetStudentAccountPassword command);

  /** 解绑：停用有效绑定并停用账号，已登录会话在下一次请求被撤销。 */
  StudentAccountView unbindAccount(UUID studentId);

  /** 新建家长档案；需要登录门户时同事务创建 GUARDIAN 类型账号并绑定。 */
  GuardianLinkView createGuardian(CreateGuardian command);

  /** 建立监护关系；主联系人每个学员同时只允许一个。 */
  GuardianLinkView bindGuardian(UUID guardianId, BindGuardian command);

  /** 解除监护关系：保留历史行，只写入解除时间与操作人；同一请求编号只生效一次。 */
  void unbindGuardian(UUID bindingId, UnbindGuardian command);

  /** 学员账号视图；accountActive 反映账号状态，status 反映绑定状态。 */
  record StudentAccountView(
      UUID bindingId,
      UUID accountId,
      String login,
      boolean accountActive,
      String status,
      String accountKind,
      long accountVersion,
      Instant boundAt,
      Instant unboundAt) {}

  /** 监护关系视图；带家长联系方式，由档案维护动作读取。 */
  record GuardianLinkView(
      UUID bindingId,
      UUID guardianId,
      String name,
      String relation,
      String phone,
      String email,
      boolean primary,
      UUID accountId,
      String accountLogin,
      long version,
      Instant boundAt) {}

  record StudentPortalView(StudentAccountView account, List<GuardianLinkView> guardians) {
    public StudentPortalView {
      guardians = List.copyOf(guardians);
    }
  }

  record OpenStudentAccount(String login, String password, UUID requestId) {}

  record ResetStudentAccountPassword(long expectedVersion, String password, UUID requestId) {}

  record CreateGuardian(
      UUID schoolId,
      String name,
      String relation,
      String phone,
      String email,
      String login,
      String password,
      UUID requestId) {}

  record BindGuardian(UUID studentId, boolean primary, UUID requestId) {}

  record UnbindGuardian(UUID requestId) {}
}
