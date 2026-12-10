package org.teraschool.approval.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.approval.api.*;
import org.teraschool.enrollment.api.DiscountApproval;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuthorizationEligibility;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessNotice;
import org.teraschool.platform.api.BusinessNotificationPublisher;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 审批策略与审批单。
 *
 * <p>退费类动作在策略要求时必须持有已批准且金额匹配的审批单，审批单只能被消耗一次；申请人不能审批自己的单据。缺少或停用策略时拒绝执行，由学校明确配置规则。
 */
@Service
public class ApprovalService
    implements ApprovalQueries, ApprovalCommands, ApprovalGate, DiscountApproval {
  private static final Set<String> ACTIONS =
      Set.of(
          "REFUND_HOURS",
          "CASH_REFUND",
          "ENROLLMENT_DISCOUNT",
          "SERVICE_FEE_REFUND",
          "SERVICE_FEE_REVERSAL",
          "ENROLLMENT_TRANSFER",
          "ENROLLMENT_WITHDRAWAL",
          "ENROLLMENT_DEFER",
          "ENROLLMENT_REDUCTION",
          "SERVICE_FEE_REDUCTION");
  private static final Set<String> DECISIONS = Set.of("APPROVED", "REJECTED");
  private static final java.util.regex.Pattern DECIMAL =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");

  private record ConfiguredWorkflow(
      UUID policyId, Long policyVersion, List<ApprovalPolicyStage> stages) {}

  private final CurrentActor actors;
  private final AuthorizationEligibility authorization;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final EnrollmentAccess enrollments;
  private final BusinessNotificationPublisher notifications;

  public ApprovalService(
      CurrentActor actors,
      AuthorizationEligibility authorization,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      EnrollmentAccess enrollments,
      BusinessNotificationPublisher notifications) {
    this.actors = actors;
    this.authorization = authorization;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.enrollments = enrollments;
    this.notifications = notifications;
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public ApprovalCapabilities capabilities() {
    var scope = actors.requireResourceScope("APPROVAL");
    var manage = schoolsOf("APPROVAL_MANAGE");
    var decide = schoolsOf("APPROVAL_DECIDE");
    if (scope.readableSchoolIds().isEmpty())
      return new ApprovalCapabilities(true, false, false, scope.accountId(), List.of());
    return tx.execute(
        scope.tenantId(),
        () -> {
          var names = schools.names(scope.readableSchoolIds());
          var options =
              scope.readableSchoolIds().stream()
                  .filter(names::containsKey)
                  .sorted(
                      Comparator.comparing((UUID key) -> names.get(key)).thenComparing(key -> key))
                  .map(
                      key ->
                          new ApprovalCapabilities.ApprovalSchoolOption(
                              key, names.get(key), manage.contains(key), decide.contains(key)))
                  .toList();
          return new ApprovalCapabilities(
              true,
              options.stream().anyMatch(ApprovalCapabilities.ApprovalSchoolOption::canManage),
              options.stream().anyMatch(ApprovalCapabilities.ApprovalSchoolOption::canDecide),
              scope.accountId(),
              options);
        });
  }

  @Override
  public List<ApprovalPolicyView> policies(UUID schoolId) {
    var scope = actors.requireResourceScope("APPROVAL");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () ->
            sql.fetch(
                    "select id,school_id,action,free_below,active,version from approval.policy"
                        + " where school_id=? order by action",
                    schoolId)
                .map(this::policyView));
  }

  @Override
  public List<ApprovalApproverOption> approvers(UUID schoolId, String search) {
    var manager = actors.requireAction("APPROVAL_MANAGE");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return tx.execute(
        manager.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("APPROVAL_MANAGE");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的审批策略维护权限");
          var options = new ArrayList<ApprovalApproverOption>();
          var roleRows =
              sql.fetch(
                  "select r.id,r.name from identity.permission_role r"
                      + " join identity.role_action g on g.tenant_id=r.tenant_id and g.role_id=r.id"
                      + " where r.tenant_id=? and r.active and g.action='APPROVAL_DECIDE' and g.effect='ALLOW'"
                      + " and exists(select 1 from identity.account_role ar where ar.tenant_id=r.tenant_id"
                      + " and ar.role_id=r.id and ar.school_id=?) order by r.name,r.id",
                  manager.tenantId(),
                  schoolId);
          for (var row : roleRows) {
            var roleId = row.get("id", UUID.class);
            if (roleHasEligibleApprover(manager.tenantId(), schoolId, roleId))
              options.add(
                  new ApprovalApproverOption("ROLE", roleId, row.get("name", String.class)));
          }
          var accountPrefix = search == null ? "" : search.strip();
          if (accountPrefix.length() > 100) throw new IllegalArgumentException("审批人检索词过长");
          if (accountPrefix.length() >= 2) {
            var escapedPrefix =
                accountPrefix.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            var accountRows =
                sql.fetch(
                    "select id,login from identity.account where tenant_id=? and active"
                        + " and login ilike ? escape '!' order by login,id",
                    manager.tenantId(),
                    escapedPrefix);
            for (var row : accountRows) {
              var accountId = row.get("id", UUID.class);
              if (authorization.hasActionAtSchool(accountId, "APPROVAL_DECIDE", schoolId))
                options.add(
                    new ApprovalApproverOption(
                        "ACCOUNT", accountId, row.get("login", String.class)));
            }
          }
          return List.copyOf(options);
        });
  }

  @Override
  public List<ApprovalRequestView> requests(UUID schoolId, String status) {
    var scope = actors.requireResourceScope("APPROVAL");
    requireReadable(scope, schoolId);
    var filter = status == null || status.isBlank() ? "" : " and status=?";
    return tx.execute(
        scope.tenantId(),
        () -> {
          var args = new ArrayList<Object>();
          args.add(schoolId);
          if (!filter.isEmpty()) args.add(status);
          return sql.fetch(
                  "select id,school_id,action,enrollment_id,amount,reason,status,requested_by,"
                      + "decided_by,decision_note,used_at,version,created_at,requested_until,current_stage,stage_count,policy_version from approval.request"
                      + " where school_id=?"
                      + filter
                      + " order by created_at desc, id limit 200",
                  args.toArray())
              .map(this::requestView);
        });
  }

  // ---------------------------------------------------------------- 策略

  @Override
  public ApprovalPolicyView upsertPolicy(UpsertPolicy command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return upsertPolicyWithTrace(command);
    }
  }

  private ApprovalPolicyView upsertPolicyWithTrace(UpsertPolicy command) {
    if (command == null || command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var action = action(command.action());
    var freeBelow = amount(command.freeBelow(), "免批阈值", true);
    if ("ENROLLMENT_DEFER".equals(action) && freeBelow.signum() != 0)
      throw new IllegalArgumentException("延期审批不使用金额免批额度");
    validateStageShape(command.stages());
    var manage = actors.requireAction("APPROVAL_MANAGE");
    return tx.execute(
        manage.tenantId(),
        () -> {
          schools.lockTenant(manage.tenantId());
          var verified = actors.requireActionInTransaction("APPROVAL_MANAGE");
          if (!verified.schools().contains(command.schoolId()))
            throw new AccessDeniedException("无该学校的审批策略维护权限");
          if (!schools.require(command.schoolId()).active())
            throw new AccessDeniedException("学校已停用，不能修改审批策略");
          if (command.stages() != null)
            validateStageTargets(manage.tenantId(), command.schoolId(), command.stages());
          var existing =
              sql.fetchOne(
                  "select id,version,free_below,active from approval.policy where school_id=? and action=? for update",
                  command.schoolId(),
                  action);
          var active = command.active() == null || command.active();
          if (existing == null) {
            if (command.expectedVersion() != null && command.expectedVersion() != 0)
              throw new ApprovalConflict("VERSION_CONFLICT");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into approval.policy(id,tenant_id,school_id,action,free_below,active)"
                    + " values (?,?,?,?,?,?)",
                id,
                manage.tenantId(),
                command.schoolId(),
                action,
                freeBelow,
                active);
            if (command.stages() != null)
              replacePolicyStages(manage.tenantId(), id, command.stages());
            audit(manage, "POLICY_UPDATED", id, command.schoolId(), freeBelow, "create");
            return policyView(requirePolicy(id));
          }
          if (command.expectedVersion() != null
              && !existing.get("version", Long.class).equals(command.expectedVersion()))
            throw new ApprovalConflict("VERSION_CONFLICT");
          var updated =
              sql.execute(
                  "update approval.policy set free_below=?,active=?,version=version+1,"
                      + "updated_at=CURRENT_TIMESTAMP where id=? and version=?",
                  freeBelow,
                  active,
                  existing.get("id", UUID.class),
                  command.expectedVersion() == null
                      ? existing.get("version", Long.class)
                      : command.expectedVersion());
          if (updated != 1) throw new ApprovalConflict("VERSION_CONFLICT");
          if (command.stages() != null)
            replacePolicyStages(
                manage.tenantId(), existing.get("id", UUID.class), command.stages());
          audit(
              manage,
              "POLICY_UPDATED",
              existing.get("id", UUID.class),
              command.schoolId(),
              freeBelow,
              "free_below,active");
          return policyView(requirePolicy(existing.get("id", UUID.class)));
        });
  }

  // ---------------------------------------------------------------- 审批单

  @Override
  public ApprovalRequestView request(CreateApprovalRequest command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return requestWithTrace(command);
    }
  }

  private ApprovalRequestView requestWithTrace(CreateApprovalRequest command) {
    if (command == null || command.requestId() == null || command.enrollmentId() == null)
      throw new IllegalArgumentException("需要请求标识和报名");
    var action = action(command.action());
    var amount =
        amount(
            command.amount(),
            "申请金额",
            Set.of("ENROLLMENT_TRANSFER", "ENROLLMENT_WITHDRAWAL", "ENROLLMENT_DEFER")
                .contains(action));
    var reason = text(command.reason(), 200, "申请原因");
    var requestedUntil = command.requestedUntil();
    if ("ENROLLMENT_DEFER".equals(action) != (requestedUntil != null))
      throw new IllegalArgumentException("延期申请必须明确新有效截止日，其他审批动作不得携带截止日");
    if ("ENROLLMENT_DEFER".equals(action) && amount.signum() != 0)
      throw new IllegalArgumentException("延期属于非金额审批，金额必须为零");
    var fingerprint =
        fingerprint(
            action,
            command.enrollmentId().toString(),
            amount.toPlainString(),
            Objects.toString(reason, ""),
            Objects.toString(requestedUntil, ""));
    var permission = requestPermission(action);
    var apply = actors.requireAction(permission);
    return tx.execute(
        apply.tenantId(),
        () -> {
          schools.lockTenant(apply.tenantId());
          sql.fetch(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              "approval-request:"
                  + apply.tenantId()
                  + ":"
                  + apply.accountId()
                  + ":"
                  + command.requestId());
          var verified = actors.requireActionInTransaction(permission);
          var previous =
              sql.fetchOne(
                  "select fingerprint,approval_id from approval.request_command where tenant_id=? and actor_id=? and request_id=?",
                  apply.tenantId(),
                  apply.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new ApprovalConflict("IDEMPOTENCY_KEY_REUSED");
            var priorRequest = requireRequest(previous.get("approval_id", UUID.class));
            if (!apply.accountId().equals(priorRequest.get("requested_by", UUID.class))
                || !verified.schools().contains(priorRequest.get("school_id", UUID.class)))
              throw new AccessDeniedException("当前无权读取原审批申请");
            return requestView(priorRequest);
          }
          var enrollment = enrollments.require(command.enrollmentId());
          var schoolId = enrollment.schoolId();
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的业务审批申请权限");
          if ("ENROLLMENT_DEFER".equals(action)) {
            if (enrollment.validUntil() == null)
              throw new ApprovalConflict("ENROLLMENT_TERM_NOT_CONFIGURED");
            if (!requestedUntil.isAfter(enrollment.validUntil()))
              throw new ApprovalConflict("DEFER_DATE_MUST_EXTEND_TERM");
          }
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能申请审批");
          var pending =
              sql.fetchOne(
                  "select id from approval.request where enrollment_id=? and action=? and status='PENDING'",
                  command.enrollmentId(),
                  action);
          if (pending != null) throw new ApprovalConflict("APPROVAL_ALREADY_PENDING");
          var id = UUID.randomUUID();
          var workflow = configuredWorkflow(schoolId, action);
          sql.execute(
              "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,reason,"
                  + "requested_by,requested_until,policy_id,policy_version,stage_count)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              apply.tenantId(),
              schoolId,
              action,
              command.enrollmentId(),
              amount,
              reason,
              apply.accountId(),
              requestedUntil,
              workflow.policyId(),
              workflow.policyVersion(),
              workflow.stages().size());
          var stages = workflow.stages();
          for (int index = 0; index < stages.size(); index++) {
            var stage = stages.get(index);
            sql.execute(
                "insert into approval.request_stage(tenant_id,request_id,stage_number,target_role_id,target_account_id)"
                    + " values (?,?,?,?,?)",
                apply.tenantId(),
                id,
                index + 1,
                stage.roleId(),
                stage.accountId());
          }
          sql.execute(
              "insert into approval.request_command(tenant_id,actor_id,request_id,fingerprint,approval_id)"
                  + " values (?,?,?,?,?)",
              apply.tenantId(),
              apply.accountId(),
              command.requestId(),
              fingerprint,
              id);
          audit(apply, "REQUESTED", id, schoolId, amount, action);
          publishStageNotice(
              apply.tenantId(),
              apply.accountId(),
              schoolId,
              id,
              action,
              amount,
              apply.accountId(),
              1,
              "APPROVAL_REQUESTED",
              "approval:" + id + ":stage:1:v1",
              "approval:" + id + ":stage:1",
              "{{action}} · {{amount}} · 第 {{stage}} 级待处理");
          return requestView(requireRequest(id));
        });
  }

  @Override
  public ApprovalRequestView decide(UUID id, DecideApproval command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return decideWithTrace(id, command);
    }
  }

  private ApprovalRequestView decideWithTrace(UUID id, DecideApproval command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要审批单和版本");
    var decision =
        command.decision() == null ? null : command.decision().strip().toUpperCase(Locale.ROOT);
    if (!DECISIONS.contains(decision)) throw new IllegalArgumentException("审批决定无效");
    var note = text(command.note(), 200, "审批说明");
    var decide = actors.requireAction("APPROVAL_DECIDE");
    return tx.execute(
        decide.tenantId(),
        () -> {
          schools.lockTenant(decide.tenantId());
          var verified = actors.requireActionInTransaction("APPROVAL_DECIDE");
          var row = requireRequestForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的审批权限");
          if (!"PENDING".equals(row.get("status", String.class)))
            throw new ApprovalConflict("APPROVAL_NOT_PENDING");
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new ApprovalConflict("VERSION_CONFLICT");
          if (decide.accountId().equals(row.get("requested_by", UUID.class)))
            throw new ApprovalConflict("APPROVAL_SELF_DECISION");
          var stageNumber = row.get("current_stage", Integer.class);
          var stage =
              sql.fetchOne(
                  "select id,target_role_id,target_account_id,status from approval.request_stage"
                      + " where request_id=? and stage_number=? for update",
                  id,
                  stageNumber);
          if (stage == null || !"PENDING".equals(stage.get("status", String.class)))
            throw new ApprovalConflict("APPROVAL_NOT_PENDING");
          var targetAccount = stage.get("target_account_id", UUID.class);
          var targetRole = stage.get("target_role_id", UUID.class);
          if (targetAccount != null && !targetAccount.equals(decide.accountId()))
            throw new AccessDeniedException("当前审批节点指定了其他审批人");
          if (targetRole != null && !hasRoleAtSchool(decide.accountId(), targetRole, schoolId))
            throw new AccessDeniedException("当前账号不属于本审批节点指定角色");
          var stageStatus = decision.equals("APPROVED") ? "APPROVED" : "REJECTED";
          var stageUpdated =
              sql.execute(
                  "update approval.request_stage set status=?,decided_by=?,decision_note=?,"
                      + "decided_at=CURRENT_TIMESTAMP where id=? and status='PENDING'",
                  stageStatus,
                  decide.accountId(),
                  note,
                  stage.get("id", UUID.class));
          if (stageUpdated != 1) throw new ApprovalConflict("VERSION_CONFLICT");
          var finalStage = stageNumber.equals(row.get("stage_count", Integer.class));
          var requestStatus =
              decision.equals("REJECTED") ? "REJECTED" : finalStage ? "APPROVED" : "PENDING";
          var updated =
              sql.execute(
                  "update approval.request set status=?,current_stage=?,decided_by=?,decision_note=?,"
                      + "decided_at=CURRENT_TIMESTAMP,version=version+1"
                      + " where id=? and version=? and status='PENDING'",
                  requestStatus,
                  decision.equals("APPROVED") && !finalStage ? stageNumber + 1 : stageNumber,
                  decision.equals("APPROVED") && !finalStage ? null : decide.accountId(),
                  decision.equals("APPROVED") && !finalStage ? null : note,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new ApprovalConflict("VERSION_CONFLICT");
          if (decision.equals("REJECTED"))
            sql.execute(
                "update approval.request_stage set status='SKIPPED' where request_id=?"
                    + " and stage_number>? and status='PENDING'",
                id,
                stageNumber);
          audit(
              decide,
              decision.equals("APPROVED") ? "APPROVED" : "REJECTED",
              id,
              schoolId,
              row.get("amount", BigDecimal.class),
              "stage=" + stageNumber + "/" + row.get("stage_count", Integer.class));
          notifications.closeTodo(decide.tenantId(), "approval:" + id + ":stage:" + stageNumber);
          publishStateNotice(
              decide,
              row,
              id,
              "approval:" + id + ":decision:v" + (command.expectedVersion() + 1),
              decision.equals("REJECTED") ? "已驳回" : finalStage ? "已通过" : "已进入下一审批节点");
          if (decision.equals("APPROVED") && !finalStage)
            publishStageNotice(
                decide.tenantId(),
                decide.accountId(),
                schoolId,
                id,
                row.get("action", String.class),
                row.get("amount", BigDecimal.class),
                row.get("requested_by", UUID.class),
                stageNumber + 1,
                "APPROVAL_REQUESTED",
                "approval:"
                    + id
                    + ":stage:"
                    + (stageNumber + 1)
                    + ":v"
                    + (command.expectedVersion() + 1),
                "approval:" + id + ":stage:" + (stageNumber + 1),
                "{{action}} · {{amount}} · 第 {{stage}} 级待处理");
          return requestView(requireRequest(id));
        });
  }

  @Override
  public ApprovalRequestView withdraw(UUID id, long expectedVersion) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null || expectedVersion < 0) throw new IllegalArgumentException("需要审批单和版本");
      var scope = actors.requireResourceScope("APPROVAL");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var actor = actors.requireIdentityInTransaction();
            var row = requireRequestForUpdate(id);
            if (!actor.accountId().equals(row.get("requested_by", UUID.class)))
              throw new AccessDeniedException("仅申请人可以撤回审批单");
            if (!"PENDING".equals(row.get("status", String.class)))
              throw new ApprovalConflict("APPROVAL_NOT_PENDING");
            if (!row.get("version", Long.class).equals(expectedVersion))
              throw new ApprovalConflict("VERSION_CONFLICT");
            int changed =
                sql.execute(
                    "update approval.request set status='WITHDRAWN',version=version+1 where id=? and status='PENDING' and version=?",
                    id,
                    expectedVersion);
            if (changed != 1) throw new ApprovalConflict("VERSION_CONFLICT");
            sql.execute(
                "update approval.request_stage set status='WITHDRAWN',decided_by=?,decision_note='申请人撤回',"
                    + "decided_at=CURRENT_TIMESTAMP where request_id=? and stage_number=? and status='PENDING'",
                actor.accountId(),
                id,
                row.get("current_stage", Integer.class));
            sql.execute(
                "update approval.request_stage set status='SKIPPED' where request_id=?"
                    + " and stage_number>? and status='PENDING'",
                id,
                row.get("current_stage", Integer.class));
            audit(
                actor,
                "WITHDRAWN",
                id,
                row.get("school_id", UUID.class),
                row.get("amount", BigDecimal.class),
                "status");
            notifications.closeTodo(
                actor.tenantId(),
                "approval:" + id + ":stage:" + row.get("current_stage", Integer.class));
            publishStateNotice(
                actor,
                row,
                id,
                "approval:" + id + ":withdrawn:v" + (expectedVersion + 1),
                "申请人已撤回");
            return requestView(requireRequest(id));
          });
    }
  }

  @Override
  public ApprovalRequestView expire(UUID id, long expectedVersion, String reason) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null || expectedVersion < 0) throw new IllegalArgumentException("需要审批单和版本");
      var note = text(reason, 200, "失效原因");
      if (note == null) throw new IllegalArgumentException("失效原因必填");
      var decide = actors.requireAction("APPROVAL_DECIDE");
      return tx.execute(
          decide.tenantId(),
          () -> {
            schools.lockTenant(decide.tenantId());
            var actor = actors.requireActionInTransaction("APPROVAL_DECIDE");
            var row = requireRequestForUpdate(id);
            var schoolId = row.get("school_id", UUID.class);
            if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的审批权限");
            if (!"PENDING".equals(row.get("status", String.class)))
              throw new ApprovalConflict("APPROVAL_NOT_PENDING");
            if (!row.get("version", Long.class).equals(expectedVersion))
              throw new ApprovalConflict("VERSION_CONFLICT");
            if (decide.accountId().equals(row.get("requested_by", UUID.class)))
              throw new ApprovalConflict("APPROVAL_SELF_DECISION");
            int changed =
                sql.execute(
                    "update approval.request set status='EXPIRED',decided_by=?,decision_note=?,decided_at=CURRENT_TIMESTAMP,version=version+1 where id=? and status='PENDING' and version=?",
                    decide.accountId(),
                    note,
                    id,
                    expectedVersion);
            if (changed != 1) throw new ApprovalConflict("VERSION_CONFLICT");
            sql.execute(
                "update approval.request_stage set status='EXPIRED',decided_by=?,decision_note=?,"
                    + "decided_at=CURRENT_TIMESTAMP where request_id=? and stage_number=? and status='PENDING'",
                decide.accountId(),
                note,
                id,
                row.get("current_stage", Integer.class));
            sql.execute(
                "update approval.request_stage set status='SKIPPED' where request_id=?"
                    + " and stage_number>? and status='PENDING'",
                id,
                row.get("current_stage", Integer.class));
            audit(actor, "EXPIRED", id, schoolId, row.get("amount", BigDecimal.class), "status");
            notifications.closeTodo(
                decide.tenantId(),
                "approval:" + id + ":stage:" + row.get("current_stage", Integer.class));
            publishStateNotice(
                actor, row, id, "approval:" + id + ":expired:v" + (expectedVersion + 1), "审批已失效");
            return requestView(requireRequest(id));
          });
    }
  }

  @Override
  public ApprovalRequestView reassignStage(UUID id, ReassignApprovalStage command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return reassignStageWithTrace(id, command);
    }
  }

  private ApprovalRequestView reassignStageWithTrace(UUID id, ReassignApprovalStage command) {
    if (id == null
        || command == null
        || command.expectedVersion() == null
        || command.target() == null) throw new IllegalArgumentException("需要审批单、版本和新审批人");
    var reason = text(command.reason(), 200, "转交原因");
    if (reason == null) throw new IllegalArgumentException("转交原因必填");
    validateStageShape(List.of(command.target()));
    var manager = actors.requireAction("APPROVAL_MANAGE");
    return tx.execute(
        manager.tenantId(),
        () -> {
          schools.lockTenant(manager.tenantId());
          var actor = actors.requireActionInTransaction("APPROVAL_MANAGE");
          var request = requireRequestForUpdate(id);
          var schoolId = request.get("school_id", UUID.class);
          if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的审批转交权限");
          if (!"PENDING".equals(request.get("status", String.class)))
            throw new ApprovalConflict("APPROVAL_NOT_PENDING");
          if (!request.get("version", Long.class).equals(command.expectedVersion()))
            throw new ApprovalConflict("VERSION_CONFLICT");
          var stageNumber = request.get("current_stage", Integer.class);
          var current =
              sql.fetchOne(
                  "select id,target_role_id,target_account_id from approval.request_stage"
                      + " where request_id=? and stage_number=? and status='PENDING' for update",
                  id,
                  stageNumber);
          if (current == null) throw new ApprovalConflict("APPROVAL_NOT_PENDING");
          validateStageTargets(manager.tenantId(), schoolId, List.of(command.target()));
          var updated =
              sql.execute(
                  "update approval.request_stage set target_role_id=?,target_account_id=?"
                      + " where id=? and status='PENDING'",
                  command.target().roleId(),
                  command.target().accountId(),
                  current.get("id", UUID.class));
          if (updated != 1) throw new ApprovalConflict("VERSION_CONFLICT");
          int requestUpdated =
              sql.execute(
                  "update approval.request set version=version+1 where id=? and status='PENDING' and version=?",
                  id,
                  command.expectedVersion());
          if (requestUpdated != 1) throw new ApprovalConflict("VERSION_CONFLICT");
          sql.execute(
              "insert into approval.request_stage_handoff(tenant_id,request_id,stage_number,"
                  + "previous_role_id,previous_account_id,next_role_id,next_account_id,actor_id,reason)"
                  + " values (?,?,?,?,?,?,?,?,?)",
              manager.tenantId(),
              id,
              stageNumber,
              current.get("target_role_id", UUID.class),
              current.get("target_account_id", UUID.class),
              command.target().roleId(),
              command.target().accountId(),
              actor.accountId(),
              reason);
          audit(
              actor,
              "APPROVER_REASSIGNED",
              id,
              schoolId,
              request.get("amount", BigDecimal.class),
              "stage=" + stageNumber + ";" + reason);
          notifications.closeTodo(manager.tenantId(), "approval:" + id + ":stage:" + stageNumber);
          publishStageNotice(
              manager.tenantId(),
              actor.accountId(),
              schoolId,
              id,
              request.get("action", String.class),
              request.get("amount", BigDecimal.class),
              request.get("requested_by", UUID.class),
              stageNumber,
              "APPROVAL_STAGE_REASSIGNED",
              "approval:" + id + ":reassigned:v" + (command.expectedVersion() + 1),
              "approval:" + id + ":stage:" + stageNumber,
              "{{action}} · {{amount}} · 第 {{stage}} 级审批人已变更");
          return requestView(requireRequest(id));
        });
  }

  // ---------------------------------------------------------------- 闸门

  @Override
  public void consume(
      String action, UUID schoolId, UUID enrollmentId, BigDecimal amount, UUID approvalId) {
    if (action == null || schoolId == null || enrollmentId == null || amount == null)
      throw new IllegalArgumentException("审批校验缺少参数");
    var policy =
        sql.fetchOne(
            "select free_below,active from approval.policy where school_id=? and action=?",
            schoolId,
            action);
    // 不将漏配或停用误解释为免审批；显式配置阈值后才允许免批或审批执行。
    if (policy == null || !policy.get("active", Boolean.class))
      throw new ApprovalConflict("APPROVAL_POLICY_NOT_CONFIGURED");
    if (amount.compareTo(policy.get("free_below", BigDecimal.class)) < 0) return;
    if (approvalId == null) throw new ApprovalConflict("APPROVAL_REQUIRED");
    var row = requireRequestForUpdate(approvalId);
    if (!"APPROVED".equals(row.get("status", String.class)))
      throw new ApprovalConflict("APPROVAL_NOT_APPROVED");
    if (!action.equals(row.get("action", String.class))
        || !enrollmentId.equals(row.get("enrollment_id", UUID.class))
        || row.get("amount", BigDecimal.class).compareTo(amount) != 0)
      throw new ApprovalConflict("APPROVAL_MISMATCH");
    if (row.get("used_at", java.time.OffsetDateTime.class) != null)
      throw new ApprovalConflict("APPROVAL_ALREADY_USED");
    int updated =
        sql.execute(
            "update approval.request set used_at=CURRENT_TIMESTAMP where id=? and used_at is null",
            approvalId);
    if (updated != 1) throw new ApprovalConflict("APPROVAL_ALREADY_USED");
    // 消耗者是当前业务操作的执行人，不是申请人。
    audit(
        actors.requireIdentityInTransaction(),
        "CONSUMED",
        approvalId,
        schoolId,
        row.get("amount", BigDecimal.class),
        action);
  }

  @Override
  public void consume(UUID schoolId, UUID enrollmentId, BigDecimal amount, UUID approvalId) {
    consume("ENROLLMENT_DISCOUNT", schoolId, enrollmentId, amount, approvalId);
  }

  @Override
  public boolean consumeDefer(
      UUID schoolId, UUID enrollmentId, LocalDate validUntil, UUID approvalId) {
    if (schoolId == null || enrollmentId == null || validUntil == null || approvalId == null)
      throw new IllegalArgumentException("延期审批校验缺少参数");
    var row = requireRequestForUpdate(approvalId);
    if (!"APPROVED".equals(row.get("status", String.class)))
      throw new ApprovalConflict("APPROVAL_NOT_APPROVED");
    if (!"ENROLLMENT_DEFER".equals(row.get("action", String.class))
        || !enrollmentId.equals(row.get("enrollment_id", UUID.class))
        || !schoolId.equals(row.get("school_id", UUID.class))
        || !validUntil.equals(row.get("requested_until", LocalDate.class))
        || row.get("amount", BigDecimal.class).signum() != 0)
      throw new ApprovalConflict("APPROVAL_MISMATCH");
    if (row.get("used_at", java.time.OffsetDateTime.class) != null) return true;
    var policy =
        sql.fetchOne(
            "select active from approval.policy where school_id=? and action='ENROLLMENT_DEFER'",
            schoolId);
    if (policy == null || !policy.get("active", Boolean.class))
      throw new ApprovalConflict("APPROVAL_POLICY_NOT_CONFIGURED");
    int updated =
        sql.execute(
            "update approval.request set used_at=CURRENT_TIMESTAMP where id=? and used_at is null",
            approvalId);
    if (updated != 1) throw new ApprovalConflict("APPROVAL_ALREADY_USED");
    audit(
        actors.requireIdentityInTransaction(),
        "CONSUMED",
        approvalId,
        schoolId,
        BigDecimal.ZERO,
        "ENROLLMENT_DEFER:" + validUntil);
    return false;
  }

  // ---------------------------------------------------------------- 内部

  private Set<UUID> schoolsOf(String action) {
    try {
      return actors.requireAction(action).schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  private void requireReadable(org.teraschool.identity.api.ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的审批读取权限");
  }

  private Record requirePolicy(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,action,free_below,active,version from approval.policy where id=?",
            id);
    if (row == null) throw new AccessDeniedException("审批策略不存在或不可访问");
    return row;
  }

  private Record requireRequest(UUID id) {
    var row =
        sql.fetchOne(
            "select id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,"
                + "decided_by,decision_note,used_at,version,created_at,requested_until,current_stage,stage_count,policy_version from approval.request where id=?",
            id);
    if (row == null) throw new AccessDeniedException("审批单不存在或不可访问");
    return row;
  }

  private Record requireRequestForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,"
                + "decided_by,decision_note,used_at,version,created_at,requested_until,current_stage,stage_count,policy_version from approval.request"
                + " where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("审批单不存在或不可访问");
    return row;
  }

  private List<ApprovalPolicyStage> policyStages(UUID policyId) {
    return sql.fetch(
            "select target_role_id,target_account_id from approval.policy_stage"
                + " where policy_id=? order by stage_number",
            policyId)
        .map(
            row ->
                new ApprovalPolicyStage(
                    row.get("target_role_id", UUID.class),
                    row.get("target_account_id", UUID.class)));
  }

  private ConfiguredWorkflow configuredWorkflow(UUID schoolId, String action) {
    var policy =
        sql.fetchOne(
            "select id,version from approval.policy where school_id=? and action=?",
            schoolId,
            action);
    if (policy == null)
      return new ConfiguredWorkflow(null, null, List.of(new ApprovalPolicyStage(null, null)));
    var stages = policyStages(policy.get("id", UUID.class));
    if (stages.isEmpty()) stages = List.of(new ApprovalPolicyStage(null, null));
    return new ConfiguredWorkflow(
        policy.get("id", UUID.class), policy.get("version", Long.class), stages);
  }

  private void replacePolicyStages(UUID tenantId, UUID policyId, List<ApprovalPolicyStage> stages) {
    sql.execute("delete from approval.policy_stage where policy_id=?", policyId);
    for (int index = 0; index < stages.size(); index++) {
      var stage = stages.get(index);
      sql.execute(
          "insert into approval.policy_stage(tenant_id,policy_id,stage_number,target_role_id,target_account_id)"
              + " values (?,?,?,?,?)",
          tenantId,
          policyId,
          index + 1,
          stage.roleId(),
          stage.accountId());
    }
  }

  private void validateStageTargets(
      UUID tenantId, UUID schoolId, List<ApprovalPolicyStage> stages) {
    for (var stage : stages) {
      if (stage.roleId() != null && !roleHasEligibleApprover(tenantId, schoolId, stage.roleId()))
        throw new ApprovalConflict("APPROVAL_STAGE_NO_APPROVER");
      if (stage.accountId() != null
          && !authorization.hasActionAtSchool(stage.accountId(), "APPROVAL_DECIDE", schoolId))
        throw new ApprovalConflict("APPROVAL_STAGE_NO_APPROVER");
    }
  }

  private boolean roleHasEligibleApprover(UUID tenantId, UUID schoolId, UUID roleId) {
    var role =
        sql.fetchOne(
            "select 1 from identity.permission_role r where r.tenant_id=? and r.id=? and r.active"
                + " and exists(select 1 from identity.role_action g where g.tenant_id=r.tenant_id"
                + " and g.role_id=r.id and g.action='APPROVAL_DECIDE' and g.effect='ALLOW')",
            tenantId,
            roleId);
    if (role == null) return false;
    return sql
        .fetch(
            "select account_id from identity.account_role where tenant_id=? and role_id=? and school_id=?",
            tenantId,
            roleId,
            schoolId)
        .map(row -> row.get("account_id", UUID.class))
        .stream()
        .anyMatch(
            accountId -> authorization.hasActionAtSchool(accountId, "APPROVAL_DECIDE", schoolId));
  }

  private boolean hasRoleAtSchool(UUID accountId, UUID roleId, UUID schoolId) {
    return sql.fetchOne(
                "select 1 from identity.account_role ar"
                    + " join identity.permission_role r on r.tenant_id=ar.tenant_id and r.id=ar.role_id and r.active"
                    + " join identity.role_action g on g.tenant_id=r.tenant_id and g.role_id=r.id"
                    + " where ar.account_id=? and ar.role_id=? and ar.school_id=?"
                    + " and g.action='APPROVAL_DECIDE' and g.effect='ALLOW'",
                accountId,
                roleId,
                schoolId)
            != null
        && authorization.hasActionAtSchool(accountId, "APPROVAL_DECIDE", schoolId);
  }

  private static void validateStageShape(List<ApprovalPolicyStage> stages) {
    if (stages == null) return;
    if (stages.isEmpty()) throw new IllegalArgumentException("审批节点至少需要一项");
    var seen = new HashSet<String>();
    for (var stage : stages) {
      if (stage == null || (stage.roleId() == null) == (stage.accountId() == null))
        throw new IllegalArgumentException("每个审批节点须指定一个角色或账号");
      var key = stage.roleId() == null ? "ACCOUNT:" + stage.accountId() : "ROLE:" + stage.roleId();
      if (!seen.add(key)) throw new IllegalArgumentException("审批节点不能重复指定同一角色或账号");
    }
  }

  private ApprovalPolicyView policyView(Record row) {
    return new ApprovalPolicyView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("action", String.class),
        money(row.get("free_below", BigDecimal.class)),
        row.get("active", Boolean.class),
        row.get("version", Long.class),
        policyStages(row.get("id", UUID.class)));
  }

  private ApprovalRequestView requestView(Record row) {
    var usedAt = row.get("used_at", java.time.OffsetDateTime.class);
    return new ApprovalRequestView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("action", String.class),
        row.get("enrollment_id", UUID.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("reason", String.class),
        row.get("status", String.class),
        row.get("requested_by", UUID.class),
        row.get("decided_by", UUID.class),
        row.get("decision_note", String.class),
        usedAt == null ? null : usedAt.toInstant().toString(),
        row.get("version", Long.class),
        row.get("created_at", java.time.OffsetDateTime.class) == null
            ? null
            : row.get("created_at", java.time.OffsetDateTime.class).toInstant().toString(),
        row.get("requested_until", LocalDate.class),
        row.get("current_stage", Integer.class),
        row.get("stage_count", Integer.class),
        row.get("policy_version", Long.class));
  }

  private void publishStageNotice(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID requestId,
      String action,
      BigDecimal amount,
      UUID requesterId,
      int stageNumber,
      String kind,
      String eventKey,
      String todoKey,
      String body) {
    var stage =
        sql.fetchOne(
            "select target_role_id,target_account_id from approval.request_stage"
                + " where request_id=? and stage_number=?",
            requestId,
            stageNumber);
    var accounts = new LinkedHashSet<UUID>();
    accounts.add(requesterId);
    var roles = new LinkedHashSet<UUID>();
    var todoAccounts = new LinkedHashSet<UUID>();
    var todoRoles = new LinkedHashSet<UUID>();
    if (stage != null) {
      var targetAccount = stage.get("target_account_id", UUID.class);
      var targetRole = stage.get("target_role_id", UUID.class);
      if (targetAccount != null) {
        accounts.add(targetAccount);
        todoAccounts.add(targetAccount);
      }
      if (targetRole != null) {
        roles.add(targetRole);
        todoRoles.add(targetRole);
      }
    }
    notifications.publish(
        new BusinessNotice(
            tenantId,
            schoolId,
            actorId,
            kind,
            "APPROVAL_READ",
            eventKey,
            "APPROVAL_STAGE_REASSIGNED".equals(kind) ? "审批节点已转交" : "有新的审批待处理",
            body,
            "APPROVAL",
            requestId,
            "/approval?schoolId=" + schoolId + "&requestId=" + requestId,
            todoKey,
            List.copyOf(todoAccounts),
            List.copyOf(todoRoles),
            List.of(),
            List.copyOf(accounts),
            List.copyOf(roles),
            Map.of(
                "action", actionLabel(action),
                "amount", money(amount),
                "stage", Integer.toString(stageNumber),
                "status", "待处理")));
  }

  private void publishStateNotice(
      Actor actor, Record request, UUID requestId, String eventKey, String status) {
    notifications.publish(
        new BusinessNotice(
            actor.tenantId(),
            request.get("school_id", UUID.class),
            actor.accountId(),
            "APPROVAL_UPDATED",
            "APPROVAL_READ",
            eventKey,
            "审批状态已更新",
            "{{action}} · {{amount}} · {{status}}",
            "APPROVAL",
            requestId,
            "/approval?schoolId="
                + request.get("school_id", UUID.class)
                + "&requestId="
                + requestId,
            null,
            List.of(),
            List.of(),
            List.of(),
            List.of(request.get("requested_by", UUID.class)),
            List.of(),
            Map.of(
                "action", actionLabel(request.get("action", String.class)),
                "amount", money(request.get("amount", BigDecimal.class)),
                "stage", Integer.toString(request.get("current_stage", Integer.class)),
                "status", status)));
  }

  private static String actionLabel(String action) {
    return switch (action) {
      case "REFUND_HOURS" -> "课时退款";
      case "CASH_REFUND" -> "现金退款";
      case "ENROLLMENT_DISCOUNT" -> "报名优惠";
      case "SERVICE_FEE_REFUND" -> "服务费退款";
      case "SERVICE_FEE_REVERSAL" -> "服务费冲正";
      case "ENROLLMENT_TRANSFER" -> "转班";
      case "ENROLLMENT_WITHDRAWAL" -> "退班";
      case "ENROLLMENT_DEFER" -> "延期";
      case "ENROLLMENT_REDUCTION" -> "减课时";
      case "SERVICE_FEE_REDUCTION" -> "服务费减免";
      default -> action;
    };
  }

  private String action(String value) {
    var text = value == null ? null : value.strip().toUpperCase(Locale.ROOT);
    if (!ACTIONS.contains(text)) throw new IllegalArgumentException("审批动作无效");
    return text;
  }

  private String requestPermission(String action) {
    return switch (action) {
      case "ENROLLMENT_TRANSFER", "ENROLLMENT_WITHDRAWAL", "ENROLLMENT_DEFER" ->
          "ENROLLMENT_MAINTAIN";
      case "ENROLLMENT_DISCOUNT", "ENROLLMENT_REDUCTION" -> "ENROLLMENT_DISCOUNT";
      case "REFUND_HOURS",
          "CASH_REFUND",
          "SERVICE_FEE_REFUND",
          "SERVICE_FEE_REVERSAL",
          "SERVICE_FEE_REDUCTION" ->
          "REFUND_APPLY";
      default -> throw new IllegalArgumentException("审批动作无对应申请权限");
    };
  }

  private BigDecimal amount(String value, String label, boolean allowZero) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "必填");
    var text = value.strip();
    if (!DECIMAL.matcher(text).matches())
      throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() < 0 || (!allowZero && amount.signum() == 0))
      throw new IllegalArgumentException(label + "必须大于零");
    return amount;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private String fingerprint(String... parts) {
    var value = String.join("\u001f", parts);
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private void audit(
      Actor actor, String action, UUID resource, UUID school, BigDecimal amount, String fields) {
    sql.execute(
        "insert into audit.approval_event(tenant_id,actor_id,action,resource_id,school_id,amount,"
            + "changed_fields,trace_id) values (?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        amount,
        fields,
        RequestTrace.id());
  }
}
