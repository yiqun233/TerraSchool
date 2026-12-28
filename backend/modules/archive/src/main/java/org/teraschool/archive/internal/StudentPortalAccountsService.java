package org.teraschool.archive.internal;

import static org.teraschool.archive.api.StudentPortalAccounts.*;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentConflict;
import org.teraschool.archive.api.StudentPortalAccounts;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.PortalAccountCommands;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 学员门户账号与监护关系的档案侧用例。
 *
 * <p>账号行由身份域的 {@link PortalAccountCommands} 在同一事务内创建、重置和停用；本服务只维护“绑定关系”，
 * 因此账号与档案不会出现只写一半的状态。所有跨表读取都按当前租户与授权学校过滤。
 */
@Service
public class StudentPortalAccountsService implements StudentPortalAccounts {
  private static final Set<String> RELATIONS = Set.of("FATHER", "MOTHER", "GUARDIAN", "OTHER");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final PortalAccountCommands accounts;
  private final PortalAccess access;

  public StudentPortalAccountsService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      PortalAccountCommands accounts,
      PortalAccess access) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.accounts = accounts;
    this.access = access;
  }

  @Override
  public StudentPortalView portal(UUID studentId) {
    var scope = actors.requireResourceScope("STUDENT");

    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("STUDENT");
          access.requireStudent(
              verified,
              access.intersect(
                  verified, actors.requireActionInTransaction("STUDENT_ACCOUNT_MAINTAIN")),
              studentId);
          return portalView(verified, studentId);
        });
  }

  @Override
  public StudentAccountView openAccount(UUID studentId, OpenStudentAccount command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var grant = access.intersect(scope, actors.requireAction("STUDENT_ACCOUNT_MAINTAIN"));
      var fingerprint =
          access.fingerprint(
              "STUDENT", String.valueOf(command.login()), String.valueOf(command.password()));
      return tx.execute(
          scope.tenantId(),
          () -> {
            // 与学校停用、授权替换共用机构锁，锁内重新确认授权后再落库。
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var inTx =
                access.intersect(
                    verified, actors.requireActionInTransaction("STUDENT_ACCOUNT_MAINTAIN"));
            var student = access.requireStudent(verified, inTx, studentId);
            sql.fetch(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                scope.tenantId() + ":" + scope.accountId() + ":" + command.requestId());
            var previous =
                sql.fetchOne(
                    "select id,fingerprint from archive.student_account"
                        + " where tenant_id=? and request_id=?",
                    scope.tenantId(),
                    command.requestId());
            if (previous != null) {
              if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              return accountView(scope.tenantId(), previous.get("id", UUID.class));
            }
            if (activeBinding(scope.tenantId(), studentId) != null)
              throw new StudentConflict("STUDENT_ACCOUNT_EXISTS");
            var created =
                accounts.create(
                    new PortalAccountCommands.CreatePortalAccount(
                        command.login(), command.password(), "STUDENT"));
            var bindingId =
                sql.fetchOne(
                        "insert into archive.student_account(tenant_id,student_id,account_id,login,bound_by,request_id,fingerprint)"
                            + " values (?,?,?,?,?,?,?) returning id",
                        scope.tenantId(),
                        studentId,
                        created.id(),
                        created.login(),
                        verified.accountId(),
                        command.requestId(),
                        fingerprint)
                    .get(0, UUID.class);
            access.audit(
                verified,
                "STUDENT_ACCOUNT_CREATED",
                studentId,
                student.get("school_id", UUID.class),
                "account_kind=STUDENT");
            return accountView(scope.tenantId(), bindingId);
          });
    }
  }

  @Override
  public StudentAccountView resetPassword(UUID studentId, ResetStudentAccountPassword command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var grant = access.intersect(scope, actors.requireAction("STUDENT_ACCOUNT_MAINTAIN"));
      var fingerprint =
          access.fingerprint(
              "ACCOUNT_RESET",
              String.valueOf(studentId),
              String.valueOf(command.expectedVersion()),
              String.valueOf(command.password()));
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var inTx =
                access.intersect(
                    verified, actors.requireActionInTransaction("STUDENT_ACCOUNT_MAINTAIN"));
            var student = access.requireStudent(verified, inTx, studentId);
            sql.fetch(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                scope.tenantId() + ":" + scope.accountId() + ":" + command.requestId());
            var previous =
                previousRequest(scope.tenantId(), scope.accountId(), command.requestId());
            if (previous != null) {
              if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              return accountView(scope.tenantId(), previous.get("resource_id", UUID.class));
            }
            var binding = activeBinding(scope.tenantId(), studentId);
            if (binding == null) throw new StudentConflict("STUDENT_ACCOUNT_NOT_FOUND");
            var account = accounts.find(binding.get("account_id", UUID.class));
            if (account == null || !account.active())
              throw new StudentConflict("STUDENT_ACCOUNT_NOT_FOUND");
            accounts.resetPassword(
                account.id(),
                "STUDENT",
                new PortalAccountCommands.ResetPortalPassword(
                    command.expectedVersion(), command.password()));
            recordRequest(
                scope.tenantId(),
                scope.accountId(),
                command.requestId(),
                "ACCOUNT_RESET",
                binding.get("id", UUID.class),
                fingerprint);
            access.audit(
                verified,
                "STUDENT_ACCOUNT_PASSWORD_RESET",
                studentId,
                student.get("school_id", UUID.class),
                "password_change_required");
            return accountView(scope.tenantId(), binding.get("id", UUID.class));
          });
    }
  }

  @Override
  public StudentAccountView unbindAccount(UUID studentId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var grant = access.intersect(scope, actors.requireAction("STUDENT_ACCOUNT_MAINTAIN"));
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var inTx =
                access.intersect(
                    verified, actors.requireActionInTransaction("STUDENT_ACCOUNT_MAINTAIN"));
            var student = access.requireStudent(verified, inTx, studentId);
            var binding = activeBinding(scope.tenantId(), studentId);
            if (binding == null) {
              // 解绑是幂等动作：重复调用返回最近一次已解除的绑定，而不是报不存在。
              var latest = latestBinding(scope.tenantId(), studentId);
              if (latest == null) throw new StudentConflict("STUDENT_ACCOUNT_NOT_FOUND");
              return accountView(scope.tenantId(), latest.get("id", UUID.class));
            }
            var updated =
                sql.execute(
                    "update archive.student_account set status='UNBOUND',unbound_at=CURRENT_TIMESTAMP,"
                        + "unbound_by=?,version=version+1 where tenant_id=? and id=? and status='ACTIVE'",
                    verified.accountId(),
                    scope.tenantId(),
                    binding.get("id", UUID.class));
            if (updated != 1) throw new StudentConflict("ACCOUNT_VERSION_CONFLICT");
            // 解绑同时停用账号：已登录会话凭据版本失效，无法继续访问门户。
            accounts.disable(binding.get("account_id", UUID.class), "STUDENT");
            access.audit(
                verified,
                "STUDENT_ACCOUNT_UNBOUND",
                studentId,
                student.get("school_id", UUID.class),
                "status=UNBOUND");
            return accountView(scope.tenantId(), binding.get("id", UUID.class));
          });
    }
  }

  @Override
  public GuardianLinkView createGuardian(CreateGuardian command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var name = text(command.name(), 50, "家长姓名");
    var relation = relation(command.relation());
    var phone = text(command.phone(), 30, "联系电话");
    var email =
        command.email() == null || command.email().isBlank() ? null : command.email().strip();
    if (email != null && email.length() > 100) throw new IllegalArgumentException("邮箱不超过100字符");
    var login =
        command.login() == null || command.login().isBlank() ? null : command.login().strip();
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var grant = access.intersect(scope, actors.requireAction("STUDENT_ACCOUNT_MAINTAIN"));
      var fingerprint =
          access.fingerprint(
              "GUARDIAN",
              String.valueOf(command.schoolId()),
              name,
              relation,
              phone,
              String.valueOf(email),
              String.valueOf(login));
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var inTx =
                access.intersect(
                    verified, actors.requireActionInTransaction("STUDENT_ACCOUNT_MAINTAIN"));
            access.requireSchool(verified, inTx, command.schoolId());
            if (!schools.require(command.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能新增家长档案");
            sql.fetch(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                scope.tenantId() + ":" + scope.accountId() + ":" + command.requestId());
            var previous =
                sql.fetchOne(
                    "select id,fingerprint from archive.guardian where tenant_id=? and request_id=?",
                    scope.tenantId(),
                    command.requestId());
            if (previous != null) {
              if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              return guardianView(verified, previous.get("id", UUID.class), null);
            }
            PortalAccountCommands.PortalAccount account = null;
            if (login != null)
              account =
                  accounts.create(
                      new PortalAccountCommands.CreatePortalAccount(
                          login, command.password(), "GUARDIAN"));
            var guardianId =
                sql.fetchOne(
                        "insert into archive.guardian(tenant_id,school_id,name,relation,phone,email,account_id,login,request_id,fingerprint)"
                            + " values (?,?,?,?,?,?,?,?,?,?) returning id",
                        scope.tenantId(),
                        command.schoolId(),
                        name,
                        relation,
                        phone,
                        email,
                        account == null ? null : account.id(),
                        account == null ? null : account.login(),
                        command.requestId(),
                        fingerprint)
                    .get(0, UUID.class);
            access.audit(
                verified,
                "STUDENT_GUARDIAN_CREATED",
                guardianId,
                command.schoolId(),
                account == null ? "portal=none" : "portal=GUARDIAN");
            return guardianView(verified, guardianId, null);
          });
    }
  }

  @Override
  public GuardianLinkView bindGuardian(UUID guardianId, BindGuardian command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    if (command.studentId() == null) throw new IllegalArgumentException("需要学员");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var grant = access.intersect(scope, actors.requireAction("STUDENT_ACCOUNT_MAINTAIN"));
      var fingerprint =
          access.fingerprint(
              "GUARDIAN_BIND",
              String.valueOf(guardianId),
              String.valueOf(command.studentId()),
              String.valueOf(command.primary()));
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var inTx =
                access.intersect(
                    verified, actors.requireActionInTransaction("STUDENT_ACCOUNT_MAINTAIN"));
            var guardian =
                sql.fetchOne(
                    "select id,school_id,status from archive.guardian where tenant_id=? and id=?",
                    scope.tenantId(),
                    guardianId);
            if (guardian == null) throw new StudentConflict("GUARDIAN_NOT_FOUND");
            if (!"ACTIVE".equals(guardian.get("status", String.class)))
              throw new AccessDeniedException("家长档案已停用");
            access.requireSchool(verified, inTx, guardian.get("school_id", UUID.class));
            var student = access.requireStudent(verified, inTx, command.studentId());
            sql.fetch(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                scope.tenantId() + ":" + scope.accountId() + ":" + command.requestId());
            var previous =
                sql.fetchOne(
                    "select id,fingerprint from archive.guardian_student where tenant_id=? and request_id=?",
                    scope.tenantId(),
                    command.requestId());
            if (previous != null) {
              if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              return guardianView(verified, guardianId, previous.get("id", UUID.class));
            }
            if (sql.fetchOne(
                    "select 1 from archive.guardian_student where tenant_id=? and guardian_id=?"
                        + " and student_id=? and unbound_at is null",
                    scope.tenantId(),
                    guardianId,
                    command.studentId())
                != null) throw new StudentConflict("GUARDIAN_ALREADY_BOUND");
            if (command.primary()
                && sql.fetchOne(
                        "select 1 from archive.guardian_student where tenant_id=? and student_id=?"
                            + " and unbound_at is null and is_primary",
                        scope.tenantId(),
                        command.studentId())
                    != null) throw new StudentConflict("GUARDIAN_PRIMARY_EXISTS");
            var bindingId =
                sql.fetchOne(
                        "insert into archive.guardian_student(tenant_id,guardian_id,student_id,is_primary,bound_by,request_id,fingerprint)"
                            + " values (?,?,?,?,?,?,?) returning id",
                        scope.tenantId(),
                        guardianId,
                        command.studentId(),
                        command.primary(),
                        verified.accountId(),
                        command.requestId(),
                        fingerprint)
                    .get(0, UUID.class);
            access.audit(
                verified,
                "STUDENT_GUARDIAN_LINKED",
                command.studentId(),
                student.get("school_id", UUID.class),
                command.primary() ? "primary=true" : "primary=false");
            return guardianView(verified, guardianId, bindingId);
          });
    }
  }

  @Override
  public void unbindGuardian(UUID bindingId, UnbindGuardian command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求编号");
    var fingerprint = access.fingerprint("GUARDIAN_UNBIND", String.valueOf(bindingId));
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      var grant = access.intersect(scope, actors.requireAction("STUDENT_ACCOUNT_MAINTAIN"));
      tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            var inTx =
                access.intersect(
                    verified, actors.requireActionInTransaction("STUDENT_ACCOUNT_MAINTAIN"));
            sql.fetch(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                scope.tenantId() + ":" + scope.accountId() + ":" + command.requestId());
            var previous =
                previousRequest(scope.tenantId(), scope.accountId(), command.requestId());
            if (previous != null) {
              if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                throw new StudentConflict("IDEMPOTENCY_MISMATCH");
              return null;
            }
            var binding =
                sql.fetchOne(
                    "select id,student_id,version,unbound_at from archive.guardian_student"
                        + " where tenant_id=? and id=?",
                    scope.tenantId(),
                    bindingId);
            if (binding == null) throw new StudentConflict("GUARDIAN_BINDING_NOT_FOUND");
            if (binding.get("unbound_at") != null) {
              recordRequest(
                  scope.tenantId(),
                  scope.accountId(),
                  command.requestId(),
                  "GUARDIAN_UNBIND",
                  bindingId,
                  fingerprint);
              return null;
            }
            var student =
                access.requireStudent(verified, inTx, binding.get("student_id", UUID.class));
            var updated =
                sql.execute(
                    "update archive.guardian_student set unbound_at=CURRENT_TIMESTAMP,unbound_by=?,"
                        + "version=version+1 where tenant_id=? and id=? and unbound_at is null",
                    verified.accountId(),
                    scope.tenantId(),
                    bindingId);
            if (updated != 1) throw new StudentConflict("GUARDIAN_BINDING_CONFLICT");
            recordRequest(
                scope.tenantId(),
                scope.accountId(),
                command.requestId(),
                "GUARDIAN_UNBIND",
                bindingId,
                fingerprint);
            access.audit(
                verified,
                "STUDENT_GUARDIAN_UNLINKED",
                student.get("id", UUID.class),
                student.get("school_id", UUID.class),
                "binding=" + bindingId);
            return null;
          });
    }
  }

  private StudentPortalView portalView(ResourceScope scope, UUID studentId) {
    var tenantId = scope.tenantId();
    var binding = activeBinding(tenantId, studentId);
    var guardians =
        sql.fetch(
                "select gs.id as binding_id,gd.id as guardian_id,gd.school_id,gd.name,gd.relation,gd.phone,gd.email,"
                    + "gs.is_primary,gd.account_id,gd.login,gs.version,gs.bound_at"
                    + " from archive.guardian_student gs"
                    + " join archive.guardian gd on gd.tenant_id=gs.tenant_id and gd.id=gs.guardian_id"
                    + " where gs.tenant_id=? and gs.student_id=? and gs.unbound_at is null"
                    + " order by gs.is_primary desc,gd.name,gd.id",
                tenantId,
                studentId)
            .map(row -> guardianLink(scope, row));
    return new StudentPortalView(
        binding == null ? null : accountView(tenantId, binding.get("id", UUID.class)), guardians);
  }

  private StudentAccountView accountView(UUID tenantId, UUID bindingId) {
    var binding =
        sql.fetchOne(
            "select id,account_id,login,status,bound_at,unbound_at from archive.student_account"
                + " where tenant_id=? and id=?",
            tenantId,
            bindingId);
    if (binding == null) return null;
    var account = accounts.find(binding.get("account_id", UUID.class));
    return new StudentAccountView(
        binding.get("id", UUID.class),
        binding.get("account_id", UUID.class),
        binding.get("login", String.class),
        account != null && account.active(),
        binding.get("status", String.class),
        account == null ? null : account.accountKind(),
        account == null ? 0L : account.version(),
        binding.get("bound_at", java.time.OffsetDateTime.class) == null
            ? null
            : binding.get("bound_at", java.time.OffsetDateTime.class).toInstant(),
        binding.get("unbound_at", java.time.OffsetDateTime.class) == null
            ? null
            : binding.get("unbound_at", java.time.OffsetDateTime.class).toInstant());
  }

  private GuardianLinkView guardianView(ResourceScope scope, UUID guardianId, UUID bindingId) {
    var tenantId = scope.tenantId();
    var row =
        sql.fetchOne(
            "select gs.id as binding_id,gd.id as guardian_id,gd.school_id,gd.name,gd.relation,gd.phone,gd.email,"
                + "gs.is_primary,gd.account_id,gd.login,gs.version,gs.bound_at"
                + " from archive.guardian gd"
                + " left join archive.guardian_student gs on gs.tenant_id=gd.tenant_id"
                + " and gs.guardian_id=gd.id and gs.unbound_at is null"
                + " and (?::uuid is null or gs.id=?) where gd.tenant_id=? and gd.id=?"
                + " order by gs.id limit 1",
            bindingId,
            bindingId,
            tenantId,
            guardianId);
    if (row == null) throw new StudentConflict("GUARDIAN_NOT_FOUND");
    return guardianLink(scope, row);
  }

  private GuardianLinkView guardianLink(ResourceScope scope, Record row) {
    var school = row.get("school_id", UUID.class);
    var boundAt = row.get("bound_at", java.time.OffsetDateTime.class);
    var phone =
        access.readable(scope, school, "CONTACT_PHONE") ? row.get("phone", String.class) : null;
    var email =
        access.readable(scope, school, "STUDENT_EMAIL") ? row.get("email", String.class) : null;
    if (phone != null || email != null)
      access.audit(
          scope,
          "STUDENT_SENSITIVE_READ",
          row.get("guardian_id", UUID.class),
          school,
          "GUARDIAN:"
              + (phone != null ? "CONTACT_PHONE" : "")
              + (email != null ? ",STUDENT_EMAIL" : ""));
    return new GuardianLinkView(
        row.get("binding_id", UUID.class),
        row.get("guardian_id", UUID.class),
        row.get("name", String.class),
        row.get("relation", String.class),
        phone,
        email,
        Boolean.TRUE.equals(row.get("is_primary", Boolean.class)),
        row.get("account_id", UUID.class),
        row.get("login", String.class),
        row.get("version", Long.class) == null ? 0L : row.get("version", Long.class),
        boundAt == null ? null : boundAt.toInstant());
  }

  private Record previousRequest(UUID tenantId, UUID actorId, UUID requestId) {
    return sql.fetchOne(
        "select action,resource_id,fingerprint from archive.portal_request"
            + " where tenant_id=? and actor_id=? and request_id=?",
        tenantId,
        actorId,
        requestId);
  }

  private void recordRequest(
      UUID tenantId,
      UUID actorId,
      UUID requestId,
      String action,
      UUID resourceId,
      String fingerprint) {
    sql.execute(
        "insert into archive.portal_request(tenant_id,actor_id,request_id,action,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        tenantId,
        actorId,
        requestId,
        action,
        resourceId,
        fingerprint);
  }

  private Record latestBinding(UUID tenantId, UUID studentId) {
    return sql.fetchOne(
        "select id,account_id from archive.student_account"
            + " where tenant_id=? and student_id=? order by id desc limit 1",
        tenantId,
        studentId);
  }

  private Record activeBinding(UUID tenantId, UUID studentId) {
    return sql.fetchOne(
        "select id,account_id from archive.student_account"
            + " where tenant_id=? and student_id=? and status='ACTIVE'",
        tenantId,
        studentId);
  }

  private String relation(String value) {
    var relation = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    if (!RELATIONS.contains(relation))
      throw new IllegalArgumentException("监护关系须为 FATHER/MOTHER/GUARDIAN/OTHER");
    return relation;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    var text = value.strip();
    if (text.length() > max) throw new IllegalArgumentException(label + "不超过" + max + "字符");
    return text;
  }
}
