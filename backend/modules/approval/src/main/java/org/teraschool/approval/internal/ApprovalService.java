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
  private static final Set<String> CONDITION_OPERATORS =
      Set.of("NONE", "GTE", "LTE", "HOURS", "DAYS", "TOTAL", "RATE");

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
          Map.entry(
              "ENROLLMENT_REDUCTION", new TypeDefault("报名减款", "报名学费特殊减款或原售价纠错", "ENROLLMENT")),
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
          + " and (exists(select 1 from identity.active_account_permission ap where ap.tenant_id=r.tenant_id"
          + " and ap.account_id=? and ap.action='APPROVAL_DECIDE' and ap.effect='ALLOW'"
          + " and (ap.school_id is null or ap.school_id=r.school_id))"
          + " or exists(select 1 from identity.account_role ar2 join identity.role_action rl"
          + " on rl.tenant_id=ar2.tenant_id and rl.role_id=ar2.role_id"
          + " where ar2.tenant_id=r.tenant_id and ar2.account_id=? and ar2.school_id=r.school_id"
          + " and rl.action='APPROVAL_DECIDE' and rl.effect='ALLOW')))))";

  private static final java.util.Map<String, String> FEE_DUTIES =
      java.util.Map.of(
          "SERVICE_FEE_BUSINESS_CONFIRM", "业务负责人确认",
          "SERVICE_FEE_REVIEW", "服务费复核",
          "SERVICE_FEE_FINANCE_APPROVE", "财务审核",
          "SERVICE_FEE_FINANCE_SUPERVISE", "第三方财务主管审批");

  private String pendingFor(UUID actor, Collection<UUID> schools, List<Object> args) {
    for (int i = 0; i < 4; i++) args.add(actor);
    var condition = new StringBuilder(PENDING_PREDICATE);
    condition.append(
        " and not exists(select 1 from approval.request_stage fs where fs.request_id=r.id and fs.stage_number=r.current_stage and fs.required_action is not null and (r.requested_by=? or exists(select 1 from approval.request_stage prev where prev.request_id=r.id and prev.decided_by=?) or not (false");
    args.add(actor);
    args.add(actor);
    for (var school : schools) {
      if (!authorization.hasActionAtSchool(actor, "APPROVAL_DECIDE", school)) continue;
      for (var duty : FEE_DUTIES.keySet()) {
        if (!authorization.hasActionAtSchool(actor, duty, school)) continue;
        condition.append(" or (r.school_id=? and fs.required_action=?)");
        args.add(school);
        args.add(duty);
      }
    }
    return condition.append(")))").toString();
  }

  private static final String ROW_SELECT =
      "select r.id,r.school_id,r.action,r.enrollment_id,s.name as student_name,r.amount,r.reason,"
          + "r.status,r.requested_by,ra.login as requested_by_name,r.decided_by,"
          + "da.login as decided_by_name,r.decision_note,r.used_at,r.version,r.created_at,"
          + "r.requested_until,r.requested_from,r.current_stage,r.stage_count,r.policy_version,r.promotion_id,"
          + "r.coupon_code,r.trial_request_id,cs.required_action,cr.name as current_role_name,ca.login as current_account_name,"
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
  private final org.springframework.transaction.support.TransactionTemplate alertTransaction;
  private final TrialApprovalLink trialApprovals;

  private final org.springframework.beans.factory.ObjectProvider<RefundLifecycle> refundLifecycle;

  public ApprovalService(
      org.springframework.beans.factory.ObjectProvider<RefundLifecycle> refundLifecycle,
      CurrentActor actors,
      AuthorizationEligibility authorization,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      OrganizationQueries organization,
      EnrollmentAccess enrollments,
      BusinessNotificationPublisher notifications,
      org.springframework.transaction.PlatformTransactionManager transactions,
      TrialApprovalLink trialApprovals) {
    alertTransaction =
        new org.springframework.transaction.support.TransactionTemplate(transactions);
    alertTransaction.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.refundLifecycle = refundLifecycle;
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
    var configure = schoolsOf("APPROVAL_CONFIG_MANAGE");
    var decide = schoolsOf("APPROVAL_DECIDE");
    var audit = schoolsOf("APPROVAL_AUDIT");
    var exports = schoolsOf("APPROVAL_AUDIT_EXPORT");
    var enrollmentSchools = schoolsOf("ENROLLMENT_READ");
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
                              key,
                              names.get(key),
                              manage.contains(key),
                              decide.contains(key),
                              configure.contains(key),
                              audit.contains(key),
                              audit.contains(key) && exports.contains(key),
                              enrollmentSchools.contains(key)))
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
      var reader = requireConfigRead(schoolId);
      if (!reader.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的审批策略读取权限");
      tenantId = reader.tenantId();
    }
    return tx.execute(
        tenantId,
        () ->
            sql.fetch(
                    "select id,school_id,action,free_below,active,version,refund_hours_limit,refund_daily_amount,refund_daily_hours,discount_terms::text as terms from approval.policy"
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
                      + "decided_by,decision_note,used_at,version,created_at,requested_until,requested_from,current_stage,stage_count,policy_version,promotion_id,coupon_code,trial_request_id,requested_hours,benefit_snapshot->>'subject' as refund_subject,benefit_snapshot->>'additional' as extra_consume from approval.request"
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
    var reader = requireConfigRead(schoolId);
    return tx.execute(
        reader.tenantId(),
        () -> {
          var verified = requireConfigRead(schoolId);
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
    var read =
        permissions.grantedActions().contains("APPROVAL_CONFIG_READ")
            || permissions.grantedActions().contains("APPROVAL_CONFIG_REVIEW")
            || permissions.grantedActions().contains("APPROVAL_CONFIG_PUBLISH");
    var manage = permissions.grantedActions().contains("APPROVAL_CONFIG_MANAGE");
    var preview = permissions.grantedActions().contains("APPROVAL_CONFIG_PREVIEW");
    if (!read && !manage && !preview)
      return new ApprovalConfigCapabilities(false, false, false, List.of());
    var readSchools = new LinkedHashSet<>(schoolsOf("APPROVAL_CONFIG_READ"));
    var reviewSchools = schoolsOf("APPROVAL_CONFIG_REVIEW");
    var publishSchools = schoolsOf("APPROVAL_CONFIG_PUBLISH");
    readSchools.addAll(reviewSchools);
    readSchools.addAll(publishSchools);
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
                              previewSchools.contains(id),
                              reviewSchools.contains(id),
                              publishSchools.contains(id)))
                  .toList();
          return new ApprovalConfigCapabilities(read, manage, preview, options);
        });
  }

  @Override
  public ApprovalPathPreview previewPath(
      UUID schoolId,
      String action,
      BigDecimal amount,
      UUID departmentId,
      Map<String, BigDecimal> assumptions) {
    if (assumptions.values().stream()
            .anyMatch(x -> x.signum() < 0 || x.scale() > 2 || x.precision() > 14 || x.scale() < -12)
        || assumptions.getOrDefault("RATE", BigDecimal.ZERO).compareTo(BigDecimal.valueOf(100)) > 0
        || assumptions.getOrDefault("DAYS", BigDecimal.ZERO).stripTrailingZeros().scale() > 0
        || amount != null
            && (amount.signum() < 0
                || assumptions.getOrDefault("TOTAL", amount).compareTo(amount) < 0))
      throw new IllegalArgumentException("模拟值无效，累计金额不能小于本单金额");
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
          if (!Set.of(
                      "ENROLLMENT_DISCOUNT",
                      "ENROLLMENT_REDUCTION",
                      "SERVICE_FEE_REDUCTION",
                      "CASH_REFUND",
                      "REFUND_HOURS",
                      "SERVICE_FEE_REFUND",
                      "SERVICE_FEE_REVERSAL")
                  .contains(action)
              && amount != null
              && amount.compareTo(freeBelow) < 0
              && requiredStages(
                      schoolId, normalized, null, assumptions.getOrDefault("TOTAL", amount))
                  == 0
              && policyStages(policy.get("id", UUID.class)).stream().noneMatch(this::dynamicStage))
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
            var match =
                matchStage(
                    stage,
                    amount,
                    departmentId,
                    assumptions.containsKey(stage.conditionOperator()) ? assumptions : Map.of());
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
    var reader = requireConfigRead(schoolId);
    return tx.execute(
        reader.tenantId(),
        () -> {
          var verified = requireConfigRead(schoolId);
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
    if ("CASH_REFUND".equals(action) && Boolean.FALSE.equals(command.active()))
      throw new ApprovalConflict("MANDATORY_APPROVAL");
    var freeBelow = amount(command.freeBelow(), "免批阈值", true);
    if (("ENROLLMENT_DEFER".equals(action) || "ENROLLMENT_SUSPEND".equals(action))
        && freeBelow.signum() != 0) throw new IllegalArgumentException("延期与停课审批不使用金额免批额度");
    validateStageShape(command.stages());
    if (command.stages() != null)
      for (var stage : command.stages()) {
        var op = normalizedOperator(stage.conditionOperator());
        if (("HOURS".equals(op) && !"REFUND_HOURS".equals(action))
            || ("DAYS".equals(op)
                && !Set.of("ENROLLMENT_SUSPEND", "ENROLLMENT_DEFER").contains(action))
            || ("RATE".equals(op)
                && (!"ENROLLMENT_DISCOUNT".equals(action)
                    || new BigDecimal(stage.conditionAmount()).compareTo(BigDecimal.valueOf(100))
                        > 0))) throw new IllegalArgumentException("条件与审批类型不匹配");
      }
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
          long version = existing == null ? 0L : existing.get("version", Long.class);
          if (command.expectedVersion() != null && command.expectedVersion() != version)
            throw new ApprovalConflict("VERSION_CONFLICT");
          var previous =
              existing == null ? null : policyView(requirePolicy(existing.get("id", UUID.class)));
          var proposal =
              new UpsertPolicy(
                  command.schoolId(),
                  action,
                  money(freeBelow),
                  active,
                  version,
                  command.stages() == null && previous != null && !previous.stages().isEmpty()
                      ? previous.stages()
                      : command.stages(),
                  command.refundHoursLimit(),
                  command.refundDailyAmount(),
                  command.refundDailyHours(),
                  command.discountTerms() == null && previous != null
                      ? previous.discountTerms()
                      : command.discountTerms());
          validateTerms(proposal);
          validateLimits(proposal);
          var revision = UUID.randomUUID();
          if (sql.execute(
                  "insert into approval.policy_revision(id,tenant_id,school_id,action,base_version,proposed,previous,author) values (?,?,?,?,?,?::jsonb,?::jsonb,?) on conflict do nothing",
                  revision,
                  manage.tenantId(),
                  command.schoolId(),
                  action,
                  version,
                  JSON.writeValueAsString(proposal),
                  previous == null ? null : JSON.writeValueAsString(previous),
                  manage.accountId())
              != 1) throw new ApprovalConflict("POLICY_REVIEW_PENDING");
          return new ApprovalPolicyView(
              previous == null ? null : previous.id(),
              command.schoolId(),
              action,
              money(freeBelow),
              active,
              version,
              proposal.stages(),
              proposal.refundHoursLimit(),
              proposal.refundDailyAmount(),
              proposal.refundDailyHours(),
              revision,
              proposal.discountTerms());
        });
  }

  private static final tools.jackson.databind.json.JsonMapper JSON =
      tools.jackson.databind.json.JsonMapper.builder().build();

  private void validateLimits(UpsertPolicy command) {
    if (!"REFUND_HOURS".equals(command.action())) return;
    if (command.refundHoursLimit() == null
        && command.refundDailyHours() == null
        && command.refundDailyAmount() == null) return;
    amount(command.refundHoursLimit(), "单笔课时", false);
    amount(command.refundDailyAmount(), "当日金额", false);
    amount(command.refundDailyHours(), "当日课时", false);
  }

  @Override
  public List<PolicyRevision> revisions(UUID schoolId) {
    var actor = actors.permissions();
    return tx.execute(
        actor.tenantId(),
        () -> {
          boolean allowed = false;
          for (var code :
              List.of(
                  "APPROVAL_CONFIG_READ",
                  "APPROVAL_CONFIG_MANAGE",
                  "APPROVAL_CONFIG_REVIEW",
                  "APPROVAL_CONFIG_PUBLISH")) {
            try {
              if (actors.requireActionInTransaction(code).schools().contains(schoolId))
                allowed = true;
            } catch (AccessDeniedException denied) {
              /* 按学校取并集 */
            }
          }
          if (!allowed) throw new AccessDeniedException("无策略版本查看权限");
          return sql.fetch(
                  "select *,proposed::text as proposal,previous::text as before_value from approval.policy_revision where school_id=? order by submitted_at desc,id",
                  schoolId)
              .map(
                  r ->
                      new PolicyRevision(
                          r.get("id", UUID.class),
                          schoolId,
                          r.get("action", String.class),
                          r.get("base_version", Long.class),
                          "PROMOTION_RULE".equals(r.get("action"))
                              ? null
                              : JSON.readValue(r.get("proposal", String.class), UpsertPolicy.class),
                          "PROMOTION_RULE".equals(r.get("action")) || r.get("before_value") == null
                              ? null
                              : JSON.readValue(
                                  r.get("before_value", String.class), ApprovalPolicyView.class),
                          r.get("author", UUID.class),
                          r.get("status", String.class),
                          r.get("reviewer", UUID.class),
                          r.get("note", String.class),
                          r.get("submitted_at", String.class),
                          r.get("reviewed_at", String.class),
                          "PROMOTION_RULE".equals(r.get("action"))
                              ? JSON.readValue(
                                  r.get("proposal", String.class),
                                  UpsertPromotionApprovalRule.class)
                              : null,
                          "PROMOTION_RULE".equals(r.get("action")) && r.get("before_value") != null
                              ? JSON.readValue(
                                  r.get("before_value", String.class),
                                  PromotionApprovalRuleView.class)
                              : null,
                          r.get("publisher", UUID.class),
                          r.get("published_at", String.class),
                          r.get("returned_by", UUID.class),
                          r.get("return_note", String.class)));
        });
  }

  @Override
  public void reviewPolicy(UUID id, PolicyRevision.Decision decision) {
    processRevision(id, decision, false);
  }

  @Override
  public void publishRevision(UUID id) {
    processRevision(id, null, true);
  }

  // 缺员时业务事务会回滚，通知用独立事务且不引用未提交的审批单。
  private ApprovalConflict missingApprover(UUID tenant, UUID school) {
    var actor = actors.requireIdentityInTransaction().accountId();
    alertTransaction.executeWithoutResult(
        status ->
            tx.execute(
                tenant,
                () -> {
                  var managers =
                      sql
                          .fetch(
                              "select id from identity.account where tenant_id=? and active",
                              tenant)
                          .getValues("id", UUID.class)
                          .stream()
                          .filter(
                              id -> authorization.hasActionAtSchool(id, "APPROVAL_MANAGE", school))
                          .toList();
                  if (!managers.isEmpty())
                    notifications.publish(
                        new BusinessNotice(
                            tenant,
                            school,
                            actor,
                            "APPROVAL_UPDATED",
                            "APPROVAL_MANAGE",
                            "approval:coverage:" + school + ":" + RequestTrace.id(),
                            "审批流程缺员",
                            "审批缺少独立办理人员，操作已阻断，请检查学校节点和岗位授权。",
                            "APPROVAL",
                            school,
                            "/approval?schoolId=" + school,
                            null,
                            null,
                            null,
                            null,
                            managers,
                            null,
                            Map.of("action", "审批流程缺员", "amount", "请检查节点与授权", "status", "已阻断")));
                  return true;
                }));
    return new ApprovalConflict("APPROVAL_STAGE_NO_APPROVER");
  }

  private void validateCoverage(UUID tenant, UUID school, List<ApprovalPolicyStage> stages) {
    if (stages == null || stages.isEmpty()) {
      validateSeats(tenant, school, List.of());
      return;
    }
    // 仅同时命中的节点需要不同人。金额区间在每个边界检查，动态累计与折扣按可能触发加审模拟。
    var amounts = new java.util.HashSet<BigDecimal>();
    amounts.add(BigDecimal.ZERO);
    var departments = new java.util.HashSet<UUID>();
    departments.add(null);
    for (var stage : stages) {
      departments.addAll(stage.departmentIds());
      if (Set.of("GTE", "LTE").contains(stage.conditionOperator()))
        amounts.add(new BigDecimal(stage.conditionAmount()));
    }
    var seen = new java.util.HashSet<List<ApprovalPolicyStage>>();
    for (var dept : departments)
      for (var amount : amounts) {
        var path =
            stages.stream().filter(x -> matchStage(x, amount, dept, Map.of()).matched()).toList();
        if (!path.isEmpty() && seen.add(path)) validateSeats(tenant, school, path);
      }
  }

  private void validateSeats(UUID tenant, UUID school, List<ApprovalPolicyStage> stages) {
    var candidates = approvers(tenant, school);
    if (candidates.isEmpty()) throw missingApprover(tenant, school);
    if (stages == null) return;
    var options = new ArrayList<List<UUID>>();
    var owners = new java.util.HashMap<UUID, Integer>();
    for (var stage : stages) {
      options.add(
          candidates.stream()
              .filter(
                  x ->
                      (stage.accountId() == null || x.equals(stage.accountId()))
                          && (stage.roleId() == null || hasRoleAtSchool(x, stage.roleId(), school)))
              .toList());
      if (!allocate(options.size() - 1, options, owners, new java.util.HashSet<>()))
        throw missingApprover(tenant, school);
    }
  }

  private void processRevision(UUID id, PolicyRevision.Decision decision, boolean publish) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (!publish
          && (decision == null
              || decision.approve() == null
              || text(decision.note(), 200, "复核意见") == null))
        throw new IllegalArgumentException("需要复核结论和意见");
      var permission = publish ? "APPROVAL_CONFIG_PUBLISH" : "APPROVAL_CONFIG_REVIEW";
      var actor = actors.requireAction(permission);
      tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var manage = actors.requireActionInTransaction(permission);
            var row =
                sql.fetchOne(
                    "select *,proposed::text as proposal from approval.policy_revision where id=? for update",
                    id);
            if (row == null || !manage.schools().contains(row.get("school_id", UUID.class)))
              throw new AccessDeniedException("无本校复核权限");
            if (!publish && !decision.approve() && "REVIEWED".equals(row.get("status"))) {
              if (manage.accountId().equals(row.get("author")))
                throw new ApprovalConflict("APPROVAL_SELF_DECISION");
              sql.execute(
                  "update approval.policy_revision set status='REJECTED',returned_by=?,returned_at=current_timestamp,return_note=? where id=?",
                  manage.accountId(),
                  decision.note(),
                  id);
              return true;
            }
            if (!(publish ? "REVIEWED" : "PENDING").equals(row.get("status")))
              throw new ApprovalConflict("VERSION_CONFLICT");
            var reviewer = publish ? row.get("reviewer", UUID.class) : manage.accountId();
            if (publish
                && !authorization.hasActionAtSchool(
                    reviewer, "APPROVAL_CONFIG_REVIEW", row.get("school_id", UUID.class)))
              throw new AccessDeniedException("复核人权限已失效，请退回重审");
            if (manage.accountId().equals(row.get("author")))
              throw new ApprovalConflict("APPROVAL_SELF_DECISION");
            if (publish || decision.approve()) {
              if ("PROMOTION_RULE".equals(row.get("action"))) {
                var rule =
                    JSON.readValue(
                        row.get("proposal", String.class), UpsertPromotionApprovalRule.class);
                if (!rule.schoolId().equals(row.get("school_id"))
                    || !schools.require(rule.schoolId()).active()
                    || !authorization.hasActionAtSchool(
                        row.get("author", UUID.class), "APPROVAL_CONFIG_MANAGE", rule.schoolId()))
                  throw new AccessDeniedException("学校或提案人权限已失效");
                var policy =
                    sql.fetchOne(
                        "select id from approval.policy where school_id=? and action='PROMOTION_REDEMPTION'",
                        rule.schoolId());
                if (policy != null)
                  for (var stage : policyStages(policy.get("id", UUID.class))) {
                    if (reviewer.equals(stage.accountId())
                        || (stage.roleId() != null
                            && hasRoleAtSchool(reviewer, stage.roleId(), rule.schoolId())))
                      throw new ApprovalConflict("POLICY_REVIEW_CONFLICT");
                  }
                if (publish) {
                  if (policy != null)
                    validateCoverage(
                        actor.tenantId(),
                        rule.schoolId(),
                        policyStages(policy.get("id", UUID.class)));
                  publishPromotion(manage, rule);
                }
              } else {
                var command = JSON.readValue(row.get("proposal", String.class), UpsertPolicy.class);
                if (!command.schoolId().equals(row.get("school_id"))
                    || !command.action().equals(row.get("action"))
                    || !schools.require(command.schoolId()).active()
                    || !authorization.hasActionAtSchool(
                        row.get("author", UUID.class),
                        "APPROVAL_CONFIG_MANAGE",
                        command.schoolId())) throw new AccessDeniedException("学校或提案人权限已失效");
                if (command.stages() != null) {
                  validateStageShape(command.stages());
                  validateStageTargets(actor.tenantId(), command.schoolId(), command.stages());
                  for (var stage : command.stages())
                    if (reviewer.equals(stage.accountId())
                        || (stage.roleId() != null
                            && hasRoleAtSchool(reviewer, stage.roleId(), command.schoolId())))
                      throw new ApprovalConflict("POLICY_REVIEW_CONFLICT");
                }
                validateTerms(command);
                if (command.discountTerms() != null
                    && !discountRolesForUser(reviewer, command.schoolId(), command.discountTerms())
                        .isEmpty()) throw new ApprovalConflict("POLICY_REVIEW_CONFLICT");
                if (publish) {
                  if (command.active()) {
                    var floor =
                        sql.fetchOne(
                                "select coalesce(max(min_stages),0) from approval.control_floor where action=? and (school_id is null or school_id=?)",
                                command.action(),
                                command.schoolId())
                            .get(0, Integer.class);
                    if (floor > (command.stages() == null ? 1 : command.stages().size()))
                      throw new ApprovalConflict("APPROVAL_BELOW_CONTROL_FLOOR");
                    validateCoverage(actor.tenantId(), command.schoolId(), command.stages());
                  }
                  publishPolicy(manage, command);
                }
              }
            }
            if (publish)
              sql.execute(
                  "update approval.policy_revision set status='PUBLISHED',publisher=?,published_at=current_timestamp where id=?",
                  manage.accountId(),
                  id);
            else
              sql.execute(
                  "update approval.policy_revision set status=?,reviewer=?,reviewed_at=current_timestamp,note=? where id=?",
                  decision.approve() ? "REVIEWED" : "REJECTED",
                  manage.accountId(),
                  decision.note(),
                  id);
            return true;
          });
    }
  }

  private ApprovalPolicyView publishPolicy(Actor manage, UpsertPolicy command) {
    var action = command.action();
    var freeBelow = amount(command.freeBelow(), "免批阈值", true);
    var active = command.active();
    var existing =
        sql.fetchOne(
            "select id,version from approval.policy where school_id=? and action=? for update",
            command.schoolId(),
            action);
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
      if (command.stages() != null) replacePolicyStages(manage.tenantId(), id, command.stages());
      audit(manage, "POLICY_UPDATED", id, command.schoolId(), freeBelow, "create");
      saveLimits(id, command);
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
      replacePolicyStages(manage.tenantId(), existing.get("id", UUID.class), command.stages());
    audit(
        manage,
        "POLICY_UPDATED",
        existing.get("id", UUID.class),
        command.schoolId(),
        freeBelow,
        "free_below,active");
    saveLimits(existing.get("id", UUID.class), command);
    return policyView(requirePolicy(existing.get("id", UUID.class)));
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
    var correction = command.correction();
    if (correction != null
        && (!"ENROLLMENT_REDUCTION".equals(action) || correction.curriculumId() == null))
      throw new IllegalArgumentException("纠错须指定报名课程并使用报名减款审批");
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
              correction != null
                  || Set.of(
                          "ENROLLMENT_TRANSFER",
                          "ENROLLMENT_WITHDRAWAL",
                          "ENROLLMENT_DEFER",
                          "ENROLLMENT_SUSPEND")
                      .contains(action));
    }
    var reason = text(command.reason(), 200, "申请原因");
    if (REDUCTIONS.contains(action) && reason == null)
      throw new IllegalArgumentException("特殊减款须填写申请原因");
    if ("CASH_REFUND".equals(action) && reason == null)
      throw new IllegalArgumentException("退款必须填写原因和核验依据");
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
    var requestedHours =
        command.requestedHours() == null ? null : amount(command.requestedHours(), "申请课时", false);
    if ("REFUND_HOURS".equals(action) && requestedHours == null)
      throw new IllegalArgumentException("退课必须填写申请课时");
    if (requestedHours != null && !"REFUND_HOURS".equals(action))
      throw new IllegalArgumentException("仅退课审批填写课时");
    var proof =
        correction == null
            ? null
            : correctionProof(
                correction.curriculumId(),
                amount(correction.correctedAmount(), "更正后原价", true),
                amount(correction.correctedDiscount(), "更正后优惠", true),
                reason);
    var baseFingerprint =
        fingerprint(
            action,
            subject.toString(),
            amount == null ? "" : amount.toPlainString(),
            proof == null ? Objects.toString(reason, "") : proof,
            Objects.toString(requestedUntil, ""),
            Objects.toString(promotionId, ""),
            Objects.toString(couponCode, ""),
            Objects.toString(requestedFrom, "")
                + (requestedHours == null ? "" : "|hours=" + requestedHours)
                + (command.refundSubjectId() == null ? "" : "|subject=" + command.refundSubjectId())
                + (command.additionalConsume() == null
                    ? ""
                    : "|additional=" + command.additionalConsume()));
    var evidence = command.feeEvidence();
    if (evidence != null && !"SERVICE_FEE_REFUND".equals(action))
      throw new IllegalArgumentException("仅项目退费允许履约凭证");
    var destination = command.destination();
    if (destination != null && !"CASH_REFUND".equals(action))
      throw new IllegalArgumentException("仅退款可指定变更去向");
    var fingerprint =
        "CASH_REFUND".equals(action)
            ? fingerprint(
                baseFingerprint,
                Objects.toString(command.refundSources(), ""),
                destination == null
                    ? Objects.toString(command.payee(), "")
                    : JSON.writeValueAsString(
                        java.util.Arrays.asList(command.payee(), destination)))
            : evidence == null
                ? baseFingerprint
                : fingerprint(baseFingerprint, JSON.writeValueAsString(evidence));
    var permission = correction == null ? requestPermission(action) : "ENROLLMENT_PRICE_CORRECT";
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
          var requestReason = reason;
          if (correction != null) {
            var original = enrollments.require(enrollmentId);
            var course =
                original.courses().stream()
                    .filter(c -> c.curriculumId().equals(correction.curriculumId()))
                    .findFirst()
                    .orElseThrow(() -> new ApprovalConflict("ENROLLMENT_COURSE_NOT_FOUND"));
            var after = amount(correction.correctedAmount(), "更正后原价", true);
            var discount = amount(correction.correctedDiscount(), "更正后优惠", true);
            if (amount.compareTo(discount.add(course.amount().subtract(after).max(BigDecimal.ZERO)))
                != 0) throw new ApprovalConflict("APPROVAL_MISMATCH");
            requestReason =
                text(
                    "【原售价纠错】课程"
                        + course.curriculumId()
                        + " 原价"
                        + course.amount()
                        + "→"
                        + after
                        + " 优惠"
                        + original.discount()
                        + "→"
                        + discount
                        + " "
                        + reason,
                    200,
                    "纠错摘要");
          } else if (REDUCTIONS.contains(action)) {
            var deal =
                priceDiscount(
                    schoolId,
                    enrollmentId,
                    action,
                    "SERVICE_FEE_REDUCTION".equals(action) ? "SERVICE_FEE" : "TUITION",
                    amount);
            if (deal.exception()) requestReason = text("【突破成交底线特批】" + reason, 200, "特批原因");
          }
          var pending =
              trial
                  ? sql.fetchOne(
                      "select id from approval.request where trial_request_id=? and action=? and status='PENDING'",
                      trialRequestId,
                      action)
                  : sql.fetchOne(
                      "select id from approval.request where enrollment_id=? and action=? and status='PENDING' limit 1",
                      enrollmentId,
                      action);
          if (pending != null && !"CASH_REFUND".equals(action))
            throw new ApprovalConflict("APPROVAL_ALREADY_PENDING");
          if ("CASH_REFUND".equals(action)
              && sql.fetchOne(
                      "select 1 from approval.policy where school_id=? and action=? and active",
                      schoolId,
                      action)
                  == null) throw new ApprovalConflict("APPROVAL_POLICY_NOT_CONFIGURED");
          var id = UUID.randomUUID();
          var departmentId = applicantDepartment(apply.accountId(), schoolId);
          var risk =
              riskBasis(
                  action, enrollmentId, amount, requestedHours, requestedFrom, requestedUntil);
          var campaign = promotionId;
          if (couponCode != null) {
            campaign = enrollments.couponCampaign(schoolId, couponCode);
            if (campaign == null || (promotionId != null && !campaign.equals(promotionId)))
              throw new ApprovalConflict("APPROVAL_MISMATCH");
          }
          var minimum =
              requiredStages(schoolId, action, enrollmentId, risk.getOrDefault("TOTAL", amount));
          if (minimum > 0) risk.put("requiredStages", BigDecimal.valueOf(minimum));
          var workflow = configuredWorkflow(schoolId, action, amount, departmentId, risk);
          if (workflow.stages().size() < minimum)
            throw new ApprovalConflict("APPROVAL_BELOW_CONTROL_FLOOR");
          var selected = new java.util.HashSet<UUID>();
          for (var stage : workflow.stages()) {
            if (stage.accountId() != null
                && (!selected.add(stage.accountId())
                    || stage.accountId().equals(apply.accountId())
                    || !authorization.hasActionAtSchool(
                        stage.accountId(), "APPROVAL_DECIDE", schoolId)))
              throw missingApprover(apply.tenantId(), schoolId);
            if (stage.roleId() != null
                && !roleHasEligibleApprover(apply.tenantId(), schoolId, stage.roleId()))
              throw missingApprover(apply.tenantId(), schoolId);
          }
          if (workflow.stages().isEmpty()) throw new ApprovalConflict("APPROVAL_NO_MATCHING_STAGE");
          var stages = new java.util.ArrayList<>(workflow.stages());
          var feeReview =
              "SERVICE_FEE_REFUND".equals(action)
                  ? feeReview(command, enrollmentId, amount, reason)
                  : null;
          if (feeReview != null) {
            if (feeReview.fulfilled()) stages.add(0, new ApprovalPolicyStage(null, null));
            if (feeReview.special()) stages.add(new ApprovalPolicyStage(null, null));
          }
          if (destination != null) stages.add(new ApprovalPolicyStage(null, null));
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
              "CASH_REFUND".equals(action)
                  ? refundSummary(command, reason)
                  : feeReview == null ? requestReason : feeReview.reason(),
              apply.accountId(),
              requestedUntil,
              workflow.policyId(),
              workflow.policyVersion(),
              stages.size(),
              campaign,
              couponCode,
              resolvedTrialRequestId,
              requestedFrom);
          sql.execute(
              "update approval.request set discount_correction=?::jsonb,fee_exception=?,destination_review=?,risk_basis=?::jsonb,requested_hours=?,benefit_snapshot=?::jsonb where id=?",
              proof,
              feeReview != null && feeReview.special(),
              destination != null,
              JSON.writeValueAsString(risk),
              requestedHours,
              "PROMOTION_REDEMPTION".equals(action)
                  ? promotionSnapshot(schoolId, campaign, enrollmentId)
                  : benefitSnapshot(
                      action, enrollmentId, command.refundSubjectId(), command.additionalConsume()),
              id);
          for (int index = 0; index < stages.size(); index++) {
            var stage = stages.get(index);
            sql.execute(
                "insert into approval.request_stage(tenant_id,request_id,stage_number,target_role_id,"
                    + "target_account_id,condition_operator,condition_amount,department_ids,required_action)"
                    + " values (?,?,?,?,?,?,?,cast(? as uuid[]),?)",
                apply.tenantId(),
                id,
                index + 1,
                stage.roleId(),
                stage.accountId(),
                normalizedOperator(stage.conditionOperator()),
                stage.conditionAmount() == null
                    ? null
                    : amount(stage.conditionAmount(), "节点金额阈值", false),
                uuidArrayText(stage.departmentIds()),
                feeReview == null ? null : feeReview.requiredAction(index, stages.size()));
          }
          if (uncoveredStage(id, schoolId, approvers(apply.tenantId(), schoolId)) > 0)
            throw missingApprover(apply.tenantId(), schoolId);
          sql.execute(
              "insert into approval.request_command(tenant_id,actor_id,request_id,fingerprint,approval_id)"
                  + " values (?,?,?,?,?)",
              apply.tenantId(),
              apply.accountId(),
              command.requestId(),
              fingerprint,
              id);
          if ("CASH_REFUND".equals(action))
            refundLifecycle.getObject().reserve(id, command, amount);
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
          if (sql.fetchOne(
                  "select 1 from approval.request_stage where request_id=? and decided_by=? and status='APPROVED'",
                  id,
                  decide.accountId())
              != null) throw new AccessDeniedException("同一人不能审批多个层级");
          var stageNumber = row.get("current_stage", Integer.class);
          var stage =
              sql.fetchOne(
                  "select id,target_role_id,target_account_id,status,required_action from approval.request_stage"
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
          if (stageNumber.equals(row.get("stage_count", Integer.class))
              && "CASH_REFUND".equals(row.get("action"))
              && sql.fetchOne(
                      "select 1 from approval.request where id=? and destination_review", id)
                  != null
              && !actors
                  .requireActionInTransaction("REFUND_RECONCILE")
                  .schools()
                  .contains(schoolId)) throw new AccessDeniedException("变更退款去向需要本校退款对账权限");
          if ("APPROVED".equals(decision)) {
            if ("REFUND_HOURS".equals(row.get("action")) && row.get("requested_hours") == null)
              throw new ApprovalConflict("APPROVAL_MISMATCH");

            if ("SERVICE_FEE_REFUND".equals(row.get("action"))
                && stageNumber.equals(row.get("stage_count", Integer.class))
                && stage.get("required_action") == null)
              throw new ApprovalConflict("APPROVAL_MISMATCH");
          }
          String requiredAction = stage.get("required_action", String.class);
          if (requiredAction != null
              && !actors.requireActionInTransaction(requiredAction).schools().contains(schoolId))
            throw new AccessDeniedException("无本校项目退费节点所需岗位权限");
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
          if ("CASH_REFUND".equals(row.get("action")) && !"PENDING".equals(requestStatus)) {
            boolean approved = "APPROVED".equals(requestStatus);
            refundLifecycle.getObject().resolve(id, approved);
            if (approved)
              sql.execute("update approval.request set used_at=CURRENT_TIMESTAMP where id=?", id);
          }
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
            if ("CASH_REFUND".equals(row.get("action")))
              refundLifecycle.getObject().resolve(id, false);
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
            if ("CASH_REFUND".equals(row.get("action")))
              refundLifecycle.getObject().resolve(id, false);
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
          if (uncoveredStage(id, schoolId, approvers(manager.tenantId(), schoolId)) > 0)
            throw missingApprover(manager.tenantId(), schoolId);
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
    consumeChecked(action, schoolId, enrollmentId, amount, approvalId, false);
  }

  @Override
  public UUID consumeOverride(
      UUID schoolId, UUID enrollmentId, BigDecimal amount, UUID approvalId, BigDecimal hours) {
    verifyHours(approvalId, hours);
    return consumeChecked("REFUND_HOURS", schoolId, enrollmentId, amount, approvalId, true);
  }

  private void verifyHours(UUID id, BigDecimal hours) {
    if (id != null
        && sql.fetchOne(
                "select 1 from approval.request where id=? and requested_hours is distinct from ?",
                id,
                hours)
            != null) throw new ApprovalConflict("APPROVAL_MISMATCH");
  }

  private UUID consumeChecked(
      String action,
      UUID schoolId,
      UUID enrollmentId,
      BigDecimal amount,
      UUID approvalId,
      boolean special) {
    if (action == null || schoolId == null || enrollmentId == null || amount == null)
      throw new IllegalArgumentException("审批校验缺少参数");
    var policy =
        sql.fetchOne(
            "select free_below,active,discount_terms::text as terms from approval.policy where school_id=? and action=?",
            schoolId,
            action);
    // 不将漏配或停用误解释为免审批；显式配置阈值后才允许免批或审批执行。
    if (policy == null || !policy.get("active", Boolean.class))
      throw new ApprovalConflict("APPROVAL_POLICY_NOT_CONFIGURED");
    requireEnabledType(schoolId, action);
    if ("ENROLLMENT_DISCOUNT".equals(action)) {
      var discounts = enrollments.discounts(enrollmentId);
      var terms = terms(policy);
      if (discounts.special().signum() > 0
          || (discounts.standard().signum() > 0 && (terms == null || !terms.allowAfterPromotion())))
        throw new ApprovalConflict("DISCOUNT_STACKING_NOT_ALLOWED");
    }
    if (!special
        && !REDUCTIONS.contains(action)
        && !Set.of("CASH_REFUND", "REFUND_HOURS", "SERVICE_FEE_REFUND", "SERVICE_FEE_REVERSAL")
            .contains(action)
        && approvalId == null
        && ("ENROLLMENT_DISCOUNT".equals(action)
            ? manualExempt(policy, schoolId, enrollmentId, amount)
            : amount.compareTo(policy.get("free_below", BigDecimal.class)) < 0)
        && !requiresExtra(schoolId, action, enrollmentId, amount, null)) return null;
    if (approvalId == null) throw new ApprovalConflict("APPROVAL_REQUIRED");
    var row = requireRequestForUpdate(approvalId);
    if (!"APPROVED".equals(row.get("status", String.class)))
      throw new ApprovalConflict("APPROVAL_NOT_APPROVED");
    var reviewer = row.get("decided_by", UUID.class);
    if (!schoolId.equals(row.get("school_id", UUID.class))
        || (special
            && (reviewer == null
                || reviewer.equals(row.get("requested_by", UUID.class))
                || !actors
                    .requireIdentityInTransaction()
                    .accountId()
                    .equals(row.get("requested_by", UUID.class)))))
      throw new ApprovalConflict("APPROVAL_MISMATCH");
    if (!action.equals(row.get("action", String.class))
        || !enrollmentId.equals(row.get("enrollment_id", UUID.class))
        || row.get("amount", BigDecimal.class).compareTo(amount) != 0)
      throw new ApprovalConflict("APPROVAL_MISMATCH");
    if (row.get("used_at", java.time.OffsetDateTime.class) != null)
      throw new ApprovalConflict("APPROVAL_ALREADY_USED");
    if ("SERVICE_FEE_REFUND".equals(action)
        && sql.fetchOne(
                "select 1 from approval.request_stage where request_id=? and stage_number=? and required_action in ('SERVICE_FEE_FINANCE_APPROVE','SERVICE_FEE_FINANCE_SUPERVISE')",
                approvalId,
                row.get("stage_count"))
            == null) throw new ApprovalConflict("APPROVAL_MISMATCH");
    if ("ENROLLMENT_DISCOUNT".equals(action))
      verifySnapshot(approvalId, action, enrollmentId, null, null);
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
    return reviewer;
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
  public List<String> coverageWarnings(UUID schoolId) {
    var manager = actors.requireAction("APPROVAL_MANAGE");
    return tx.execute(
        manager.tenantId(),
        () -> {
          if (!actors.requireActionInTransaction("APPROVAL_MANAGE").schools().contains(schoolId))
            throw new AccessDeniedException("无此学校审批管理权");
          var warnings = new LinkedHashSet<String>();
          var candidates = approvers(manager.tenantId(), schoolId);
          for (var stage :
              sql.fetch(
                  "select p.action,s.stage_number,s.target_account_id,s.target_role_id from approval.policy p join approval.policy_stage s on s.policy_id=p.id where p.active and p.school_id=? order by p.action,s.stage_number",
                  schoolId)) {
            if (eligible(stage, candidates, schoolId, Set.of(), null).isEmpty())
              warnings.add(
                  actionLabel(stage.get("action", String.class))
                      + " · 配置第 "
                      + stage.get("stage_number")
                      + " 级缺有效审批人");
          }
          for (var request :
              sql.fetch(
                  "select id,action from approval.request where status='PENDING' and school_id=? order by created_at,id",
                  schoolId)) {
            var id = request.get("id", UUID.class);
            int missing = uncoveredStage(id, schoolId, candidates);
            if (missing > 0)
              warnings.add(
                  actionLabel(request.get("action", String.class))
                      + " · "
                      + id
                      + " 第 "
                      + missing
                      + " 级缺独立审批人，请核对任职、权限并改派");
          }
          return List.copyOf(warnings);
        });
  }

  private List<UUID> approvers(UUID tenant, UUID schoolId) {
    return sql
        .fetch("select id from identity.account where tenant_id=? and active", tenant)
        .getValues("id", UUID.class)
        .stream()
        .filter(id -> authorization.hasActionAtSchool(id, "APPROVAL_DECIDE", schoolId))
        .toList();
  }

  // 同一人不能签两级。允许前面较宽的节点让出后续节点唯一可用的人选。
  private static boolean allocate(
      int index, List<List<UUID>> options, java.util.Map<UUID, Integer> owners, Set<UUID> visited) {
    for (var id : options.get(index)) {
      if (!visited.add(id)) continue;
      var other = owners.get(id);
      if (other == null || allocate(other, options, owners, visited)) {
        owners.put(id, index);
        return true;
      }
    }
    return false;
  }

  private int uncoveredStage(UUID request, UUID school, List<UUID> candidates) {
    var excluded =
        new java.util.HashSet<>(
            sql.fetch(
                    "select decided_by from approval.request_stage where request_id=? and status='APPROVED'",
                    request)
                .getValues("decided_by", UUID.class));
    var options = new ArrayList<List<UUID>>();
    var owners = new java.util.HashMap<UUID, Integer>();
    for (var stage :
        sql.fetch(
            "select s.stage_number,s.target_account_id,s.target_role_id,s.required_action,r.stage_count,r.fee_exception,r.destination_review,r.requested_by from approval.request r join approval.request_stage s on s.request_id=r.id where r.id=? and s.stage_number>=r.current_stage order by s.stage_number",
            request)) {
      var number = stage.get("stage_number", Integer.class);
      String extra = stage.get("required_action", String.class);
      if (number.equals(stage.get("stage_count"))
          && Boolean.TRUE.equals(stage.get("destination_review"))) extra = "REFUND_RECONCILE";
      excluded.add(stage.get("requested_by", UUID.class));
      options.add(eligible(stage, candidates, school, excluded, extra));
      if (!allocate(options.size() - 1, options, owners, new java.util.HashSet<>())) return number;
    }
    return 0;
  }

  private List<UUID> eligible(
      Record stage, List<UUID> candidates, UUID school, Set<UUID> excluded, String extra) {
    var target = stage.get("target_account_id", UUID.class);
    var role = stage.get("target_role_id", UUID.class);
    return candidates.stream()
        .filter(
            id ->
                !excluded.contains(id)
                    && (target == null || id.equals(target))
                    && (role == null || hasRoleAtSchool(id, role, school))
                    && (extra == null || authorization.hasActionAtSchool(id, extra, school)))
        .toList();
  }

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
              workbenchRows(
                  sql.fetch(
                      ROW_SELECT
                          + ROW_FROM
                          + where
                          + " order by r.created_at desc, r.id limit ? offset ?",
                      pageArgs.toArray()),
                  "PENDING".equals(box));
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
              workbenchRows(List.of(row), false).get(0),
              stageViews(request),
              timelineEvents(requestId));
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
          var pending = pendingFor(scope.accountId(), scope.readableSchoolIds(), args);
          args.add(scope.accountId());
          var row =
              sql.fetchOne(
                  "select count(*) as n from approval.request r where r.school_id in ("
                      + in
                      + ")"
                      + pending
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
            if (!actors
                    .requireActionInTransaction("APPROVAL_AUDIT")
                    .schools()
                    .contains(filter.schoolId())
                || !actors
                    .requireActionInTransaction("APPROVAL_AUDIT_EXPORT")
                    .schools()
                    .contains(filter.schoolId())) throw new AccessDeniedException("无本校审批审计导出权限");
            var args = new ArrayList<Object>();
            var where = workbenchWhere(filter, scope.accountId(), args);
            var pageArgs = new ArrayList<Object>();
            pageArgs.add(scope.accountId());
            pageArgs.addAll(args);
            pageArgs.add(CsvExport.MAX_ROWS + 1);
            var rows =
                workbenchRows(
                    sql.fetch(
                        ROW_SELECT + ROW_FROM + where + " order by r.created_at desc, r.id limit ?",
                        pageArgs.toArray()),
                    false);
            CsvExport.requireComplete(rows.size());
            var out = new StringBuilder();
            out.append(
                csvLine(
                    List.of(
                        "审批单号", "类型", "状态", "学员", "申请人", "金额", "原因", "当前节点", "节点进度", "提交时间", "使用时间",
                        "活动", "券码", "执行状态", "退款单号", "付款状态")));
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
                          Objects.toString(row.couponCode(), ""),
                          row.executionStatus(),
                          row.payments().stream()
                              .map(p -> p.refundId() + " " + p.status())
                              .collect(java.util.stream.Collectors.joining(" / ")),
                          Objects.toString(row.paymentStatus(), ""))));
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
            if (!actors
                    .requireActionInTransaction("APPROVAL_AUDIT")
                    .schools()
                    .contains(filter.schoolId())
                || !actors
                    .requireActionInTransaction("APPROVAL_AUDIT_EXPORT")
                    .schools()
                    .contains(filter.schoolId())) throw new AccessDeniedException("无本校审批审计导出权限");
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
      var manager = requireConfigManage();
      var threshold =
          command.minDiscountAmount() == null
              ? null
              : amount(command.minDiscountAmount(), "优惠审批阈值", true);
      return tx.execute(
          manager.tenantId(),
          () -> {
            schools.lockTenant(manager.tenantId());
            var verified = requireConfigManageInTransaction();
            if (!verified.schools().contains(command.schoolId()))
              throw new AccessDeniedException("无该学校的审批策略维护权限");
            if (!schools.require(command.schoolId()).active())
              throw new AccessDeniedException("学校已停用");
            var row =
                sql.fetchOne(
                    "select id,min_discount_amount,require_coupon,require_campaign,active,version"
                        + " from approval.promotion_rule where school_id=? for update",
                    command.schoolId());
            long version = row == null ? 0 : row.get("version", Long.class);
            if (!Objects.equals(
                command.expectedVersion() == null ? 0L : command.expectedVersion(), version))
              throw new ApprovalConflict("VERSION_CONFLICT");
            var previous =
                row == null
                    ? null
                    : new PromotionApprovalRuleView(
                        command.schoolId(),
                        money(row.get("min_discount_amount", BigDecimal.class)),
                        row.get("require_coupon", Boolean.class),
                        row.get("require_campaign", Boolean.class),
                        row.get("active", Boolean.class),
                        version);
            var next =
                new UpsertPromotionApprovalRule(
                    command.schoolId(),
                    threshold == null
                        ? (previous == null ? "0.00" : previous.minDiscountAmount())
                        : money(threshold),
                    command.requireCoupon() == null
                        ? previous != null && previous.requireCoupon()
                        : command.requireCoupon(),
                    command.requireCampaign() == null
                        ? previous != null && previous.requireCampaign()
                        : command.requireCampaign(),
                    command.active() == null
                        ? previous == null || previous.active()
                        : command.active(),
                    version);
            var revision = UUID.randomUUID();
            if (sql.execute(
                    "insert into approval.policy_revision(id,tenant_id,school_id,action,base_version,proposed,previous,author) values (?,?,?,'PROMOTION_RULE',?,?::jsonb,?::jsonb,?) on conflict do nothing",
                    revision,
                    verified.tenantId(),
                    command.schoolId(),
                    version,
                    JSON.writeValueAsString(next),
                    previous == null ? null : JSON.writeValueAsString(previous),
                    verified.accountId())
                != 1) throw new ApprovalConflict("POLICY_REVIEW_PENDING");
            return new PromotionApprovalRuleView(
                command.schoolId(),
                next.minDiscountAmount(),
                next.requireCoupon(),
                next.requireCampaign(),
                next.active(),
                version,
                revision);
          });
    }
  }

  private void publishPromotion(Actor reviewer, UpsertPromotionApprovalRule rule) {
    var prior =
        sql.fetchOne(
            "select id,version from approval.promotion_rule where school_id=? for update",
            rule.schoolId());
    var threshold = amount(rule.minDiscountAmount(), "优惠审批阈值", true);
    UUID id;
    if (prior == null) {
      if (rule.expectedVersion() != 0L) throw new ApprovalConflict("VERSION_CONFLICT");
      id = UUID.randomUUID();
      sql.execute(
          "insert into approval.promotion_rule(id,tenant_id,school_id,min_discount_amount,require_coupon,require_campaign,active,version) values (?,?,?,?,?,?,?,1)",
          id,
          reviewer.tenantId(),
          rule.schoolId(),
          threshold,
          rule.requireCoupon(),
          rule.requireCampaign(),
          rule.active());
    } else {
      id = prior.get("id", UUID.class);
      if (sql.execute(
              "update approval.promotion_rule set min_discount_amount=?,require_coupon=?,require_campaign=?,active=?,version=version+1,updated_at=current_timestamp where id=? and version=?",
              threshold,
              rule.requireCoupon(),
              rule.requireCampaign(),
              rule.active(),
              id,
              rule.expectedVersion())
          != 1) throw new ApprovalConflict("VERSION_CONFLICT");
    }
    audit(
        reviewer,
        "PROMOTION_RULE_UPDATED",
        id,
        rule.schoolId(),
        null,
        "min_discount_amount,require_coupon,require_campaign,active");
  }

  // ---------------------------------------------------------------- 优惠核销审批

  @Override
  public boolean required(
      UUID schoolId,
      UUID enrollmentId,
      UUID promotionId,
      String couponCode,
      BigDecimal discountAmount) {
    if (schoolId == null) return false;
    var rule =
        sql.fetchOne(
            "select min_discount_amount,require_coupon,require_campaign,active"
                + " from approval.promotion_rule where school_id=?",
            schoolId);
    if (rule == null || !rule.get("active", Boolean.class))
      throw new ApprovalConflict("APPROVAL_POLICY_NOT_CONFIGURED");
    if (requiredStages(
            schoolId,
            "PROMOTION_REDEMPTION",
            enrollmentId,
            discountAmount.add(enrollments.discounts(enrollmentId).standard()))
        > 0) return true;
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
    if (sql.fetchOne(
            "select 1 from approval.request where id=? and benefit_snapshot=?::jsonb",
            approvalId,
            promotionSnapshot(schoolId, promotionId, enrollmentId))
        == null) throw new ApprovalConflict("APPROVAL_MISMATCH");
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
                + " and coupon_code is not distinct from ? and benefit_snapshot=?::jsonb order by created_at desc, id limit 1",
            schoolId,
            enrollmentId,
            discountAmount,
            promotionId,
            couponCode(couponCode),
            promotionSnapshot(schoolId, promotionId, enrollmentId));
    return row == null ? null : row.get("id", UUID.class);
  }

  private static String normalizedOperator(String value) {
    var operator = value == null ? "NONE" : value.strip().toUpperCase(Locale.ROOT);
    if (!CONDITION_OPERATORS.contains(operator)) throw new IllegalArgumentException("审批节点条件运算符无效");
    return operator;
  }

  private record StageMatch(boolean matched, String reason) {}

  /** 判断节点条件是否命中：部门范围先判定，再按金额阈值判定。 */
  private StageMatch matchStage(
      ApprovalPolicyStage stage,
      BigDecimal amount,
      UUID departmentId,
      Map<String, BigDecimal> risk) {
    var departments = stage.departmentIds();
    if (!departments.isEmpty()) {
      if (departmentId == null || !departments.contains(departmentId))
        return new StageMatch(false, "申请人部门不在节点部门范围");
    }
    var operator = normalizedOperator(stage.conditionOperator());
    if ("NONE".equals(operator))
      return new StageMatch(true, departments.isEmpty() ? "无条件节点，命中" : "申请人部门在节点部门范围，命中");
    var threshold = new BigDecimal(stage.conditionAmount());
    if (Set.of("TOTAL", "HOURS", "RATE", "DAYS").contains(operator)) {
      var actual = risk.get(operator);
      if (actual == null) {
        if (risk.isEmpty()) return new StageMatch(true, "预览缺少原单，暂按加审展示");
        throw new ApprovalConflict("APPROVAL_RISK_BASIS_REQUIRED");
      }
      boolean matched =
          "RATE".equals(operator)
              ? actual.compareTo(threshold) <= 0
              : actual.compareTo(threshold) >= 0;
      return new StageMatch(matched, "业务值 " + actual + (matched ? " 命中" : " 跳过"));
    }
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
    if ("CASH_REFUND".equals(action) && Boolean.FALSE.equals(command.active()))
      throw new ApprovalConflict("MANDATORY_APPROVAL");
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
        where.append(pendingFor(accountId, List.of(filter.schoolId()), args));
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

  private List<ApprovalWorkbenchRow> workbenchRows(
      List<? extends Record> rows, boolean pendingBox) {
    var ids =
        rows.stream()
            .filter(r -> "CASH_REFUND".equals(r.get("action")))
            .map(r -> r.get("id", UUID.class))
            .toList();
    var payments = refundLifecycle.getObject().payments(ids);
    return rows.stream()
        .map(
            row ->
                workbenchRow(
                    row, pendingBox, payments.getOrDefault(row.get("id", UUID.class), List.of())))
        .toList();
  }

  private ApprovalWorkbenchRow workbenchRow(
      Record row, boolean pendingBox, List<RefundLifecycle.Payment> payments) {
    var states = payments.stream().map(RefundLifecycle.Payment::status).distinct().toList();
    String paymentState =
        states.isEmpty()
            ? null
            : states.size() == 1
                ? states.getFirst()
                : states.contains("UNKNOWN")
                    ? "UNKNOWN"
                    : states.contains("FAILED")
                        ? "FAILED"
                        : states.contains("EXECUTING")
                            ? "EXECUTING"
                            : states.contains("PAID") ? "PARTIAL" : "MIXED";
    var readAt = row.get("read_at", OffsetDateTime.class);
    var roleName = row.get("current_role_name", String.class);
    var accountName = row.get("current_account_name", String.class);
    var approver = roleName == null ? accountName : roleName;
    String duty = row.get("required_action", String.class);
    if (duty != null) approver = FEE_DUTIES.get(duty) + (approver == null ? "" : " · " + approver);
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
        pendingBox && readAt == null,
        row.get("used_at") != null
            ? "EXECUTED"
            : "APPROVED".equals(row.get("status")) ? "WAITING" : "NOT_APPLICABLE",
        List.copyOf(payments),
        paymentState);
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

  private Actor requireConfigRead(UUID school) {
    for (var code :
        List.of(
            "APPROVAL_CONFIG_READ",
            "APPROVAL_CONFIG_MANAGE",
            "APPROVAL_CONFIG_REVIEW",
            "APPROVAL_CONFIG_PUBLISH")) {
      try {
        var actor = actors.requireAction(code);
        if (actor.schools().contains(school)) return actor;
      } catch (AccessDeniedException denied) {
        /* 分校合并授权 */
      }
    }
    throw new AccessDeniedException("无本校策略读取权限");
  }

  private String refundSummary(CreateApprovalRequest command, String reason) {
    var summary = new StringBuilder("原付款人 ").append(text(command.payee(), 100, "原付款人"));
    var d = command.destination();
    if (d != null) {
      var bank = "BANK".equals(d.channel());
      if ((!bank && !"CASH".equals(d.channel()))
          || (bank
              ? d.bankTail() == null || !d.bankTail().matches("[0-9]{4}")
              : d.bankTail() != null)) throw new IllegalArgumentException("核对退款渠道和银行尾号");
      var recipient = text(d.recipient(), 50, "收款人");
      var change = text(d.reason(), 50, "变更原因");
      var proof = text(d.authorizationRef(), 40, "身份及授权凭据编号");
      if (recipient == null
          || change == null
          || proof == null
          || command.refundSources() == null
          || command.refundSources().isEmpty())
        throw new IllegalArgumentException("需指定原单、收款人、变更原因及身份授权凭据");
      summary
          .append(" · 去向特批 ")
          .append(recipient)
          .append(bank ? " 银行尾号" + d.bankTail() : " 现金")
          .append(" · 变更原因 ")
          .append(change)
          .append(" · 身份授权凭据 ")
          .append(proof);
    }
    if (command.refundSources() != null)
      for (var part : command.refundSources()) {
        if (part == null || part.receiptId() == null && part.groupPaymentId() == null)
          throw new IllegalArgumentException("缺少退款来源");
        var sourceId = part.groupPaymentId() == null ? part.receiptId() : part.groupPaymentId();
        if (part.groupPaymentId() != null) summary.append(" 团培");
        summary
            .append(" · ")
            .append(sourceId.toString(), 30, 36)
            .append(" ")
            .append(part.amount())
            .append("元");
      }
    return text(summary.append(" · ").append(reason).toString(), 200, "退款申请摘要");
  }

  private Actor requireConfigManage() {
    return actors.requireAction("APPROVAL_CONFIG_MANAGE");
  }

  private Actor requireConfigManageInTransaction() {
    return actors.requireActionInTransaction("APPROVAL_CONFIG_MANAGE");
  }

  @Override
  public void checkPayer(UUID id, UUID school, UUID payer, boolean combined) {
    if (id == null) throw new ApprovalConflict("APPROVAL_REQUIRED");
    var row = requireRequestForUpdate(id);
    if (!school.equals(row.get("school_id"))
        || !"CASH_REFUND".equals(row.get("action"))
        || !"APPROVED".equals(row.get("status"))
        || row.get("decided_by") == null) throw new ApprovalConflict("APPROVAL_NOT_APPROVED");
    if ((!combined && payer.equals(row.get("requested_by")))
        || payer.equals(row.get("decided_by"))
        || sql.fetchOne(
                "select 1 from approval.request_stage where request_id=? and decided_by=?",
                id,
                payer)
            != null) throw new ApprovalConflict("REFUND_ROLE_CONFLICT");
  }

  private void requireReadable(org.teraschool.identity.api.ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的审批读取权限");
  }

  private Record requirePolicy(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,action,free_below,active,version,refund_hours_limit,refund_daily_amount,refund_daily_hours,discount_terms::text as terms from approval.policy where id=?",
            id);
    if (row == null) throw new AccessDeniedException("审批策略不存在或不可访问");
    return row;
  }

  private Record requireRequest(UUID id) {
    var row =
        sql.fetchOne(
            "select id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,"
                + "decided_by,decision_note,used_at,version,created_at,requested_until,requested_from,current_stage,stage_count,policy_version,promotion_id,coupon_code,trial_request_id,requested_hours,benefit_snapshot->>'subject' as refund_subject,benefit_snapshot->>'additional' as extra_consume from approval.request where id=?",
            id);
    if (row == null) throw new AccessDeniedException("审批单不存在或不可访问");
    return row;
  }

  private Record requireRequestForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,"
                + "decided_by,decision_note,used_at,version,created_at,requested_until,requested_from,current_stage,stage_count,policy_version,promotion_id,coupon_code,trial_request_id,requested_hours,benefit_snapshot->>'subject' as refund_subject,benefit_snapshot->>'additional' as extra_consume from approval.request"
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

  // 同一报名同类待批和已批申请纳入风险基数，已使用的审批仍保留，避免拆单降级。

  private boolean dynamicStage(ApprovalPolicyStage s) {
    return Set.of("TOTAL", "HOURS", "RATE", "DAYS")
        .contains(normalizedOperator(s.conditionOperator()));
  }

  private int requiredStages(UUID school, String action, UUID enrollment, BigDecimal amount) {
    UUID campus = enrollment == null ? null : enrollments.require(enrollment).campusId();
    return sql.fetchOne(
            "select coalesce(max(min_stages),0) from approval.control_floor where action=? and (school_id is null or school_id=?) and (campus_id is null or campus_id=?) and required_from<=?",
            action,
            school,
            campus,
            amount == null ? BigDecimal.ZERO : amount)
        .get(0, Integer.class);
  }

  private boolean requiresExtra(
      UUID school, String action, UUID enrollment, BigDecimal amount, BigDecimal hours) {
    var risk = riskBasis(action, enrollment, amount, hours, null, null);
    if (requiredStages(school, action, enrollment, risk.getOrDefault("TOTAL", amount)) > 0)
      return true;
    var policy =
        sql.fetchOne(
            "select id from approval.policy where school_id=? and action=?", school, action);
    if (policy == null) return false;
    var extra =
        policyStages(policy.get("id", UUID.class)).stream().filter(this::dynamicStage).toList();
    if (extra.isEmpty()) return false;
    var department = applicantDepartment(actors.requireIdentityInTransaction().accountId(), school);
    return extra.stream().anyMatch(s -> matchStage(s, amount, department, risk).matched());
  }

  private Map<String, BigDecimal> riskBasis(
      String action,
      UUID enrollmentId,
      BigDecimal amount,
      BigDecimal hours,
      java.time.LocalDate from,
      java.time.LocalDate until) {
    var basis = new java.util.HashMap<String, BigDecimal>();
    if (enrollmentId == null) return basis;
    var e = enrollments.require(enrollmentId);
    var totals =
        sql.fetchOne(
            "select coalesce(sum(amount),0) total,coalesce(sum(requested_hours),0) qty from approval.request where enrollment_id=? and action=? and status in ('PENDING','APPROVED')",
            enrollmentId,
            action);
    if (amount != null) {
      var total = amount.add(totals.get("total", BigDecimal.class));
      if ("ENROLLMENT_DISCOUNT".equals(action) && e.price().signum() > 0) {
        var discounts = enrollments.discounts(enrollmentId);
        total = amount.add(discounts.manual());
        var base = e.price().subtract(discounts.tuitionPromotion());
        if (base.signum() <= 0) throw new ApprovalConflict("DISCOUNT_EXCEED_RECEIVABLE");
        basis.put(
            "RATE",
            base.subtract(total)
                .multiply(BigDecimal.valueOf(100))
                .divide(base, 6, java.math.RoundingMode.DOWN));
      }
      if ("PROMOTION_REDEMPTION".equals(action))
        total = total.max(amount.add(enrollments.discounts(enrollmentId).standard()));
      if ("REFUND_HOURS".equals(action)) {
        var prior =
            e.courses().stream()
                .map(EnrollmentAccess.CourseRef::cancelledAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        total = total.max(prior.add(amount));
      }
      basis.put("TOTAL", total);
    }
    if (hours != null)
      basis.put(
          "HOURS",
          hours.add(totals.get("qty", BigDecimal.class)).max(hours.add(e.cancelledHours())));
    if (until != null) {
      var start = from == null ? e.validUntil() : from;
      if (start != null)
        basis.put(
            "DAYS", BigDecimal.valueOf(java.time.temporal.ChronoUnit.DAYS.between(start, until)));
    }
    return basis;
  }

  private ConfiguredWorkflow configuredWorkflow(
      UUID schoolId,
      String action,
      BigDecimal amount,
      UUID departmentId,
      Map<String, BigDecimal> risk) {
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
        stages.stream()
            .filter(stage -> matchStage(stage, amount, departmentId, risk).matched())
            .toList();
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
        throw missingApprover(tenantId, schoolId);
      if (stage.accountId() != null
          && !authorization.hasActionAtSchool(stage.accountId(), "APPROVAL_DECIDE", schoolId))
        throw missingApprover(tenantId, schoolId);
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

  private void saveLimits(UUID id, UpsertPolicy command) {
    if (command.discountTerms() != null)
      sql.execute(
          "update approval.policy set discount_terms=?::jsonb where id=?",
          JSON.writeValueAsString(command.discountTerms()),
          id);
    if (!"REFUND_HOURS".equals(command.action())) return;
    var h = command.refundHoursLimit();
    var a = command.refundDailyAmount();
    var d = command.refundDailyHours();
    if (h == null && a == null && d == null) {
      sql.execute(
          "update approval.policy set refund_hours_limit=null,refund_daily_amount=null,refund_daily_hours=null where id=?",
          id);
      return;
    }
    sql.execute(
        "update approval.policy set refund_hours_limit=?,refund_daily_amount=?,refund_daily_hours=? where id=?",
        amount(h, "单笔课时", false),
        amount(a, "当日金额", false),
        amount(d, "当日课时", false),
        id);
  }

  @Override
  public UUID consumeHours(
      UUID school,
      UUID enrollment,
      BigDecimal amount,
      BigDecimal hours,
      boolean partial,
      BigDecimal dailyAmount,
      BigDecimal dailyHours,
      UUID approval) {
    if (sql.fetchOne(
            "select 1 from approval.request where enrollment_id=? and action='REFUND_HOURS' and status='PENDING'",
            enrollment)
        != null) throw new ApprovalConflict("APPROVAL_ALREADY_PENDING");
    if (partial
        && approval == null
        && !requiresExtra(school, "REFUND_HOURS", enrollment, amount, hours)
        && sql.fetchOne(
                "select 1 from approval.policy where school_id=? and action='REFUND_HOURS' and active and free_below>=? and refund_hours_limit>=? and refund_daily_amount>=? and refund_daily_hours>=?",
                school,
                amount,
                hours,
                dailyAmount.add(amount),
                dailyHours.add(hours))
            != null) {
      requireEnabledType(school, "REFUND_HOURS");
      return null;
    }
    verifyHours(approval, hours);
    return consumeChecked("REFUND_HOURS", school, enrollment, amount, approval, false);
  }

  private ApprovalPolicyView policyView(Record row) {
    return new ApprovalPolicyView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("action", String.class),
        money(row.get("free_below", BigDecimal.class)),
        row.get("active", Boolean.class),
        row.get("version", Long.class),
        policyStages(row.get("id", UUID.class)),
        row.get("refund_hours_limit", String.class),
        row.get("refund_daily_amount", String.class),
        row.get("refund_daily_hours", String.class),
        null,
        terms(row));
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
        row.get("requested_from", LocalDate.class),
        row.get("requested_hours", String.class),
        row.get("refund_subject", String.class),
        row.get("extra_consume", String.class));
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
            "select target_role_id,target_account_id,required_action from approval.request_stage"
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
      if (stage.get("required_action") != null) {
        var excluded =
            new java.util.HashSet<>(
                sql.fetch(
                        "select decided_by from approval.request_stage where request_id=? and status='APPROVED'",
                        requestId)
                    .getValues("decided_by", UUID.class));
        excluded.add(requesterId);
        todoAccounts.addAll(
            eligible(
                stage,
                approvers(tenantId, schoolId),
                schoolId,
                excluded,
                stage.get("required_action", String.class)));
        accounts.addAll(todoAccounts);
      } else if (targetAccount != null) {
        accounts.add(targetAccount);
        todoAccounts.add(targetAccount);
      }
      if (targetRole != null && stage.get("required_action") == null) {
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
      case "ENROLLMENT_REDUCTION" -> "报名减款";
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

  public List<DiscountTerms.DiscountRole> discountRoles(UUID schoolId) {
    var manager = requireConfigManage();
    return tx.execute(
        manager.tenantId(),
        () -> {
          if (!requireConfigManageInTransaction().schools().contains(schoolId))
            throw new AccessDeniedException("无策略维护权限");
          return rolesWithDiscount(schoolId);
        });
  }

  private List<DiscountTerms.DiscountRole> rolesWithDiscount(UUID schoolId) {
    return sql.fetch(
            "select distinct r.id,r.name from identity.permission_role r join identity.account_role ar on ar.role_id=r.id join identity.role_action g on g.role_id=r.id where ar.school_id=? and r.active and g.action='ENROLLMENT_DISCOUNT' and g.effect='ALLOW' order by r.name,r.id",
            schoolId)
        .map(
            r ->
                new DiscountTerms.DiscountRole(
                    r.get("id", UUID.class), r.get("name", String.class)));
  }

  private DiscountTerms terms(Record row) {
    var text = row.get("terms", String.class);
    return text == null ? null : JSON.readValue(text, DiscountTerms.class);
  }

  private void validateTerms(UpsertPolicy cmd) {
    var t = cmd.discountTerms();
    if (t == null) return;
    if (!"ENROLLMENT_DISCOUNT".equals(cmd.action())
        || t.mode() == null
        || !Set.of("ALL", "AMOUNT", "RATE", "BOTH").contains(t.mode()))
      throw new IllegalArgumentException("手工优惠控制模式无效");
    var targets = new java.util.HashSet<String>();
    for (var floor : t.priceFloors()) {
      if (floor.scope() == null
          || !Set.of("PRODUCT", "COURSE").contains(floor.scope())
          || !targets.add(floor.scope() + ":" + floor.targetId()))
        throw new IllegalArgumentException("成交底线范围无效或重复");
      amount(floor.minimumAmount(), "最低成交金额", true);
      if (amount(floor.minimumRate(), "最低成交折扣", true).compareTo(BigDecimal.valueOf(100)) > 0)
        throw new IllegalArgumentException("最低成交折扣不能超过100%");
    }
    boolean rate = Set.of("RATE", "BOTH").contains(t.mode());
    if (rate == t.floors().isEmpty()) throw new IllegalArgumentException("折扣控制必须配置岗位下限");
    var available =
        rolesWithDiscount(cmd.schoolId()).stream().map(DiscountTerms.DiscountRole::id).toList();
    var seen = new HashSet<UUID>();
    for (var floor : t.floors()) {
      if (!available.contains(floor.roleId())
          || !seen.add(floor.roleId())
          || amount(floor.minimumRate(), "岗位折扣下限", false).compareTo(BigDecimal.valueOf(100)) > 0)
        throw new IllegalArgumentException("折扣岗位或下限无效");
    }
  }

  private List<BigDecimal> discountRolesForUser(UUID account, UUID school, DiscountTerms t) {
    var roles =
        sql.fetch(
                "select ar.role_id from identity.account_role ar join identity.permission_role r on ar.role_id=r.id join identity.role_action g on g.role_id=r.id where ar.account_id=? and ar.school_id=? and r.active and g.action='ENROLLMENT_DISCOUNT' and g.effect='ALLOW'",
                account,
                school)
            .getValues("role_id", UUID.class);
    return t.floors().stream()
        .filter(f -> roles.contains(f.roleId()))
        .map(f -> new BigDecimal(f.minimumRate()))
        .toList();
  }

  private static final Set<String> REDUCTIONS =
      Set.of("ENROLLMENT_REDUCTION", "SERVICE_FEE_REDUCTION");

  private record PricingPolicy(long version, DiscountTerms terms) {}

  private PricingPolicy pricingPolicy(UUID school) {
    var policy =
        sql.fetchOne(
            "select version,active,discount_terms::text as terms from approval.policy where school_id=? and action='ENROLLMENT_DISCOUNT'",
            school);
    if (policy == null || !Boolean.TRUE.equals(policy.get("active")))
      throw new ApprovalConflict("APPROVAL_POLICY_NOT_CONFIGURED");
    requireEnabledType(school, "ENROLLMENT_DISCOUNT");
    var t = terms(policy);
    return new PricingPolicy(
        policy.get("version", Long.class),
        t == null ? new DiscountTerms("ALL", false, List.of()) : t);
  }

  @Override
  public void consumeCorrection(
      UUID school,
      UUID id,
      UUID approval,
      UUID curriculum,
      BigDecimal before,
      BigDecimal after,
      BigDecimal discount,
      String reason) {
    if (approval == null) throw new ApprovalConflict("APPROVAL_REQUIRED");
    if (sql.fetchOne(
            "select 1 from approval.request where id=? and discount_correction=?::jsonb",
            approval,
            correctionProof(curriculum, after, discount, reason))
        == null) throw new ApprovalConflict("APPROVAL_MISMATCH");
    verifySnapshot(approval, "ENROLLMENT_REDUCTION", id, null, null);
    var old = enrollments.require(id).discount();
    if (discount.compareTo(old) > 0
        && (old.signum() > 0 || enrollments.discounts(id).standard().signum() > 0)
        && !pricingPolicy(school).terms().allowSpecialStack())
      throw new ApprovalConflict("DISCOUNT_STACKING_NOT_ALLOWED");
    consumeChecked(
        "ENROLLMENT_REDUCTION",
        school,
        id,
        discount.add(before.subtract(after).max(BigDecimal.ZERO)),
        approval,
        false);
  }

  private String correctionProof(
      UUID course, BigDecimal price, BigDecimal discount, String reason) {
    return JSON.writeValueAsString(
        Map.of("course", course, "price", price, "discount", discount, "reason", reason));
  }

  @Override
  public void consumeReduction(
      String action, UUID school, UUID id, BigDecimal amount, UUID approval, String reason) {
    if (!REDUCTIONS.contains(action) || approval == null)
      throw new ApprovalConflict("APPROVAL_REQUIRED");
    var deal =
        priceDiscount(
            school,
            id,
            action,
            "SERVICE_FEE_REDUCTION".equals(action) ? "SERVICE_FEE" : "TUITION",
            amount);
    if (reason == null
        || sql.fetchOne(
                "select 1 from approval.request where id=? and discount_correction is null and reason=?",
                approval,
                deal.exception() ? "【突破成交底线特批】" + reason : reason)
            == null) throw new ApprovalConflict("APPROVAL_MISMATCH");
    verifySnapshot(approval, action, id, null, null);
    consumeChecked(action, school, id, amount, approval, false);
  }

  private boolean checkPrice(
      DiscountTerms t,
      String scope,
      UUID target,
      BigDecimal gross,
      BigDecimal net,
      boolean special) {
    boolean exception = false;
    for (var rule : t.priceFloors()) {
      if (!scope.equals(rule.scope()) || rule.targetId() != null && !rule.targetId().equals(target))
        continue;
      if (net.compareTo(new BigDecimal(rule.minimumAmount())) < 0
          || net.multiply(BigDecimal.valueOf(100))
                  .compareTo(gross.multiply(new BigDecimal(rule.minimumRate())))
              < 0) {
        if (!special || !rule.allowException()) throw new ApprovalConflict("DISCOUNT_PRICE_FLOOR");
        exception = true;
      }
    }
    return exception;
  }

  @Override
  public org.teraschool.enrollment.api.DiscountPricing.Quote priceDiscount(
      UUID school, UUID id, String action, String scope, BigDecimal amount) {
    var e = enrollments.require(id);
    if (!school.equals(e.schoolId())) throw new AccessDeniedException("报名学校不匹配");
    var policy = pricingPolicy(school);
    boolean special = REDUCTIONS.contains(action);
    if ("SERVICE_FEE".equals(scope) && amount.compareTo(enrollments.remainingServiceFee(id)) > 0)
      throw new ApprovalConflict("SERVICE_FEE_REDUCTION_EXCEEDS_REMAINING");
    var prior = enrollments.discounts(id);
    if (special
        && !policy.terms().allowSpecialStack()
        && (prior.manual().signum() > 0
            || prior.standard().signum() > 0
            || prior.special().signum() > 0))
      throw new ApprovalConflict("DISCOUNT_STACKING_NOT_ALLOWED");
    var fee = "SERVICE_FEE".equals(scope) ? amount : BigDecimal.ZERO;
    var product = enrollments.productId(id);
    var gross = e.price();
    var total = e.discount().add(amount).subtract(fee);
    if ("ALL".equals(scope) && total.compareTo(gross) > 0) {
      fee = total.subtract(gross);
      if (fee.compareTo(enrollments.remainingServiceFee(id)) > 0)
        throw new ApprovalConflict("DISCOUNT_EXCEED_RECEIVABLE");
      total = gross;
    }
    if (total.signum() < 0 || total.compareTo(gross) > 0)
      throw new ApprovalConflict("DISCOUNT_EXCEED_RECEIVABLE");
    var net = gross.subtract(total);
    boolean exception = checkPrice(policy.terms(), "PRODUCT", product, gross, net, special);
    var rows = new ArrayList<Map<String, Object>>();
    var prefix = BigDecimal.ZERO;
    var allocated = BigDecimal.ZERO;
    for (var c : e.courses()) {
      prefix = prefix.add(c.amount());
      var cumulative =
          gross.signum() == 0
              ? BigDecimal.ZERO
              : total.multiply(prefix).divide(gross, 2, RoundingMode.HALF_UP);
      var share = cumulative.subtract(allocated);
      allocated = cumulative;
      var remaining = c.amount().subtract(share);
      if (remaining.signum() < 0) throw new ApprovalConflict("DISCOUNT_ALLOCATION_INVALID");
      exception |=
          checkPrice(policy.terms(), "COURSE", c.curriculumId(), c.amount(), remaining, special);
      rows.add(
          Map.of(
              "course",
              c.curriculumId(),
              "gross",
              c.amount(),
              "discount",
              share,
              "net",
              remaining));
    }
    if (!rows.isEmpty() && prefix.compareTo(gross) != 0)
      throw new ApprovalConflict("DISCOUNT_ALLOCATION_INVALID");
    var snapshot = new java.util.HashMap<String, Object>();
    snapshot.put("product", product);
    snapshot.put("policy", policy);
    snapshot.put("exception", exception);
    snapshot.put("net", net);
    snapshot.put("courses", rows);
    snapshot.put("scope", scope);
    return new org.teraschool.enrollment.api.DiscountPricing.Quote(
        fee, JSON.writeValueAsString(snapshot), exception);
  }

  private boolean manualExempt(Record policy, UUID school, UUID id, BigDecimal amount) {
    var t = terms(policy);
    var mode = t == null ? "AMOUNT" : t.mode();
    if ("ALL".equals(mode)) return false;
    var d = enrollments.discounts(id);
    var total = d.manual().add(amount);
    if (!"RATE".equals(mode) && total.compareTo(policy.get("free_below", BigDecimal.class)) > 0)
      return false;
    if ("AMOUNT".equals(mode)) return true;
    var floors = discountRolesForUser(actors.requireIdentityInTransaction().accountId(), school, t);
    var base = enrollments.require(id).price().subtract(d.tuitionPromotion());
    return !floors.isEmpty()
        && base.signum() > 0
        && floors.stream()
            .allMatch(
                floor ->
                    base.subtract(total)
                            .multiply(BigDecimal.valueOf(100))
                            .compareTo(base.multiply(floor))
                        >= 0);
  }

  private String promotionSnapshot(UUID school, UUID promotion, UUID enrollment) {
    var version = enrollments.promotionVersion(school, promotion);
    if (version == null) throw new ApprovalConflict("PROMOTION_REVIEW_REQUIRED");
    return JSON.writeValueAsString(
        Map.of(
            "campaignVersion",
            version,
            "net",
            enrollments.require(enrollment).netAmount(),
            "pricing",
            pricingPolicy(school),
            "courses",
            enrollments.require(enrollment).courses()));
  }

  private record FeeReview(boolean special, boolean fulfilled, boolean thirdParty, String reason) {
    String requiredAction(int index, int size) {
      if (fulfilled && index == 0) return "SERVICE_FEE_BUSINESS_CONFIRM";
      if (index == size - 1)
        return thirdParty ? "SERVICE_FEE_FINANCE_SUPERVISE" : "SERVICE_FEE_FINANCE_APPROVE";
      if (special && index == size - 2) return "SERVICE_FEE_REVIEW";
      return null;
    }
  }

  private FeeReview feeReview(
      CreateApprovalRequest command, UUID id, BigDecimal requested, String reason) {
    var items = enrollments.feeItemIds(id);
    var item = command.refundSubjectId();
    if (item == null && items.size() == 1) item = items.getFirst();
    var fee = item == null ? null : enrollments.feePolicy(id, item);
    var policy = fee == null ? "LEGACY" : fee.policy();
    if ("EXTERNAL".equals(policy))
      throw new ApprovalConflict("SERVICE_FEE_ORIGINAL_BUSINESS_REQUIRED");
    var evidence = command.feeEvidence();
    var proof = evidence == null ? null : text(evidence.reference(), 60, "核实凭证");
    var extra =
        command.additionalConsume() != null
            && !command.additionalConsume().isBlank()
            && amount(command.additionalConsume(), "额外消费", true).signum() > 0;
    var special =
        extra || fee != null && fee.fulfilled() || !Set.of("STANDARD", "LEGACY").contains(policy);
    if (special && reason == null) throw new IllegalArgumentException("需说明项目退费例外原因");
    if (!Set.of("STANDARD", "LEGACY").contains(policy) && proof == null)
      throw new IllegalArgumentException("需填写退回验收、第三方追回或例外凭据");
    var label =
        switch (policy) {
          case "GOODS" -> "实物已验收";
          case "THIRD_PARTY" -> "第三方";
          case "NON_REFUNDABLE" -> "不可退例外";
          case "LEGACY" -> "历史项目";
          default -> "服务费";
        };
    if ("THIRD_PARTY".equals(policy)) {
      var cap = amount(evidence.recoverable(), "实际可追回金额", false);
      if (requested.add(fee.refunded()).compareTo(cap) > 0 || cap.compareTo(fee.amount()) > 0)
        throw new ApprovalConflict("SERVICE_FEE_RECOVERY_LIMIT");
      label += "累计可追回" + money(cap);
    }
    return new FeeReview(
        special,
        fee != null && fee.fulfilled(),
        "THIRD_PARTY".equals(policy),
        text(
            label
                + (extra ? " · 附带消费" : "")
                + (fee != null && fee.fulfilled() ? " · 部分履约" : "")
                + (proof == null ? "" : " · 凭证" + proof)
                + " · "
                + Objects.toString(reason, ""),
            200,
            "退费审批摘要"));
  }

  private String benefitSnapshot(String action, UUID id, UUID subject, String additional) {
    if (!REDUCTIONS.contains(action)
        && !Set.of("REFUND_HOURS", "SERVICE_FEE_REFUND", "ENROLLMENT_DISCOUNT").contains(action))
      return null;
    var e = enrollments.require(id);
    var snapshot = new java.util.HashMap<String, Object>();
    if (REDUCTIONS.contains(action) || "ENROLLMENT_DISCOUNT".equals(action)) {
      snapshot.put("pricing", pricingPolicy(e.schoolId()));
      snapshot.put("product", enrollments.productId(id));
      snapshot.put("price", e.price());
      snapshot.put("serviceFee", e.serviceFee());
      snapshot.put("feeRefunded", e.serviceFeeRefunded());
      snapshot.put("prior", enrollments.discounts(id));
      if (REDUCTIONS.contains(action))
        snapshot.put(
            "items",
            enrollments.feeItemIds(id).stream()
                .sorted()
                .map(item -> java.util.Arrays.asList(item, enrollments.feePolicy(id, item)))
                .toList());
    }
    snapshot.put("discount", e.discount());
    snapshot.put("net", e.netAmount());
    snapshot.put("hours", e.cancelledHours());
    snapshot.put("courses", e.courses());
    if ("SERVICE_FEE_REFUND".equals(action)) {
      var items = enrollments.feeItemIds(id);
      if (items.isEmpty()) items = List.of(id);
      if (subject == null && items.size() == 1) subject = items.getFirst();
      if (subject == null || !items.contains(subject))
        throw new ApprovalConflict("SERVICE_FEE_ITEM_REQUIRED");
      snapshot.put("feePolicy", enrollments.feePolicy(id, subject));
      snapshot.put(
          "additional",
          additional == null || additional.isBlank()
              ? BigDecimal.ZERO
              : amount(additional, "额外消费", true));
    }
    if ("REFUND_HOURS".equals(action)) {
      var courses = e.courses().stream().map(EnrollmentAccess.CourseRef::curriculumId).toList();
      if (subject == null && courses.size() == 1) subject = courses.getFirst();
      if ((subject == null && courses.size() > 1)
          || (subject != null && !courses.isEmpty() && !courses.contains(subject)))
        throw new ApprovalConflict("APPROVAL_MISMATCH");
    }
    snapshot.put("subject", subject);
    return JSON.writeValueAsString(snapshot);
  }

  private void verifySnapshot(
      UUID approval, String action, UUID id, UUID subject, String additional) {
    var saved =
        sql.fetchOne(
            "select benefit_snapshot=?::jsonb matches from approval.request where id=? and action=? and enrollment_id=?",
            benefitSnapshot(action, id, subject, additional),
            approval,
            action,
            id);
    if (saved == null || !Boolean.TRUE.equals(saved.get("matches")))
      throw new ApprovalConflict("APPROVAL_MISMATCH");
  }

  public void verifyRefundSubject(UUID approval, UUID id, UUID subject, String additional) {
    if (approval == null) return;
    var row =
        sql.fetchOne(
            "select action from approval.request where id=? and enrollment_id=?", approval, id);
    if (row == null) throw new ApprovalConflict("APPROVAL_MISMATCH");
    verifySnapshot(approval, row.get("action", String.class), id, subject, additional);
  }
}
