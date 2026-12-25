package org.teraschool.enrollment.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.EnrollmentConflict;
import org.teraschool.enrollment.api.GroupAllocationView;
import org.teraschool.enrollment.api.GroupImpactPreview;
import org.teraschool.enrollment.api.GroupPaymentView;
import org.teraschool.enrollment.api.GroupTrainingCommands;
import org.teraschool.enrollment.api.GroupTrainingQueries;
import org.teraschool.enrollment.api.ReallocateGroupPayment;
import org.teraschool.enrollment.api.RecordGroupPayment;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 团体培训付款与分摊。
 *
 * <p>付款按来源记一次，按累计金额舍入。重算追加版本并保留已消部分，合同核定与退款冻结逐来源追溯。
 */
@Service
class GroupTrainingService
    implements org.teraschool.enrollment.api.GroupReplacement,
        org.teraschool.enrollment.api.GroupRefundAccess,
        GroupTrainingQueries,
        GroupTrainingCommands {
  private static final Set<String> METHODS = Set.of("CASH", "BANK", "OTHER");
  private static final Set<String> ALLOCATION_METHODS =
      Set.of("HEADCOUNT", "HOURS", "AGREED", "CONTRACT");
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final PeriodGate periods;
  private final StudentAccess students;

  GroupTrainingService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      PeriodGate periods,
      StudentAccess students) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.periods = periods;
    this.students = students;
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public List<GroupPaymentView> groupPayments(UUID classId) {
    if (classId == null) throw new IllegalArgumentException("需要班级");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var room = requireClass(classId);
          requireReadable(verified, room.schoolId);
          requireGroupTraining(room);
          return sql.fetch(
                  PAYMENT_SELECT
                      + " where p.class_id=? order by p.occurred_on desc,p.created_at desc,p.id",
                  classId)
              .map(row -> view(row, false));
        });
  }

  @Override
  public List<GroupAllocationView> groupAllocations(UUID paymentId) {
    if (paymentId == null) throw new IllegalArgumentException("需要团体付款单");
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var payment = requirePayment(paymentId);
          var room = requireClass(payment.classId);
          requireReadable(verified, room.schoolId);
          return allocations(paymentId);
        });
  }

  @Override
  public GroupImpactPreview groupImpact(UUID paymentId, String method) {
    if (paymentId == null) throw new IllegalArgumentException("需要团体付款单");
    var allocationMethod = allocationMethod(method);
    var scope = actors.requireResourceScope("ENROLLMENT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("ENROLLMENT");
          var payment = requirePayment(paymentId);
          var room = requireClass(payment.classId);
          requireReadable(verified, room.schoolId);
          return impact(payment, room, allocationMethod);
        });
  }

  // ---------------------------------------------------------------- 写入

  @Override
  public GroupPaymentView recordGroupPayment(UUID classId, RecordGroupPayment command) {
    if (classId == null || command == null) throw new IllegalArgumentException("需要班级和团体付款信息");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var payerName = text(command.payerName(), 120, "付款方");
    var contracting =
        command.contractingParty() == null
            ? payerName
            : text(command.contractingParty(), 120, "签约方");
    var bearer =
        command.costBearer() == null ? payerName : text(command.costBearer(), 120, "费用承担方");
    var amount = money(command.amount(), "团体付款金额");
    var method = method(command.method());
    var occurredOn = date(command.occurredOn());
    var allocationMethod = allocationMethod(command.allocationMethod());
    var fingerprint =
        fingerprint(
            "GROUP_PAYMENT",
            contracting,
            bearer,
            classId,
            payerName,
            amount.toPlainString(),
            method,
            occurredOn.toString(),
            command.receiptId(),
            allocationMethod);
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("FUNDS_RECEIPT");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("FUNDS_RECEIPT");
            var room = requireClass(classId);
            if (!verified.schools().contains(room.schoolId))
              throw new AccessDeniedException("无该学校的团体付款登记权限");
            requireGroupTraining(room);
            var replay =
                previousRequest(verified, command.requestId(), fingerprint, "GROUP_PAYMENT");
            if (replay != null) return view(requirePayment(replay), true);
            if (!schools.require(room.schoolId).active())
              throw new AccessDeniedException("学校已停用，不能登记团体付款");
            periods.requireOpen(room.schoolId, occurredOn);
            if (command.receiptId() != null)
              requireReceipt(room.schoolId, command.receiptId(), amount);
            var paymentId = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.group_training_payment(id,tenant_id,school_id,class_id,payer_name,"
                    + "amount,method,occurred_on,receipt_id,status,request_id,fingerprint,created_by,contracting_party,cost_bearer)"
                    + " values (?,?,?,?,?,?,?,?,?,'CONFIRMED',?,?,?,?,?)",
                paymentId,
                verified.tenantId(),
                room.schoolId,
                classId,
                payerName,
                amount,
                method,
                occurredOn,
                command.receiptId(),
                command.requestId(),
                fingerprint,
                verified.accountId(),
                contracting,
                bearer);
            var members = members(classId);
            if (members.isEmpty()) throw new EnrollmentConflict("GROUP_CLASS_NO_MEMBERS");
            var shares = split(amount, members, allocationMethod);
            for (int i = 0; i < members.size(); i++)
              insertShare(
                  paymentId,
                  members.get(i).enrollmentId,
                  members.get(i).studentId,
                  shares.get(i),
                  allocationMethod,
                  ZERO,
                  verified.accountId());
            rememberRequest(verified, command.requestId(), "GROUP_PAYMENT", paymentId, fingerprint);
            audit(
                verified,
                "GROUP_PAYMENT_RECORDED",
                paymentId,
                room.schoolId,
                room.name + "/" + amount.toPlainString() + "/" + allocationMethod);
            return view(requirePayment(paymentId), true);
          });
    }
  }

  @Override
  public GroupPaymentView reallocateGroupPayment(UUID paymentId, ReallocateGroupPayment command) {
    if (paymentId == null || command == null) throw new IllegalArgumentException("需要团体付款单和分摊方式");
    if (command.requestId() == null) throw new IllegalArgumentException("需要请求号");
    var allocationMethod = allocationMethod(command.allocationMethod());
    var fingerprint =
        fingerprint("GROUP_REALLOCATE", paymentId, allocationMethod, command.previewToken());
    try (var ignored = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("FUNDS_RECEIPT");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("FUNDS_RECEIPT");
            var payment = requirePayment(paymentId);
            var room = requireClass(payment.classId);
            if (!verified.schools().contains(room.schoolId))
              throw new AccessDeniedException("无该学校的团体付款重算权限");
            requireGroupTraining(room);
            if (!"CONFIRMED".equals(payment.status))
              throw new EnrollmentConflict("GROUP_PAYMENT_NOT_CONFIRMED");
            var replay =
                previousRequest(verified, command.requestId(), fingerprint, "GROUP_REALLOCATE");
            if (replay != null) return view(requirePayment(paymentId), true);
            periods.requireOpen(room.schoolId, payment.occurredOn);
            var members = members(payment.classId);
            if (members.isEmpty()) throw new EnrollmentConflict("GROUP_CLASS_NO_MEMBERS");
            requireNoReturns(paymentId);
            var preview = impact(payment, room, allocationMethod);
            if (!preview.previewToken().equals(command.previewToken()))
              throw new EnrollmentConflict("GROUP_PREVIEW_CHANGED");
            sql.execute(
                "update enrollment.group_training_payment set version=version+1,revision=revision+1 where id=?",
                paymentId);
            for (var line : preview.members()) {
              var amount = new BigDecimal(line.nextAmount());
              if (line.left() && amount.signum() == 0) continue;
              insertShare(
                  paymentId,
                  line.enrollmentId(),
                  line.studentId(),
                  amount,
                  allocationMethod,
                  new BigDecimal(line.lockedAmount()),
                  verified.accountId());
            }
            rememberRequest(
                verified, command.requestId(), "GROUP_REALLOCATE", paymentId, fingerprint);
            audit(
                verified,
                "GROUP_PAYMENT_REALLOCATED",
                paymentId,
                room.schoolId,
                "members=" + members.size() + ";method=" + allocationMethod);
            return view(requirePayment(paymentId), true);
          });
    }
  }

  // ---------------------------------------------------------------- 分摊

  // 对累计金额舍入，避免大批小额分摊时末行出现负值。人数法先分人，再在本人各单内分配。
  private static List<BigDecimal> distribute(BigDecimal amount, List<BigDecimal> weights) {
    var total = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    if (total.signum() <= 0) throw new EnrollmentConflict("GROUP_ZERO_WEIGHT");
    var result = new ArrayList<BigDecimal>();
    var prefix = BigDecimal.ZERO;
    var previous = ZERO;
    for (var w : weights) {
      prefix = prefix.add(w);
      var current = amount.multiply(prefix).divide(total, 2, RoundingMode.HALF_UP);
      result.add(current.subtract(previous));
      previous = current;
    }
    return result;
  }

  private List<BigDecimal> split(BigDecimal amount, List<Member> members, String method) {
    if (!"HEADCOUNT".equals(method))
      return distribute(amount, members.stream().map(m -> weight(m, method)).toList());
    var people = new LinkedHashMap<UUID, List<Integer>>();
    for (int i = 0; i < members.size(); i++)
      people.computeIfAbsent(members.get(i).studentId, k -> new ArrayList<>()).add(i);
    var totals = distribute(amount, java.util.Collections.nCopies(people.size(), BigDecimal.ONE));
    var result = new ArrayList<>(java.util.Collections.nCopies(members.size(), ZERO));
    int person = 0;
    for (var indices : people.values()) {
      var parts =
          distribute(
              totals.get(person++), java.util.Collections.nCopies(indices.size(), BigDecimal.ONE));
      for (int i = 0; i < indices.size(); i++) result.set(indices.get(i), parts.get(i));
    }
    return result;
  }

  private static BigDecimal weight(Member member, String allocationMethod) {
    if ("HEADCOUNT".equals(allocationMethod)) return BigDecimal.ONE;
    if ("AGREED".equals(allocationMethod)) return member.hours;
    if ("CONTRACT".equals(allocationMethod)) return member.price;
    var remaining = member.hours.subtract(member.cancelledHours).subtract(member.consumedHours);
    return remaining.signum() > 0 ? remaining : BigDecimal.ZERO;
  }

  private void insertShare(
      UUID payment,
      UUID enrollment,
      UUID student,
      BigDecimal amount,
      String method,
      BigDecimal locked,
      UUID operator) {
    sql.execute(
        """
 insert into enrollment.group_training_allocation(tenant_id,payment_id,class_id,enrollment_id,student_id,amount,method,revision,locked_amount,consumed_base,remaining_base,operator_id)
 select p.tenant_id,p.id,p.class_id,e.id,?,?,?,p.revision,?,
 case when p.revision=0 then 0 else used.hours end,
 greatest(0,e.hours-coalesce((select sum(hours) from enrollment.hours_cancellation where enrollment_id=e.id),0)-case when p.revision=0 then 0 else used.hours end),?
 from enrollment.group_training_payment p join enrollment.enrollment e on e.id=?
 cross join lateral (select coalesce(sum(hours),0) hours from teaching.consumption where enrollment_id=e.id) used
 where p.id=?
 """,
        student,
        amount,
        method,
        locked,
        operator,
        enrollment,
        payment);
  }

  @Override
  public String replacementSnapshot(
      UUID classId, UUID source, UUID target, BigDecimal expected, UUID operator, boolean post) {
    var room = requireClass(classId);
    requireGroupTraining(room);
    var verified = actors.requireActionInTransaction("TEACHING_MAINTAIN");
    if (!verified.accountId().equals(operator) || !verified.schools().contains(room.schoolId))
      throw new AccessDeniedException("无换人授权");
    var rows =
        sql.fetch(
            """
 select a.*,p.occurred_on,coalesce(a.remaining_base,e.hours) base,
 coalesce((select sum(hours) from teaching.consumption where enrollment_id=a.enrollment_id),0) used_hours
 from enrollment.group_training_allocation a join enrollment.group_training_payment p on p.id=a.payment_id and p.revision=a.revision
 join enrollment.enrollment e on e.id=a.enrollment_id
 where p.class_id=? and a.enrollment_id=? and p.status='CONFIRMED'
 order by p.id
 """,
            classId,
            source);
    var total = ZERO;
    var snapshot = new StringBuilder();
    var student =
        sql.fetchOne(
            "select student_id from enrollment.enrollment where id=? and school_id=? and status='ACTIVE'",
            target,
            room.schoolId);
    if (student == null) throw new EnrollmentConflict("GROUP_TARGET_INVALID");
    for (var r : rows) {
      var fixed = fixedAmount(r);
      var amount = r.get("amount", BigDecimal.class).subtract(fixed);
      if (amount.signum() <= 0) continue;
      var payment = r.get("payment_id", UUID.class);
      requireNoReturns(payment);
      var revision = r.get("revision", Long.class);
      periods.requireOpen(room.schoolId, r.get("occurred_on", LocalDate.class));
      total = total.add(amount);
      snapshot.append(payment).append(':').append(revision).append(':').append(amount).append(';');
      if (post) {
        sql.execute(
            "update enrollment.group_training_payment set version=version+1,revision=revision+1 where id=?",
            payment);
        sql.execute(
            """
 insert into enrollment.group_training_allocation(tenant_id,payment_id,class_id,enrollment_id,student_id,amount,method,revision,locked_amount,consumed_base,remaining_base,operator_id)
 select tenant_id,payment_id,class_id,enrollment_id,student_id,amount,method,revision+1,locked_amount,consumed_base,remaining_base,? from enrollment.group_training_allocation
 where payment_id=? and revision=? and enrollment_id<>?
 """,
            operator,
            payment,
            revision,
            source);
        if (fixed.signum() > 0)
          insertShare(
              payment,
              source,
              r.get("student_id", UUID.class),
              fixed,
              r.get("method", String.class),
              fixed,
              operator);
        insertShare(
            payment,
            target,
            student.get("student_id", UUID.class),
            amount,
            r.get("method", String.class),
            ZERO,
            operator);
      }
    }
    if (total.signum() <= 0 || total.compareTo(expected) != 0)
      throw new EnrollmentConflict("GROUP_REPLACEMENT_AMOUNT_MISMATCH");
    return snapshot.toString();
  }

  private static final String RETURN_SQL =
      """
 select a.*,p.receipt_id,p.payer_name,p.cost_bearer,p.method route,coalesce(a.remaining_base,e.hours) base,
 coalesce((select sum(hours) from teaching.consumption where enrollment_id=a.enrollment_id),0) used_hours,
 l.id limit_id,l.maximum,l.evidence,l.reviewer,
 coalesce(t.frozen,0) frozen,coalesce(t.paid,0) paid
 from enrollment.group_training_allocation a join enrollment.group_training_payment p on p.id=a.payment_id and p.revision=a.revision
 join enrollment.enrollment e on e.id=a.enrollment_id and e.school_id=p.school_id
 left join lateral (select * from enrollment.group_return_limit where payment_id=p.id and enrollment_id=e.id and revision=p.revision order by created_at desc,id desc limit 1) l on true
 left join lateral (select sum(amount) filter(where state='ACTIVE') frozen,sum(amount) filter(where state='SETTLED') paid from enrollment.group_return where payment_id=p.id and enrollment_id=e.id) t on true
 where p.class_id=? and a.enrollment_id=? and p.status='CONFIRMED' and (p.receipt_id is null or exists(select 1 from funds.unreversed_receipt r where r.id=p.receipt_id and r.status='CONFIRMED' and r.purpose<>'DEPOSIT'))
 """;

  private static BigDecimal occupied(Record row) {
    return row.get("frozen", BigDecimal.class).add(row.get("paid", BigDecimal.class));
  }

  private static BigDecimal available(Record row) {
    var left = row.get("amount", BigDecimal.class).subtract(fixedAmount(row));
    var maximum = row.get("maximum", BigDecimal.class);
    return (maximum == null ? left : left.min(maximum)).subtract(occupied(row)).max(ZERO);
  }

  private Record currentSource(Payment payment, UUID enrollmentId) {
    var row = sql.fetchOne(RETURN_SQL + " and p.id=?", payment.classId, enrollmentId, payment.id);
    if (row == null) throw new EnrollmentConflict("GROUP_RETURN_SOURCE_INVALID");
    return row;
  }

  @Override
  public void confirmReturnLimit(UUID paymentId, GroupReturnLimit command) {
    var actor = actors.requireAction("RECEIPT_REVIEW");
    var maximum = nonNegative(command.maximum(), "合同累计可退上限");
    var evidence = text(command.evidence(), 180, "合同依据");
    tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var who = actors.requireActionInTransaction("RECEIPT_REVIEW");
          var payment = requirePayment(paymentId);
          if (!who.schools().contains(payment.schoolId)) throw new AccessDeniedException("无合同核定权限");
          var row = currentSource(payment, command.enrollmentId());
          if (maximum.compareTo(occupied(row)) < 0
              || maximum.compareTo(row.get("amount", BigDecimal.class).subtract(fixedAmount(row)))
                  > 0) throw new EnrollmentConflict("GROUP_RETURN_OVER_LIMIT");
          sql.execute(
              "insert into enrollment.group_return_limit(tenant_id,payment_id,enrollment_id,revision,maximum,evidence,reviewer) values (?,?,?,?,?,?,?)",
              who.tenantId(),
              paymentId,
              command.enrollmentId(),
              row.get("revision", Long.class),
              maximum,
              evidence,
              who.accountId());
          return true;
        });
  }

  @Override
  public boolean groupReceipt(UUID receiptId) {
    return sql.fetchOne(
            "select 1 from enrollment.group_training_payment where receipt_id=? and status='CONFIRMED' limit 1",
            receiptId)
        != null;
  }

  @Override
  public Source hold(UUID paymentId, UUID enrollmentId, UUID refundId, BigDecimal amount) {
    var who = actors.requireActionInTransaction("REFUND_APPLY");
    var payment = requirePayment(paymentId);
    if (!who.schools().contains(payment.schoolId)) throw new AccessDeniedException("无该校团培退款权限");
    var row = currentSource(payment, enrollmentId);
    if (row.get("limit_id") == null || who.accountId().equals(row.get("reviewer")))
      throw new EnrollmentConflict("GROUP_LIMIT_REVIEW_REQUIRED");
    if (amount.signum() <= 0 || amount.compareTo(available(row)) > 0)
      throw new EnrollmentConflict("GROUP_RETURN_OVER_LIMIT");
    sql.execute(
        "insert into enrollment.group_return(tenant_id,refund_id,payment_id,enrollment_id,limit_id,amount,state) values (?,?,?,?,?,?,'ACTIVE')",
        who.tenantId(),
        refundId,
        paymentId,
        enrollmentId,
        row.get("limit_id", UUID.class),
        amount);
    return new Source(
        row.get("receipt_id", UUID.class),
        row.get("payer_name", String.class),
        row.get("route", String.class),
        payment.classId);
  }

  @Override
  public void checkGroupHold(UUID refundId) {
    var hold =
        sql.fetchOne(
            "select payment_id,enrollment_id from enrollment.group_return where refund_id=? and state='ACTIVE'",
            refundId);
    if (hold == null) throw new EnrollmentConflict("GROUP_RETURN_NOT_ACTIVE");
    var payment = requirePayment(hold.get("payment_id", UUID.class));
    var row = currentSource(payment, hold.get("enrollment_id", UUID.class));
    if (row.get("maximum") == null
        || occupied(row)
                .compareTo(
                    row.get("maximum", BigDecimal.class)
                        .min(row.get("amount", BigDecimal.class).subtract(fixedAmount(row))))
            > 0) throw new EnrollmentConflict("GROUP_RETURN_OVER_LIMIT");
  }

  @Override
  public void resolveGroupHold(UUID refundId, String status) {
    if (sql.execute(
            "update enrollment.group_return set state=?,resolved_at=current_timestamp where refund_id=? and state='ACTIVE'",
            status,
            refundId)
        != 1) throw new EnrollmentConflict("GROUP_RETURN_NOT_ACTIVE");
  }

  private void requireNoReturns(UUID paymentId) {
    if (sql.fetchOne(
            "select 1 from enrollment.group_return where payment_id=? and state<>'RELEASED' limit 1",
            paymentId)
        != null) throw new EnrollmentConflict("GROUP_RETURN_LOCKED");
  }

  @Override
  public List<GroupReturnSource> groupReturnPreview(
      UUID classId, UUID enrollmentId, String amount) {
    var requested = nonNegative(amount, "拟退金额");
    var actor = actors.requireAction("FUNDS_READ");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var room = requireClass(classId);
          requireGroupTraining(room);
          requireReadable(actors.requireResourceScopeInTransaction("ENROLLMENT"), room.schoolId);
          if (!actors.requireActionInTransaction("FUNDS_READ").schools().contains(room.schoolId))
            throw new AccessDeniedException("无该校退款核对权限");
          var sources =
              sql.fetch(RETURN_SQL + " order by p.occurred_on,p.id", classId, enrollmentId);
          var caps = sources.map(GroupTrainingService::available);
          if (requested.compareTo(caps.stream().reduce(ZERO, BigDecimal::add)) > 0)
            throw new EnrollmentConflict("GROUP_RETURN_OVER_LIMIT");
          var proposed =
              requested.signum() == 0
                  ? java.util.Collections.nCopies(caps.size(), ZERO)
                  : distribute(requested, caps);
          var result = new ArrayList<GroupReturnSource>();
          for (int i = 0; i < sources.size(); i++) {
            var row = sources.get(i);
            result.add(
                new GroupReturnSource(
                    row.get("payment_id", UUID.class),
                    row.get("receipt_id", UUID.class),
                    row.get("payer_name", String.class),
                    row.get("cost_bearer", String.class),
                    row.get("route", String.class),
                    money(caps.get(i)),
                    money(proposed.get(i)),
                    row.get("maximum") == null ? null : money(row.get("maximum", BigDecimal.class)),
                    money(row.get("frozen", BigDecimal.class)),
                    money(row.get("paid", BigDecimal.class)),
                    row.get("evidence", String.class)));
          }
          return result;
        });
  }

  private static BigDecimal fixedAmount(Record row) {
    var prior = row.get("locked_amount", BigDecimal.class);
    var amount = row.get("amount", BigDecimal.class);
    var base = row.get("base", BigDecimal.class);
    var consumed =
        row.get("used_hours", BigDecimal.class)
            .subtract(row.get("consumed_base", BigDecimal.class))
            .max(ZERO);
    return base.signum() == 0
        ? amount
        : prior.add(
            amount
                .subtract(prior)
                .multiply(consumed.min(base))
                .divide(base, 2, RoundingMode.HALF_UP));
  }

  private GroupImpactPreview impact(Payment payment, Room room, String allocationMethod) {
    var members = members(room.id);
    var existing = new LinkedHashMap<UUID, BigDecimal>();
    var existingStudent = new HashMap<UUID, UUID>();
    var locked = new HashMap<UUID, BigDecimal>();
    var pool = payment.amount;
    long revision = 0;
    var snapshot = new StringBuilder();
    for (var row :
        sql.fetch(
            """
 select a.*,coalesce(a.remaining_base,e.hours) base,
 coalesce((select sum(hours) from teaching.consumption where enrollment_id=a.enrollment_id),0) used_hours
 from enrollment.group_training_allocation a join enrollment.group_training_payment p on p.id=a.payment_id and p.revision=a.revision
 join enrollment.enrollment e on e.id=a.enrollment_id where a.payment_id=? order by a.enrollment_id
 """,
            payment.id)) {
      var id = row.get("enrollment_id", UUID.class);
      revision = row.get("revision", Long.class);
      var amount = row.get("amount", BigDecimal.class);
      var consumed = row.get("used_hours", BigDecimal.class);
      var fixed = fixedAmount(row);
      existing.put(id, amount);
      existingStudent.put(id, row.get("student_id", UUID.class));
      locked.put(id, fixed);
      pool = pool.subtract(fixed);
      snapshot.append(id).append(':').append(consumed).append(';');
    }
    var memberById = new HashMap<UUID, Member>();
    for (var member : members) memberById.put(member.enrollmentId, member);
    var shares = members.isEmpty() ? List.<BigDecimal>of() : split(pool, members, allocationMethod);
    var next = new HashMap<UUID, BigDecimal>(locked);
    for (int i = 0; i < members.size(); i++)
      next.merge(members.get(i).enrollmentId, shares.get(i), BigDecimal::add);
    var keys = new LinkedHashSet<UUID>();
    for (var member : members) keys.add(member.enrollmentId);
    keys.addAll(existing.keySet());
    var studentIds = new ArrayList<UUID>();
    for (var member : members) studentIds.add(member.studentId);
    studentIds.addAll(existingStudent.values());
    var names = students.names(studentIds);
    var rows = new ArrayList<GroupImpactPreview.MemberImpact>();
    for (var key : keys) {
      var member = memberById.get(key);
      var current = existing.getOrDefault(key, ZERO);
      var nextAmount = next.getOrDefault(key, ZERO);
      var studentId = member != null ? member.studentId : existingStudent.get(key);
      rows.add(
          new GroupImpactPreview.MemberImpact(
              key,
              studentId,
              names.get(studentId),
              hours(member == null ? BigDecimal.ZERO : weight(member, allocationMethod)),
              money(locked.getOrDefault(key, ZERO)),
              money(current),
              money(nextAmount),
              money(nextAmount.subtract(current)),
              member != null && !existing.containsKey(key),
              member == null));
    }
    return new GroupImpactPreview(
        payment.id,
        room.id,
        allocationMethod,
        allocationLabel(allocationMethod),
        money(payment.amount),
        fingerprint(payment.id, revision, allocationMethod, members, snapshot, rows),
        rows);
  }

  // ---------------------------------------------------------------- 事实读取

  private static final String PAYMENT_SELECT =
      "select p.id,p.school_id,p.class_id,p.payer_name,p.amount,p.method,p.occurred_on,p.receipt_id,"
          + "p.status,p.created_at,p.contracting_party,p.cost_bearer,p.revision,"
          + "coalesce((select sum(a.amount) from enrollment.group_training_allocation a"
          + "   where a.payment_id=p.id and a.revision=p.revision),0) as allocated_amount,"
          + "(select count(distinct a.student_id) from enrollment.group_training_allocation a where a.payment_id=p.id and a.revision=p.revision)"
          + " as member_count from enrollment.group_training_payment p";

  private List<GroupAllocationView> allocations(UUID paymentId) {
    var rows =
        sql.fetch(
            "select a.id,a.payment_id,a.enrollment_id,a.student_id,a.amount,a.method,a.allocated_at"
                + " from enrollment.group_training_allocation a join enrollment.group_training_payment p on p.id=a.payment_id and p.revision=a.revision where a.payment_id=?"
                + " order by a.enrollment_id",
            paymentId);
    var names = students.names(rows.map(row -> row.get("student_id", UUID.class)));
    return rows.map(
        row ->
            new GroupAllocationView(
                row.get("id", UUID.class),
                row.get("payment_id", UUID.class),
                row.get("enrollment_id", UUID.class),
                row.get("student_id", UUID.class),
                names.get(row.get("student_id", UUID.class)),
                money(row.get("amount", BigDecimal.class)),
                row.get("method", String.class),
                allocationLabel(row.get("method", String.class)),
                row.get("allocated_at", OffsetDateTime.class) == null
                    ? null
                    : row.get("allocated_at", OffsetDateTime.class).toInstant().toString()));
  }

  private List<Member> members(UUID classId) {
    return sql.fetch(
            "select ec.enrollment_id,e.student_id,e.hours,e.price,"
                + " coalesce((select sum(c.hours) from enrollment.hours_cancellation c"
                + "   where c.enrollment_id=e.id),0) as cancelled_hours,"
                + " coalesce((select sum(x.hours) from teaching.consumption x"
                + "   where x.enrollment_id=e.id),0) as consumed_hours"
                + " from teaching.enrollment_class ec"
                + " join enrollment.enrollment e on e.id=ec.enrollment_id and e.tenant_id=ec.tenant_id"
                + " where ec.class_id=? and ec.active and e.status='ACTIVE'"
                + " order by ec.enrollment_id",
            classId)
        .map(
            row ->
                new Member(
                    row.get("enrollment_id", UUID.class),
                    row.get("student_id", UUID.class),
                    dec(row.get("hours", BigDecimal.class)),
                    dec(row.get("cancelled_hours", BigDecimal.class)),
                    dec(row.get("consumed_hours", BigDecimal.class)),
                    row.get("price", BigDecimal.class)));
  }

  private GroupPaymentView view(Payment payment, boolean withAllocations) {
    var row = sql.fetchOne(PAYMENT_SELECT + " where p.id=?", payment.id);
    return view(row, withAllocations);
  }

  private GroupPaymentView view(Record row, boolean withAllocations) {
    var amount = row.get("amount", BigDecimal.class);
    var allocated = row.get("allocated_amount", BigDecimal.class);
    var status = row.get("status", String.class);
    return new GroupPaymentView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("payer_name", String.class),
        money(amount),
        row.get("method", String.class),
        methodLabel(row.get("method", String.class)),
        row.get("occurred_on", LocalDate.class) == null
            ? null
            : row.get("occurred_on", LocalDate.class).toString(),
        row.get("receipt_id", UUID.class),
        status,
        "CONFIRMED".equals(status) ? "已确认" : "已作废",
        money(allocated),
        money(amount.subtract(allocated)),
        row.get("member_count", Integer.class) == null ? 0 : row.get("member_count", Integer.class),
        row.get("created_at", OffsetDateTime.class) == null
            ? null
            : row.get("created_at", OffsetDateTime.class).toInstant().toString(),
        row.get("contracting_party", String.class),
        row.get("cost_bearer", String.class),
        row.get("revision", Long.class),
        withAllocations ? allocations(row.get("id", UUID.class)) : List.of());
  }

  private Room requireClass(UUID classId) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,status,group_training from teaching.class where id=?",
            classId);
    if (row == null) throw new AccessDeniedException("班级不存在或不可访问");
    return new Room(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("status", String.class),
        Boolean.TRUE.equals(row.get("group_training", Boolean.class)));
  }

  private static void requireGroupTraining(Room room) {
    if (!room.groupTraining) throw new EnrollmentConflict("GROUP_TRAINING_REQUIRED");
  }

  private Payment requirePayment(UUID paymentId) {
    var row = sql.fetchOne(PAYMENT_SELECT + " where p.id=?", paymentId);
    if (row == null) throw new AccessDeniedException("团体付款单不存在或不可访问");
    return new Payment(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("class_id", UUID.class),
        row.get("amount", BigDecimal.class),
        row.get("occurred_on", LocalDate.class),
        row.get("status", String.class));
  }

  private void requireReceipt(UUID schoolId, UUID receiptId, BigDecimal amount) {
    var exists =
        sql.fetchOne(
            "select 1 from funds.unreversed_receipt where id=? and school_id=? and status='CONFIRMED' and amount=?",
            receiptId,
            schoolId,
            amount);
    if (exists == null) throw new EnrollmentConflict("GROUP_RECEIPT_NOT_FOUND");
    var used =
        sql.fetchOne(
            "select 1 from enrollment.group_training_payment where receipt_id=? and status='CONFIRMED'",
            receiptId);
    if (used != null) throw new EnrollmentConflict("GROUP_RECEIPT_ALREADY_USED");
  }

  // ---------------------------------------------------------------- 幂等与审计

  private UUID previousRequest(Actor actor, UUID requestId, String fingerprint, String kind) {
    var row =
        sql.fetchOne(
            "select kind,fingerprint,resource_id from enrollment.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!kind.equals(row.get("kind", String.class))
        || !fingerprint.equals(row.get("fingerprint", String.class)))
      throw new EnrollmentConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      Actor actor, UUID requestId, String kind, UUID resourceId, String fingerprint) {
    sql.execute(
        "insert into enrollment.creation_request(tenant_id,actor_id,request_id,kind,resource_id,"
            + "fingerprint) values (?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        requestId,
        kind,
        resourceId,
        fingerprint);
  }

  private void audit(Actor actor, String action, UUID resourceId, UUID schoolId, String fields) {
    sql.execute(
        "insert into audit.enrollment_event(tenant_id,actor_id,action,resource_id,school_id,"
            + "changed_fields,trace_id) values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resourceId,
        schoolId,
        fields,
        RequestTrace.id());
  }

  private static void requireReadable(ResourceScope scope, UUID schoolId) {
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的报名读取权限");
  }

  // ---------------------------------------------------------------- 工具

  private static String allocationMethod(String value) {
    if (value == null || value.isBlank()) return "HEADCOUNT";
    var method = value.strip().toUpperCase(java.util.Locale.ROOT);
    if (!ALLOCATION_METHODS.contains(method))
      throw new IllegalArgumentException("请选择人数、约定课时、剩余课时或合同金额");
    return method;
  }

  private static String method(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要付款方式");
    var method = value.strip().toUpperCase(java.util.Locale.ROOT);
    if (!METHODS.contains(method)) throw new IllegalArgumentException("付款方式须为 CASH、BANK 或 OTHER");
    return method;
  }

  private static String methodLabel(String method) {
    return switch (method) {
      case "CASH" -> "现金";
      case "BANK" -> "银行转账";
      default -> "其他";
    };
  }

  private static String allocationLabel(String method) {
    return switch (method) {
      case "HOURS" -> "按剩余课时";
      case "AGREED" -> "按约定课时";
      case "CONTRACT" -> "按合同金额";
      default -> "按人数";
    };
  }

  private static String text(String value, int max, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    var text = value.strip();
    if (text.length() > max) throw new IllegalArgumentException(label + "不能超过" + max + "个字符");
    return text;
  }

  private static BigDecimal money(String value, String label) {
    var amount = nonNegative(value, label);
    if (amount.signum() == 0) throw new IllegalArgumentException(label + "必须大于零");
    return amount;
  }

  private static BigDecimal nonNegative(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      var amount = new BigDecimal(value.strip()).setScale(2, RoundingMode.UNNECESSARY);
      if (amount.signum() < 0) throw new IllegalArgumentException(label + "不能为负数");
      return amount;
    } catch (NumberFormatException | ArithmeticException error) {
      throw new IllegalArgumentException(label + "须为两位小数金额");
    }
  }

  private static LocalDate date(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要发生日期");
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException error) {
      throw new IllegalArgumentException("发生日期格式无效，应为 YYYY-MM-DD");
    }
  }

  private static String fingerprint(Object... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : parts)
        digest.update((part == null ? "" : part.toString()).getBytes(StandardCharsets.UTF_8));
      var bytes = digest.digest();
      var builder = new StringBuilder(bytes.length * 2);
      for (var value : bytes) builder.append(String.format("%02x", value));
      return builder.toString();
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 不可用", error);
    }
  }

  private static BigDecimal dec(BigDecimal value) {
    return value == null ? ZERO : value;
  }

  private static String money(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static String hours(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private record Room(UUID id, UUID schoolId, String name, String status, boolean groupTraining) {}

  private record Payment(
      UUID id,
      UUID schoolId,
      UUID classId,
      BigDecimal amount,
      LocalDate occurredOn,
      String status) {}

  private record Member(
      UUID enrollmentId,
      UUID studentId,
      BigDecimal hours,
      BigDecimal cancelledHours,
      BigDecimal consumedHours,
      BigDecimal price) {}
}
