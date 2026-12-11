package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.DepositCommands;
import org.teraschool.enrollment.api.DepositQueries;
import org.teraschool.enrollment.api.DepositView;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 独立定金单：先挂客户，抵扣时关联正式报名。
 *
 * <p>到期只用于列表标记与工作台提示，不改变状态、不自动作废；状态只能经抵扣或退款两个显式动作迁移。
 */
@Service
class DepositService implements DepositQueries, DepositCommands {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private static final java.util.regex.Pattern DECIMAL =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final Set<String> STATUS = Set.of("HOLD", "APPLIED", "REFUNDED");
  private static final Set<String> ENROLLMENT_STATUS = Set.of("PENDING_AUDIT", "ACTIVE");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  DepositService(CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public DepositPage list(
      UUID schoolId, String status, String expiringBefore, UUID customerId, int page, int size) {
    if (schoolId == null || page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("学校或分页无效");
    var normalized = status == null || status.isBlank() ? null : status.strip();
    if (normalized != null && !STATUS.contains(normalized))
      throw new IllegalArgumentException("定金状态无效");
    OffsetDateTime deadline = null;
    if (expiringBefore != null && !expiringBefore.isBlank()) {
      var day = businessDate(expiringBefore, "到期日", false);
      // 到期日当天仍然有效：过滤「到期日不晚于给定日期」的单据。
      deadline = day.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime();
    }
    var scope = actors.requireResourceScope("ENROLLMENT");
    var filterDeadline = deadline;
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          requireReadable(verified, schoolId);
          var conditions = new StringBuilder(" where d.school_id=?");
          var bindings = new java.util.ArrayList<Object>();
          bindings.add(schoolId);
          if (normalized != null) {
            conditions.append(" and d.status=?");
            bindings.add(normalized);
          }
          if (filterDeadline != null) {
            conditions.append(" and d.expires_at<?::timestamptz");
            bindings.add(filterDeadline);
          }
          if (customerId != null) {
            conditions.append(" and d.customer_id=?");
            bindings.add(customerId);
          }
          var total =
              sql.fetchOne(
                      "select count(*) as total from admissions.deposit_order d" + conditions,
                      bindings.toArray())
                  .get("total", Long.class);
          var pageBindings = new java.util.ArrayList<>(bindings);
          pageBindings.add(size);
          pageBindings.add((long) page * size);
          var rows =
              sql.fetch(
                  selectDeposit()
                      + conditions
                      + " order by d.created_at desc,d.id limit ? offset ?",
                  pageBindings.toArray());
          return new DepositPage(rows.map(this::view), page, size, total == null ? 0 : total);
        });
  }

  // ---------------------------------------------------------------- 写入

  @Override
  public DepositView create(DepositCreate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command);
    }
  }

  private DepositView createWithTrace(DepositCreate command) {
    if (command == null || command.requestId() == null || command.customerId() == null)
      throw new IllegalArgumentException("需要请求身份与客户");
    var amount = amount(command.amount());
    var method = method(command.method());
    var receiptNo = text(command.receiptNo(), 60, "收据号");
    var note = text(command.note(), 500, "备注");
    var paidAt = businessDate(command.paidAt(), "收款日期", true);
    var expiresAt = businessDate(command.expiresAt(), "到期日", false);
    if (expiresAt != null && expiresAt.isBefore(paidAt))
      throw new IllegalArgumentException("到期日不能早于收款日期");
    var maintain = actors.requireAction("ENROLLMENT_MAINTAIN");
    return tx.execute(
        maintain.tenantId(),
        () -> {
          schools.lockTenant(maintain.tenantId());
          var verified = actors.requireActionInTransaction("ENROLLMENT_MAINTAIN");
          var customer =
              sql.fetchOne(
                  "select id,school_id,name from admissions.customer where id=?",
                  command.customerId());
          if (customer == null) throw new AccessDeniedException("客户不存在或不可访问");
          var schoolId = customer.get("school_id", UUID.class);
          requireMaintainable(verified, schoolId);
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能登记定金");
          var fingerprint =
              fingerprint(
                  command.customerId().toString(),
                  schoolId.toString(),
                  amount.toPlainString(),
                  method,
                  Objects.toString(receiptNo, ""),
                  paidAt.toString(),
                  Objects.toString(expiresAt, ""),
                  Objects.toString(note, ""));
          var previous =
              sql.fetchOne(
                  "select id,fingerprint from admissions.deposit_order where tenant_id=? and request_id=?",
                  verified.tenantId(),
                  command.requestId().toString());
          if (previous != null) {
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
            return view(requireDeposit(previous.get("id", UUID.class)));
          }
          var id = UUID.randomUUID();
          sql.execute(
              "insert into admissions.deposit_order(id,tenant_id,school_id,customer_id,amount,method,"
                  + "receipt_no,paid_at,expires_at,status,note,request_id,fingerprint,version)"
                  + " values (?,?,?,?,?,?,?,?::timestamptz,?::timestamptz,'HOLD',?,?,?,0)",
              id,
              verified.tenantId(),
              schoolId,
              command.customerId(),
              amount,
              method,
              receiptNo,
              paidAt.atStartOfDay(ZONE).toOffsetDateTime(),
              expiresAt == null
                  ? null
                  : expiresAt.atTime(23, 59, 59).atZone(ZONE).toOffsetDateTime(),
              note,
              command.requestId().toString(),
              fingerprint);
          audit(verified, "DEPOSIT_CREATED", id, schoolId, "");
          return view(requireDeposit(id));
        });
  }

  @Override
  public DepositView apply(UUID id, DepositApply command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return applyWithTrace(id, command);
    }
  }

  private DepositView applyWithTrace(UUID id, DepositApply command) {
    if (id == null
        || command == null
        || command.expectedVersion() == null
        || command.enrollmentId() == null) throw new IllegalArgumentException("需要定金单、版本与报名");
    var maintain = actors.requireAction("ENROLLMENT_MAINTAIN");
    return tx.execute(
        maintain.tenantId(),
        () -> {
          schools.lockTenant(maintain.tenantId());
          var verified = actors.requireActionInTransaction("ENROLLMENT_MAINTAIN");
          var row = requireDepositForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          requireMaintainable(verified, schoolId);
          if (!"HOLD".equals(row.get("status", String.class)))
            throw new EnrollmentConflict("DEPOSIT_NOT_HOLD");
          if (!row.get("version", Integer.class).equals(command.expectedVersion()))
            throw new EnrollmentConflict("VERSION_CONFLICT");
          var enrollment =
              sql.fetchOne(
                  "select id,school_id,student_id,status from enrollment.enrollment where id=?",
                  command.enrollmentId());
          if (enrollment == null || !schoolId.equals(enrollment.get("school_id", UUID.class)))
            throw new EnrollmentConflict("DEPOSIT_ENROLLMENT_MISMATCH");
          if (!ENROLLMENT_STATUS.contains(enrollment.get("status", String.class)))
            throw new EnrollmentConflict("DEPOSIT_ENROLLMENT_VOIDED");
          var link =
              sql.fetchOne(
                  "select student_id from admissions.customer_student_link"
                      + " where customer_id=? and school_id=?",
                  row.get("customer_id", UUID.class),
                  schoolId);
          if (link == null) throw new EnrollmentConflict("DEPOSIT_CUSTOMER_NOT_STUDENT");
          if (!link.get("student_id", UUID.class).equals(enrollment.get("student_id", UUID.class)))
            throw new EnrollmentConflict("DEPOSIT_ENROLLMENT_MISMATCH");
          var updated =
              sql.execute(
                  "update admissions.deposit_order set status='APPLIED',enrollment_id=?,"
                      + "version=version+1,updated_at=CURRENT_TIMESTAMP"
                      + " where id=? and version=? and status='HOLD'",
                  command.enrollmentId(),
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
          audit(
              verified, "DEPOSIT_APPLIED", id, schoolId, "enrollmentId=" + command.enrollmentId());
          return view(requireDeposit(id));
        });
  }

  @Override
  public DepositView refund(UUID id, DepositRefund command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return refundWithTrace(id, command);
    }
  }

  private DepositView refundWithTrace(UUID id, DepositRefund command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要定金单和版本");
    var reason = text(command.reason(), 200, "退款原因");
    if (reason == null) throw new IllegalArgumentException("需要退款原因");
    var maintain = actors.requireAction("ENROLLMENT_MAINTAIN");
    return tx.execute(
        maintain.tenantId(),
        () -> {
          schools.lockTenant(maintain.tenantId());
          var verified = actors.requireActionInTransaction("ENROLLMENT_MAINTAIN");
          var row = requireDepositForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          requireMaintainable(verified, schoolId);
          if (!"HOLD".equals(row.get("status", String.class)))
            throw new EnrollmentConflict("DEPOSIT_NOT_HOLD");
          if (!row.get("version", Integer.class).equals(command.expectedVersion()))
            throw new EnrollmentConflict("VERSION_CONFLICT");
          var updated =
              sql.execute(
                  "update admissions.deposit_order set status='REFUNDED',"
                      + "version=version+1,updated_at=CURRENT_TIMESTAMP"
                      + " where id=? and version=? and status='HOLD'",
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new EnrollmentConflict("VERSION_CONFLICT");
          audit(verified, "DEPOSIT_REFUNDED", id, schoolId, "reason=" + reason);
          return view(requireDeposit(id));
        });
  }

  // ---------------------------------------------------------------- 辅助

  private String selectDeposit() {
    return "select d.id,d.school_id,d.customer_id,c.name as customer_name,d.amount,d.method,"
        + "d.receipt_no,d.paid_at,d.expires_at,d.status,d.enrollment_id,e.enrollment_no,"
        + "d.note,d.version,d.created_at,d.updated_at from admissions.deposit_order d"
        + " join admissions.customer c on c.tenant_id=d.tenant_id and c.id=d.customer_id"
        + " left join enrollment.enrollment e on e.tenant_id=d.tenant_id and e.id=d.enrollment_id";
  }

  private Record requireDeposit(UUID id) {
    var row = sql.fetchOne(selectDeposit() + " where d.id=?", id);
    if (row == null) throw new AccessDeniedException("定金单不存在或不可访问");
    return row;
  }

  private Record requireDepositForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,customer_id,status,version from admissions.deposit_order"
                + " where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("定金单不存在或不可访问");
    return row;
  }

  private DepositView view(Record row) {
    var status = row.get("status", String.class);
    var expiresAt = date(row.get("expires_at", OffsetDateTime.class));
    return new DepositView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("customer_id", UUID.class),
        row.get("customer_name", String.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("method", String.class),
        row.get("receipt_no", String.class),
        Objects.toString(date(row.get("paid_at", OffsetDateTime.class)), null),
        Objects.toString(expiresAt, null),
        status,
        row.get("enrollment_id", UUID.class),
        row.get("enrollment_no", String.class),
        row.get("note", String.class),
        row.get("version", Integer.class),
        "HOLD".equals(status) && expiresAt != null && expiresAt.isBefore(LocalDate.now(ZONE)),
        instant(row.get("created_at", OffsetDateTime.class)),
        instant(row.get("updated_at", OffsetDateTime.class)));
  }

  private void requireReadable(ResourceScope scope, UUID schoolId) {
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的报名读取权限");
  }

  private void requireMaintainable(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的报名维护权限");
  }

  private BigDecimal amount(String value) {
    if (value == null || !DECIMAL.matcher(value.strip()).matches())
      throw new IllegalArgumentException("定金金额须为正数且最多两位小数");
    var amount = new BigDecimal(value.strip());
    if (amount.signum() <= 0) throw new IllegalArgumentException("定金金额须为正数且最多两位小数");
    return amount;
  }

  private String method(String value) {
    var method = value == null ? "" : value.strip();
    if (method.isEmpty() || method.length() > 30)
      throw new IllegalArgumentException("收款方式须为 1 到 30 个字符");
    return method;
  }

  private String text(String value, int max, String label) {
    var text = value == null ? "" : value.strip();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException(label + "不超过 " + max + " 个字符");
    return text;
  }

  private LocalDate businessDate(String value, String label, boolean required) {
    if (value == null || value.isBlank()) {
      if (required) throw new IllegalArgumentException("需要" + label);
      return null;
    }
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private String money(BigDecimal value) {
    return value == null
        ? null
        : value.setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString();
  }

  private LocalDate date(OffsetDateTime value) {
    return value == null ? null : value.atZoneSameInstant(ZONE).toLocalDate();
  }

  private String instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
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

  private void audit(Actor actor, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.enrollment_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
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
