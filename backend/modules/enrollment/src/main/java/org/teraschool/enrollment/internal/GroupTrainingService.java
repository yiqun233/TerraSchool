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
 * <p>团体付款是一笔班费而不是某个学员的收款：登记后按人数或课时分摊到当前在场成员报名， 分摊合计必须与付款金额分毫不差，四舍五入的尾差统一落给最后一名成员（按报名号排序）。
 * 成员退出或转入不自动改账，由财务先看影响预览再手工重算；重算整体替换旧明细并留下审计。 已关联收款单的团培付款会在收入报表里从个人收款口径剔除，避免同笔钱被计两次。
 */
@Service
class GroupTrainingService implements GroupTrainingQueries, GroupTrainingCommands {
  private static final Set<String> METHODS = Set.of("CASH", "BANK", "OTHER");
  private static final Set<String> ALLOCATION_METHODS = Set.of("HEADCOUNT", "HOURS");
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
    var amount = money(command.amount(), "团体付款金额");
    var method = method(command.method());
    var occurredOn = date(command.occurredOn());
    var allocationMethod = allocationMethod(command.allocationMethod());
    var fingerprint =
        fingerprint(
            "GROUP_PAYMENT",
            classId,
            payerName,
            amount.toPlainString(),
            method,
            occurredOn.toString(),
            command.receiptId());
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
            if (command.receiptId() != null) requireReceipt(room.schoolId, command.receiptId());
            var paymentId = UUID.randomUUID();
            sql.execute(
                "insert into enrollment.group_training_payment(id,tenant_id,school_id,class_id,payer_name,"
                    + "amount,method,occurred_on,receipt_id,status,request_id,fingerprint,created_by)"
                    + " values (?,?,?,?,?,?,?,?,?,'CONFIRMED',?,?,?)",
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
                verified.accountId());
            var members = members(classId);
            if (members.isEmpty()) throw new EnrollmentConflict("GROUP_CLASS_NO_MEMBERS");
            var shares = split(amount, members, allocationMethod);
            allocateRows(
                verified.tenantId(), paymentId, classId, members, shares, allocationMethod);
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
    var fingerprint = fingerprint("GROUP_REALLOCATE", paymentId, allocationMethod);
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
            var shares = split(payment.amount, members, allocationMethod);
            sql.execute(
                "delete from enrollment.group_training_allocation where payment_id=?", paymentId);
            allocateRows(
                verified.tenantId(), paymentId, payment.classId, members, shares, allocationMethod);
            sql.execute(
                "update enrollment.group_training_payment set version=version+1 where id=?",
                paymentId);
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

  /** 成员分摊份额：前 n−1 名四舍五入两位，最后一名取差额，保证合计等于付款金额。 */
  private List<BigDecimal> split(BigDecimal amount, List<Member> members, String allocationMethod) {
    var weights = new ArrayList<BigDecimal>();
    for (var member : members) weights.add(weight(member, allocationMethod));
    var total = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    if (total.signum() <= 0) {
      // 按课时分摊但所有成员课时已耗尽：退回按人数，避免出现零权重的除零。
      weights.clear();
      for (int i = 0; i < members.size(); i++) weights.add(BigDecimal.ONE);
      total = BigDecimal.valueOf(members.size());
    }
    var result = new ArrayList<BigDecimal>();
    var allocated = ZERO;
    for (int i = 0; i < members.size() - 1; i++) {
      var share = amount.multiply(weights.get(i)).divide(total, 2, RoundingMode.HALF_UP);
      result.add(share);
      allocated = allocated.add(share);
    }
    var last = amount.subtract(allocated);
    if (last.signum() < 0) {
      // 金额极小时四舍五入可能把尾差算成负数：从最大的一笔里扣回，仍保持合计与明细非负。
      int index = 0;
      for (int i = 1; i < result.size(); i++)
        if (result.get(i).compareTo(result.get(index)) > 0) index = i;
      var repaired = result.get(index).add(last);
      if (repaired.signum() < 0) throw new EnrollmentConflict("GROUP_PAYMENT_AMOUNT_TOO_SMALL");
      result.set(index, repaired);
      last = ZERO;
    }
    result.add(last);
    return result;
  }

  private static BigDecimal weight(Member member, String allocationMethod) {
    if ("HEADCOUNT".equals(allocationMethod)) return BigDecimal.ONE;
    var remaining = member.hours.subtract(member.cancelledHours).subtract(member.consumedHours);
    return remaining.signum() > 0 ? remaining : BigDecimal.ZERO;
  }

  private void allocateRows(
      UUID tenantId,
      UUID paymentId,
      UUID classId,
      List<Member> members,
      List<BigDecimal> shares,
      String allocationMethod) {
    for (int i = 0; i < members.size(); i++) {
      var member = members.get(i);
      sql.execute(
          "insert into enrollment.group_training_allocation(id,tenant_id,payment_id,class_id,"
              + "enrollment_id,student_id,amount,method) values (?,?,?,?,?,?,?,?)",
          UUID.randomUUID(),
          tenantId,
          paymentId,
          classId,
          member.enrollmentId,
          member.studentId,
          shares.get(i),
          allocationMethod);
    }
  }

  private GroupImpactPreview impact(Payment payment, Room room, String allocationMethod) {
    var members = members(room.id);
    var existing = new LinkedHashMap<UUID, BigDecimal>();
    var existingStudent = new HashMap<UUID, UUID>();
    for (var row :
        sql.fetch(
            "select enrollment_id,student_id,amount from enrollment.group_training_allocation"
                + " where payment_id=? order by enrollment_id",
            payment.id)) {
      existing.put(row.get("enrollment_id", UUID.class), row.get("amount", BigDecimal.class));
      existingStudent.put(row.get("enrollment_id", UUID.class), row.get("student_id", UUID.class));
    }
    var memberById = new HashMap<UUID, Member>();
    for (var member : members) memberById.put(member.enrollmentId, member);
    var shares =
        members.isEmpty()
            ? List.<BigDecimal>of()
            : split(payment.amount, members, allocationMethod);
    var next = new HashMap<UUID, BigDecimal>();
    for (int i = 0; i < members.size(); i++) next.put(members.get(i).enrollmentId, shares.get(i));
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
        rows);
  }

  // ---------------------------------------------------------------- 事实读取

  private static final String PAYMENT_SELECT =
      "select p.id,p.school_id,p.class_id,p.payer_name,p.amount,p.method,p.occurred_on,p.receipt_id,"
          + "p.status,p.created_at,"
          + "coalesce((select sum(a.amount) from enrollment.group_training_allocation a"
          + "   where a.payment_id=p.id),0) as allocated_amount,"
          + "(select count(*) from enrollment.group_training_allocation a where a.payment_id=p.id)"
          + " as member_count from enrollment.group_training_payment p";

  private List<GroupAllocationView> allocations(UUID paymentId) {
    var rows =
        sql.fetch(
            "select a.id,a.payment_id,a.enrollment_id,a.student_id,a.amount,a.method,a.allocated_at"
                + " from enrollment.group_training_allocation a where a.payment_id=?"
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
            "select ec.enrollment_id,e.student_id,e.hours,"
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
                    dec(row.get("consumed_hours", BigDecimal.class))));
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

  private void requireReceipt(UUID schoolId, UUID receiptId) {
    var exists =
        sql.fetchOne(
            "select 1 from funds.unreversed_receipt where id=? and school_id=? and status='CONFIRMED'",
            receiptId,
            schoolId);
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
      throw new IllegalArgumentException("分摊方式须为 HEADCOUNT 或 HOURS");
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
    return "HOURS".equals(method) ? "按课时" : "按人数";
  }

  private static String text(String value, int max, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    var text = value.strip();
    if (text.length() > max) throw new IllegalArgumentException(label + "不能超过" + max + "个字符");
    return text;
  }

  private static BigDecimal money(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("需要" + label);
    try {
      var amount = new BigDecimal(value.strip()).setScale(2, RoundingMode.UNNECESSARY);
      if (amount.signum() <= 0) throw new IllegalArgumentException(label + "必须大于零");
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
      BigDecimal consumedHours) {}
}
