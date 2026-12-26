package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.PriceCorrections;
import org.teraschool.finance.api.DifferenceLedger;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 报名原售价纠错：更正课程行原价与整单优惠，差额回记原报名月台账。
 *
 * <p>更正只允许 ACTIVE 报名，且原报名月必须未锁月；差额（新原价 − 旧原价 − 新优惠 + 旧优惠）写入 应收调整并同步 finance.difference_ledger 的
 * PRICE_CORRECTION 来源，留下操作人、原因与前后值。
 */
@Service
class PriceCorrectionService implements PriceCorrections {
  private static final String PRICE_CORRECT = "ENROLLMENT_PRICE_CORRECT";
  private static final java.util.regex.Pattern MONEY =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

  private final DSLContext sql;
  private final TenantTransactions tx;
  private final CurrentActor actors;
  private final SchoolAccess schools;
  private final PeriodGate periods;
  private final org.teraschool.enrollment.api.DiscountApproval approvals;
  private final DifferenceLedger differences;

  PriceCorrectionService(
      DSLContext sql,
      TenantTransactions tx,
      CurrentActor actors,
      SchoolAccess schools,
      PeriodGate periods,
      DifferenceLedger differences,
      @org.springframework.context.annotation.Lazy
          org.teraschool.enrollment.api.DiscountApproval approvals) {
    this.approvals = approvals;
    this.sql = sql;
    this.tx = tx;
    this.actors = actors;
    this.schools = schools;
    this.periods = periods;
    this.differences = differences;
  }

  @Override
  public PriceCorrectionView correct(UUID enrollmentId, CorrectEnrollmentPrice command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、更正金额与请求身份");
    if (command.courseId() == null) throw new IllegalArgumentException("需要更正的报名课程");
    var correctedAmount = nonnegativeMoney(command.correctedAmount(), "更正后课程原价");
    var correctedDiscount =
        command.correctedDiscount() == null || command.correctedDiscount().isBlank()
            ? BigDecimal.ZERO.setScale(2)
            : nonnegativeMoney(command.correctedDiscount(), "更正后优惠");
    var reason = text(command.reason(), 200, "更正原因");
    if (reason == null) throw new IllegalArgumentException("需要更正原因");
    var actor = actors.requireAction(PRICE_CORRECT);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction(PRICE_CORRECT);
            var enrollment = requireEnrollmentForUpdate(enrollmentId);
            var schoolId = enrollment.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId))
              throw new AccessDeniedException("无该学校的报名原售价纠错权限");
            if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用");
            if (!"ACTIVE".equals(enrollment.get("status", String.class)))
              throw new EnrollmentConflict("ENROLLMENT_NOT_ACTIVE");
            if (command.expectedVersion() != null
                && command.expectedVersion() != enrollment.get("version", Long.class))
              throw new EnrollmentConflict("VERSION_CONFLICT");
            var course =
                sql.fetchOne(
                    "select c.id,c.curriculum_id,c.amount,cu.name as curriculum_name"
                        + " from enrollment.enrollment_course c"
                        + " join product.curriculum cu on cu.id=c.curriculum_id"
                        + " where (c.id=? or c.curriculum_id=?) and c.enrollment_id=? for update",
                    command.courseId(),
                    command.courseId(),
                    enrollmentId);
            if (course == null) throw new EnrollmentConflict("ENROLLMENT_COURSE_NOT_FOUND");
            var previousAmount =
                course.get("amount", BigDecimal.class).setScale(2, RoundingMode.UNNECESSARY);
            var previousDiscount = discountAmount(enrollmentId);
            var createdAt = enrollment.get("created_at", OffsetDateTime.class);
            var originalDate = createdAt.atZoneSameInstant(BUSINESS_ZONE).toLocalDate();
            var period = YearMonth.from(originalDate).toString();
            // 跨期锁月：原报名月已锁账时不允许再改原售价，避免回写历史月。
            periods.requireOpen(schoolId, originalDate);
            var digest =
                fingerprint(
                    "PRICE_CORRECTION",
                    enrollmentId.toString(),
                    command.courseId().toString(),
                    correctedAmount.toPlainString(),
                    correctedDiscount.toPlainString(),
                    command.approvalId() == null ? reason : reason + "|" + command.approvalId());
            var prior = previousRequest(actor, command.requestId(), digest);
            if (prior != null) return view(prior);
            var amountDelta = correctedAmount.subtract(previousAmount);
            var discountDelta = correctedDiscount.subtract(previousDiscount);
            var difference = amountDelta.subtract(discountDelta);
            boolean reviewed =
                discountDelta.signum() != 0
                    || amountDelta.signum() < 0
                    || previousDiscount.signum() > 0 && amountDelta.signum() != 0;
            if (reviewed)
              approvals.consumeCorrection(
                  schoolId,
                  enrollmentId,
                  command.approvalId(),
                  course.get("curriculum_id", UUID.class),
                  previousAmount,
                  correctedAmount,
                  correctedDiscount,
                  reason);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.price_correction"
                    + "(id,tenant_id,school_id,enrollment_id,course_id,previous_amount,corrected_amount,"
                    + "previous_discount,corrected_discount,difference_amount,difference_period,reason,"
                    + "corrected_by,request_id,fingerprint,approval_id) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                actor.tenantId(),
                schoolId,
                enrollmentId,
                course.get("id", UUID.class),
                previousAmount,
                correctedAmount,
                previousDiscount,
                correctedDiscount,
                difference,
                period,
                reason,
                actor.accountId(),
                command.requestId().toString(),
                digest,
                reviewed ? command.approvalId() : null);
            sql.execute(
                "update enrollment.enrollment_course set amount=?,version=version+1 where id=?",
                correctedAmount,
                course.get("id", UUID.class));
            if (amountDelta.signum() != 0)
              sql.execute(
                  "update enrollment.enrollment set price=price+?,version=version+1 where id=?",
                  amountDelta,
                  enrollmentId);
            else
              sql.execute(
                  "update enrollment.enrollment set version=version+1 where id=?", enrollmentId);
            if (reviewed)
              approvals.priceDiscount(
                  schoolId, enrollmentId, "PRICE_CORRECTION", "TUITION", BigDecimal.ZERO);
            if (difference.signum() != 0)
              sql.execute(
                  "insert into enrollment.charge(id,tenant_id,enrollment_id,kind,amount,reason)"
                      + " values (?,?,?,'ADJUSTMENT',?,?)",
                  UUID.randomUUID(),
                  actor.tenantId(),
                  enrollmentId,
                  difference,
                  "原售价纠错差额：" + reason);
            rememberRequest(actor, command.requestId(), "PRICE_CORRECTION", id, digest);
            if (difference.signum() != 0)
              differences.record(
                  new DifferenceLedger.RecordDifference(
                      schoolId,
                      "PRICE_CORRECTION",
                      id,
                      enrollmentId,
                      null,
                      period,
                      difference,
                      BigDecimal.ZERO.setScale(2),
                      "报名原售价纠错：" + reason));
            audit(
                actor,
                "PRICE_CORRECTED",
                id,
                schoolId,
                "course="
                    + course.get("id", UUID.class)
                    + ",amount="
                    + previousAmount.toPlainString()
                    + "->"
                    + correctedAmount.toPlainString()
                    + ",discount="
                    + previousDiscount.toPlainString()
                    + "->"
                    + correctedDiscount.toPlainString()
                    + ",difference="
                    + difference.toPlainString());
            return view(id);
          });
    }
  }

  @Override
  public List<PriceCorrectionView> corrections(UUID enrollmentId) {
    if (enrollmentId == null) throw new IllegalArgumentException("需要报名");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var row =
              sql.fetchOne("select school_id from enrollment.enrollment where id=?", enrollmentId);
          if (row == null) throw new IllegalArgumentException("报名不存在");
          if (!scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
            throw new AccessDeniedException("无该报名的查看权限");
          return sql.fetch(
                  "select c.*,cu.name as curriculum_name from enrollment.price_correction c"
                      + " join enrollment.enrollment_course ec on ec.id=c.course_id"
                      + " join product.curriculum cu on cu.id=ec.curriculum_id"
                      + " where c.enrollment_id=? order by c.corrected_at desc",
                  enrollmentId)
              .map(this::rowView);
        });
  }

  // ---------------------------------------------------------------- 工具

  private PriceCorrectionView view(UUID id) {
    var row =
        sql.fetchOne(
            "select c.*,cu.name as curriculum_name from enrollment.price_correction c"
                + " join enrollment.enrollment_course ec on ec.id=c.course_id"
                + " join product.curriculum cu on cu.id=ec.curriculum_id where c.id=?",
            id);
    if (row == null) throw new IllegalArgumentException("原售价更正记录不存在");
    return rowView(row);
  }

  private PriceCorrectionView rowView(Record row) {
    return new PriceCorrectionView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("course_id", UUID.class),
        row.get("curriculum_name", String.class),
        money(row.get("previous_amount", BigDecimal.class)),
        money(row.get("corrected_amount", BigDecimal.class)),
        money(row.get("previous_discount", BigDecimal.class)),
        money(row.get("corrected_discount", BigDecimal.class)),
        money(row.get("difference_amount", BigDecimal.class)),
        row.get("difference_period", String.class),
        row.get("reason", String.class),
        row.get("corrected_by", UUID.class),
        timestamp(row.get("corrected_at", OffsetDateTime.class)));
  }

  private Record requireEnrollmentForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,status,version,created_at from enrollment.enrollment where id=?"
                + " for update",
            id);
    if (row == null) throw new AccessDeniedException("报名不存在或不可访问");
    return row;
  }

  private BigDecimal discountAmount(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select (select coalesce(sum(amount-coalesce(service_share,0)),0) from enrollment.discount where enrollment_id=?)"
                    + " + (select coalesce(sum(corrected_discount-previous_discount),0)"
                    + " from enrollment.price_correction where enrollment_id=?) as total",
                enrollmentId,
                enrollmentId)
            .get("total", java.math.BigDecimal.class);
    return value == null
        ? BigDecimal.ZERO.setScale(2)
        : value.setScale(2, RoundingMode.UNNECESSARY);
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

  private BigDecimal nonnegativeMoney(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    var text = value.strip();
    if (!MONEY.matcher(text).matches()) throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() < 0) throw new IllegalArgumentException(label + "不能为负数");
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

  private String timestamp(OffsetDateTime value) {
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
