package org.teraschool.approval.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.approval.api.*;
import org.teraschool.enrollment.api.DiscountApproval;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.PromotionApproval;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuthorizationEligibility;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.OrganizationUnit;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessNotice;
import org.teraschool.platform.api.BusinessNotificationPublisher;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 审批策略与审批单。
 *
 * <p>退费类动作在策略要求时必须持有已批准且金额匹配的审批单，审批单只能被消耗一次；申请人不能审批自己的单据。缺少或停用策略时拒绝执行，由学校明确配置规则。
 */
@Service
public class ApprovalService
    implements ApprovalQueries,
        ApprovalCommands,
        ApprovalGate,
        DiscountApproval,
        ApprovalWorkbenchQueries,
        ApprovalWorkbenchCommands,
        PromotionApproval {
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
          "SERVICE_FEE_REDUCTION",
          "PROMOTION_REDEMPTION",
          "TRIAL_REQUEST",
          "ENROLLMENT_SUSPEND");
  private static final Set<String> DECISIONS = Set.of("APPROVED", "REJECTED");
  private static final Set<String> BOXES = Set.of("MINE", "PENDING", "DECIDED", "ALL");
  private static final Set<String> REQUEST_STATUSES =
      Set.of("PENDING", "APPROVED", "REJECTED", "WITHDRAWN", "EXPIRED");
  private static final Set<String> AUDIT_ACTIONS =
      Set.of(
          "POLICY_UPDATED",
          "REQUESTED",
          "APPROVED",
          "REJECTED",
          "CONSUMED",
          "WITHDRAWN",
          "EXPIRED",
          "APPROVER_REASSIGNED",
          "PROMOTION_RULE_UPDATED",
          "EXPORTED");
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

  /** 审批类型目录的固定展示顺序。 */
  private static final List<String> ACTION_ORDER =
      List.of(
          "REFUND_HOURS",
          "CASH_REFUND",
          "ENROLLMENT_DISCOUNT",
          "SERVICE_FEE_REFUND",
          "SERVICE_FEE_REVERSAL",
          "ENROLLMENT_TRANSFER",
          "ENROLLMENT_WITHDRAWAL",
          "ENROLLMENT_DEFER",
          "ENROLLMENT_REDUCTION",
          "SERVICE_FEE_REDUCTION",
          "PROMOTION_REDEMPTION",
          "TRIAL_REQUEST");

  /** 节点条件运算符：NONE 无条件，GTE 金额不小于，LTE 金额不大于。 */
  private static final Set<String> CONDITION_OPERATORS = Set.of("NONE", "GTE", "LTE");

  /** 审批类型业务域。 */
  private static final Set<String> TYPE_DOMAINS = Set.of("FINANCE", "SETTLEMENT", "ENROLLMENT");

  private record TypeDefault(String name, String description, String domain) {}

  /** 审批类型内置默认目录：显示名、说明、业务域。 */
  private static final Map<String, TypeDefault> TYPE_DEFAULTS =
      Map.ofEntries(
          Map.entry("REFUND_HOURS", new TypeDefault("课时退款", "退还已消耗课时对应的学费", "FINANCE")),
          Map.entry("CASH_REFUND", new TypeDefault("现金退款", "按现金方式退还学费", "FINANCE")),
          Map.entry("ENROLLMENT_DISCOUNT", new TypeDefault("报名优惠", "报名时给予的优惠折扣", "ENROLLMENT")),
          Map.entry("SERVICE_FEE_REFUND", new TypeDefault("服务费退款", "退还已收取的服务费", "SETTLEMENT")),
          Map.entry("SERVICE_FEE_REVERSAL", new TypeDefault("服务费冲正", "冲正错误收取的服务费", "SETTLEMENT")),
          Map.entry("ENROLLMENT_TRANSFER", new TypeDefault("转班", "学员从一个班转到另一个班", "ENROLLMENT")),
          Map.entry("ENROLLMENT_WITHDRAWAL", new TypeDefault("退班", "学员退出所在班级", "ENROLLMENT")),
          Map.entry("ENROLLMENT_DEFER", new TypeDefault("延期", "延长报名有效期", "ENROLLMENT")),
          Map.entry("ENROLLMENT_REDUCTION", new TypeDefault("减课时", "减少报名包含的课时", "ENROLLMENT")),
          Map.entry("SERVICE_FEE_REDUCTION", new TypeDefault("服务费减免", "减免应收服务费", "SETTLEMENT")),
          Map.entry("PROMOTION_REDEMPTION", new TypeDefault("优惠核销", "核销活动或优惠券", "ENROLLMENT")),
          Map.entry("TRIAL_REQUEST", new TypeDefault("试听申请", "安排试听并转正式报名", "ENROLLMENT")));

  /**
   * 待我审批：当前节点派给我的账号；派给我在本校持有的角色；或未指定审批人的通用节点， 此时任何在本校具备 APPROVAL_DECIDE 的账号都可处理（与 decide 的校验口径一致）。
   */
  private static final String PENDING_PREDICATE =
      " and r.status='PENDING' and exists(select 1 from approval.request_stage st"
          + " where st.request_id=r.id and st.stage_number=r.current_stage and st.status='PENDING'"
          + " and (st.target_account_id=?"
          + " or (st.target_account_id is null and st.target_role_id is not null"
          + " and exists(select 1 from identity.account_role ar where ar.tenant_id=r.tenant_id"
          + " and ar.account_id=? and ar.role_id=st.target_role_id and ar.school_id=r.school_id))"
          + " or (st.target_account_id is null and st.target_role_id is null"
          + " and (exists(select 1 from identity.account_permission ap where ap.tenant_id=r.tenant_id"
          + " and ap.account_id=? and ap.action='APPROVAL_DECIDE' and ap.effect='ALLOW'"
          + " and (ap.school_id is null or ap.school_id=r.school_id))"
          + " or exists(select 1 from identity.account_role ar2 join identity.role_action rl"
          + " on rl.tenant_id=ar2.tenant_id and rl.role_id=ar2.role_id"
          + " where ar2.tenant_id=r.tenant_id and ar2.account_id=? and ar2.school_id=r.school_id"
          + " and rl.action='APPROVAL_DECIDE' and rl.effect='ALLOW')))))";

  private static final String ROW_SELECT =
      "select r.id,r.school_id,r.action,r.enrollment_id,s.name as student_name,r.amount,r.reason,"
          + "r.status,r.requested_by,ra.login as requested_by_name,r.decided_by,"
          + "da.login as decided_by_name,r.decision_note,r.used_at,r.version,r.created_at,"
          + "r.requested_until,r.requested_from,r.current_stage,r.stage_count,r.policy_version,r.promotion_id,"
          + "r.coupon_code,r.trial_request_id,cr.name as current_role_name,ca.login as current_account_name,"
          + "(select rr.read_at from approval.request_read rr where rr.tenant_id=r.tenant_id"
          + " and rr.request_id=r.id and rr.account_id=?) as read_at";
  private static final String ROW_FROM =
      " from approval.request r"
          + " left join enrollment.enrollment e on e.id=r.enrollment_id"
          + " left join archive.student s on s.id=e.student_id"
          + " left join approval.request_stage cs on cs.request_id=r.id"
          + " and cs.stage_number=r.current_stage"
          + " left join identity.permission_role cr on cr.id=cs.target_role_id"
          + " left join identity.account ca on ca.id=cs.target_account_id"
          + " left join identity.account ra on ra.id=r.requested_by"
          + " left join identity.account da on da.id=r.decided_by";
  private static final Pattern DECIMAL = Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");

  private record ConfiguredWorkflow(
      UUID policyId, Long policyVersion, List<ApprovalPolicyStage> stages) {}

  private final CurrentActor actors;
  private final AuthorizationEligibility authorization;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final OrganizationQueries organization;
  private final EnrollmentAccess enrollments;
  private final BusinessNotificationPublisher notifications;
  private final TrialApprovalLink trialApprovals;

  public ApprovalService(
      CurrentActor actors,
      AuthorizationEligibility authorization,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      OrganizationQueries organization,
      EnrollmentAccess enrollments,
      BusinessNotificationPublisher notifications,
      TrialApprovalLink trialApprovals) {
    this.actors = actors;
    this.authorization = authorization;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.organization = organization;
    this.enrollments = enrollments;
    this.notifications = notifications;
    this.trialApprovals = trialApprovals;
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public ApprovalCapabilities capabilities() {
    var scope = actors.requireResourceScope("APPROVAL");
    var manage = schoolsOf("APPROVAL_MANAGE");
    var decide = schoolsOf("APPROVAL_DECIDE");
    var audit = schoolsOf("APPROVAL_AUDIT");
    if (scope.readableSchoolIds().isEmpty())
      return new ApprovalCapabilities(true, false, false, false, scope.accountId(), List.of());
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
              !audit.isEmpty(),
              scope.accountId(),
              options);
        });
  }

  @Override
  public List<ApprovalPolicyView> policies(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    UUID tenantId;
    try {
      var scope = actors.requireResourceScope("APPROVAL");
      requireReadable(scope, schoolId);
      tenantId = scope.tenantId();
    } catch (AccessDeniedException denied) {
      var reader = requireConfigRead();
      if (!reader.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的审批策略读取权限");
      tenantId = reader.tenantId();
    }
    return tx.execute(
        tenantId,
        () ->
            sql.fetch(
                    "select id,school_id,action,free_below,active,version from approval.policy"
                        + " where school_id=? order by action",
                    schoolId)
                .map(this::policyView));
  }

  @Override
  public List<ApprovalApproverOption> approvers(UUID schoolId, String search) {
    var manager = requireConfigManage();
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    return tx.execute(
        manager.tenantId(),
        () -> {
          var verified = requireConfigManageInTransaction();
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
                      + "decided_by,decision_note,used_at,version,created_at,requested_until,requested_from,current_stage,stage_count,policy_version,promotion_id,coupon_code,trial_request_id from approval.request"
                      + " where school_id=?"
                      + filter
                      + " order by created_at desc, id limit 200",
                  args.toArray())
              .map(this::requestView);
        });
  }

  @Override
  public List<ApprovalTypeView> types(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var reader = requireConfigRead();
    return tx.execute(
        reader.tenantId(),
        () -> {
          var verified = requireConfigRead();
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的审批类型配置读取权限");
          var stored = new HashMap<String, Record>();
          sql.fetch(
                  "select action,name,description,domain,active,version from approval.action_type"
                      + " where school_id=?",
                  schoolId)
              .forEach(row -> stored.put(row.get("action", String.class), row));
          var views = new ArrayList<ApprovalTypeView>();
          for (var action : ACTION_ORDER) {
            var defaults = TYPE_DEFAULTS.get(action);
            var row = stored.get(action);
            if (row == null) {
              views.add(
                  new ApprovalTypeView(
                      schoolId,
                      action,
                      defaults.name(),
                      defaults.description(),
                      defaults.domain(),
                      true,
                      0L,
                      false));
            } else {
              views.add(
                  new ApprovalTypeView(
                      schoolId,
                      action,
                      row.get("name", String.class),
                      row.get("description", String.class),
                      row.get("domain", String.class),
                      row.get("active", Boolean.class),
                      row.get("version", Long.class),
                      true));
            }
          }
          return List.copyOf(views);
        });
  }

  @Override
  public ApprovalConfigCapabilities configCapabilities() {
    var permissions = actors.permissions();
    var read = permissions.grantedActions().contains("APPROVAL_CONFIG_READ");
    var manage = permissions.grantedActions().contains("APPROVAL_CONFIG_MANAGE");
    var preview = permissions.grantedActions().contains("APPROVAL_CONFIG_PREVIEW");
    if (!read && !manage && !preview)
      return new ApprovalConfigCapabilities(false, false, false, List.of());
    var readSchools = schoolsOf("APPROVAL_CONFIG_READ");
    var manageSchools = schoolsOf("APPROVAL_CONFIG_MANAGE");
    var previewSchools = schoolsOf("APPROVAL_CONFIG_PREVIEW");
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var visible = new LinkedHashSet<UUID>();
          visible.addAll(readSchools);
          visible.addAll(manageSchools);
          visible.addAll(previewSchools);
          var names = schools.names(visible);
          var options =
              visible.stream()
                  .filter(names::containsKey)
                  .sorted(
                      Comparator.comparing((UUID id) -> names.get(id))
                          .thenComparing(UUID::toString))
                  .map(
                      id ->
                          new ApprovalConfigCapabilities.School(
                              id,
                              names.get(id),
                              manageSchools.contains(id),
                              previewSchools.contains(id)))
                  .toList();
          return new ApprovalConfigCapabilities(read, manage, preview, options);
        });
  }

  @Override
  public ApprovalPathPreview previewPath(
      UUID schoolId, String action, BigDecimal amount, UUID departmentId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var normalized = action(action);
    var viewer = actors.requireAction("APPROVAL_CONFIG_PREVIEW");
    return tx.execute(
        viewer.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("APPROVAL_CONFIG_PREVIEW");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的审批配置预览权限");
          var departmentName = departmentName(schoolId, departmentId);
          var policy =
              sql.fetchOne(
                  "select id,free_below from approval.policy where school_id=? and action=?",
                  schoolId,
                  normalized);
          if (policy == null)
            return new ApprovalPathPreview(
                schoolId,
                normalized,
                money(amount),
                departmentId,
                departmentName,
                null,
                false,
                List.of(
                    new ApprovalPathPreview.PreviewStage(
                        1,
                        null,
                        null,
                        "学校通用审批权限",
                        "NONE",
                        null,
                        List.of(),
                        true,
                        "未配置审批策略，按学校通用审批权限审批")));
          var freeBelow = policy.get("free_below", BigDecimal.class);
          if (amount != null && amount.compareTo(freeBelow) < 0)
            return new ApprovalPathPreview(
                schoolId,
                normalized,
                money(amount),
                departmentId,
                departmentName,
                money(freeBelow),
                true,
                List.of());
          var stages = policyStages(policy.get("id", UUID.class));
          if (stages.isEmpty()) stages = List.of(new ApprovalPolicyStage(null, null));
          var previews = new ArrayList<ApprovalPathPreview.PreviewStage>();
          for (int index = 0; index < stages.size(); index++) {
            var stage = stages.get(index);
            var match = matchStage(stage, amount, departmentId);
            previews.add(
                new ApprovalPathPreview.PreviewStage(
                    index + 1,
                    stage.roleId(),
                    stage.accountId(),
                    targetName(stage),
                    stage.conditionOperator(),
                    stage.conditionAmount(),
                    stage.departmentIds(),
                    match.matched(),
                    match.reason()));
          }
          return new ApprovalPathPreview(
              schoolId,
              normalized,
              money(amount),
              departmentId,
              departmentName,
              money(freeBelow),
              false,
              List.copyOf(previews));
        });
  }

  @Override
  public ApprovalImpact impact(String action) {
    var normalized = action(action);
    var viewer = actors.requireAction("APPROVAL_CONFIG_PREVIEW");
    return tx.execute(
        viewer.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("APPROVAL_CONFIG_PREVIEW");
          var schoolIds = verified.schools();
          if (schoolIds.isEmpty()) return new ApprovalImpact(normalized, 0L, "0.00", List.of());
          var args = new ArrayList<Object>();
          args.add(normalized);
          args.addAll(schoolIds);
          var rows =
              sql.fetch(
                  "select school_id,count(*) as total,coalesce(sum(amount),0) as amount"
                      + " from approval.request where action=? and status='PENDING' and school_id in ("
                      + questions(schoolIds.size())
                      + ") group by school_id",
                  args.toArray());
          var names = schools.names(schoolIds);
          long totalCount = 0L;
          var totalAmount = BigDecimal.ZERO;
          var impactSchools = new ArrayList<ApprovalImpact.ImpactSchool>();
          for (var row : rows) {
            var count = row.get("total", Long.class);
            var amount = row.get("amount", BigDecimal.class);
            totalCount += count;
            totalAmount = totalAmount.add(amount == null ? BigDecimal.ZERO : amount);
            var schoolId = row.get("school_id", UUID.class);
            impactSchools.add(
                new ApprovalImpact.ImpactSchool(
                    schoolId, names.getOrDefault(schoolId, "未知学校"), count, money(amount)));
          }
          impactSchools.sort(
              Comparator.comparing(ApprovalImpact.ImpactSchool::schoolName)
                  .thenComparing(ApprovalImpact.ImpactSchool::schoolId));
          return new ApprovalImpact(
              normalized, totalCount, money(totalAmount), List.copyOf(impactSchools));
        });
  }

  @Override
  public List<ApprovalDepartmentOption> departments(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var reader = requireConfigRead();
    return tx.execute(
        reader.tenantId(),
        () -> {
          var verified = requireConfigRead();
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的审批配置查看权限");
          return organization.departmentUnits(schoolId).stream()
              .filter(OrganizationUnit::active)
              .map(unit -> new ApprovalDepartmentOption(unit.id(), unit.name()))
              .toList();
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
    if (("ENROLLMENT_DEFER".equals(action) || "ENROLLMENT_SUSPEND".equals(action))
        && freeBelow.signum() != 0) throw new IllegalArgumentException("延期与停课审批不使用金额免批额度");
    validateStageShape(command.stages());
    var manage = requireConfigManage();
    return tx.execute(
        manage.tenantId(),
        () -> {
          schools.lockTenant(manage.tenantId());
          var verified = requireConfigManageInTransaction();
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
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求标识");
    var action = action(command.action());
    var trial = "TRIAL_REQUEST".equals(action);
    var enrollmentId = command.enrollmentId();
    var trialRequestId = command.trialRequestId();
    if ((enrollmentId == null) == (trialRequestId == null))
      throw new IllegalArgumentException("报名与试听申请必须二选一");
    if (trial != (trialRequestId != null))
      throw new IllegalArgumentException("试听申请审批必须关联试听申请，其他审批动作不得关联");
    final BigDecimal amount;
    if (trial) {
      if (command.amount() != null && !command.amount().isBlank())
        throw new IllegalArgumentException("试听申请审批不需要金额");
      amount = null;
    } else {
      amount =
          amount(
              command.amount(),
              "申请金额",
              Set.of(
                      "ENROLLMENT_TRANSFER",
                      "ENROLLMENT_WITHDRAWAL",
                      "ENROLLMENT_DEFER",
                      "ENROLLMENT_SUSPEND")
                  .contains(action));
    }
    var reason = text(command.reason(), 200, "申请原因");
    var requestedUntil = command.requestedUntil();
    var requestedFrom = command.requestedFrom();
    var suspend = "ENROLLMENT_SUSPEND".equals(action);
    if (suspend) {
      if (requestedFrom == null || requestedUntil == null)
        throw new IllegalArgumentException("停课申请必须明确停课开始日与计划复课日");
      if (!requestedUntil.isAfter(requestedFrom))
        throw new IllegalArgumentException("停课计划复课日必须晚于停课开始日");
    } else {
      if (requestedFrom != null) throw new IllegalArgumentException("仅停课审批可以携带停课开始日");
      if (trial && requestedUntil != null) throw new IllegalArgumentException("试听申请审批不得携带截止日");
      if ("ENROLLMENT_DEFER".equals(action) != (requestedUntil != null))
        throw new IllegalArgumentException("延期申请必须明确新有效截止日，其他审批动作不得携带截止日");
    }
    if ("ENROLLMENT_DEFER".equals(action) && amount.signum() != 0)
      throw new IllegalArgumentException("延期属于非金额审批，金额必须为零");
    if (suspend && amount.signum() != 0) throw new IllegalArgumentException("停课属于非金额审批，金额必须为零");
    var promotionId = command.promotionId();
    var couponCode = couponCode(command.couponCode());
    if ("PROMOTION_REDEMPTION".equals(action)) {
      if (promotionId == null && couponCode == null)
        throw new IllegalArgumentException("优惠核销审批需要活动或券");
    } else if (promotionId != null || couponCode != null) {
      throw new IllegalArgumentException("仅优惠核销审批可以携带活动与券");
    }
    var subject = trial ? trialRequestId : enrollmentId;
    var fingerprint =
        fingerprint(
            action,
            subject.toString(),
            amount == null ? "" : amount.toPlainString(),
            Objects.toString(reason, ""),
            Objects.toString(requestedUntil, ""),
            Objects.toString(promotionId, ""),
            Objects.toString(couponCode, ""),
            Objects.toString(requestedFrom, ""));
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
          UUID schoolId;
          UUID resolvedTrialRequestId = null;
          if (trial) {
            var target = trialApprovals.require(apply.tenantId(), trialRequestId);
            schoolId = target.schoolId();
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的业务审批申请权限");
            if (!"PENDING".equals(target.status()))
              throw new ApprovalConflict("TRIAL_REQUEST_NOT_PENDING");
            resolvedTrialRequestId = target.id();
          } else {
            var enrollment = enrollments.require(enrollmentId);
            schoolId = enrollment.schoolId();
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的业务审批申请权限");
            if ("ENROLLMENT_DEFER".equals(action)) {
              if (enrollment.validUntil() == null)
                throw new ApprovalConflict("ENROLLMENT_TERM_NOT_CONFIGURED");
              if (!requestedUntil.isAfter(enrollment.validUntil()))
                throw new ApprovalConflict("DEFER_DATE_MUST_EXTEND_TERM");
            }
          }
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能申请审批");
          requireEnabledType(schoolId, action);
          var pending =
              trial
                  ? sql.fetchOne(
                      "select id from approval.request where trial_request_id=? and action=? and status='PENDING'",
                      trialRequestId,
                      action)
                  : sql.fetchOne(
                      "select id from approval.request where enrollment_id=? and action=? and status='PENDING'",
                      enrollmentId,
                      action);
          if (pending != null) throw new ApprovalConflict("APPROVAL_ALREADY_PENDING");
          var id = UUID.randomUUID();
          var departmentId = applicantDepartment(apply.accountId(), schoolId);
          var workflow = configuredWorkflow(schoolId, action, amount, departmentId);
          if (workflow.stages().isEmpty()) throw new ApprovalConflict("APPROVAL_NO_MATCHING_STAGE");
          sql.execute(
              "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,reason,"
                  + "requested_by,requested_until,policy_id,policy_version,stage_count,promotion_id,"
                  + "coupon_code,trial_request_id,requested_from)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              apply.tenantId(),
              schoolId,
              action,
              enrollmentId,
              amount,
              reason,
              apply.accountId(),
              requestedUntil,
              workflow.policyId(),
              workflow.policyVersion(),
              workflow.stages().size(),
              promotionId,
              couponCode,
              resolvedTrialRequestId,
              requestedFrom);
          var stages = workflow.stages();
          for (int index = 0; index < stages.size(); index++) {
            var stage = stages.get(index);
            sql.execute(
                "insert into approval.request_stage(tenant_id,request_id,stage_number,target_role_id,"
                    + "target_account_id,condition_operator,condition_amount,department_ids)"
                    + " values (?,?,?,?,?,?,?,cast(? as uuid[]))",
                apply.tenantId(),
                id,
                index + 1,
                stage.roleId(),
                stage.accountId(),
                normalizedOperator(stage.conditionOperator()),
                stage.conditionAmount() == null
                    ? null
                    : amount(stage.conditionAmount(), "节点金额阈值", false),
                uuidArrayText(stage.departmentIds()));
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
              "${action} · ${amount} · 第 ${stage} 级待处理");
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
          var trialRequestId = row.get("trial_request_id", UUID.class);
          if (trialRequestId != null && !"PENDING".equals(requestStatus))
            trialApprovals.decided(
                decide.tenantId(), trialRequestId, id, requestStatus, decide.accountId(), schoolId);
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
                "${action} · ${amount} · 第 ${stage} 级待处理");
          return requestView(requireRequest(id));
        });
  }

  @Override
  public ApprovalRequestView withdraw(UUID id, long expectedVersion) {
    return withdrawWithTrace(id, expectedVersion, false);
  }

  @Override
  public ApprovalRequestView withdrawTrial(UUID id) {
    return withdrawWithTrace(id, null, true);
  }

  private ApprovalRequestView withdrawWithTrace(UUID id, Long expectedVersion, boolean trial) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null || (!trial && (expectedVersion == null || expectedVersion < 0)))
        throw new IllegalArgumentException("需要审批单和版本");
      var tenantId =
          trial
              ? actors.requireAction("TRIAL_MAINTAIN").tenantId()
              : actors.requireResourceScope("APPROVAL").tenantId();
      return tx.execute(
          tenantId,
          () -> {
            schools.lockTenant(tenantId);
            var actor =
                trial
                    ? actors.requireActionInTransaction("TRIAL_MAINTAIN")
                    : actors.requireIdentityInTransaction();
            var row = requireRequestForUpdate(id);
            var trialRequestId = row.get("trial_request_id", UUID.class);
            var schoolId = row.get("school_id", UUID.class);
            if (trial) {
              if (trialRequestId == null) throw new AccessDeniedException("该审批单不是试听申请审批");
              if (!actor.schools().contains(schoolId))
                throw new AccessDeniedException("无该学校的试听维护权限");
            } else if (!actor.accountId().equals(row.get("requested_by", UUID.class))) {
              throw new AccessDeniedException("仅申请人可以撤回审批单");
            }
            var currentVersion = row.get("version", Long.class);
            if (!"PENDING".equals(row.get("status", String.class)))
              throw new ApprovalConflict("APPROVAL_NOT_PENDING");
            if (expectedVersion != null && !currentVersion.equals(expectedVersion))
              throw new ApprovalConflict("VERSION_CONFLICT");
            int changed =
                sql.execute(
                    "update approval.request set status='WITHDRAWN',version=version+1 where id=? and status='PENDING' and version=?",
                    id,
                    currentVersion);
            if (changed != 1) throw new ApprovalConflict("VERSION_CONFLICT");
            sql.execute(
                "update approval.request_stage set status='WITHDRAWN',decided_by=?,decision_note=?,"
                    + "decided_at=CURRENT_TIMESTAMP where request_id=? and stage_number=? and status='PENDING'",
                actor.accountId(),
                trial ? "试听申请撤销" : "申请人撤回",
                id,
                row.get("current_stage", Integer.class));
            sql.execute(
                "update approval.request_stage set status='SKIPPED' where request_id=?"
                    + " and stage_number>? and status='PENDING'",
                id,
                row.get("current_stage", Integer.class));
            if (trialRequestId != null)
              trialApprovals.closed(
                  actor.tenantId(),
                  trialRequestId,
                  id,
                  actor.accountId(),
                  schoolId,
                  "TRIAL_REQUEST_CANCELED");
            audit(actor, "WITHDRAWN", id, schoolId, row.get("amount", BigDecimal.class), "status");
            notifications.closeTodo(
                actor.tenantId(),
                "approval:" + id + ":stage:" + row.get("current_stage", Integer.class));
            publishStateNotice(
                actor,
                row,
                id,
                "approval:" + id + ":withdrawn:v" + (currentVersion + 1),
                trial ? "试听申请已撤销" : "申请人已撤回");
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
            var expiredTrialRequestId = row.get("trial_request_id", UUID.class);
            if (expiredTrialRequestId != null)
              trialApprovals.closed(
                  actor.tenantId(),
                  expiredTrialRequestId,
                  id,
                  actor.accountId(),
                  schoolId,
                  "TRIAL_REQUEST_EXPIRED");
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
              "${action} · ${amount} · 第 ${stage} 级审批人已变更");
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
    requireEnabledType(schoolId, action);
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
    requireEnabledType(schoolId, "ENROLLMENT_DEFER");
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

  @Override
  public boolean consumeWithdrawal(UUID schoolId, UUID enrollmentId, UUID approvalId) {
    if (schoolId == null || enrollmentId == null || approvalId == null)
      throw new IllegalArgumentException("退班审批校验缺少参数");
    var row = requireRequestForUpdate(approvalId);
    if (!"APPROVED".equals(row.get("status", String.class)))
      throw new ApprovalConflict("APPROVAL_NOT_APPROVED");
    if (!"ENROLLMENT_WITHDRAWAL".equals(row.get("action", String.class))
        || !enrollmentId.equals(row.get("enrollment_id", UUID.class))
        || !schoolId.equals(row.get("school_id", UUID.class))
        || row.get("amount", BigDecimal.class).signum() != 0)
      throw new ApprovalConflict("APPROVAL_MISMATCH");
    if (row.get("used_at", java.time.OffsetDateTime.class) != null) return true;
    var policy =
        sql.fetchOne(
            "select active from approval.policy where school_id=? and action='ENROLLMENT_WITHDRAWAL'",
            schoolId);
    if (policy == null || !policy.get("active", Boolean.class))
      throw new ApprovalConflict("APPROVAL_POLICY_NOT_CONFIGURED");
    requireEnabledType(schoolId, "ENROLLMENT_WITHDRAWAL");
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
        "ENROLLMENT_WITHDRAWAL");
    return false;
  }

  @Override
  public boolean consumeSuspend(
      UUID schoolId,
      UUID enrollmentId,
      LocalDate suspendFrom,
      LocalDate plannedResumeOn,
      UUID approvalId) {
    if (schoolId == null
        || enrollmentId == null
        || suspendFrom == null
        || plannedResumeOn == null
        || approvalId == null) throw new IllegalArgumentException("停课审批校验缺少参数");
    var row = requireRequestForUpdate(approvalId);
    if (!"APPROVED".equals(row.get("status", String.class)))
      throw new ApprovalConflict("APPROVAL_NOT_APPROVED");
    if (!"ENROLLMENT_SUSPEND".equals(row.get("action", String.class))
        || !enrollmentId.equals(row.get("enrollment_id", UUID.class))
        || !schoolId.equals(row.get("school_id", UUID.class))
        || !suspendFrom.equals(row.get("requested_from", LocalDate.class))
        || !plannedResumeOn.equals(row.get("requested_until", LocalDate.class))
        || row.get("amount", BigDecimal.class).signum() != 0)
      throw new ApprovalConflict("APPROVAL_MISMATCH");
    if (row.get("used_at", java.time.OffsetDateTime.class) != null) return true;
    var policy =
        sql.fetchOne(
            "select active from approval.policy where school_id=? and action='ENROLLMENT_SUSPEND'",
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
        "ENROLLMENT_SUSPEND:" + suspendFrom + "~" + plannedResumeOn);
    return false;
  }

  // ---------------------------------------------------------------- 工作台与审计

  @Override
  public ApprovalWorkbenchPage workbench(ApprovalWorkbenchFilter filter) {
    if (filter == null || filter.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("APPROVAL");
    requireReadable(scope, filter.schoolId());
    var box = box(filter.box());
    if ("ALL".equals(box)) requireAuditSchool(filter.schoolId());
    return tx.execute(
        scope.tenantId(),
        () -> {
          var args = new ArrayList<Object>();
          var where = workbenchWhere(filter, scope.accountId(), args);
          var total =
              sql.fetchOne("select count(*) as n" + ROW_FROM + where, args.toArray())
                  .get("n", Long.class);
          var pageArgs = new ArrayList<Object>();
          pageArgs.add(scope.accountId());
          pageArgs.addAll(args);
          pageArgs.add(filter.limit());
          pageArgs.add(filter.offset());
          var items =
              sql.fetch(
                      ROW_SELECT
                          + ROW_FROM
                          + where
                          + " order by r.created_at desc, r.id limit ? offset ?",
                      pageArgs.toArray())
                  .map(row -> workbenchRow(row, "PENDING".equals(box)));
          return new ApprovalWorkbenchPage(
              items, total == null ? 0 : total, filter.offset(), filter.limit());
        });
  }

  @Override
  public ApprovalTimeline timeline(UUID requestId) {
    if (requestId == null) throw new IllegalArgumentException("需要审批单");
    var scope = actors.requireResourceScope("APPROVAL");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var request = requireRequest(requestId);
          requireReadable(scope, request.get("school_id", UUID.class));
          var row =
              sql.fetchOne(ROW_SELECT + ROW_FROM + " where r.id=?", scope.accountId(), requestId);
          if (row == null) throw new AccessDeniedException("审批单不存在或不可访问");
          return new ApprovalTimeline(
              workbenchRow(row, false), stageViews(request), timelineEvents(requestId));
        });
  }

  @Override
  public ApprovalUnread unread() {
    var scope = actors.requireResourceScope("APPROVAL");
    if (scope.readableSchoolIds().isEmpty()) return new ApprovalUnread(0);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var args = new ArrayList<Object>();
          var in = inClause(scope.readableSchoolIds(), args);
          args.add(scope.accountId());
          args.add(scope.accountId());
          args.add(scope.accountId());
          args.add(scope.accountId());
          args.add(scope.accountId());
          var row =
              sql.fetchOne(
                  "select count(*) as n from approval.request r where r.school_id in ("
                      + in
                      + ")"
                      + PENDING_PREDICATE
                      + " and not exists(select 1 from approval.request_read rr where"
                      + " rr.tenant_id=r.tenant_id and rr.request_id=r.id and rr.account_id=?)",
                  args.toArray());
          return new ApprovalUnread(row.get("n", Long.class));
        });
  }

  @Override
  public PromotionApprovalRuleView promotionRule(UUID schoolId) {
    var scope = actors.requireResourceScope("APPROVAL");
    requireReadable(scope, schoolId);
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row =
              sql.fetchOne(
                  "select min_discount_amount,require_coupon,require_campaign,active,version"
                      + " from approval.promotion_rule where school_id=?",
                  schoolId);
          if (row == null)
            return new PromotionApprovalRuleView(schoolId, "0.00", false, false, true, 0);
          return new PromotionApprovalRuleView(
              schoolId,
              money(row.get("min_discount_amount", BigDecimal.class)),
              row.get("require_coupon", Boolean.class),
              row.get("require_campaign", Boolean.class),
              row.get("active", Boolean.class),
              row.get("version", Long.class));
        });
  }

  @Override
  public ApprovalEventPage events(ApprovalEventFilter filter) {
    if (filter == null || filter.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var auditor = requireAuditSchool(filter.schoolId());
    return tx.execute(
        auditor.tenantId(),
        () -> {
          var args = new ArrayList<Object>();
          var where = eventWhere(filter, args);
          var total =
              sql.fetchOne(
                      "select count(*) as n from audit.approval_event ev" + where, args.toArray())
                  .get("n", Long.class);
          var pageArgs = new ArrayList<>(args);
          pageArgs.add(filter.limit());
          pageArgs.add(filter.offset());
          var items =
              sql.fetch(
                      "select ev.id,ev.resource_id,ev.school_id,ev.action,ev.actor_id,"
                          + "a.login as actor_name,ev.amount,ev.changed_fields,ev.trace_id,ev.happened_at"
                          + " from audit.approval_event ev left join identity.account a on a.id=ev.actor_id"
                          + where
                          + " order by ev.happened_at desc, ev.id limit ? offset ?",
                      pageArgs.toArray())
                  .map(this::eventRow);
          return new ApprovalEventPage(
              items, total == null ? 0 : total, filter.offset(), filter.limit());
        });
  }

  @Override
  public String exportRequests(ApprovalWorkbenchFilter filter) {
    if (filter == null || filter.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("APPROVAL");
    requireReadable(scope, filter.schoolId());
    box(filter.box());
    var auditor = requireAuditSchool(filter.schoolId());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          auditor.tenantId(),
          () -> {
            var args = new ArrayList<Object>();
            var where = workbenchWhere(filter, scope.accountId(), args);
            var pageArgs = new ArrayList<Object>();
            pageArgs.add(scope.accountId());
            pageArgs.addAll(args);
            pageArgs.add(CsvExport.MAX_ROWS + 1);
            var rows =
                sql.fetch(
                        ROW_SELECT + ROW_FROM + where + " order by r.created_at desc, r.id limit ?",
                        pageArgs.toArray())
                    .map(row -> workbenchRow(row, false));
            CsvExport.requireComplete(rows.size());
            var out = new StringBuilder();
            out.append(
                csvLine(
                    List.of(
                        "审批单号", "类型", "状态", "学员", "申请人", "金额", "原因", "当前节点", "节点进度", "提交时间", "使用时间",
                        "活动", "券码")));
            for (var row : rows) {
              out.append(
                  csvLine(
                      List.of(
                          Objects.toString(row.id(), ""),
                          actionLabel(row.action()),
                          row.status(),
                          Objects.toString(row.studentName(), ""),
                          Objects.toString(row.requestedByName(), ""),
                          Objects.toString(row.amount(), ""),
                          Objects.toString(row.reason(), ""),
                          Objects.toString(row.currentApprover(), ""),
                          row.currentStage() + "/" + row.stageCount(),
                          Objects.toString(row.createdAt(), ""),
                          Objects.toString(row.usedAt(), ""),
                          Objects.toString(row.promotionId(), ""),
                          Objects.toString(row.couponCode(), ""))));
            }
            audit(
                auditor,
                "EXPORTED",
                filter.schoolId(),
                filter.schoolId(),
                null,
                "approval_requests");
            return out.toString();
          });
    }
  }

  @Override
  public String exportEvents(ApprovalEventFilter filter) {
    if (filter == null || filter.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var auditor = requireAuditSchool(filter.schoolId());
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          auditor.tenantId(),
          () -> {
            var args = new ArrayList<Object>();
            var where = eventWhere(filter, args);
            var pageArgs = new ArrayList<>(args);
            pageArgs.add(CsvExport.MAX_ROWS + 1);
            var rows =
                sql.fetch(
                        "select ev.id,ev.resource_id,ev.school_id,ev.action,ev.actor_id,"
                            + "a.login as actor_name,ev.amount,ev.changed_fields,ev.trace_id,ev.happened_at"
                            + " from audit.approval_event ev left join identity.account a on a.id=ev.actor_id"
                            + where
                            + " limit ?",
                        pageArgs.toArray())
                    .map(this::eventRow);
            CsvExport.requireComplete(rows.size());
            var out = new StringBuilder();
            out.append(csvLine(List.of("时间", "动作", "审批单", "操作人", "金额", "变更字段", "追踪号")));
            for (var row : rows) {
              out.append(
                  csvLine(
                      List.of(
                          Objects.toString(row.at(), ""),
                          row.action(),
                          Objects.toString(row.requestId(), ""),
                          Objects.toString(row.actorName(), ""),
                          Objects.toString(row.amount(), ""),
                          Objects.toString(row.changedFields(), ""),
                          Objects.toString(row.traceId(), ""))));
            }
            audit(
                auditor, "EXPORTED", filter.schoolId(), filter.schoolId(), null, "approval_events");
            return out.toString();
          });
    }
  }

  // ---------------------------------------------------------------- 工作台写操作

  @Override
  public void markRead(UUID requestId) {
    if (requestId == null) throw new IllegalArgumentException("需要审批单");
    var scope = actors.requireResourceScope("APPROVAL");
    tx.execute(
        scope.tenantId(),
        () -> {
          var request = requireRequest(requestId);
          requireReadable(scope, request.get("school_id", UUID.class));
          sql.execute(
              "insert into approval.request_read(tenant_id,request_id,account_id,read_at)"
                  + " values (?,?,?,current_timestamp) on conflict(tenant_id,request_id,account_id)"
                  + " do update set read_at=current_timestamp",
              scope.tenantId(),
              requestId,
              scope.accountId());
          return null;
        });
  }

  @Override
  public PromotionApprovalRuleView upsertPromotionRule(UpsertPromotionApprovalRule command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.schoolId() == null) throw new IllegalArgumentException("需要学校");
      var manager = actors.requireAction("APPROVAL_MANAGE");
      var threshold =
          command.minDiscountAmount() == null
              ? null
              : amount(command.minDiscountAmount(), "优惠审批阈值", true);
      return tx.execute(
          manager.tenantId(),
          () -> {
            schools.lockTenant(manager.tenantId());
            var verified = actors.requireActionInTransaction("APPROVAL_MANAGE");
            if (!verified.schools().contains(command.schoolId()))
              throw new AccessDeniedException("无该学校的审批策略维护权限");
            if (!schools.require(command.schoolId()).active())
              throw new AccessDeniedException("学校已停用");
            var row =
                sql.fetchOne(
                    "select id,min_discount_amount,require_coupon,require_campaign,active,version"
                        + " from approval.promotion_rule where school_id=? for update",
                    command.schoolId());
            UUID id;
            if (row == null) {
              if (command.expectedVersion() != null && command.expectedVersion() != 0)
                throw new ApprovalConflict("VERSION_CONFLICT");
              id = UUID.randomUUID();
              sql.execute(
                  "insert into approval.promotion_rule(id,tenant_id,school_id,min_discount_amount,"
                      + "require_coupon,require_campaign,active,version) values (?,?,?,?,?,?,?,1)",
                  id,
                  manager.tenantId(),
                  command.schoolId(),
                  threshold == null ? BigDecimal.ZERO.setScale(2) : threshold,
                  Boolean.TRUE.equals(command.requireCoupon()),
                  Boolean.TRUE.equals(command.requireCampaign()),
                  command.active() == null || command.active());
              audit(verified, "PROMOTION_RULE_UPDATED", id, command.schoolId(), null, "create");
            } else {
              id = row.get("id", UUID.class);
              var version = row.get("version", Long.class);
              if (!Objects.equals(command.expectedVersion(), version))
                throw new ApprovalConflict("VERSION_CONFLICT");
              var min =
                  threshold == null ? row.get("min_discount_amount", BigDecimal.class) : threshold;
              var requireCoupon =
                  command.requireCoupon() == null
                      ? row.get("require_coupon", Boolean.class)
                      : command.requireCoupon();
              var requireCampaign =
                  command.requireCampaign() == null
                      ? row.get("require_campaign", Boolean.class)
                      : command.requireCampaign();
              var active =
                  command.active() == null ? row.get("active", Boolean.class) : command.active();
              var updated =
                  sql.execute(
                      "update approval.promotion_rule set min_discount_amount=?,require_coupon=?,"
                          + "require_campaign=?,active=?,version=version+1,updated_at=current_timestamp"
                          + " where id=? and version=?",
                      min,
                      requireCoupon,
                      requireCampaign,
                      active,
                      id,
                      version);
              if (updated != 1) throw new ApprovalConflict("VERSION_CONFLICT");
              audit(
                  verified,
                  "PROMOTION_RULE_UPDATED",
                  id,
                  command.schoolId(),
                  null,
                  "min_discount_amount,require_coupon,require_campaign,active");
            }
            var saved =
                sql.fetchOne(
                    "select min_discount_amount,require_coupon,require_campaign,active,version"
                        + " from approval.promotion_rule where school_id=?",
                    command.schoolId());
            return new PromotionApprovalRuleView(
                command.schoolId(),
                money(saved.get("min_discount_amount", BigDecimal.class)),
                saved.get("require_coupon", Boolean.class),
                saved.get("require_campaign", Boolean.class),
                saved.get("active", Boolean.class),
                saved.get("version", Long.class));
          });
    }
  }

  // ---------------------------------------------------------------- 优惠核销审批

  @Override
  public boolean required(
      UUID schoolId, UUID promotionId, String couponCode, BigDecimal discountAmount) {
    if (schoolId == null) return false;
    var rule =
        sql.fetchOne(
            "select min_discount_amount,require_coupon,require_campaign,active"
                + " from approval.promotion_rule where school_id=?",
            schoolId);
    if (rule == null || !rule.get("active", Boolean.class)) return false;
    var threshold = rule.get("min_discount_amount", BigDecimal.class);
    if (discountAmount != null && threshold != null && discountAmount.compareTo(threshold) >= 0)
      return true;
    if (rule.get("require_coupon", Boolean.class) && couponCode != null && !couponCode.isBlank())
      return true;
    return rule.get("require_campaign", Boolean.class) && promotionId != null;
  }

  @Override
  public void consume(
      UUID schoolId,
      UUID enrollmentId,
      BigDecimal discountAmount,
      UUID promotionId,
      String couponCode,
      UUID approvalId) {
    if (schoolId == null || enrollmentId == null || discountAmount == null || approvalId == null)
      throw new ApprovalConflict("APPROVAL_REQUIRED");
    requireEnabledType(schoolId, "PROMOTION_REDEMPTION");
    var row = requireRequestForUpdate(approvalId);
    if (!"APPROVED".equals(row.get("status", String.class)))
      throw new ApprovalConflict("APPROVAL_NOT_APPROVED");
    var code = couponCode(couponCode);
    if (!"PROMOTION_REDEMPTION".equals(row.get("action", String.class))
        || !schoolId.equals(row.get("school_id", UUID.class))
        || !enrollmentId.equals(row.get("enrollment_id", UUID.class))
        || row.get("amount", BigDecimal.class).compareTo(discountAmount) != 0
        || !Objects.equals(promotionId, row.get("promotion_id", UUID.class))
        || !Objects.equals(code, row.get("coupon_code", String.class)))
      throw new ApprovalConflict("APPROVAL_MISMATCH");
    if (row.get("used_at", OffsetDateTime.class) != null)
      throw new ApprovalConflict("APPROVAL_ALREADY_USED");
    var updated =
        sql.execute(
            "update approval.request set used_at=CURRENT_TIMESTAMP where id=? and used_at is null",
            approvalId);
    if (updated != 1) throw new ApprovalConflict("APPROVAL_ALREADY_USED");
    audit(
        actors.requireIdentityInTransaction(),
        "CONSUMED",
        approvalId,
        schoolId,
        row.get("amount", BigDecimal.class),
        "PROMOTION_REDEMPTION");
  }

  @Override
  public UUID approvedApprovalId(
      UUID schoolId,
      UUID enrollmentId,
      BigDecimal discountAmount,
      UUID promotionId,
      String couponCode) {
    if (schoolId == null || enrollmentId == null || discountAmount == null) return null;
    var row =
        sql.fetchOne(
            "select id from approval.request where school_id=? and enrollment_id=?"
                + " and action='PROMOTION_REDEMPTION' and status='APPROVED' and used_at is null"
                + " and amount=? and promotion_id is not distinct from ?"
                + " and coupon_code is not distinct from ? order by created_at desc, id limit 1",
            schoolId,
            enrollmentId,
            discountAmount,
            promotionId,
            couponCode(couponCode));
    return row == null ? null : row.get("id", UUID.class);
  }

  private static String normalizedOperator(String value) {
    var operator = value == null ? "NONE" : value.strip().toUpperCase(Locale.ROOT);
    if (!CONDITION_OPERATORS.contains(operator)) throw new IllegalArgumentException("审批节点条件运算符无效");
    return operator;
  }

  private record StageMatch(boolean matched, String reason) {}

  /** 判断节点条件是否命中：部门范围先判定，再按金额阈值判定。 */
  private StageMatch matchStage(ApprovalPolicyStage stage, BigDecimal amount, UUID departmentId) {
    var departments = stage.departmentIds();
    if (!departments.isEmpty()) {
      if (departmentId == null || !departments.contains(departmentId))
        return new StageMatch(false, "申请人部门不在节点部门范围");
    }
    var operator = normalizedOperator(stage.conditionOperator());
    if ("NONE".equals(operator))
      return new StageMatch(true, departments.isEmpty() ? "无条件节点，命中" : "申请人部门在节点部门范围，命中");
    var threshold = new BigDecimal(stage.conditionAmount());
    if (amount == null) return new StageMatch(false, "该审批无金额，金额条件不命中");
    var comparison = amount.compareTo(threshold);
    if ("GTE".equals(operator))
      return comparison >= 0
          ? new StageMatch(true, "金额 " + money(amount) + " ≥ 阈值 " + money(threshold) + "，命中")
          : new StageMatch(false, "金额 " + money(amount) + " 小于阈值 " + money(threshold) + "，跳过");
    return comparison <= 0
        ? new StageMatch(true, "金额 " + money(amount) + " ≤ 阈值 " + money(threshold) + "，命中")
        : new StageMatch(false, "金额 " + money(amount) + " 大于阈值 " + money(threshold) + "，跳过");
  }

  private String targetName(ApprovalPolicyStage stage) {
    if (stage.roleId() != null) {
      var role =
          sql.fetchOne("select name from identity.permission_role where id=?", stage.roleId());
      return role == null ? "未知角色" : role.get("name", String.class);
    }
    if (stage.accountId() != null) {
      var account =
          sql.fetchOne("select login from identity.account where id=?", stage.accountId());
      return account == null ? "未知账号" : account.get("login", String.class);
    }
    return "学校通用审批权限";
  }

  private String departmentName(UUID schoolId, UUID departmentId) {
    if (departmentId == null) return null;
    return organization.departmentUnits(schoolId).stream()
        .filter(unit -> unit.id().equals(departmentId))
        .map(OrganizationUnit::name)
        .findFirst()
        .orElse("未知部门");
  }

  /** 申请人所在部门：唯一在职员工档案的部门，缺省为空。 */
  private UUID applicantDepartment(UUID accountId, UUID schoolId) {
    return organization.employeeDepartmentId(schoolId, accountId);
  }

  private static String questions(int count) {
    return String.join(",", Collections.nCopies(count, "?"));
  }

  /** 读取 Postgres uuid[] 文本字面量 {a,b}。 */
  private static List<UUID> uuidList(String value) {
    if (value == null) return List.of();
    var body = value.strip();
    if (body.startsWith("{")) body = body.substring(1, body.length() - 1);
    if (body.isBlank()) return List.of();
    return Arrays.stream(body.split(","))
        .map(String::strip)
        .filter(part -> !part.isEmpty())
        .map(UUID::fromString)
        .toList();
  }

  private static String uuidArrayText(List<UUID> ids) {
    if (ids == null || ids.isEmpty()) return null;
    return "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
  }

  @Override
  public ApprovalTypeView upsertType(UpsertApprovalType command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return upsertTypeWithTrace(command);
    }
  }

  private ApprovalTypeView upsertTypeWithTrace(UpsertApprovalType command) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求标识");
    if (command.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var action = action(command.action());
    var name = typeName(command.name());
    var description = typeDescription(command.description());
    var domain = typeDomain(command.domain());
    var active = command.active() == null || command.active();
    var fingerprint =
        fingerprint(
            action,
            name,
            description,
            domain,
            Boolean.toString(active),
            Objects.toString(command.expectedVersion(), ""));
    var manage = actors.requireAction("APPROVAL_CONFIG_MANAGE");
    return tx.execute(
        manage.tenantId(),
        () -> {
          schools.lockTenant(manage.tenantId());
          sql.fetch(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              "approval-type:"
                  + manage.tenantId()
                  + ":"
                  + manage.accountId()
                  + ":"
                  + command.requestId());
          var verified = actors.requireActionInTransaction("APPROVAL_CONFIG_MANAGE");
          if (!verified.schools().contains(command.schoolId()))
            throw new AccessDeniedException("无该学校的审批类型配置维护权限");
          var previous =
              sql.fetchOne(
                  "select fingerprint,type_id from approval.action_type_command"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  manage.tenantId(),
                  manage.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new ApprovalConflict("IDEMPOTENCY_KEY_REUSED");
            var prior = requireType(previous.get("type_id", UUID.class));
            if (!command.schoolId().equals(prior.get("school_id", UUID.class)))
              throw new AccessDeniedException("当前无权读取原审批类型配置");
            return typeView(prior);
          }
          if (!schools.require(command.schoolId()).active())
            throw new AccessDeniedException("学校已停用，不能修改审批类型");
          var existing =
              sql.fetchOne(
                  "select id,version from approval.action_type where school_id=? and action=? for update",
                  command.schoolId(),
                  action);
          UUID id;
          if (existing == null) {
            if (command.expectedVersion() != null && command.expectedVersion() != 0)
              throw new ApprovalConflict("VERSION_CONFLICT");
            id = UUID.randomUUID();
            sql.execute(
                "insert into approval.action_type(id,tenant_id,school_id,action,name,description,"
                    + "domain,active,updated_by) values (?,?,?,?,?,?,?,?,?)",
                id,
                manage.tenantId(),
                command.schoolId(),
                action,
                name,
                description,
                domain,
                active,
                manage.accountId());
            audit(manage, "TYPE_UPDATED", id, command.schoolId(), null, "create:" + action);
          } else {
            if (command.expectedVersion() != null
                && existing.get("version", Long.class) != command.expectedVersion().longValue())
              throw new ApprovalConflict("VERSION_CONFLICT");
            id = existing.get("id", UUID.class);
            var updated =
                sql.execute(
                    "update approval.action_type set name=?,description=?,domain=?,active=?,"
                        + "version=version+1,updated_by=?,updated_at=CURRENT_TIMESTAMP"
                        + " where id=? and version=?",
                    name,
                    description,
                    domain,
                    active,
                    manage.accountId(),
                    id,
                    command.expectedVersion() == null
                        ? existing.get("version", Long.class)
                        : command.expectedVersion());
            if (updated != 1) throw new ApprovalConflict("VERSION_CONFLICT");
            audit(
                manage,
                "TYPE_UPDATED",
                id,
                command.schoolId(),
                null,
                "name,description,domain,active:" + action);
          }
          sql.execute(
              "insert into approval.action_type_command(tenant_id,actor_id,request_id,fingerprint,"
                  + "action,type_id) values (?,?,?,?,?,?)",
              manage.tenantId(),
              manage.accountId(),
              command.requestId(),
              fingerprint,
              action,
              id);
          return typeView(requireType(id));
        });
  }

  // ---------------------------------------------------------------- 审批类型内部

  private Record requireType(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,action,name,description,domain,active,version"
                + " from approval.action_type where id=?",
            id);
    if (row == null) throw new IllegalArgumentException("审批类型不存在");
    return row;
  }

  private ApprovalTypeView typeView(Record row) {
    return new ApprovalTypeView(
        row.get("school_id", UUID.class),
        row.get("action", String.class),
        row.get("name", String.class),
        row.get("description", String.class),
        row.get("domain", String.class),
        row.get("active", Boolean.class),
        row.get("version", Long.class),
        true);
  }

  private void requireEnabledType(UUID schoolId, String action) {
    var type =
        sql.fetchOne(
            "select active from approval.action_type where school_id=? and action=?",
            schoolId,
            action);
    if (type != null && !type.get("active", Boolean.class))
      throw new ApprovalConflict("APPROVAL_TYPE_DISABLED");
  }

  private String typeName(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("审批类型名称必填");
    return text(value, 60, "审批类型名称");
  }

  private String typeDescription(String value) {
    if (value == null || value.isBlank()) return "";
    return text(value, 200, "审批类型说明");
  }

  private String typeDomain(String value) {
    var domain = value == null ? null : value.strip().toUpperCase(Locale.ROOT);
    if (!TYPE_DOMAINS.contains(domain)) throw new IllegalArgumentException("审批类型业务域无效");
    return domain;
  }

  // ---------------------------------------------------------------- 工作台内部

  private String box(String value) {
    var box = value == null || value.isBlank() ? "MINE" : value.strip().toUpperCase(Locale.ROOT);
    if (!BOXES.contains(box)) throw new IllegalArgumentException("审批工作台无效");
    return box;
  }

  private String workbenchWhere(
      ApprovalWorkbenchFilter filter, UUID accountId, ArrayList<Object> args) {
    var where = new StringBuilder(" where r.school_id=?");
    args.add(filter.schoolId());
    switch (box(filter.box())) {
      case "MINE" -> {
        where.append(" and r.requested_by=?");
        args.add(accountId);
      }
      case "PENDING" -> {
        where.append(PENDING_PREDICATE);
        args.add(accountId);
        args.add(accountId);
        args.add(accountId);
        args.add(accountId);
      }
      case "DECIDED" -> {
        where.append(
            " and r.status in ('APPROVED','REJECTED','WITHDRAWN','EXPIRED')"
                + " and exists(select 1 from approval.request_stage st"
                + " where st.request_id=r.id and st.decided_by=?)");
        args.add(accountId);
      }
      default -> {}
    }
    if (filter.action() != null && !filter.action().isBlank()) {
      var action = filter.action().strip().toUpperCase(Locale.ROOT);
      if (!ACTIONS.contains(action)) throw new IllegalArgumentException("审批类型无效");
      where.append(" and r.action=?");
      args.add(action);
    }
    if (filter.status() != null && !filter.status().isBlank()) {
      var status = filter.status().strip().toUpperCase(Locale.ROOT);
      if (!REQUEST_STATUSES.contains(status)) throw new IllegalArgumentException("审批状态无效");
      where.append(" and r.status=?");
      args.add(status);
    }
    if (filter.applicant() != null && !filter.applicant().isBlank()) {
      where.append(
          " and exists(select 1 from identity.account ap where ap.tenant_id=r.tenant_id"
              + " and ap.id=r.requested_by and ap.login ilike ? escape '!')");
      args.add(likePrefix(filter.applicant()));
    }
    if (filter.from() != null) {
      where.append(" and r.created_at>=?");
      args.add(java.sql.Timestamp.from(filter.from().atStartOfDay(ZONE).toInstant()));
    }
    if (filter.to() != null) {
      where.append(" and r.created_at<?");
      args.add(java.sql.Timestamp.from(filter.to().plusDays(1).atStartOfDay(ZONE).toInstant()));
    }
    return where.toString();
  }

  private String eventWhere(ApprovalEventFilter filter, ArrayList<Object> args) {
    var where = new StringBuilder(" where ev.school_id=?");
    args.add(filter.schoolId());
    if (filter.requestId() != null) {
      where.append(" and ev.resource_id=?");
      args.add(filter.requestId());
    }
    if (filter.action() != null && !filter.action().isBlank()) {
      var action = filter.action().strip().toUpperCase(Locale.ROOT);
      if (!AUDIT_ACTIONS.contains(action)) throw new IllegalArgumentException("审批审计动作无效");
      where.append(" and ev.action=?");
      args.add(action);
    }
    if (filter.from() != null) {
      where.append(" and ev.happened_at>=?");
      args.add(java.sql.Timestamp.from(filter.from().atStartOfDay(ZONE).toInstant()));
    }
    if (filter.to() != null) {
      where.append(" and ev.happened_at<?");
      args.add(java.sql.Timestamp.from(filter.to().plusDays(1).atStartOfDay(ZONE).toInstant()));
    }
    return where.toString();
  }

  private ApprovalWorkbenchRow workbenchRow(Record row, boolean pendingBox) {
    var readAt = row.get("read_at", OffsetDateTime.class);
    var roleName = row.get("current_role_name", String.class);
    var accountName = row.get("current_account_name", String.class);
    var approver = roleName == null ? accountName : roleName;
    return new ApprovalWorkbenchRow(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("action", String.class),
        row.get("enrollment_id", UUID.class),
        row.get("student_name", String.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("reason", String.class),
        row.get("status", String.class),
        row.get("requested_by", UUID.class),
        row.get("requested_by_name", String.class),
        row.get("decided_by", UUID.class),
        row.get("decided_by_name", String.class),
        row.get("decision_note", String.class),
        instant(row.get("used_at", OffsetDateTime.class)),
        row.get("version", Long.class),
        instant(row.get("created_at", OffsetDateTime.class)),
        row.get("requested_until", LocalDate.class),
        row.get("current_stage", Integer.class),
        row.get("stage_count", Integer.class),
        row.get("policy_version", Long.class),
        row.get("promotion_id", UUID.class),
        row.get("coupon_code", String.class),
        approver,
        pendingBox && readAt == null);
  }

  private List<ApprovalTimeline.Stage> stageViews(Record request) {
    var handoffs = new HashMap<Integer, List<ApprovalTimeline.Handoff>>();
    for (var row :
        sql.fetch(
            "select h.stage_number,pr.name as previous_role_name,pa.login as previous_account_name,"
                + "nr.name as next_role_name,na.login as next_account_name,act.login as actor_name,"
                + "h.reason,h.happened_at from approval.request_stage_handoff h"
                + " left join identity.permission_role pr on pr.id=h.previous_role_id"
                + " left join identity.account pa on pa.id=h.previous_account_id"
                + " left join identity.permission_role nr on nr.id=h.next_role_id"
                + " left join identity.account na on na.id=h.next_account_id"
                + " left join identity.account act on act.id=h.actor_id"
                + " where h.request_id=? order by h.happened_at,h.id",
            request.get("id", UUID.class))) {
      handoffs
          .computeIfAbsent(row.get("stage_number", Integer.class), key -> new ArrayList<>())
          .add(
              new ApprovalTimeline.Handoff(
                  row.get("previous_role_name", String.class),
                  row.get("previous_account_name", String.class),
                  row.get("next_role_name", String.class),
                  row.get("next_account_name", String.class),
                  row.get("actor_name", String.class),
                  row.get("reason", String.class),
                  instant(row.get("happened_at", OffsetDateTime.class))));
    }
    var previous = request.get("created_at", OffsetDateTime.class);
    var stages = new ArrayList<ApprovalTimeline.Stage>();
    for (var row :
        sql.fetch(
            "select st.stage_number,st.status,st.target_role_id,pr.name as target_role_name,"
                + "st.target_account_id,pa.login as target_account_name,st.decided_by,"
                + "da.login as decided_by_name,st.decision_note,st.decided_at"
                + " from approval.request_stage st"
                + " left join identity.permission_role pr on pr.id=st.target_role_id"
                + " left join identity.account pa on pa.id=st.target_account_id"
                + " left join identity.account da on da.id=st.decided_by"
                + " where st.request_id=? order by st.stage_number",
            request.get("id", UUID.class))) {
      var decidedAt = row.get("decided_at", OffsetDateTime.class);
      Long seconds = null;
      if (decidedAt != null && previous != null) {
        seconds = Math.max(0, ChronoUnit.SECONDS.between(previous, decidedAt));
        previous = decidedAt;
      }
      var number = row.get("stage_number", Integer.class);
      stages.add(
          new ApprovalTimeline.Stage(
              number,
              row.get("status", String.class),
              row.get("target_role_id", UUID.class),
              row.get("target_role_name", String.class),
              row.get("target_account_id", UUID.class),
              row.get("target_account_name", String.class),
              row.get("decided_by", UUID.class),
              row.get("decided_by_name", String.class),
              row.get("decision_note", String.class),
              instant(decidedAt),
              seconds,
              handoffs.getOrDefault(number, List.of())));
    }
    return stages;
  }

  private List<ApprovalTimeline.Event> timelineEvents(UUID requestId) {
    return sql.fetch(
            "select ev.id,ev.action,a.login as actor_name,ev.amount,ev.changed_fields,ev.happened_at"
                + " from audit.approval_event ev left join identity.account a on a.id=ev.actor_id"
                + " where ev.resource_id=? order by ev.happened_at,ev.id limit 200",
            requestId)
        .map(
            row ->
                new ApprovalTimeline.Event(
                    row.get("id", UUID.class),
                    row.get("action", String.class),
                    row.get("actor_name", String.class),
                    money(row.get("amount", BigDecimal.class)),
                    row.get("changed_fields", String.class),
                    instant(row.get("happened_at", OffsetDateTime.class))));
  }

  private ApprovalEventRow eventRow(Record row) {
    return new ApprovalEventRow(
        row.get("id", UUID.class),
        row.get("resource_id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("action", String.class),
        row.get("actor_id", UUID.class),
        row.get("actor_name", String.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("changed_fields", String.class),
        row.get("trace_id", UUID.class) == null ? null : row.get("trace_id", UUID.class).toString(),
        instant(row.get("happened_at", OffsetDateTime.class)));
  }

  private Actor requireAuditSchool(UUID schoolId) {
    var auditor = actors.requireAction("APPROVAL_AUDIT");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!auditor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的审批审计权限");
    return auditor;
  }

  private String inClause(Collection<UUID> ids, ArrayList<Object> args) {
    var out = new StringBuilder();
    for (var id : ids) {
      if (out.length() > 0) out.append(',');
      out.append('?');
      args.add(id);
    }
    return out.toString();
  }

  private String likePrefix(String value) {
    var text = text(value, 100, "申请人检索词");
    if (text == null) return "%";
    return text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  private String couponCode(String value) {
    var text = text(value, 40, "券码");
    return text == null ? null : text.toUpperCase(Locale.ROOT);
  }

  private String instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  private String csvLine(List<String> cells) {
    var out = new StringBuilder();
    for (int index = 0; index < cells.size(); index++) {
      if (index > 0) out.append(',');
      out.append(CsvExport.cell(cells.get(index)));
    }
    return out.append('\n').toString();
  }

  // ---------------------------------------------------------------- 内部

  private Set<UUID> schoolsOf(String action) {
    try {
      return actors.requireAction(action).schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  /** 配置页读取：优先审批配置查看，其次审批配置维护；都无权限时抛出。 */
  private Actor requireConfigRead() {
    try {
      return actors.requireAction("APPROVAL_CONFIG_READ");
    } catch (AccessDeniedException denied) {
      return requireConfigManage();
    }
  }

  /** 配置页维护：审批配置维护或既有审批维护二者之一即可。 */
  private Actor requireConfigManage() {
    try {
      return actors.requireAction("APPROVAL_CONFIG_MANAGE");
    } catch (AccessDeniedException denied) {
      return actors.requireAction("APPROVAL_MANAGE");
    }
  }

  private Actor requireConfigManageInTransaction() {
    try {
      return actors.requireActionInTransaction("APPROVAL_CONFIG_MANAGE");
    } catch (AccessDeniedException denied) {
      return actors.requireActionInTransaction("APPROVAL_MANAGE");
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
                + "decided_by,decision_note,used_at,version,created_at,requested_until,requested_from,current_stage,stage_count,policy_version,promotion_id,coupon_code,trial_request_id from approval.request where id=?",
            id);
    if (row == null) throw new AccessDeniedException("审批单不存在或不可访问");
    return row;
  }

  private Record requireRequestForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,"
                + "decided_by,decision_note,used_at,version,created_at,requested_until,requested_from,current_stage,stage_count,policy_version,promotion_id,coupon_code,trial_request_id from approval.request"
                + " where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("审批单不存在或不可访问");
    return row;
  }

  private List<ApprovalPolicyStage> policyStages(UUID policyId) {
    return sql.fetch(
            "select target_role_id,target_account_id,condition_operator,condition_amount,"
                + "department_ids::text as department_ids from approval.policy_stage"
                + " where policy_id=? order by stage_number",
            policyId)
        .map(
            row ->
                new ApprovalPolicyStage(
                    row.get("target_role_id", UUID.class),
                    row.get("target_account_id", UUID.class),
                    row.get("condition_operator", String.class),
                    money(row.get("condition_amount", BigDecimal.class)),
                    uuidList(row.get("department_ids", String.class))));
  }

  private ConfiguredWorkflow configuredWorkflow(
      UUID schoolId, String action, BigDecimal amount, UUID departmentId) {
    var policy =
        sql.fetchOne(
            "select id,version from approval.policy where school_id=? and action=?",
            schoolId,
            action);
    if (policy == null)
      return new ConfiguredWorkflow(null, null, List.of(new ApprovalPolicyStage(null, null)));
    var stages = policyStages(policy.get("id", UUID.class));
    if (stages.isEmpty()) stages = List.of(new ApprovalPolicyStage(null, null));
    var matched =
        stages.stream().filter(stage -> matchStage(stage, amount, departmentId).matched()).toList();
    return new ConfiguredWorkflow(
        policy.get("id", UUID.class), policy.get("version", Long.class), matched);
  }

  private void replacePolicyStages(UUID tenantId, UUID policyId, List<ApprovalPolicyStage> stages) {
    sql.execute("delete from approval.policy_stage where policy_id=?", policyId);
    for (int index = 0; index < stages.size(); index++) {
      var stage = stages.get(index);
      sql.execute(
          "insert into approval.policy_stage(tenant_id,policy_id,stage_number,target_role_id,"
              + "target_account_id,condition_operator,condition_amount,department_ids)"
              + " values (?,?,?,?,?,?,?,cast(? as uuid[]))",
          tenantId,
          policyId,
          index + 1,
          stage.roleId(),
          stage.accountId(),
          normalizedOperator(stage.conditionOperator()),
          stage.conditionAmount() == null ? null : amount(stage.conditionAmount(), "节点金额阈值", false),
          uuidArrayText(stage.departmentIds()));
    }
  }

  private void validateStageTargets(
      UUID tenantId, UUID schoolId, List<ApprovalPolicyStage> stages) {
    var activeDepartments =
        organization.departmentUnits(schoolId).stream()
            .filter(OrganizationUnit::active)
            .map(OrganizationUnit::id)
            .collect(java.util.stream.Collectors.toSet());
    for (var stage : stages) {
      if (stage.roleId() != null && !roleHasEligibleApprover(tenantId, schoolId, stage.roleId()))
        throw new ApprovalConflict("APPROVAL_STAGE_NO_APPROVER");
      if (stage.accountId() != null
          && !authorization.hasActionAtSchool(stage.accountId(), "APPROVAL_DECIDE", schoolId))
        throw new ApprovalConflict("APPROVAL_STAGE_NO_APPROVER");
      for (var departmentId : stage.departmentIds()) {
        if (!activeDepartments.contains(departmentId))
          throw new ApprovalConflict("APPROVAL_STAGE_DEPARTMENT_INVALID");
      }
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

  private void validateStageShape(List<ApprovalPolicyStage> stages) {
    if (stages == null) return;
    if (stages.isEmpty()) throw new IllegalArgumentException("审批节点至少需要一项");
    var seen = new HashSet<String>();
    for (var stage : stages) {
      if (stage == null || (stage.roleId() == null) == (stage.accountId() == null))
        throw new IllegalArgumentException("每个审批节点须指定一个角色或账号");
      var operator = normalizedOperator(stage.conditionOperator());
      if ("NONE".equals(operator)) {
        if (stage.conditionAmount() != null) throw new IllegalArgumentException("无条件节点不得设置金额阈值");
      } else {
        if (stage.conditionAmount() == null) throw new IllegalArgumentException("金额条件节点需要阈值");
        amount(stage.conditionAmount(), "节点金额阈值", false);
      }
      var departments = stage.departmentIds();
      if (departments.stream().anyMatch(Objects::isNull)
          || new HashSet<>(departments).size() != departments.size())
        throw new IllegalArgumentException("审批节点部门范围不能重复或为空");
      var departmentKey =
          String.join(",", departments.stream().map(UUID::toString).sorted().toList());
      var key =
          (stage.roleId() == null ? "ACCOUNT:" + stage.accountId() : "ROLE:" + stage.roleId())
              + "|"
              + operator
              + "|"
              + Objects.toString(stage.conditionAmount(), "")
              + "|"
              + departmentKey;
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
        row.get("policy_version", Long.class),
        row.get("promotion_id", UUID.class),
        row.get("coupon_code", String.class),
        row.get("trial_request_id", UUID.class),
        row.get("requested_from", LocalDate.class));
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
                "amount", moneyOrDash(amount),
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
            "${action} · ${amount} · ${status}",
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
                "amount", moneyOrDash(request.get("amount", BigDecimal.class)),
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
      case "PROMOTION_REDEMPTION" -> "优惠核销";
      case "TRIAL_REQUEST" -> "试听申请";
      case "ENROLLMENT_SUSPEND" -> "停课";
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
      case "ENROLLMENT_SUSPEND" -> "ENROLLMENT_SUSPEND";
      case "ENROLLMENT_DISCOUNT", "ENROLLMENT_REDUCTION" -> "ENROLLMENT_DISCOUNT";
      case "PROMOTION_REDEMPTION" -> "PROMOTION_MAINTAIN";
      case "TRIAL_REQUEST" -> "TRIAL_MAINTAIN";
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

  private String moneyOrDash(BigDecimal value) {
    return value == null ? "—" : money(value);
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
