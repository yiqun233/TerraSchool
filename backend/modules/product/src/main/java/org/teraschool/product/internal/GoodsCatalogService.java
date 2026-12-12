package org.teraschool.product.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.product.api.CreateGoods;
import org.teraschool.product.api.Goods;
import org.teraschool.product.api.GoodsAccess;
import org.teraschool.product.api.GoodsCommands;
import org.teraschool.product.api.GoodsQueries;
import org.teraschool.product.api.ProductConflict;
import org.teraschool.product.api.UpdateGoods;

/**
 * 独立商品目录：教材等实物与服务类商品，含单价、可退规则与状态。
 *
 * <p>商品不并入服务费总额，报名按项目单独收款与退款；这里的目录只维护可售范围与默认单价。
 */
@Service
public class GoodsCatalogService implements GoodsCommands, GoodsQueries, GoodsAccess {
  private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_]{1,20}");
  private static final Pattern DECIMAL = Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999.99");
  private static final Set<String> KINDS = Set.of("MATERIAL", "SERVICE");
  private static final int MAX_ROWS = 500;
  static final String GOODS_MAINTAIN = "GOODS_MAINTAIN";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  public GoodsCatalogService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<Goods> goods(UUID schoolId) {
    var scope = actors.requireResourceScope("PRODUCT");
    if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的商品目录读取权限");
    return tx.execute(scope.tenantId(), () -> rows(schoolId));
  }

  @Override
  public Goods createGoods(CreateGoods command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command);
    }
  }

  private Goods createWithTrace(CreateGoods command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    var code = code(command.code());
    var name = required(command.name(), 100, "商品名称");
    var kind = kind(command.kind());
    var unitPrice = amount(command.unitPrice(), "商品单价");
    var refundable = command.refundable() == null || command.refundable();
    var refundNote = text(command.refundNote(), 200, "可退说明");
    var memo = text(command.memo(), 200, "商品说明");
    var actor = actors.requireAction(GOODS_MAINTAIN);
    if (!actor.schools().contains(command.schoolId()))
      throw new AccessDeniedException("无该学校的商品维护权限");
    var print =
        fingerprint(
            "GOODS",
            code,
            name,
            kind,
            unitPrice.toPlainString(),
            "" + refundable,
            refundNote,
            memo);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(GOODS_MAINTAIN);
          if (!verified.schools().contains(command.schoolId()))
            throw new AccessDeniedException("无该学校的商品维护权限");
          var school = schools.require(command.schoolId());
          if (!school.active()) throw new AccessDeniedException("学校已停用，不能新增商品");
          var previous = previousRequest(actor, command.requestId(), print, "GOODS");
          if (previous != null) return view(previous, school.name());
          var id = UUID.randomUUID();
          try {
            sql.execute(
                "insert into product.goods(id,tenant_id,school_id,code,name,kind,unit_price,refundable,"
                    + "refund_note,memo) values (?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                command.schoolId(),
                code,
                name,
                kind,
                unitPrice,
                refundable,
                refundNote == null ? "" : refundNote,
                memo == null ? "" : memo);
          } catch (RuntimeException error) {
            if (uniqueViolation(error)) throw new ProductConflict("DUPLICATE_GOODS_CODE");
            throw error;
          }
          rememberRequest(actor, command.requestId(), "GOODS", id, print);
          audit(actor, "GOODS_CREATED", id, command.schoolId(), "");
          return view(id, school.name());
        });
  }

  @Override
  public Goods updateGoods(UUID id, UpdateGoods command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return updateWithTrace(id, command);
    }
  }

  private Goods updateWithTrace(UUID id, UpdateGoods command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要商品和版本");
    var name = required(command.name(), 100, "商品名称");
    var unitPrice = amount(command.unitPrice(), "商品单价");
    var refundNote = text(command.refundNote(), 200, "可退说明");
    var memo = text(command.memo(), 200, "商品说明");
    var actor = actors.requireAction(GOODS_MAINTAIN);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction(GOODS_MAINTAIN);
          var current = requireRow(verified, id);
          var schoolId = current.get("school_id", UUID.class);
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能修改商品");
          if (!current.get("version", Long.class).equals(command.expectedVersion()))
            throw new ProductConflict("VERSION_CONFLICT");
          var refundable =
              command.refundable() == null
                  ? current.get("refundable", Boolean.class)
                  : command.refundable();
          var active =
              command.active() == null ? current.get("active", Boolean.class) : command.active();
          var updated =
              sql.execute(
                  "update product.goods set name=?,unit_price=?,refundable=?,refund_note=?,memo=?,"
                      + "active=?,version=version+1 where id=? and version=?",
                  name,
                  unitPrice,
                  refundable,
                  refundNote == null ? "" : refundNote,
                  memo == null ? "" : memo,
                  active,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new ProductConflict("VERSION_CONFLICT");
          var changed = new LinkedHashSet<String>();
          if (!Objects.equals(current.get("name", String.class), name)) changed.add("name");
          if (current.get("unit_price", BigDecimal.class).compareTo(unitPrice) != 0)
            changed.add("unit_price");
          if (!current.get("refundable", Boolean.class).equals(refundable))
            changed.add("refundable");
          if (!Objects.equals(current.get("refund_note", String.class), refundNote))
            changed.add("refund_note");
          if (!Objects.equals(current.get("memo", String.class), memo)) changed.add("memo");
          if (!current.get("active", Boolean.class).equals(active)) changed.add("active");
          audit(actor, "GOODS_UPDATED", id, schoolId, String.join(",", changed));
          return view(id, schools.require(schoolId).name());
        });
  }

  @Override
  public GoodsRef require(UUID goodsId) {
    if (goodsId == null) throw new IllegalArgumentException("需要商品");
    var row =
        sql.fetchOne(
            "select id,school_id,code,name,kind,unit_price,refundable,refund_note,active"
                + " from product.goods where id=?",
            goodsId);
    if (row == null) throw new IllegalArgumentException("商品不存在或不可访问");
    return new GoodsRef(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("code", String.class),
        row.get("name", String.class),
        row.get("kind", String.class),
        money(row.get("unit_price", BigDecimal.class)),
        row.get("refundable", Boolean.class),
        row.get("refund_note", String.class),
        row.get("active", Boolean.class));
  }

  private List<Goods> rows(UUID schoolId) {
    return sql.fetch(
            "select g.id,g.school_id,g.code,g.name,g.kind,g.unit_price,g.refundable,g.refund_note,"
                + "g.active,g.memo,g.version,u.name as school_name from product.goods g"
                + " join organization.unit u on u.id=g.school_id and u.tenant_id=g.tenant_id"
                + " where g.school_id=? order by g.kind,g.code limit ?",
            schoolId,
            MAX_ROWS)
        .map(
            row ->
                new Goods(
                    row.get("id", UUID.class),
                    row.get("school_id", UUID.class),
                    row.get("school_name", String.class),
                    row.get("code", String.class),
                    row.get("name", String.class),
                    row.get("kind", String.class),
                    money(row.get("unit_price", BigDecimal.class)),
                    row.get("refundable", Boolean.class),
                    row.get("refund_note", String.class),
                    row.get("active", Boolean.class),
                    row.get("memo", String.class),
                    row.get("version", Long.class)));
  }

  private Goods view(UUID id, String schoolName) {
    var row =
        sql.fetchOne(
            "select id,school_id,code,name,kind,unit_price,refundable,refund_note,active,memo,version"
                + " from product.goods where id=?",
            id);
    if (row == null) throw new AccessDeniedException("商品不存在或不可访问");
    return new Goods(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        schoolName,
        row.get("code", String.class),
        row.get("name", String.class),
        row.get("kind", String.class),
        money(row.get("unit_price", BigDecimal.class)),
        row.get("refundable", Boolean.class),
        row.get("refund_note", String.class),
        row.get("active", Boolean.class),
        row.get("memo", String.class),
        row.get("version", Long.class));
  }

  private Record requireRow(Actor actor, UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,code,name,kind,unit_price,refundable,refund_note,active,memo,version"
                + " from product.goods where id=?",
            id);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("商品不存在或不可访问");
    return row;
  }

  private String code(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("商品编码必填");
    var code = value.strip().toUpperCase(Locale.ROOT);
    if (!CODE.matcher(code).matches()) throw new IllegalArgumentException("商品编码须为 1–20 位字母、数字或下划线");
    return code;
  }

  private String kind(String value) {
    if (value == null || !KINDS.contains(value.strip().toUpperCase(Locale.ROOT)))
      throw new IllegalArgumentException("商品类型须为 MATERIAL 或 SERVICE");
    return value.strip().toUpperCase(Locale.ROOT);
  }

  private String required(String value, int max, String label) {
    var text = text(value, max, label);
    if (text == null) throw new IllegalArgumentException(label + "必填");
    return text;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private BigDecimal amount(String value, String label) {
    if (value == null || !DECIMAL.matcher(value.strip()).matches())
      throw new IllegalArgumentException(label + "须为不超过两位小数的非负金额");
    var amount = new BigDecimal(value.strip()).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() < 0 || amount.compareTo(MAX_AMOUNT) > 0)
      throw new IllegalArgumentException(label + "超出允许范围");
    return amount;
  }

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private UUID previousRequest(Actor actor, UUID requestId, String fingerprint, String kind) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint,kind from product.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class))
        || !kind.equals(row.get("kind", String.class)))
      throw new ProductConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      Actor actor, UUID requestId, String kind, UUID resource, String fingerprint) {
    sql.execute(
        "insert into product.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        requestId,
        kind,
        resource,
        fingerprint);
  }

  private boolean uniqueViolation(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    return false;
  }

  private String fingerprint(String kind, String... parts) {
    var text = kind;
    for (var part : parts) text += "\u001f" + String.valueOf(part);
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

  private void audit(Actor actor, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.product_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        fields,
        RequestTrace.id());
  }
}
