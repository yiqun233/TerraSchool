package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.*;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 优惠活动与优惠券。
 *
 * <p>活动只提供规则，优惠金额仍然落到既有的一次性减免事实上：核销时写一条 {@code enrollment.discount} （动作 {@code
 * PROMOTION}）、一条负向应收调整、核销记录与审计，因此应收口径、减免守卫与期间锁校验都 与人工减免共用同一条路径，不另立一套应收。
 *
 * <p>叠加顺序固定为「活动/券 → 人工减免」：活动核销只看核销当时的应收余额，人工减免再看剩余应收， 两者都以 {@code enrollment.charge}
 * 汇总为准；退款不返券，券状态只在核销时变化。
 */
@Service
class PromotionService implements PromotionQueries, PromotionCommands {
  private static final java.util.regex.Pattern DECIMAL =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final Set<String> KINDS = Set.of("PERCENTAGE", "FIXED");
  private static final Set<String> APPLIES_TO = Set.of("TUITION", "SERVICE_FEE", "ALL");
  private static final Set<String> STATUSES = Set.of("DRAFT", "ACTIVE", "DISABLED");
  private static final Set<String> COUPON_STATUSES =
      Set.of("ISSUED", "REDEEMED", "VOID", "EXPIRED");
  private static final BigDecimal HUNDRED = new BigDecimal("100");
  private static final BigDecimal MAX_MONEY = new BigDecimal("999999999999.99");
  private static final int MAX_TOTAL_LIMIT = 100_000;
  private static final int MAX_COUPON_BATCH = 500;
  private static final char[] CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
  private static final SecureRandom RANDOM = new SecureRandom();

  private static final String SELECT =
      "select campaign.id,campaign.school_id,campaign.name,campaign.kind,campaign.percent_off,"
          + "campaign.amount_off,campaign.applies_to,campaign.min_receivable,campaign.valid_from,"
          + "campaign.valid_to,campaign.total_limit,campaign.used_count,campaign.status,"
          + "campaign.version,campaign.created_at,campaign.predecessor,campaign.issue_limit,campaign.reviewed_by,"
          + "(select count(*) from enrollment.promotion_coupon coupon"
          + " where coupon.campaign_id=campaign.id) as coupon_count,"
          + "(select count(*) from enrollment.promotion_coupon coupon"
          + " where coupon.campaign_id=campaign.id and coupon.status='REDEEMED')"
          + " as redeemed_coupon_count"
          + " from enrollment.promotion_campaign campaign";

  private static final String COUPON_SELECT =
      "select coupon.id,coupon.code,coupon.status,coupon.customer_id,coupon.issued_at,"
          + "coupon.redeemed_at,coupon.redeemed_enrollment_id,customer.name as customer_name,"
          + "case when coupon.status='ISSUED' and campaign.valid_to<current_date then 'EXPIRED'"
          + " else coupon.status end as effective_status"
          + " from enrollment.promotion_coupon coupon"
          + " join enrollment.promotion_campaign campaign"
          + " on campaign.tenant_id=coupon.tenant_id and campaign.id=coupon.campaign_id"
          + " left join admissions.customer customer"
          + " on customer.tenant_id=coupon.tenant_id and customer.id=coupon.customer_id";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final org.teraschool.finance.api.PeriodGate periods;
  private final List<DiscountGuard> discountGuards;
  private final PromotionApproval approvals;

  PromotionService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      org.teraschool.finance.api.PeriodGate periods,
      List<DiscountGuard> discountGuards,
      PromotionApproval approvals) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.periods = periods;
    this.discountGuards = List.copyOf(discountGuards);
    this.approvals = approvals;
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public List<PromotionView> list(UUID schoolId, String status) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var filter = status == null || status.isBlank() ? null : status.strip();
    if (filter != null && !STATUSES.contains(filter)) throw new IllegalArgumentException("活动状态无效");
    var reader = actors.requireAction("PROMOTION_READ");
    if (!reader.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的优惠活动读取权限");
    return tx.execute(
        reader.tenantId(),
        () -> {
          schools.lockTenant(reader.tenantId());
          var verified = actors.requireActionInTransaction("PROMOTION_READ");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的优惠活动读取权限");
          var query = new StringBuilder(SELECT);
          query.append(" where campaign.school_id=?");
          var bindings = new ArrayList<Object>();
          bindings.add(schoolId);
          if (filter != null) {
            query.append(" and campaign.status=?");
            bindings.add(filter);
          }
          query.append(" order by campaign.created_at desc,campaign.id");
          return sql.fetch(query.toString(), bindings.toArray()).stream().map(this::view).toList();
        });
  }

  @Override
  public PromotionCapabilities capabilities() {
    var reader = actors.requireAction("PROMOTION_READ");
    if (reader.schools().isEmpty()) return new PromotionCapabilities(List.of());
    return tx.execute(
        reader.tenantId(),
        () -> {
          var names = schools.names(reader.schools());
          var options =
              reader.schools().stream()
                  .filter(names::containsKey)
                  .sorted(
                      Comparator.comparing((UUID key) -> names.get(key)).thenComparing(key -> key))
                  .map(key -> new SchoolOption(key, names.get(key)))
                  .toList();
          return new PromotionCapabilities(options);
        });
  }

  @Override
  public List<CouponView> coupons(UUID promotionId, String status) {
    if (promotionId == null) throw new IllegalArgumentException("需要优惠活动");
    var filter = status == null || status.isBlank() ? null : status.strip();
    if (filter != null && !COUPON_STATUSES.contains(filter))
      throw new IllegalArgumentException("券状态无效");
    var reader = actors.requireAction("PROMOTION_READ");
    return tx.execute(
        reader.tenantId(),
        () -> {
          schools.lockTenant(reader.tenantId());
          var verified = actors.requireActionInTransaction("PROMOTION_READ");
          var campaign = requireReadable(verified, promotionId);
          var query = new StringBuilder(COUPON_SELECT);
          query.append(" where coupon.campaign_id=?");
          var bindings = new ArrayList<Object>();
          bindings.add(campaign.get("id", UUID.class));
          if (filter != null) {
            query.append(
                " and (case when coupon.status='ISSUED' and campaign.valid_to<current_date");
            query.append(" then 'EXPIRED' else coupon.status end)=?");
            bindings.add(filter);
          }
          query.append(" order by coupon.issued_at desc,coupon.code");
          return sql.fetch(query.toString(), bindings.toArray()).stream()
              .map(this::couponView)
              .toList();
        });
  }

  @Override
  public CouponLookup coupon(String code) {
    var value = code == null ? null : code.strip().toUpperCase(Locale.ROOT);
    if (value == null || value.isEmpty()) throw new IllegalArgumentException("需要券码");
    var reader = actors.requireAction("PROMOTION_READ");
    return tx.execute(
        reader.tenantId(),
        () -> {
          schools.lockTenant(reader.tenantId());
          var verified = actors.requireActionInTransaction("PROMOTION_READ");
          var row =
              sql.fetchOne(
                  "select coupon.id,coupon.code,coupon.school_id,coupon.customer_id,"
                      + "customer.name as customer_name,"
                      + "case when coupon.status='ISSUED' and campaign.valid_to<current_date"
                      + " then 'EXPIRED' else coupon.status end as effective_status,"
                      + "campaign.id as campaign_id,campaign.name as campaign_name,campaign.kind,"
                      + "campaign.percent_off,campaign.amount_off,campaign.applies_to,"
                      + "campaign.min_receivable,campaign.valid_from,campaign.valid_to"
                      + " from enrollment.promotion_coupon coupon"
                      + " join enrollment.promotion_campaign campaign"
                      + " on campaign.tenant_id=coupon.tenant_id and campaign.id=coupon.campaign_id"
                      + " left join admissions.customer customer"
                      + " on customer.tenant_id=coupon.tenant_id and customer.id=coupon.customer_id"
                      + " where coupon.code=?",
                  value);
          if (row == null) return null;
          var schoolId = row.get("school_id", UUID.class);
          if (schoolId == null || !verified.schools().contains(schoolId))
            throw new AccessDeniedException("该券不属于可访问的学校");
          return new CouponLookup(
              row.get("campaign_id", UUID.class),
              row.get("campaign_name", String.class),
              row.get("code", String.class),
              row.get("effective_status", String.class),
              row.get("kind", String.class),
              percentText(row.get("percent_off", BigDecimal.class)),
              money(row.get("amount_off", BigDecimal.class)),
              row.get("applies_to", String.class),
              money(row.get("min_receivable", BigDecimal.class)),
              date(row.get("valid_from", LocalDate.class)),
              date(row.get("valid_to", LocalDate.class)),
              row.get("customer_id", UUID.class),
              row.get("customer_name", String.class));
        });
  }

  @Override
  public List<RedemptionView> redemptions(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var reader = actors.requireAction("PROMOTION_READ");
    return tx.execute(
        reader.tenantId(),
        () -> {
          schools.lockTenant(reader.tenantId());
          var verified = actors.requireActionInTransaction("PROMOTION_READ");
          var enrollment =
              sql.fetchOne("select school_id from enrollment.enrollment where id=?", enrollmentId);
          if (enrollment == null
              || !verified.schools().contains(enrollment.get("school_id", UUID.class)))
            throw new AccessDeniedException("报名不存在或不可访问");
          return sql
              .fetch(
                  "select redemption.id,redemption.campaign_id,campaign.name as campaign_name,"
                      + "redemption.coupon_id,coupon.code as coupon_code,redemption.base_amount,"
                      + "redemption.discount_amount,redemption.rule_snapshot,redemption.reason,"
                      + "redemption.created_at"
                      + " from enrollment.promotion_redemption redemption"
                      + " join enrollment.promotion_campaign campaign"
                      + " on campaign.tenant_id=redemption.tenant_id"
                      + " and campaign.id=redemption.campaign_id"
                      + " left join enrollment.promotion_coupon coupon"
                      + " on coupon.tenant_id=redemption.tenant_id and coupon.id=redemption.coupon_id"
                      + " where redemption.enrollment_id=? order by redemption.created_at,redemption.id",
                  enrollmentId)
              .stream()
              .map(
                  row ->
                      new RedemptionView(
                          row.get("id", UUID.class),
                          row.get("campaign_id", UUID.class),
                          row.get("campaign_name", String.class),
                          row.get("coupon_id", UUID.class),
                          row.get("coupon_code", String.class),
                          money(row.get("base_amount", BigDecimal.class)),
                          money(row.get("discount_amount", BigDecimal.class)),
                          row.get("rule_snapshot", String.class),
                          row.get("reason", String.class),
                          instant(row.get("created_at", OffsetDateTime.class))))
              .toList();
        });
  }

  // ---------------------------------------------------------------- 写入

  @Override
  public PromotionView create(PromotionCreate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.requestId() == null || command.schoolId() == null)
        throw new IllegalArgumentException("需要请求身份和学校");
      var name = requiredText(command.name(), 120, "活动名称");
      var kind = kind(command.kind());
      var percent = command.percentOff() == null ? null : percent(command.percentOff());
      var amount = command.amountOff() == null ? null : positiveMoney(command.amountOff(), "优惠金额");
      requireRule(kind, percent, amount);
      var appliesTo = appliesTo(command.appliesTo());
      var minReceivable = nonnegativeMoney(command.minReceivable(), "最低应收门槛");
      if (command.validFrom() == null || command.validTo() == null)
        throw new IllegalArgumentException("需要活动有效期");
      if (command.validTo().isBefore(command.validFrom()))
        throw new IllegalArgumentException("活动结束日期不能早于开始日期");
      var totalLimit = totalLimit(command.totalLimit());
      var actor = actors.requireAction("PROMOTION_MAINTAIN");
      var tenantId = actor.tenantId();
      var accountId = actor.accountId();
      var digest =
          fingerprint(
              tenantId.toString(),
              accountId.toString(),
              "CREATE",
              command.schoolId().toString(),
              name,
              kind,
              Objects.toString(percent, ""),
              Objects.toString(amount, ""),
              appliesTo,
              minReceivable.toPlainString(),
              command.validFrom().toString(),
              command.validTo().toString(),
              Integer.toString(totalLimit));
      return tx.execute(
          tenantId,
          () -> {
            schools.lockTenant(tenantId);
            var verified = actors.requireActionInTransaction("PROMOTION_MAINTAIN");
            var prior = priorRequest(verified, command.requestId(), digest);
            if (prior != null) return view(campaignRow(prior.get("resource_id", UUID.class)));
            if (!verified.schools().contains(command.schoolId()))
              throw new AccessDeniedException("无该学校的优惠活动维护权限");
            if (!schools.require(command.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能新建优惠活动");
            requireUniqueName(tenantId, command.schoolId(), name, null);
            var id = UUID.randomUUID();
            try {
              sql.execute(
                  "insert into enrollment.promotion_campaign(id,tenant_id,school_id,name,kind,"
                      + "percent_off,amount_off,applies_to,min_receivable,valid_from,valid_to,"
                      + "total_limit,used_count,status,created_by) values (?,?,?,?,?,?,?,?,?,?,?,?,0,'DRAFT',?)",
                  id,
                  tenantId,
                  command.schoolId(),
                  name,
                  kind,
                  percent,
                  amount,
                  appliesTo,
                  minReceivable,
                  command.validFrom(),
                  command.validTo(),
                  totalLimit,
                  accountId);
            } catch (RuntimeException conflict) {
              if (uniqueViolation(conflict)) throw new PromotionConflict("PROMOTION_NAME_CONFLICT");
              throw conflict;
            }
            remember(verified, command.requestId(), "CREATE", id, digest);
            audit(
                tenantId,
                accountId,
                "PROMOTION_CREATED",
                id,
                command.schoolId(),
                clip(
                    "{\"name\":\""
                        + escape(name)
                        + "\",\"kind\":\""
                        + kind
                        + "\",\"rule\":\""
                        + ruleText(kind, percent, amount)
                        + "\",\"appliesTo\":\""
                        + appliesTo
                        + "\",\"totalLimit\":"
                        + totalLimit
                        + "}",
                    400));
            return view(campaignRow(id));
          });
    }
  }

  @Override
  public PromotionView update(UUID id, PromotionUpdate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null || command == null || command.requestId() == null)
        throw new IllegalArgumentException("需要活动与请求身份");
      if (command.expectedVersion() != null && command.expectedVersion() < 0)
        throw new IllegalArgumentException("活动版本无效");
      var name = command.name() == null ? null : requiredText(command.name(), 120, "活动名称");
      var kind = command.kind() == null ? null : kind(command.kind());
      var percent = command.percentOff() == null ? null : percent(command.percentOff());
      var amount = command.amountOff() == null ? null : positiveMoney(command.amountOff(), "优惠金额");
      var appliesTo = command.appliesTo() == null ? null : appliesTo(command.appliesTo());
      var minReceivable =
          command.minReceivable() == null
              ? null
              : nonnegativeMoney(command.minReceivable(), "最低应收门槛");
      if (command.validFrom() != null
          && command.validTo() != null
          && command.validTo().isBefore(command.validFrom()))
        throw new IllegalArgumentException("活动结束日期不能早于开始日期");
      if (command.totalLimit() != null) totalLimit(command.totalLimit());
      var status = command.status() == null ? null : status(command.status());
      var actor = actors.requireAction("PROMOTION_MAINTAIN");
      var tenantId = actor.tenantId();
      var accountId = actor.accountId();
      var digest =
          fingerprint(
              tenantId.toString(),
              accountId.toString(),
              "UPDATE",
              id.toString(),
              Objects.toString(command.expectedVersion(), ""),
              Objects.toString(name, ""),
              Objects.toString(kind, ""),
              Objects.toString(percent, ""),
              Objects.toString(amount, ""),
              Objects.toString(appliesTo, ""),
              Objects.toString(minReceivable, ""),
              Objects.toString(command.validFrom(), ""),
              Objects.toString(command.validTo(), ""),
              Objects.toString(command.totalLimit(), ""),
              Objects.toString(status, ""),
              Objects.toString(command.predecessor(), ""),
              Objects.toString(command.issueLimit(), ""));
      return tx.execute(
          tenantId,
          () -> {
            schools.lockTenant(tenantId);
            var verified = actors.requireActionInTransaction("PROMOTION_MAINTAIN");
            sql.execute(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                accountId + ":" + command.requestId());
            var prior = priorRequest(verified, command.requestId(), digest);
            if (prior != null) {
              if (!id.equals(prior.get("resource_id", UUID.class)))
                throw new PromotionConflict("IDEMPOTENCY_MISMATCH");
              return view(campaignRow(id));
            }
            var row = requireCampaignForUpdate(id);
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的优惠活动维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能修改优惠活动");
            if (command.expectedVersion() != null
                && !row.get("version", Integer.class).equals(command.expectedVersion()))
              throw new PromotionConflict("VERSION_CONFLICT");
            var currentKind = row.get("kind", String.class);
            var newKind = kind == null ? currentKind : kind;
            BigDecimal newPercent;
            BigDecimal newAmount;
            if (newKind.equals(currentKind)) {
              if ("PERCENTAGE".equals(newKind) && amount != null)
                throw new IllegalArgumentException("百分比活动不能填固定金额");
              if ("FIXED".equals(newKind) && percent != null)
                throw new IllegalArgumentException("固定额活动不能填折扣比例");
              newPercent = percent != null ? percent : row.get("percent_off", BigDecimal.class);
              newAmount = amount != null ? amount : row.get("amount_off", BigDecimal.class);
            } else {
              newPercent = percent;
              newAmount = amount;
            }
            requireRule(newKind, newPercent, newAmount);
            var newAppliesTo = appliesTo == null ? row.get("applies_to", String.class) : appliesTo;
            var newMinReceivable =
                minReceivable == null ? row.get("min_receivable", BigDecimal.class) : minReceivable;
            var newFrom =
                command.validFrom() == null
                    ? row.get("valid_from", LocalDate.class)
                    : command.validFrom();
            var newTo =
                command.validTo() == null
                    ? row.get("valid_to", LocalDate.class)
                    : command.validTo();
            if (newTo.isBefore(newFrom)) throw new IllegalArgumentException("活动结束日期不能早于开始日期");
            Integer newLimit =
                command.totalLimit() == null
                    ? row.get("total_limit", Integer.class)
                    : command.totalLimit();
            if (newLimit < row.get("used_count", Integer.class))
              throw new PromotionConflict("PROMOTION_LIMIT_BELOW_USED");
            var newStatus = status == null ? row.get("status", String.class) : status;
            var newName = name == null ? row.get("name", String.class) : name;
            var activating = "ACTIVE".equals(newStatus);
            var limit =
                command.issueLimit() == null
                    ? row.get("issue_limit", Integer.class)
                    : command.issueLimit();
            var priorId =
                command.issueLimit() == null && command.predecessor() == null
                    ? row.get("predecessor", UUID.class)
                    : command.predecessor();
            if (limit != null && (limit < 0 || limit > newLimit))
              throw new PromotionConflict("PROMOTION_ISSUE_LIMIT");
            Integer priorVersion = row.get("predecessor_version", Integer.class);
            if (priorId == null) priorVersion = null;
            if (priorId != null && !"DISABLED".equals(newStatus)) {
              var prev = requireCampaign(priorId, true);
              if (priorId.equals(id)
                  || !schoolId.equals(prev.get("school_id"))
                  || !"ACTIVE".equals(prev.get("status"))
                  || prev.get("reviewed_by") == null
                  || prev.get("predecessor") != null)
                throw new PromotionConflict("DISCOUNT_STACKING_NOT_ALLOWED");
              priorVersion = prev.get("version", Integer.class);
            }
            var changed =
                !newName.equals(row.get("name"))
                    || !newKind.equals(currentKind)
                    || !sameMoney(newAmount, row.get("amount_off", BigDecimal.class))
                    || !sameMoney(newPercent, row.get("percent_off", BigDecimal.class))
                    || !newAppliesTo.equals(row.get("applies_to"))
                    || !sameMoney(newMinReceivable, row.get("min_receivable", BigDecimal.class))
                    || !newFrom.equals(row.get("valid_from", LocalDate.class))
                    || !newTo.equals(row.get("valid_to", LocalDate.class))
                    || !newLimit.equals(row.get("total_limit"))
                    || !Objects.equals(priorId, row.get("predecessor"))
                    || !Objects.equals(priorVersion, row.get("predecessor_version"))
                    || !Objects.equals(limit, row.get("issue_limit"));
            if (changed && status == null) {
              activating = false;
              newStatus = "DRAFT";
            }
            if (activating) {
              if (changed || command.expectedVersion() == null)
                throw new PromotionConflict("PROMOTION_SAVE_DRAFT_FIRST");
              if (accountId.equals(row.get("created_by")) || accountId.equals(row.get("edited_by")))
                throw new PromotionConflict("PROMOTION_SELF_REVIEW");
              if (!actors
                  .requireActionInTransaction("APPROVAL_CONFIG_REVIEW")
                  .schools()
                  .contains(schoolId)) throw new AccessDeniedException("需要本校配置复核权限");
            }
            if (changed
                && sql.fetchOne(
                        "select 1 from enrollment.promotion_coupon where campaign_id=? and status='ISSUED' limit 1",
                        id)
                    != null) throw new PromotionConflict("PROMOTION_OUTSTANDING_COUPONS");
            if (!newName.equals(row.get("name", String.class)))
              requireUniqueName(tenantId, schoolId, newName, id);
            try {
              if (sql.execute(
                      "update enrollment.promotion_campaign set name=?,kind=?,percent_off=?,"
                          + "amount_off=?,applies_to=?,min_receivable=?,valid_from=?,valid_to=?,"
                          + "total_limit=?,status=?,edited_by=?,reviewed_by=?,predecessor=?,predecessor_version=?,issue_limit=?,updated_at=CURRENT_TIMESTAMP,version=version+1"
                          + " where id=?",
                      newName,
                      newKind,
                      newPercent,
                      newAmount,
                      newAppliesTo,
                      newMinReceivable,
                      newFrom,
                      newTo,
                      newLimit,
                      newStatus,
                      activating ? row.get("edited_by") : accountId,
                      activating ? accountId : null,
                      priorId,
                      priorVersion,
                      limit,
                      id)
                  != 1) throw new PromotionConflict("PROMOTION_NOT_FOUND");
            } catch (RuntimeException conflict) {
              if (uniqueViolation(conflict)) throw new PromotionConflict("PROMOTION_NAME_CONFLICT");
              throw conflict;
            }
            if (activating)
              sql.execute(
                  "insert into enrollment.promotion_review(tenant_id,campaign_id,version,reviewer,terms) select tenant_id,id,version,reviewed_by,to_jsonb(c) from enrollment.promotion_campaign c where id=?",
                  id);
            remember(verified, command.requestId(), "UPDATE", id, digest);
            audit(
                tenantId,
                accountId,
                "PROMOTION_UPDATED",
                id,
                schoolId,
                clip(
                    "{\"before\":\""
                        + escape(row.get("name", String.class))
                        + "/"
                        + ruleText(
                            currentKind,
                            row.get("percent_off", BigDecimal.class),
                            row.get("amount_off", BigDecimal.class))
                        + "/"
                        + row.get("status", String.class)
                        + "\",\"after\":\""
                        + escape(newName)
                        + "/"
                        + ruleText(newKind, newPercent, newAmount)
                        + "/"
                        + newStatus
                        + "\",\"limit\":"
                        + newLimit
                        + "}",
                    400));
            return view(campaignRow(id));
          });
    }
  }

  @Override
  public IssuedCodes issueCoupons(UUID promotionId, CouponIssue command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (promotionId == null || command == null || command.requestId() == null)
        throw new IllegalArgumentException("需要活动与请求身份");
      var quantity = command.quantity() == null ? 0 : command.quantity();
      if (quantity < 1 || quantity > MAX_COUPON_BATCH)
        throw new IllegalArgumentException("单批券数量须在 1 到 " + MAX_COUPON_BATCH + " 之间");
      var actor = actors.requireAction("PROMOTION_MAINTAIN");
      var tenantId = actor.tenantId();
      var accountId = actor.accountId();
      var digest =
          fingerprint(
              tenantId.toString(),
              accountId.toString(),
              "COUPON_ISSUE",
              promotionId.toString(),
              Integer.toString(quantity),
              Objects.toString(command.customerId(), ""));
      return tx.execute(
          tenantId,
          () -> {
            schools.lockTenant(tenantId);
            var verified = actors.requireActionInTransaction("PROMOTION_MAINTAIN");
            var prior = priorRequest(verified, command.requestId(), digest);
            if (prior != null)
              return new IssuedCodes(
                  sql.fetch(
                          "select code from enrollment.promotion_coupon"
                              + " where tenant_id=? and campaign_id=? and request_id=? order by code",
                          tenantId,
                          promotionId,
                          command.requestId())
                      .map(row -> row.get("code", String.class)));
            var campaign = requireCampaignForUpdate(promotionId);
            var schoolId = campaign.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的优惠活动维护权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能生成优惠券");
            var customerId = command.customerId();
            if (customerId != null) requireCustomer(tenantId, schoolId, customerId);
            if (!"ACTIVE".equals(campaign.get("status")) || campaign.get("reviewed_by") == null)
              throw new PromotionConflict("PROMOTION_REVIEW_REQUIRED");
            var cap = campaign.get("issue_limit", Integer.class);
            if (cap == null) cap = campaign.get("total_limit", Integer.class);
            if (sql.fetchOne(
                            "select count(*) from enrollment.promotion_coupon where campaign_id=?",
                            promotionId)
                        .get(0, Long.class)
                    + quantity
                > cap) throw new PromotionConflict("PROMOTION_ISSUE_LIMIT");
            var codes = new ArrayList<String>(quantity);
            for (int index = 0; index < quantity; index++) {
              var code = newCode();
              try {
                sql.execute(
                    "insert into enrollment.promotion_coupon(id,tenant_id,campaign_id,school_id,code,"
                        + "customer_id,status,issued_by,request_id) values (?,?,?,?,?,?,'ISSUED',?,?)",
                    UUID.randomUUID(),
                    tenantId,
                    promotionId,
                    schoolId,
                    code,
                    customerId,
                    accountId,
                    command.requestId());
              } catch (RuntimeException conflict) {
                if (uniqueViolation(conflict)) throw new PromotionConflict("COUPON_CODE_CONFLICT");
                throw conflict;
              }
              codes.add(code);
            }
            remember(verified, command.requestId(), "COUPON_ISSUE", promotionId, digest);
            audit(
                tenantId,
                accountId,
                "COUPON_ISSUED",
                campaign.get("id", UUID.class),
                schoolId,
                clip(
                    "{\"quantity\":"
                        + quantity
                        + ",\"campaign\":\""
                        + escape(campaign.get("name", String.class))
                        + "\"}",
                    400));
            // 券码随机生成，重放时按码排序返回；首次生成也排序，保证同一请求两次响应顺序一致。
            codes.sort(null);
            return new IssuedCodes(codes);
          });
    }
  }

  @Override
  public RedeemResult redeem(UUID enrollmentId, ApplyPromotion command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (enrollmentId == null || command == null || command.requestId() == null)
        throw new IllegalArgumentException("需要报名与请求身份");
      var reason = requiredText(command.reason(), 200, "核销原因");
      var code =
          command.couponCode() == null || command.couponCode().isBlank()
              ? null
              : command.couponCode().strip().toUpperCase(Locale.ROOT);
      if (code == null && command.promotionId() == null)
        throw new IllegalArgumentException("需要活动或券码");
      var actor = actors.requireAction("PROMOTION_MAINTAIN");
      var tenantId = actor.tenantId();
      var accountId = actor.accountId();
      var digest =
          fingerprint(
              tenantId.toString(),
              accountId.toString(),
              "REDEEM",
              enrollmentId.toString(),
              Objects.toString(command.promotionId(), ""),
              Objects.toString(code, ""),
              reason,
              Objects.toString(command.expectedVersion(), ""));
      return tx.execute(
          tenantId,
          () -> {
            schools.lockTenant(tenantId);
            var verified = actors.requireActionInTransaction("PROMOTION_MAINTAIN");
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的优惠核销权限");
            if (!schools.require(schoolId).active())
              throw new AccessDeniedException("学校已停用，不能核销优惠");
            var prior = priorRequest(verified, command.requestId(), digest);
            if (prior != null)
              return replayRedeem(prior.get("resource_id", UUID.class), enrollmentId);
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new PromotionConflict("ENROLLMENT_NOT_ACTIVE");
            periods.requireOpen(schoolId, LocalDate.now());
            if (command.expectedVersion() != null
                && !enrollment.get("version", Long.class).equals(command.expectedVersion()))
              throw new PromotionConflict("VERSION_CONFLICT");
            if (cancelledHours(enrollmentId).signum() > 0)
              throw new PromotionConflict("DISCOUNT_AFTER_REFUND");
            var plan = plan(tenantId, enrollmentId, enrollment, command.promotionId(), code, true);
            var needsApproval =
                approvals.required(schoolId, enrollmentId, plan.campaignId(), code, plan.amount());
            if (needsApproval) {
              if (command.approvalId() == null)
                throw new PromotionConflict("PROMOTION_APPROVAL_REQUIRED");
              approvals.consume(
                  schoolId,
                  enrollmentId,
                  plan.amount(),
                  plan.campaignId(),
                  code,
                  command.approvalId());
            }
            for (var guard : discountGuards)
              guard.requireAllowed(
                  enrollmentId,
                  schoolId,
                  enrollment.get("student_id", UUID.class),
                  plan.newNetAmount());
            if (sql.execute(
                    "update enrollment.promotion_campaign set used_count=used_count+1,"
                        + "updated_at=CURRENT_TIMESTAMP where id=? and used_count<total_limit",
                    plan.campaignId())
                != 1) throw new PromotionConflict("PROMOTION_EXHAUSTED");
            if (plan.coupon() != null
                && sql.execute(
                        "update enrollment.promotion_coupon set status='REDEEMED',"
                            + "redeemed_at=CURRENT_TIMESTAMP,redeemed_enrollment_id=?,redeemed_by=?"
                            + " where id=? and status='ISSUED'",
                        enrollmentId,
                        accountId,
                        plan.coupon().get("id", UUID.class))
                    != 1) throw new PromotionConflict("COUPON_ALREADY_REDEEMED");
            var campaignName = plan.campaignName();
            var snapshot = plan.snapshot();
            var discountId = UUID.randomUUID();
            var discountVersion =
                sql.fetchOne(
                        "select coalesce(max(version_no),0)+1 from enrollment.discount"
                            + " where enrollment_id=?",
                        enrollmentId)
                    .get(0, Long.class);
            sql.execute(
                "insert into enrollment.discount(id,tenant_id,enrollment_id,amount,reason,created_by,"
                    + "version_no,previous_total,new_total,approval_id,action,service_share,pricing_snapshot)"
                    + " values (?,?,?,?,?,?,?,?,?,?,'PROMOTION',?,?::jsonb)",
                discountId,
                tenantId,
                enrollmentId,
                plan.amount(),
                clip("优惠活动:" + (code == null ? campaignName : code), 200),
                accountId,
                discountVersion,
                plan.outstanding(),
                plan.newNetAmount(),
                needsApproval ? command.approvalId() : null,
                plan.pricing().serviceShare(),
                plan.pricing().snapshot());
            sql.execute(
                "insert into enrollment.charge(tenant_id,enrollment_id,kind,amount,reason)"
                    + " values (?,?,'ADJUSTMENT',?,?)",
                tenantId,
                enrollmentId,
                plan.amount().negate(),
                clip("优惠活动:" + (code == null ? campaignName : code), 200));
            sql.execute(
                "update enrollment.enrollment set version=version+1 where id=?", enrollmentId);
            var redemptionId = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.promotion_redemption(id,tenant_id,campaign_id,coupon_id,"
                    + "enrollment_id,discount_id,base_amount,discount_amount,rule_snapshot,reason,"
                    + "request_id,created_by,campaign_version,authorization_id) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                redemptionId,
                tenantId,
                plan.campaignId(),
                plan.coupon() == null ? null : plan.coupon().get("id", UUID.class),
                enrollmentId,
                discountId,
                plan.base(),
                plan.amount(),
                snapshot,
                reason,
                command.requestId(),
                accountId,
                requireCampaign(plan.campaignId(), false).get("version"),
                needsApproval ? command.approvalId() : null);
            remember(verified, command.requestId(), "REDEEM", redemptionId, digest);
            audit(
                tenantId,
                accountId,
                "PROMOTION_REDEEMED",
                enrollmentId,
                schoolId,
                clip(
                    "{\"before\":\""
                        + plan.outstanding().toPlainString()
                        + "\",\"after\":\""
                        + plan.newNetAmount().toPlainString()
                        + "\",\"coupon\":\""
                        + (code == null ? "" : escape(code))
                        + "\",\"campaign\":\""
                        + escape(campaignName)
                        + "\",\"reason\":\""
                        + escape(reason)
                        + "\"}",
                    400));
            return new RedeemResult(
                code,
                money(plan.amount()),
                money(plan.newNetAmount()),
                snapshot,
                enrollment.get("version", Long.class) + 1);
          });
    }
  }

  @Override
  public PromotionQuote quote(UUID enrollmentId, QuotePromotion command) {
    if (enrollmentId == null || command == null) throw new IllegalArgumentException("需要报名");
    var code =
        command.couponCode() == null || command.couponCode().isBlank()
            ? null
            : command.couponCode().strip().toUpperCase(Locale.ROOT);
    if (code == null && command.promotionId() == null)
      throw new IllegalArgumentException("需要活动或券码");
    var actor = actors.requireAction("PROMOTION_MAINTAIN");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("PROMOTION_MAINTAIN");
          var enrollment = requireEnrollmentForUpdate(enrollmentId);
          var schoolId = enrollment.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的优惠核销权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能核销优惠");
          if (!"ACTIVE".equals(enrollment.get("status", String.class)))
            throw new PromotionConflict("ENROLLMENT_NOT_ACTIVE");
          periods.requireOpen(schoolId, LocalDate.now());
          if (cancelledHours(enrollmentId).signum() > 0)
            throw new PromotionConflict("DISCOUNT_AFTER_REFUND");
          var plan =
              plan(actor.tenantId(), enrollmentId, enrollment, command.promotionId(), code, false);
          return new PromotionQuote(
              command.promotionId(),
              code,
              plan.campaignId(),
              plan.campaignName(),
              money(plan.base()),
              money(plan.amount()),
              money(plan.newNetAmount()),
              plan.snapshot(),
              approvals.required(schoolId, enrollmentId, plan.campaignId(), code, plan.amount()),
              approvals.approvedApprovalId(
                  schoolId, enrollmentId, plan.amount(), plan.campaignId(), code));
        });
  }

  /** 优惠核销计划：校验券、活动、应收与金额边界并算出优惠额；核销与试算共用同一段规则， 差别只在是否锁券与活动行。 */
  private Plan plan(
      UUID tenantId,
      UUID enrollmentId,
      Record enrollment,
      UUID promotionId,
      String code,
      boolean lock) {
    Record coupon = null;
    Record campaign;
    if (code != null) {
      coupon =
          sql.fetchOne(
              "select id,campaign_id,school_id,code,customer_id,status from enrollment.promotion_coupon"
                  + (lock ? " where code=? for update" : " where code=?"),
              code);
      if (coupon == null) throw new PromotionConflict("COUPON_NOT_FOUND");
      if (!enrollment.get("school_id", UUID.class).equals(coupon.get("school_id", UUID.class)))
        throw new PromotionConflict("PROMOTION_SCHOOL_MISMATCH");
      if (promotionId != null && !promotionId.equals(coupon.get("campaign_id", UUID.class)))
        throw new PromotionConflict("COUPON_CAMPAIGN_MISMATCH");
      campaign = requireCampaign(coupon.get("campaign_id", UUID.class), lock);
    } else {
      campaign = requireCampaign(promotionId, lock);
    }
    var campaignId = campaign.get("id", UUID.class);
    var schoolId = enrollment.get("school_id", UUID.class);
    if (!schoolId.equals(campaign.get("school_id", UUID.class)))
      throw new PromotionConflict("PROMOTION_SCHOOL_MISMATCH");
    var today = LocalDate.now();
    if (coupon != null) {
      var stored = coupon.get("status", String.class);
      if ("REDEEMED".equals(stored)) throw new PromotionConflict("COUPON_ALREADY_REDEEMED");
      if ("VOID".equals(stored)) throw new PromotionConflict("COUPON_VOID");
      if (today.isAfter(campaign.get("valid_to", LocalDate.class)))
        throw new PromotionConflict("COUPON_EXPIRED");
      var owner = coupon.get("customer_id", UUID.class);
      if (owner != null)
        requireCouponCustomer(owner, enrollment.get("student_id", UUID.class), schoolId);
    }
    if (!"ACTIVE".equals(campaign.get("status", String.class)))
      throw new PromotionConflict("PROMOTION_NOT_ACTIVE");
    if (today.isBefore(campaign.get("valid_from", LocalDate.class)))
      throw new PromotionConflict("PROMOTION_NOT_STARTED");
    if (today.isAfter(campaign.get("valid_to", LocalDate.class)))
      throw new PromotionConflict("PROMOTION_EXPIRED");
    if (campaign.get("used_count", Integer.class) >= campaign.get("total_limit", Integer.class))
      throw new PromotionConflict("PROMOTION_EXHAUSTED");
    if (sql.fetchExists(
        sql.selectOne()
            .from("enrollment.promotion_redemption")
            .where(
                "tenant_id=? and enrollment_id=? and campaign_id=?",
                tenantId,
                enrollmentId,
                campaignId))) throw new PromotionConflict("PROMOTION_ALREADY_APPLIED");
    var outstanding = netAmount(enrollmentId);
    var threshold = campaign.get("min_receivable", BigDecimal.class);
    if (outstanding.compareTo(threshold) < 0)
      throw new PromotionConflict("PROMOTION_BELOW_MIN_RECEIVABLE");
    var appliesTo = campaign.get("applies_to", String.class);
    var base = baseAmount(appliesTo, outstanding, serviceFeeRemaining(enrollment, enrollmentId));
    if (base.signum() <= 0) throw new PromotionConflict("PROMOTION_NO_RECEIVABLE");
    if (campaign.get("reviewed_by") == null)
      throw new PromotionConflict("PROMOTION_REVIEW_REQUIRED");
    var used =
        sql.fetch(
            "select r.campaign_id,r.campaign_version,r.coupon_id from enrollment.discount d left join enrollment.promotion_redemption r on r.discount_id=d.id where d.enrollment_id=?",
            enrollmentId);
    if (!used.isEmpty()) {
      var first = used.getFirst();
      if (used.size() != 1
          || first.get("coupon_id") != null
          || campaign.get("predecessor") == null
          || !campaign.get("predecessor").equals(first.get("campaign_id"))
          || !Objects.equals(campaign.get("predecessor_version"), first.get("campaign_version")))
        throw new PromotionConflict("DISCOUNT_STACKING_NOT_ALLOWED");
      var previous = requireCampaign(campaign.get("predecessor", UUID.class), lock);
      if (!"ACTIVE".equals(previous.get("status"))
          || !previous.get("version").equals(first.get("campaign_version")))
        throw new PromotionConflict("DISCOUNT_STACKING_NOT_ALLOWED");
    }
    var kind = campaign.get("kind", String.class);
    var percent = campaign.get("percent_off", BigDecimal.class);
    var amountOff = campaign.get("amount_off", BigDecimal.class);
    var amount =
        "PERCENTAGE".equals(kind)
            ? base.multiply(percent).divide(HUNDRED).setScale(2, RoundingMode.HALF_UP)
            : amountOff;
    if (amount.signum() <= 0) throw new PromotionConflict("PROMOTION_AMOUNT_EMPTY");
    if (amount.compareTo(base) > 0) throw new PromotionConflict("PROMOTION_EXCEED_BASE");
    if (amount.compareTo(outstanding) > 0)
      throw new PromotionConflict("PROMOTION_EXCEED_RECEIVABLE");
    var campaignName = campaign.get("name", String.class);
    var snapshot =
        clip(
            "活动:"
                + campaignName
                + "|类型:"
                + kind
                + "|"
                + ruleText(kind, percent, amountOff)
                + "|范围:"
                + appliesTo
                + "|基数:"
                + base.toPlainString()
                + "|优惠:"
                + amount.toPlainString()
                + (code == null ? "" : "|券:" + code),
            300);
    var pricing =
        approvals.priceDiscount(
            enrollment.get("school_id", UUID.class), enrollmentId, "PROMOTION", appliesTo, amount);
    return new Plan(
        pricing,
        coupon,
        campaignName,
        campaignId,
        outstanding,
        base,
        amount,
        outstanding.subtract(amount),
        snapshot);
  }

  private record Plan(
      org.teraschool.enrollment.api.DiscountPricing.Quote pricing,
      Record coupon,
      String campaignName,
      UUID campaignId,
      BigDecimal outstanding,
      BigDecimal base,
      BigDecimal amount,
      BigDecimal newNetAmount,
      String snapshot) {}

  /** 试算不锁行，核销锁行；核销仍会在写入前重跑一遍同一计划。 */
  private Record requireCampaign(UUID id, boolean lock) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,kind,percent_off,amount_off,applies_to,min_receivable,"
                + "valid_from,valid_to,total_limit,used_count,status,version,created_by,edited_by,reviewed_by,predecessor,predecessor_version,issue_limit"
                + " from enrollment.promotion_campaign where id=?"
                + (lock ? " for update" : ""),
            id);
    if (row == null) throw new PromotionConflict("PROMOTION_NOT_FOUND");
    return row;
  }

  // ---------------------------------------------------------------- 视图与辅助

  private PromotionView view(Record row) {
    return new PromotionView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("kind", String.class),
        percentText(row.get("percent_off", BigDecimal.class)),
        money(row.get("amount_off", BigDecimal.class)),
        row.get("applies_to", String.class),
        money(row.get("min_receivable", BigDecimal.class)),
        date(row.get("valid_from", LocalDate.class)),
        date(row.get("valid_to", LocalDate.class)),
        row.get("total_limit", Integer.class),
        row.get("used_count", Integer.class),
        row.get("coupon_count", Long.class) == null ? 0L : row.get("coupon_count", Long.class),
        row.get("redeemed_coupon_count", Long.class) == null
            ? 0L
            : row.get("redeemed_coupon_count", Long.class),
        row.get("status", String.class),
        row.get("version", Integer.class),
        instant(row.get("created_at", OffsetDateTime.class)),
        row.get("predecessor", UUID.class),
        row.get("issue_limit", Integer.class),
        row.get("reviewed_by") != null);
  }

  private CouponView couponView(Record row) {
    return new CouponView(
        row.get("id", UUID.class),
        row.get("code", String.class),
        row.get("effective_status", String.class),
        row.get("customer_id", UUID.class),
        row.get("customer_name", String.class),
        instant(row.get("issued_at", OffsetDateTime.class)),
        instant(row.get("redeemed_at", OffsetDateTime.class)),
        row.get("redeemed_enrollment_id", UUID.class));
  }

  private Record requireReadable(Actor actor, UUID id) {
    var row = campaignRow(id);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("优惠活动不存在或不可访问");
    return row;
  }

  private Record campaignRow(UUID id) {
    return sql.fetchOne(SELECT + " where campaign.id=?", id);
  }

  private static boolean sameMoney(BigDecimal a, BigDecimal b) {
    return a == null ? b == null : b != null && a.compareTo(b) == 0;
  }

  private Record requireCampaignForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,kind,percent_off,amount_off,applies_to,min_receivable,"
                + "valid_from,valid_to,total_limit,used_count,status,version,created_by,edited_by,reviewed_by,predecessor,predecessor_version,issue_limit"
                + " from enrollment.promotion_campaign where id=? for update",
            id);
    if (row == null) throw new PromotionConflict("PROMOTION_NOT_FOUND");
    return row;
  }

  private Record requireEnrollmentForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,student_id,status,version,price,hours,service_fee"
                + " from enrollment.enrollment where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    return row;
  }

  private void requireUniqueName(UUID tenantId, UUID schoolId, String name, UUID excludeId) {
    var query =
        new StringBuilder(
            "select 1 from enrollment.promotion_campaign where tenant_id=? and school_id=? and name=?");
    var bindings = new ArrayList<Object>();
    bindings.add(tenantId);
    bindings.add(schoolId);
    bindings.add(name);
    if (excludeId != null) {
      query.append(" and id<>?");
      bindings.add(excludeId);
    }
    if (sql.fetchOne(query.toString(), bindings.toArray()) != null)
      throw new PromotionConflict("PROMOTION_NAME_CONFLICT");
  }

  private void requireCustomer(UUID tenantId, UUID schoolId, UUID customerId) {
    if (sql.fetchOne(
            "select 1 from admissions.customer where tenant_id=? and school_id=? and id=?",
            tenantId,
            schoolId,
            customerId)
        == null) throw new PromotionConflict("CUSTOMER_NOT_FOUND");
  }

  /** 券指定客户时，只有该客户转化的学员能用券；未指定则不限。 */
  private void requireCouponCustomer(UUID customerId, UUID studentId, UUID schoolId) {
    if (sql.fetchOne(
            "select 1 from admissions.customer_student_link"
                + " where customer_id=? and student_id=? and school_id=?",
            customerId,
            studentId,
            schoolId)
        == null) throw new PromotionConflict("COUPON_CUSTOMER_MISMATCH");
  }

  private BigDecimal netAmount(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from enrollment.charge where enrollment_id=?",
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private BigDecimal serviceFeeRemaining(Record enrollment, UUID enrollmentId) {
    var refunded =
        sql.fetchOne(
                "select coalesce(sum(refund.amount),0) as total from enrollment.service_fee_refund refund"
                    + " where refund.enrollment_id=? and not exists (select 1 from"
                    + " enrollment.service_fee_refund_reversal reversal where reversal.refund_id=refund.id)",
                enrollmentId)
            .get("total", BigDecimal.class);
    var reduced =
        sql.fetchOne(
                "select coalesce(sum(coalesce(service_share,case when action='SERVICE_FEE_REDUCTION' then amount else 0 end)),0) as total from enrollment.discount"
                    + " where enrollment_id=?",
                enrollmentId)
            .get("total", BigDecimal.class);
    var fee = enrollment.get("service_fee", BigDecimal.class);
    var left =
        fee.subtract(refunded == null ? BigDecimal.ZERO : refunded)
            .subtract(reduced == null ? BigDecimal.ZERO : reduced);
    return left.signum() < 0 ? BigDecimal.ZERO : left;
  }

  /** 优惠基数：全部=当前应收、学费=应收减服务费剩余、服务费=两者较小值。 */
  private BigDecimal baseAmount(
      String appliesTo, BigDecimal outstanding, BigDecimal serviceFeeLeft) {
    if ("TUITION".equals(appliesTo)) {
      var tuition = outstanding.subtract(serviceFeeLeft);
      return tuition.signum() < 0 ? BigDecimal.ZERO : tuition;
    }
    if ("SERVICE_FEE".equals(appliesTo)) return outstanding.min(serviceFeeLeft);
    return outstanding;
  }

  private BigDecimal cancelledHours(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(hours),0) as total from enrollment.hours_cancellation where enrollment_id=?",
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private Record priorRequest(Actor actor, UUID requestId, String fingerprint) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint from enrollment.promotion_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class)))
      throw new PromotionConflict("IDEMPOTENCY_MISMATCH");
    return row;
  }

  private void remember(
      Actor actor, UUID requestId, String kind, UUID resource, String fingerprint) {
    sql.execute(
        "insert into enrollment.promotion_request(id,tenant_id,actor_id,request_id,kind,resource_id,"
            + "fingerprint) values (?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        actor.tenantId(),
        actor.accountId(),
        requestId,
        kind,
        resource,
        fingerprint);
  }

  private RedeemResult replayRedeem(UUID redemptionId, UUID enrollmentId) {
    var row =
        sql.fetchOne(
            "select redemption.discount_amount,redemption.rule_snapshot,coupon.code"
                + " from enrollment.promotion_redemption redemption"
                + " left join enrollment.promotion_coupon coupon"
                + " on coupon.tenant_id=redemption.tenant_id and coupon.id=redemption.coupon_id"
                + " where redemption.id=?",
            redemptionId);
    if (row == null) throw new PromotionConflict("PROMOTION_NOT_FOUND");
    var version =
        sql.fetchOne("select version from enrollment.enrollment where id=?", enrollmentId)
            .get("version", Long.class);
    return new RedeemResult(
        row.get("code", String.class),
        money(row.get("discount_amount", BigDecimal.class)),
        money(netAmount(enrollmentId)),
        row.get("rule_snapshot", String.class),
        version);
  }

  private void audit(
      UUID tenantId, UUID accountId, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.enrollment_event(tenant_id,actor_id,action,resource_id,school_id,"
            + "changed_fields,trace_id) values (?,?,?,?,?,?,?)",
        tenantId,
        accountId,
        action,
        resource,
        school,
        fields,
        RequestTrace.id());
  }

  private String fingerprint(String... parts) {
    var text = String.join("\u001f", parts);
    try {
      var digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      var hex = new StringBuilder(digest.length * 2);
      for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value));
      return hex.toString();
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("无法计算请求摘要", unavailable);
    }
  }

  private String kind(String value) {
    var kind = value == null ? null : value.strip();
    if (kind == null || !KINDS.contains(kind)) throw new IllegalArgumentException("活动类型须为百分比或固定额");
    return kind;
  }

  private String appliesTo(String value) {
    var appliesTo = value == null || value.isBlank() ? "ALL" : value.strip();
    if (!APPLIES_TO.contains(appliesTo)) throw new IllegalArgumentException("适用收费项无效");
    return appliesTo;
  }

  private String status(String value) {
    var status = value == null ? null : value.strip();
    if (status == null || !STATUSES.contains(status)) throw new IllegalArgumentException("活动状态无效");
    return status;
  }

  private int totalLimit(Integer value) {
    if (value == null || value < 1 || value > MAX_TOTAL_LIMIT)
      throw new IllegalArgumentException("总量上限须在 1 到 " + MAX_TOTAL_LIMIT + " 之间");
    return value;
  }

  private BigDecimal percent(String value) {
    var percent = decimal(value, "折扣比例");
    if (percent.signum() <= 0 || percent.compareTo(HUNDRED) > 0)
      throw new IllegalArgumentException("折扣比例须在 0 到 100 之间");
    return percent;
  }

  private BigDecimal positiveMoney(String value, String label) {
    var amount = decimal(value, label);
    if (amount.signum() <= 0) throw new IllegalArgumentException(label + "必须大于零");
    if (amount.compareTo(MAX_MONEY) > 0) throw new IllegalArgumentException(label + "超出金额上限");
    return amount;
  }

  private BigDecimal nonnegativeMoney(String value, String label) {
    if (value == null || value.isBlank()) return BigDecimal.ZERO.setScale(2);
    var amount = decimal(value, label);
    if (amount.compareTo(MAX_MONEY) > 0) throw new IllegalArgumentException(label + "超出金额上限");
    return amount;
  }

  private BigDecimal decimal(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "必填");
    var text = value.strip();
    if (!DECIMAL.matcher(text).matches())
      throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    return new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
  }

  private void requireRule(String kind, BigDecimal percent, BigDecimal amount) {
    if ("PERCENTAGE".equals(kind)) {
      if (percent == null) throw new IllegalArgumentException("百分比折扣需要填写折扣比例");
      if (amount != null) throw new IllegalArgumentException("百分比活动不能填固定金额");
      return;
    }
    if (amount == null) throw new IllegalArgumentException("固定额活动需要填写优惠金额");
    if (percent != null) throw new IllegalArgumentException("固定额活动不能填折扣比例");
  }

  private String requiredText(String value, int max, String label) {
    var text = value == null ? null : value.strip();
    if (text == null || text.isEmpty()) throw new IllegalArgumentException(label + "必填");
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private String ruleText(String kind, BigDecimal percent, BigDecimal amount) {
    if ("PERCENTAGE".equals(kind))
      return percent == null ? "百分比" : percent.stripTrailingZeros().toPlainString() + "%";
    return amount == null ? "立减" : "立减" + amount.stripTrailingZeros().toPlainString();
  }

  private String newCode() {
    var code = new StringBuilder(12);
    for (int index = 0; index < 12; index++)
      code.append(CODE_ALPHABET[RANDOM.nextInt(CODE_ALPHABET.length)]);
    return code.toString();
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private String percentText(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private String date(LocalDate value) {
    return value == null ? null : value.toString();
  }

  private String instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  private String escape(String value) {
    return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  private String clip(String value, int max) {
    return value.length() <= max ? value : value.substring(0, max);
  }

  private boolean uniqueViolation(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    return false;
  }
}
