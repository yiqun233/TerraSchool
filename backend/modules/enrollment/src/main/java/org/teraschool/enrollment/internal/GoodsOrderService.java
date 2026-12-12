package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.GoodsOrderQueries;
import org.teraschool.enrollment.api.GoodsOrders;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.product.api.GoodsAccess;

/**
 * 报名商品明细：加购、按项目收款、按项目退款与商品消费登记审核。
 *
 * <p>商品金额独立于报名净应收与服务费，按"金额 − 已退 − 已消费 − 待审消费"判断可用数量；收款与退款只累加 商品明细自身的已收/已退金额，不动
 * enrollment.charge，因此不并入服务费总额。
 */
@Service
class GoodsOrderService implements GoodsOrders, GoodsOrderQueries {
  private static final String ENROLLMENT_MAINTAIN = "ENROLLMENT_MAINTAIN";
  private static final String REFUND_APPLY = "REFUND_APPLY";
  private static final String EXTRA_MAINTAIN = "EXTRA_CONSUMPTION_MAINTAIN";
  private static final String SERVICE_FEE_REVIEW = "SERVICE_FEE_REVIEW";
  private static final java.util.regex.Pattern MONEY =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final PeriodGate periods;
  private final GoodsAccess goods;

  GoodsOrderService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      PeriodGate periods,
      GoodsAccess goods) {
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.periods = periods;
    this.goods = goods;
  }

  @Override
  public GoodsItemView addItem(UUID enrollmentId, AddGoodsItem command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、商品和请求身份");
    var quantity = command.quantity() == null ? 1 : command.quantity();
    if (quantity < 1 || quantity > 999) throw new IllegalArgumentException("商品数量须在 1 到 999 之间");
    var memo = text(command.memo(), 200, "商品说明");
    var actor = actors.requireAction(ENROLLMENT_MAINTAIN);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(ENROLLMENT_MAINTAIN);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名维护权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            var item = goods.require(command.goodsId());
            if (!item.schoolId().equals(schoolId))
              throw new IllegalArgumentException("商品不属于该报名所在学校");
            if (!item.active()) throw new EnrollmentConflict("GOODS_INACTIVE");
            var digest =
                fingerprint(
                    "GOODS_ITEM",
                    enrollmentId.toString(),
                    command.goodsId().toString(),
                    String.valueOf(quantity),
                    String.valueOf(memo));
            var prior = previousRequest(actor, command.requestId(), digest);
            if (prior != null) return item(prior);
            var id = UUID.randomUUID();
            var amount =
                new BigDecimal(item.unitPrice())
                    .multiply(BigDecimal.valueOf(quantity))
                    .setScale(2, RoundingMode.UNNECESSARY);
            sql.execute(
                "insert into enrollment.goods_item"
                    + "(id,tenant_id,enrollment_id,goods_id,goods_code,name,kind,unit_price,quantity,amount,"
                    + "refundable,refund_note,memo,request_id,fingerprint,created_by)"
                    + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                enrollmentId,
                item.id(),
                item.code(),
                item.name(),
                item.kind(),
                new BigDecimal(item.unitPrice()),
                quantity,
                amount,
                item.refundable(),
                item.refundNote() == null ? "" : item.refundNote(),
                memo == null ? "" : memo,
                command.requestId().toString(),
                digest,
                actor.accountId());
            rememberRequest(actor, command.requestId(), "GOODS_ITEM", id, digest);
            audit(
                actor,
                "GOODS_ITEM_ADDED",
                id,
                schoolId,
                "goods="
                    + item.code()
                    + ",quantity="
                    + quantity
                    + ",amount="
                    + amount.toPlainString());
            return item(id);
          });
    }
  }

  @Override
  public GoodsItemView recordPayment(UUID enrollmentId, RecordGoodsPayment command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、商品明细、金额和请求身份");
    var amount = positiveMoney(command.amount(), "商品收款金额");
    var paidOn = businessDate(command.paidOn(), "收款日期");
    var memo = text(command.memo(), 200, "收款说明");
    var actor = actors.requireAction(ENROLLMENT_MAINTAIN);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(ENROLLMENT_MAINTAIN);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名维护权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var item = requireItemForUpdate(enrollmentId, command.goodsItemId());
            if (!"ACTIVE".equals(item.get("status", String.class)))
              throw new EnrollmentConflict("GOODS_ITEM_CLOSED");
            var paid = item.get("paid_amount", BigDecimal.class);
            var total = item.get("amount", BigDecimal.class);
            if (paid.add(amount).compareTo(total) > 0)
              throw new EnrollmentConflict("GOODS_PAYMENT_EXCEEDS_AMOUNT");
            var digest =
                fingerprint(
                    "GOODS_PAYMENT",
                    enrollmentId.toString(),
                    command.goodsItemId().toString(),
                    amount.toPlainString(),
                    paidOn.toString(),
                    String.valueOf(memo));
            var priorId = previousRequest(actor, command.requestId(), digest);
            if (priorId != null) return item(priorId);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.goods_payment"
                    + "(id,tenant_id,enrollment_id,goods_item_id,amount,paid_on,memo,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                enrollmentId,
                command.goodsItemId(),
                amount,
                paidOn,
                memo == null ? "" : memo,
                actor.accountId(),
                command.requestId().toString(),
                digest);
            sql.execute(
                "update enrollment.goods_item set paid_amount=paid_amount+?,version=version+1 where id=?",
                amount,
                command.goodsItemId());
            rememberRequest(actor, command.requestId(), "GOODS_PAYMENT", id, digest);
            audit(
                actor,
                "GOODS_PAYMENT_RECORDED",
                command.goodsItemId(),
                schoolId,
                "amount=" + amount.toPlainString() + ",date=" + paidOn);
            return item(command.goodsItemId());
          });
    }
  }

  @Override
  public GoodsItemView refundItem(UUID enrollmentId, RefundGoodsItem command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、商品明细、退款金额和请求身份");
    var amount = positiveMoney(command.amount(), "商品退款金额");
    var reason = text(command.reason(), 200, "退款原因");
    if (reason == null) throw new IllegalArgumentException("需要退款原因");
    var refundedOn = businessDate(command.refundedOn(), "退款日期");
    var actor = actors.requireAction(REFUND_APPLY);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(REFUND_APPLY);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的退款权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            var item = requireItemForUpdate(enrollmentId, command.goodsItemId());
            if (!item.get("refundable", Boolean.class))
              throw new EnrollmentConflict("GOODS_NOT_REFUNDABLE");
            var paid = item.get("paid_amount", BigDecimal.class);
            var refunded = item.get("refunded_amount", BigDecimal.class);
            if (amount.compareTo(paid.subtract(refunded)) > 0)
              throw new EnrollmentConflict("GOODS_REFUND_EXCEEDS_PAID");
            periods.requireOpen(schoolId, refundedOn);
            var digest =
                fingerprint(
                    "GOODS_REFUND",
                    enrollmentId.toString(),
                    command.goodsItemId().toString(),
                    amount.toPlainString(),
                    refundedOn.toString(),
                    reason);
            var priorId = previousRequest(actor, command.requestId(), digest);
            if (priorId != null) return item(priorId);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.goods_refund"
                    + "(id,tenant_id,enrollment_id,goods_item_id,amount,refunded_on,reason,created_by,request_id,fingerprint)"
                    + " values (?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                enrollmentId,
                command.goodsItemId(),
                amount,
                refundedOn,
                reason,
                actor.accountId(),
                command.requestId().toString(),
                digest);
            sql.execute(
                "update enrollment.goods_item set refunded_amount=refunded_amount+?,version=version+1 where id=?",
                amount,
                command.goodsItemId());
            rememberRequest(actor, command.requestId(), "GOODS_REFUND", id, digest);
            audit(
                actor,
                "GOODS_REFUNDED",
                command.goodsItemId(),
                schoolId,
                "amount=" + amount.toPlainString() + ",reason=" + reason);
            return item(command.goodsItemId());
          });
    }
  }

  @Override
  public GoodsConsumptionView registerConsumption(
      UUID enrollmentId, GoodsConsumptionRegister command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、商品明细、消费金额和请求身份");
    var amount = positiveMoney(command.amount(), "商品消费金额");
    var consumedOn = businessDate(command.consumedOn(), "消费日期");
    var memo = text(command.memo(), 200, "消费说明");
    var actor = actors.requireAction(EXTRA_MAINTAIN);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(EXTRA_MAINTAIN);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的额外消费维护权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            var item = requireItemForUpdate(enrollmentId, command.goodsItemId());
            if (!"ACTIVE".equals(item.get("status", String.class)))
              throw new EnrollmentConflict("GOODS_ITEM_CLOSED");
            periods.requireOpen(schoolId, consumedOn);
            var digest =
                fingerprint(
                    "GOODS_CONSUMPTION",
                    enrollmentId.toString(),
                    command.goodsItemId().toString(),
                    amount.toPlainString(),
                    consumedOn.toString(),
                    String.valueOf(memo));
            var prior = previousRequest(actor, command.requestId(), digest);
            if (prior != null) return consumption(prior);
            var available = available(item, null);
            if (amount.compareTo(available) > 0)
              throw new EnrollmentConflict("GOODS_CONSUMPTION_EXCEEDS_REMAINING");
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.goods_consumption"
                    + "(id,tenant_id,enrollment_id,goods_item_id,amount,consumed_on,status,memo,created_by,"
                    + "request_id,fingerprint) values (?,?,?,?,?,?,'PENDING',?,?,?,?)",
                id,
                actor.tenantId(),
                enrollmentId,
                command.goodsItemId(),
                amount,
                consumedOn,
                memo,
                actor.accountId(),
                command.requestId().toString(),
                digest);
            rememberRequest(actor, command.requestId(), "GOODS_CONSUMPTION", id, digest);
            audit(
                actor,
                "GOODS_CONSUMPTION_REQUESTED",
                id,
                schoolId,
                "item=" + command.goodsItemId() + ",amount=" + amount.toPlainString());
            return consumption(id);
          });
    }
  }

  @Override
  public GoodsConsumptionView reviewConsumption(UUID id, GoodsConsumptionReview command) {
    if (id == null || command == null || command.decision() == null)
      throw new IllegalArgumentException("需要消费单与审核决定");
    var target = decision(command.decision());
    var reason = text(command.reason(), 200, "审核说明");
    if (reason == null) throw new IllegalArgumentException("需要审核说明");
    var actor = actors.requireAction(SERVICE_FEE_REVIEW);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(SERVICE_FEE_REVIEW);
            var row = requireConsumptionForUpdate(id);
            var schoolId = schoolOfEnrollment(row.get("enrollment_id", UUID.class));
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的服务费审核权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (command.version() != null && command.version() != row.get("version", Long.class))
              throw new EnrollmentConflict("VERSION_CONFLICT");
            var current = row.get("status", String.class);
            if (!"PENDING".equals(current)) {
              if (target.equals(current)
                  && actor.accountId().equals(row.get("reviewed_by", UUID.class))
                  && reason.equals(row.get("review_reason", String.class))) return consumption(id);
              throw new EnrollmentConflict("GOODS_CONSUMPTION_ALREADY_REVIEWED");
            }
            if (actor.accountId().equals(row.get("created_by", UUID.class)))
              throw new AccessDeniedException("登记人不能审核自己提交的消费");
            periods.requireOpen(schoolId, row.get("consumed_on", LocalDate.class));
            if ("APPROVED".equals(target)) {
              var item =
                  sql.fetchOne(
                      "select * from enrollment.goods_item where id=? and enrollment_id=? for update",
                      row.get("goods_item_id", UUID.class),
                      row.get("enrollment_id", UUID.class));
              if (item == null) throw new EnrollmentConflict("GOODS_ITEM_NOT_FOUND");
              var available = available(item, id);
              if (row.get("amount", BigDecimal.class).compareTo(available) > 0)
                throw new EnrollmentConflict("GOODS_CONSUMPTION_EXCEEDS_REMAINING");
              sql.execute(
                  "update enrollment.goods_item set consumed_amount=consumed_amount+?,version=version+1"
                      + " where id=?",
                  row.get("amount", BigDecimal.class),
                  row.get("goods_item_id", UUID.class));
            }
            sql.execute(
                "update enrollment.goods_consumption set status=?,review_reason=?,"
                    + "reviewed_by=?,reviewed_at=clock_timestamp(),version=version+1 where id=? and status='PENDING'",
                target,
                reason,
                actor.accountId(),
                id);
            audit(
                actor,
                "APPROVED".equals(target) ? "GOODS_CONSUMED" : "GOODS_CONSUMPTION_REJECTED",
                id,
                schoolId,
                "item="
                    + row.get("goods_item_id", UUID.class)
                    + ",amount="
                    + row.get("amount", BigDecimal.class).toPlainString());
            return consumption(id);
          });
    }
  }

  @Override
  public List<GoodsItemView> items(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          readableEnrollment(scope, enrollmentId);
          return sql.fetch(
                  "select * from enrollment.goods_item where enrollment_id=? order by created_at",
                  enrollmentId)
              .map(this::itemRow);
        });
  }

  @Override
  public List<GoodsConsumptionView> consumptions(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          readableEnrollment(scope, enrollmentId);
          return sql.fetch(
                  "select * from enrollment.goods_consumption where enrollment_id=?"
                      + " order by consumed_on desc,created_at desc",
                  enrollmentId)
              .map(this::consumptionRow);
        });
  }

  // ---------------------------------------------------------------- 工具

  /** 商品可用金额：金额 − 已退 − 已批消费 − 待审消费（排除指定消费单）。 */
  private BigDecimal available(Record item, UUID excludeConsumption) {
    var itemId = item.get("id", UUID.class);
    var consumed =
        sql.fetchOne(
                "select coalesce(sum(amount),0) from enrollment.goods_consumption"
                    + " where goods_item_id=? and status='APPROVED'",
                itemId)
            .get(0, BigDecimal.class);
    var pending =
        sql.fetchOne(
                "select coalesce(sum(amount),0) from enrollment.goods_consumption"
                    + " where goods_item_id=? and status='PENDING'"
                    + " and (?::uuid is null or id<>?::uuid)",
                itemId,
                excludeConsumption,
                excludeConsumption)
            .get(0, BigDecimal.class);
    return item.get("amount", BigDecimal.class)
        .subtract(item.get("refunded_amount", BigDecimal.class))
        .subtract(consumed)
        .subtract(pending)
        .max(BigDecimal.ZERO);
  }

  private GoodsItemView item(UUID id) {
    var row = sql.fetchOne("select * from enrollment.goods_item where id=?", id);
    if (row == null) throw new IllegalArgumentException("商品明细不存在");
    return itemRow(row);
  }

  private GoodsItemView itemRow(Record row) {
    return new GoodsItemView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("goods_id", UUID.class),
        row.get("goods_code", String.class),
        row.get("name", String.class),
        row.get("kind", String.class),
        money(row.get("unit_price", BigDecimal.class)),
        row.get("quantity", Integer.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("refundable", Boolean.class),
        row.get("refund_note", String.class),
        money(row.get("paid_amount", BigDecimal.class)),
        money(row.get("refunded_amount", BigDecimal.class)),
        money(row.get("consumed_amount", BigDecimal.class)),
        row.get("status", String.class),
        row.get("memo", String.class),
        row.get("version", Long.class));
  }

  private GoodsConsumptionView consumption(UUID id) {
    var row = sql.fetchOne("select * from enrollment.goods_consumption where id=?", id);
    if (row == null) throw new IllegalArgumentException("商品消费单不存在");
    return consumptionRow(row);
  }

  private GoodsConsumptionView consumptionRow(Record row) {
    return new GoodsConsumptionView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("goods_item_id", UUID.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("consumed_on", LocalDate.class).toString(),
        row.get("status", String.class),
        row.get("memo", String.class),
        row.get("review_reason", String.class),
        String.valueOf(row.get("reviewed_by", UUID.class)),
        timestamp(row.get("reviewed_at", java.time.OffsetDateTime.class)),
        row.get("version", Long.class));
  }

  private Record requireEnrollmentForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,status,version from enrollment.enrollment where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    return row;
  }

  private Record requireItemForUpdate(UUID enrollmentId, UUID itemId) {
    if (itemId == null) throw new IllegalArgumentException("需要商品明细");
    var row =
        sql.fetchOne(
            "select * from enrollment.goods_item where id=? and enrollment_id=? for update",
            itemId,
            enrollmentId);
    if (row == null) throw new IllegalArgumentException("商品明细不存在");
    return row;
  }

  private Record requireConsumptionForUpdate(UUID id) {
    var row = sql.fetchOne("select * from enrollment.goods_consumption where id=? for update", id);
    if (row == null) throw new IllegalArgumentException("商品消费单不存在");
    return row;
  }

  private UUID schoolOfEnrollment(UUID enrollmentId) {
    var row = sql.fetchOne("select school_id from enrollment.enrollment where id=?", enrollmentId);
    if (row == null) throw new IllegalArgumentException("报名不存在");
    return row.get("school_id", UUID.class);
  }

  private Record readableEnrollment(ResourceScope scope, UUID enrollmentId) {
    var row =
        sql.fetchOne("select id,school_id from enrollment.enrollment where id=?", enrollmentId);
    if (row == null) throw new IllegalArgumentException("报名不存在");
    if (!scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("无该报名的查看权限");
    return row;
  }

  private UUID previousRequest(Actor actor, UUID requestId, String fingerprint) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint from enrollment.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class)))
      throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      Actor actor, UUID requestId, String kind, UUID resource, String fingerprint) {
    sql.execute(
        "insert into enrollment.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        requestId,
        kind,
        resource,
        fingerprint);
  }

  private String decision(String value) {
    var normalized = value.strip().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "APPROVE", "APPROVED" -> "APPROVED";
      case "REJECT", "REJECTED" -> "REJECTED";
      default -> throw new IllegalArgumentException("审核决定须为 APPROVE 或 REJECT");
    };
  }

  private LocalDate businessDate(String value, String label) {
    if (value == null || value.isBlank())
      return LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private BigDecimal positiveMoney(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    var text = value.strip();
    if (!MONEY.matcher(text).matches()) throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() <= 0) throw new IllegalArgumentException(label + "必须大于零");
    return amount;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.chars().anyMatch(c -> c < 0x20 || c == 0x7f))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private String timestamp(java.time.OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  private void audit(Actor actor, String action, UUID resource, UUID school, String changed) {
    sql.execute(
        "insert into audit.enrollment_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        changed,
        RequestTrace.id());
  }

  private String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(String.join("\u001f", parts).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unsupported) {
      throw new IllegalStateException(unsupported);
    }
  }
}
