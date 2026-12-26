package org.teraschool.funds.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.approval.api.ApprovalGate;
import org.teraschool.archive.api.StudentAccess;
import org.teraschool.enrollment.api.AdmissionGate;
import org.teraschool.enrollment.api.CancelHours;
import org.teraschool.enrollment.api.CancelServiceFee;
import org.teraschool.enrollment.api.EnrollmentAccess;
import org.teraschool.enrollment.api.EnrollmentCommands;
import org.teraschool.enrollment.api.EnrollmentPaymentEvidence;
import org.teraschool.enrollment.api.ReverseServiceFeeRefund;
import org.teraschool.finance.api.PeriodGate;
import org.teraschool.funds.api.*;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CodedValueScope;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.DataDictionaries;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.ConsumptionAccess;

/**
 * 收款、分配与账户流水的完整用例。
 *
 * <p>记账规则：收款确认写入正流水，分配写入负流水，释放写回正流水，撤销收款写入负流水。账户余额永远由流水
 * 汇总得出，不保存可变的“余额字段”，因此不会出现两处余额不一致。所有资金动作都先锁该学员的资金序列， 避免并发分配把同一笔钱分两次。
 */
@Service
public class FundsService
    implements FundsQueries, FundsCommands, org.teraschool.approval.api.RefundLifecycle {
  private static final java.util.regex.Pattern DECIMAL =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final Set<String> METHODS = Set.of("CASH", "BANK", "OTHER");
  private static final Set<String> BANK_ACCOUNT_STATUSES = Set.of("ACTIVE", "INACTIVE");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final DataDictionaries dictionaries;
  private final StudentAccess students;
  private final org.teraschool.enrollment.api.GroupRefundAccess groupRefunds;
  private final EnrollmentAccess enrollments;
  private final ConsumptionAccess consumption;
  private final EnrollmentCommands enrollmentCommands;
  private final ApprovalGate approvals;
  private final PeriodGate periods;
  private final AdmissionGate admission;
  private final EnrollmentPaymentEvidence paymentEvidence;

  public FundsService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      DataDictionaries dictionaries,
      StudentAccess students,
      org.teraschool.enrollment.api.GroupRefundAccess groupRefunds,
      EnrollmentAccess enrollments,
      ConsumptionAccess consumption,
      EnrollmentCommands enrollmentCommands,
      ApprovalGate approvals,
      PeriodGate periods,
      AdmissionGate admission,
      EnrollmentPaymentEvidence paymentEvidence) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.dictionaries = dictionaries;
    this.students = students;
    this.groupRefunds = groupRefunds;
    this.enrollments = enrollments;
    this.consumption = consumption;
    this.enrollmentCommands = enrollmentCommands;
    this.approvals = approvals;
    this.periods = periods;
    this.admission = admission;
    this.paymentEvidence = paymentEvidence;
  }

  @Override
  public StudentBalance openBalance(OpenBalance command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return openBalanceWithTrace(command);
    }
  }

  /**
   * 记一条期初余额。
   *
   * <p>只写 `OPENING` 账户分录：不建收款、不参与分配来源，因此不影响"未收金额"。 金额为负表示历史欠款（旧库余额可能为负），会直接减少可用余额。
   */
  private StudentBalance openBalanceWithTrace(OpenBalance command) {
    if (command == null
        || command.requestId() == null
        || command.schoolId() == null
        || command.studentId() == null) throw new IllegalArgumentException("需要请求身份、学校与学员");
    var amount = new BigDecimal(command.amount() == null ? "0" : command.amount().strip());
    if (amount.signum() == 0 || amount.scale() > 2)
      throw new IllegalArgumentException("期初金额必须非零且最多两位小数");
    var occurredOn = businessDate(command.occurredOn(), "期初日期");
    var reason = text(command.reason(), 200, "期初原因");
    var scope = actors.requireResourceScope("FUNDS");
    actors.requireAction("MIGRATION_MANAGE");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("FUNDS");
          var migrationScope = actors.requireActionInTransaction("MIGRATION_MANAGE");
          var student = students.require(command.studentId());
          if (!verified.readableSchoolIds().contains(command.schoolId())
              || !migrationScope.schools().contains(command.schoolId()))
            throw new AccessDeniedException("无该学校的资金权限");
          if (!command.schoolId().equals(student.schoolId()))
            throw new FundsConflict("STUDENT_NOT_IN_SCHOOL");
          if (!schools.require(command.schoolId()).active())
            throw new AccessDeniedException("学校已停用，不能记期初余额");
          periods.requireOpen(command.schoolId(), occurredOn);
          var fingerprint =
              fingerprint(
                  command.studentId().toString(), amount.toPlainString(), occurredOn.toString());
          var previous = previousRequest(scope.reader(), command.requestId(), fingerprint);
          // 幂等命中时 resource_id 是账户分录 id，余额仍按学员算。
          if (previous != null) return balance(command.studentId());
          var id = UUID.randomUUID();
          sql.execute(
              "insert into funds.account_entry(id,tenant_id,student_id,kind,amount,source_id)"
                  + " values (?,?,?,'OPENING',?,?)",
              id,
              scope.tenantId(),
              command.studentId(),
              amount,
              id);
          rememberRequest(scope.reader(), command.requestId(), "OPENING", id, fingerprint);
          audit(
              scope.reader(),
              "OPENING_POSTED",
              id,
              command.schoolId(),
              amount,
              reason == null ? "迁移期初" : reason);
          return balance(command.studentId());
        });
  }

  // ---------------------------------------------------------------- 查询

  @Override
  public FundsCapabilities capabilities() {
    var scope = actors.requireResourceScope("FUNDS");
    var receiptSchools = schoolsOf("FUNDS_RECEIPT");
    var allocateSchools = schoolsOf("FUNDS_ALLOCATE");
    var refundSchools = schoolsOf("REFUND_APPLY");
    var paySchools = schoolsOf("REFUND_PAY");
    if (scope.readableSchoolIds().isEmpty())
      return new FundsCapabilities(true, false, false, false, false, List.of());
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
                          new FundsCapabilities.FundsSchoolOption(
                              key,
                              names.get(key),
                              receiptSchools.contains(key),
                              allocateSchools.contains(key),
                              refundSchools.contains(key),
                              paySchools.contains(key)))
                  .toList();
          return new FundsCapabilities(
              true,
              options.stream().anyMatch(FundsCapabilities.FundsSchoolOption::canReceipt),
              options.stream().anyMatch(FundsCapabilities.FundsSchoolOption::canAllocate),
              options.stream().anyMatch(FundsCapabilities.FundsSchoolOption::canRefund),
              options.stream().anyMatch(FundsCapabilities.FundsSchoolOption::canPay),
              options);
        });
  }

  @Override
  public StudentBalance balance(UUID studentId) {
    var scope = actors.requireResourceScope("FUNDS");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var student = students.require(studentId);
          if (!scope.readableSchoolIds().contains(student.schoolId()))
            throw new AccessDeniedException("无该学员的资金读取权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(student.schoolId(), false);
          if (!amountTypes.unrestricted()) throw new AccessDeniedException("学员账户余额需要全部金额类型的查看范围");
          var allocated = activeAllocated(studentId);
          var total = accountTotal(studentId);
          var reserved = reservedTotal(studentId);
          return new StudentBalance(
              studentId,
              student.name(),
              money(total),
              money(reserved),
              money(allocated),
              money(total.subtract(reserved)));
        });
  }

  @Override
  public List<Receipt> receipts(UUID studentId) {
    var scope = actors.requireResourceScope("FUNDS");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var student = students.require(studentId);
          if (!scope.readableSchoolIds().contains(student.schoolId()))
            throw new AccessDeniedException("无该学员的资金读取权限");
          var verified = actors.requireResourceScopeInTransaction("FUNDS");
          if (!verified.readableSchoolIds().contains(student.schoolId()))
            throw new AccessDeniedException("无该学员的资金读取权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(student.schoolId(), false);
          var query =
              "select r.id,r.school_id,r.student_id,r.amount,r.method,r.method_label_snapshot,"
                  + "r.occurred_on,r.status,r.version,r.purpose,r.purpose_label_snapshot,"
                  + "r.intended_enrollment_id,r.void_reason,"
                  + "r.bank_account_id,r.bank_reference,r.value_date,r.cleared_on,"
                  + "b.bank_name as bank_name,b.account_number as bank_account_number,"
                  + "(select coalesce(sum(a.amount),0) from funds.allocation a"
                  + " where a.receipt_id=r.id and a.status='ACTIVE') as allocated,"
                  + "(select coalesce(sum(f.amount),0) from funds.cash_refund f"
                  + " where f.source_receipt_id=r.id and f.status in ('PREPARED','PAID')) as refunded,"
                  + "(select coalesce(sum(v.amount),0) from funds.receipt_reversal v"
                  + " where v.receipt_id=r.id) as reversed"
                  + " from funds.receipt r"
                  + " left join funds.school_bank_account b"
                  + " on b.tenant_id=r.tenant_id and b.id=r.bank_account_id"
                  + " where r.student_id=?"
                  + codedValueFilter("r.purpose", amountTypes)
                  + " order by r.occurred_on desc, r.id limit 200";
          var bindings = new ArrayList<Object>();
          bindings.add(studentId);
          addCodedValueBindings(bindings, amountTypes);
          return sql.fetch(query, bindings.toArray())
              .map(
                  row -> {
                    var amount = row.get("amount", BigDecimal.class);
                    var allocated = row.get("allocated", BigDecimal.class);
                    return new Receipt(
                        row.get("id", UUID.class),
                        row.get("school_id", UUID.class),
                        row.get("student_id", UUID.class),
                        student.name(),
                        money(amount),
                        money(allocated),
                        money(
                            amount
                                .subtract(allocated)
                                .subtract(row.get("refunded", BigDecimal.class))
                                .subtract(row.get("reversed", BigDecimal.class))),
                        row.get("method", String.class),
                        row.get("occurred_on", LocalDate.class).toString(),
                        row.get("status", String.class),
                        row.get("version", Long.class),
                        row.get("purpose", String.class),
                        row.get("intended_enrollment_id", UUID.class),
                        row.get("void_reason", String.class),
                        row.get("method_label_snapshot", String.class),
                        row.get("purpose_label_snapshot", String.class),
                        row.get("bank_account_id", UUID.class),
                        bankAccountLabel(
                            row.get("bank_name", String.class),
                            row.get("bank_account_number", String.class)),
                        row.get("bank_reference", String.class),
                        date(row, "value_date"),
                        date(row, "cleared_on"));
                  });
        });
  }

  @Override
  public List<BankAccount> bankAccounts(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireAction("BANK_ACCOUNT_READ");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("BANK_ACCOUNT_READ");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的银行账号查看权限");
          return sql.fetch(
                  "select id,school_id,account_name,bank_name,branch_name,account_number,currency,"
                      + "is_default,status,version from funds.school_bank_account where school_id=?"
                      + " order by is_default desc,status,id",
                  schoolId)
              .map(this::bankAccountView);
        });
  }

  @Override
  public List<Allocation> allocations(UUID enrollmentId) {
    var scope = actors.requireResourceScope("FUNDS");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          if (!scope.readableSchoolIds().contains(enrollment.schoolId()))
            throw new AccessDeniedException("无该报名的资金读取权限");
          var amountTypes =
              actors.requireAmountTypeScopeInTransaction(enrollment.schoolId(), false);
          var query =
              "select a.id,a.receipt_id,a.enrollment_id,a.amount,a.status,a.created_at "
                  + "from funds.allocation a join funds.receipt r on r.id=a.receipt_id "
                  + "where a.enrollment_id=?"
                  + codedValueFilter("r.purpose", amountTypes)
                  + " order by a.created_at,a.id";
          var bindings = new ArrayList<Object>();
          bindings.add(enrollmentId);
          addCodedValueBindings(bindings, amountTypes);
          return sql.fetch(query, bindings.toArray())
              .map(
                  row ->
                      new Allocation(
                          row.get("id", UUID.class),
                          row.get("receipt_id", UUID.class),
                          row.get("enrollment_id", UUID.class),
                          money(row.get("amount", BigDecimal.class)),
                          row.get("status", String.class),
                          row.get("created_at", java.time.OffsetDateTime.class) == null
                              ? null
                              : row.get("created_at", java.time.OffsetDateTime.class)
                                  .toInstant()
                                  .toString()));
        });
  }

  @Override
  public String outstanding(UUID enrollmentId) {
    var scope = actors.requireResourceScope("FUNDS");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          if (!scope.readableSchoolIds().contains(enrollment.schoolId()))
            throw new AccessDeniedException("无该报名的资金读取权限");
          var amountTypes =
              actors.requireAmountTypeScopeInTransaction(enrollment.schoolId(), false);
          if (!amountTypes.unrestricted()) throw new AccessDeniedException("报名未收金额需要全部金额类型的查看范围");
          return money(outstandingOf(enrollmentId));
        });
  }

  // ---------------------------------------------------------------- 写入

  // ---------------------------------------------------------------- 银行账号

  @Override
  public BankAccount createBankAccount(CreateBankAccount command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createBankAccountWithTrace(command);
    }
  }

  private BankAccount createBankAccountWithTrace(CreateBankAccount command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    var accountName = requiredText(command.accountName(), 100, "开户名");
    var bankName = requiredText(command.bankName(), 100, "银行名称");
    var branchName = text(command.branchName(), 120, "支行名称");
    var accountNumber = accountNumber(command.accountNumber());
    var currency = currency(command.currency());
    var makeDefault = Boolean.TRUE.equals(command.isDefault());
    var actor = actors.requireAction("BANK_ACCOUNT_MAINTAIN");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("BANK_ACCOUNT_MAINTAIN");
          if (!verified.schools().contains(command.schoolId()))
            throw new AccessDeniedException("无该学校的银行账号维护权限");
          if (!schools.require(command.schoolId()).active())
            throw new AccessDeniedException("学校已停用，不能新增银行账号");
          var fingerprint =
              fingerprint(
                  command.schoolId().toString(),
                  accountName,
                  bankName,
                  Objects.toString(branchName, ""),
                  accountNumber,
                  currency,
                  Boolean.toString(makeDefault));
          var previous = previousRequest(actor, command.requestId(), fingerprint, "BANK_ACCOUNT");
          if (previous != null) return bankAccountView(requireBankAccount(previous));
          if (bankAccountNumberExists(command.schoolId(), accountNumber, null))
            throw new FundsConflict("BANK_ACCOUNT_NUMBER_EXISTS");
          var id = UUID.randomUUID();
          if (makeDefault) {
            for (var replaced : clearDefaultAccounts(command.schoolId(), null)) {
              audit(
                  actor,
                  "BANK_ACCOUNT_DEFAULT_CHANGED",
                  replaced,
                  command.schoolId(),
                  null,
                  "isDefault=true->false;replacedBy=" + id + ";operator=" + actor.accountId());
            }
          }
          sql.execute(
              "insert into funds.school_bank_account(id,tenant_id,school_id,account_name,bank_name,"
                  + "branch_name,account_number,currency,is_default) values (?,?,?,?,?,?,?,?,?)",
              id,
              actor.tenantId(),
              command.schoolId(),
              accountName,
              bankName,
              branchName,
              accountNumber,
              currency,
              makeDefault);
          rememberRequest(actor, command.requestId(), "BANK_ACCOUNT", id, fingerprint);
          audit(
              actor,
              "BANK_ACCOUNT_CREATED",
              id,
              command.schoolId(),
              null,
              changed(
                  List.of(
                      "accountNumber=" + accountNumber,
                      "currency=" + currency,
                      "status=ACTIVE",
                      "isDefault=false->" + makeDefault,
                      "operator=" + actor.accountId())));
          return bankAccountView(requireBankAccount(id));
        });
  }

  @Override
  public BankAccount updateBankAccount(UUID id, UpdateBankAccount command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return updateBankAccountWithTrace(id, command);
    }
  }

  private BankAccount updateBankAccountWithTrace(UUID id, UpdateBankAccount command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要银行账号和版本");
    var requestedName =
        command.accountName() == null ? null : requiredText(command.accountName(), 100, "开户名");
    var requestedBank =
        command.bankName() == null ? null : requiredText(command.bankName(), 100, "银行名称");
    var requestedBranch =
        command.branchName() == null ? null : text(command.branchName(), 120, "支行名称");
    var requestedNumber =
        command.accountNumber() == null ? null : accountNumber(command.accountNumber());
    var requestedStatus = command.status() == null ? null : bankAccountStatus(command.status());
    var reason = text(command.reason(), 200, "修改原因");
    var actor = actors.requireAction("BANK_ACCOUNT_MAINTAIN");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("BANK_ACCOUNT_MAINTAIN");
          var row = requireBankAccountForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的银行账号维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能修改银行账号");
          if (row.get("version", Long.class) != command.expectedVersion().longValue())
            throw new FundsConflict("VERSION_CONFLICT");
          var accountName =
              requestedName == null ? row.get("account_name", String.class) : requestedName;
          var bankName = requestedBank == null ? row.get("bank_name", String.class) : requestedBank;
          var branchName =
              command.branchName() == null ? row.get("branch_name", String.class) : requestedBranch;
          var accountNumber =
              requestedNumber == null ? row.get("account_number", String.class) : requestedNumber;
          var oldStatus = row.get("status", String.class);
          var status = requestedStatus == null ? oldStatus : requestedStatus;
          var oldDefault = row.get("is_default", Boolean.class);
          var makeDefault = command.isDefault() == null ? oldDefault : command.isDefault();
          if ("INACTIVE".equals(status) && Boolean.TRUE.equals(command.isDefault()))
            throw new FundsConflict("BANK_ACCOUNT_INACTIVE_CANNOT_DEFAULT");
          if ("INACTIVE".equals(status)) makeDefault = false;
          if (!accountNumber.equals(row.get("account_number", String.class))
              && bankAccountNumberExists(schoolId, accountNumber, id))
            throw new FundsConflict("BANK_ACCOUNT_NUMBER_EXISTS");
          var changes = new ArrayList<String>();
          addChange(changes, "accountName", row.get("account_name", String.class), accountName);
          addChange(changes, "bankName", row.get("bank_name", String.class), bankName);
          addChange(changes, "branchName", row.get("branch_name", String.class), branchName);
          addChange(
              changes, "accountNumber", row.get("account_number", String.class), accountNumber);
          addChange(changes, "status", oldStatus, status);
          addChange(changes, "isDefault", oldDefault, makeDefault);
          if (reason != null) changes.add("reason=" + reason);
          changes.add("operator=" + actor.accountId());
          if (makeDefault && !oldDefault) {
            for (var replaced : clearDefaultAccounts(schoolId, id)) {
              audit(
                  actor,
                  "BANK_ACCOUNT_DEFAULT_CHANGED",
                  replaced,
                  schoolId,
                  null,
                  "isDefault=true->false;replacedBy=" + id + ";operator=" + actor.accountId());
            }
          }
          int updated =
              sql.execute(
                  "update funds.school_bank_account set account_name=?,bank_name=?,branch_name=?,"
                      + "account_number=?,status=?,is_default=?,version=version+1,"
                      + "updated_at=CURRENT_TIMESTAMP where id=? and version=?",
                  accountName,
                  bankName,
                  branchName,
                  accountNumber,
                  status,
                  makeDefault,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new FundsConflict("VERSION_CONFLICT");
          audit(actor, "BANK_ACCOUNT_UPDATED", id, schoolId, null, changed(changes));
          return bankAccountView(requireBankAccount(id));
        });
  }

  @Override
  public BankAccount setDefaultBankAccount(UUID id, FundsVersion command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return setDefaultBankAccountWithTrace(id, command);
    }
  }

  private BankAccount setDefaultBankAccountWithTrace(UUID id, FundsVersion command) {
    if (id == null) throw new IllegalArgumentException("需要银行账号");
    var actor = actors.requireAction("BANK_ACCOUNT_MAINTAIN");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("BANK_ACCOUNT_MAINTAIN");
          var row = requireBankAccountForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的银行账号维护权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能切换默认账号");
          if (command != null
              && command.expectedVersion() != null
              && row.get("version", Long.class) != command.expectedVersion().longValue())
            throw new FundsConflict("VERSION_CONFLICT");
          if (!"ACTIVE".equals(row.get("status", String.class)))
            throw new FundsConflict("BANK_ACCOUNT_INACTIVE");
          if (row.get("is_default", Boolean.class)) return bankAccountView(row);
          var previous =
              sql.fetchOne(
                  "select id from funds.school_bank_account where school_id=? and is_default"
                      + " and id<>? for update",
                  schoolId,
                  id);
          if (previous != null) {
            var previousId = previous.get("id", UUID.class);
            sql.execute(
                "update funds.school_bank_account set is_default=false,version=version+1,"
                    + "updated_at=CURRENT_TIMESTAMP where id=?",
                previousId);
            audit(
                actor,
                "BANK_ACCOUNT_DEFAULT_CHANGED",
                previousId,
                schoolId,
                null,
                "isDefault=true->false;replacedBy=" + id + ";operator=" + actor.accountId());
          }
          sql.execute(
              "update funds.school_bank_account set is_default=true,version=version+1,"
                  + "updated_at=CURRENT_TIMESTAMP where id=?",
              id);
          audit(
              actor,
              "BANK_ACCOUNT_DEFAULT_CHANGED",
              id,
              schoolId,
              null,
              "isDefault=false->true;previous="
                  + (previous == null ? "" : previous.get("id", UUID.class))
                  + ";operator="
                  + actor.accountId());
          return bankAccountView(requireBankAccount(id));
        });
  }

  @Override
  public Receipt createReceipt(CreateReceipt command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createReceiptWithTrace(command);
    }
  }

  private Receipt createReceiptWithTrace(CreateReceipt command) {
    if (command == null || command.requestId() == null || command.studentId() == null)
      throw new IllegalArgumentException("需要请求身份和学员");
    var amount = moneyAmount(command.amount(), "收款金额");
    var method = method(command.method());
    var purpose = command.purpose() == null ? "UNSPECIFIED" : command.purpose();
    if (!Set.of("UNSPECIFIED", "DEPOSIT", "TUITION").contains(purpose))
      throw new IllegalArgumentException("收款用途无效");
    var occurredOn = businessDate(command.occurredOn(), "收款日期");
    var bankAccountId = command.bankAccountId();
    var bankReference = text(command.bankReference(), 64, "银行流水号");
    var requestedValueDate =
        command.valueDate() == null || command.valueDate().isBlank()
            ? null
            : businessDate(command.valueDate(), "到账日期");
    if (!"BANK".equals(method)) {
      if (bankAccountId != null || bankReference != null || requestedValueDate != null)
        throw new IllegalArgumentException("仅银行转账收款可登记银行账号、流水号与到账日期");
    } else if (bankAccountId == null) {
      throw new FundsConflict("BANK_ACCOUNT_REQUIRED");
    }
    var receipt = actors.requireAction("FUNDS_RECEIPT");
    return tx.execute(
        receipt.tenantId(),
        () -> {
          schools.lockTenant(receipt.tenantId());
          var verified = actors.requireActionInTransaction("FUNDS_RECEIPT");
          var student = students.require(command.studentId());
          var schoolId = student.schoolId();
          if (command.schoolId() != null && !schoolId.equals(command.schoolId()))
            throw new AccessDeniedException("学员不在指定收款学校");
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的收款权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能确认收款");
          if (bankAccountId != null) {
            var bankAccount = requireBankAccount(bankAccountId);
            if (!schoolId.equals(bankAccount.get("school_id", UUID.class)))
              throw new FundsConflict("BANK_ACCOUNT_SCHOOL_MISMATCH");
            if (!"ACTIVE".equals(bankAccount.get("status", String.class)))
              throw new FundsConflict("BANK_ACCOUNT_INACTIVE");
          }
          var valueDate = requestedValueDate == null ? occurredOn : requestedValueDate;
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, true);
          if (!amountTypes.allows(purpose)) throw new AccessDeniedException("无该金额类型的收款登记权限");
          periods.requireOpen(schoolId, occurredOn);
          lockStudent(student.id());
          var legacy = "UNSPECIFIED".equals(purpose) && command.intendedEnrollmentId() == null;
          var base =
              legacy
                  ? new String[] {
                    student.id().toString(), amount.toPlainString(), method, occurredOn.toString()
                  }
                  : new String[] {
                    student.id().toString(),
                    amount.toPlainString(),
                    method,
                    occurredOn.toString(),
                    purpose,
                    Objects.toString(command.intendedEnrollmentId(), "")
                  };
          var parts = new ArrayList<>(List.of(base));
          if (bankAccountId != null) {
            parts.add(bankAccountId.toString());
            parts.add(Objects.toString(bankReference, ""));
            parts.add(valueDate.toString());
          }
          if (command.replacesReceiptId() != null)
            parts.add("replacement:" + command.replacesReceiptId());
          var fingerprint = fingerprint(parts.toArray(String[]::new));
          var previous = previousRequest(receipt, command.requestId(), fingerprint);
          if (previous != null) return receiptView(requireReceipt(previous), student.name());
          if (command.replacesReceiptId() != null) {
            var original = requireReceiptForUpdate(command.replacesReceiptId());
            if (!schoolId.equals(original.get("school_id"))
                || !student.id().equals(original.get("student_id"))
                || !actors
                    .requireAmountTypeScopeInTransaction(schoolId, true)
                    .allows(original.get("purpose", String.class))
                || reversedAmount(command.replacesReceiptId()).signum() <= 0
                || sql.fetchOne(
                        "select 1 from funds.receipt where replaces_receipt_id=?",
                        command.replacesReceiptId())
                    != null) throw new FundsConflict("INVALID_REPLACEMENT_RECEIPT");
          }
          var methodLabel =
              configuredLabel(
                  schoolId, "PAYMENT_METHOD", method, defaultMethodLabel(method), "收款方式");
          var purposeLabel =
              configuredLabel(
                  schoolId, "AMOUNT_TYPE", purpose, defaultPurposeLabel(purpose), "金额类型");
          admission.verifyCollection(
              schoolId, student.id(), command.intendedEnrollmentId(), purpose);
          var id = UUID.randomUUID();
          sql.execute(
              "insert into funds.receipt(id,tenant_id,school_id,student_id,amount,method,occurred_on,"
                  + "purpose,intended_enrollment_id,method_label_snapshot,purpose_label_snapshot,"
                  + "bank_account_id,bank_reference,value_date,replaces_receipt_id)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              receipt.tenantId(),
              schoolId,
              student.id(),
              amount,
              method,
              occurredOn,
              purpose,
              command.intendedEnrollmentId(),
              methodLabel,
              purposeLabel,
              bankAccountId,
              bankReference,
              bankAccountId == null ? null : valueDate,
              command.replacesReceiptId());
          sql.execute(
              "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
                  + " values (?,?,'RECEIPT',?,?)",
              receipt.tenantId(),
              student.id(),
              amount,
              id);
          rememberRequest(receipt, command.requestId(), id, fingerprint);
          var auditFields =
              bankAccountId == null
                  ? ""
                  : "bankAccountId="
                      + bankAccountId
                      + ";bankReference="
                      + Objects.toString(bankReference, "")
                      + ";valueDate="
                      + valueDate
                      + ";operator="
                      + receipt.accountId();
          audit(receipt, "RECEIPT_CONFIRMED", id, schoolId, amount, auditFields);
          return receiptView(requireReceipt(id), student.name());
        });
  }

  @Override
  public Receipt clearReceipt(UUID id, ClearReceipt command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return clearReceiptWithTrace(id, command);
    }
  }

  private Receipt clearReceiptWithTrace(UUID id, ClearReceipt command) {
    if (id == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要收款和请求身份");
    var bankReference = requiredText(command.bankReference(), 64, "银行流水号");
    var valueDate = businessDate(command.valueDate(), "到账日期");
    var clearedOn = businessDate(command.clearedOn(), "清账日期");
    var actor = actors.requireAction("FUNDS_RECEIPT");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("FUNDS_RECEIPT");
          var row = requireReceiptForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的收款权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, true);
          if (!amountTypes.allows(row.get("purpose", String.class)))
            throw new AccessDeniedException("无该金额类型的收款维护权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能清账");
          var student = students.require(row.get("student_id", UUID.class));
          if (!"BANK".equals(row.get("method", String.class)))
            throw new FundsConflict("RECEIPT_NOT_BANK");
          var bankAccountId = row.get("bank_account_id", UUID.class);
          if (bankAccountId == null) throw new FundsConflict("BANK_ACCOUNT_REQUIRED");
          if (!"CONFIRMED".equals(row.get("status", String.class)))
            throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
          var bankAccount = requireBankAccount(bankAccountId);
          if (!schoolId.equals(bankAccount.get("school_id", UUID.class)))
            throw new FundsConflict("BANK_ACCOUNT_SCHOOL_MISMATCH");
          periods.requireOpen(schoolId, clearedOn);
          lockStudent(student.id());
          var fingerprint =
              fingerprint(id.toString(), bankReference, valueDate.toString(), clearedOn.toString());
          var previous = previousRequest(actor, command.requestId(), fingerprint, "RECEIPT_CLEAR");
          if (previous != null) return receiptView(requireReceipt(previous), student.name());
          if (row.get("cleared_on", LocalDate.class) != null)
            throw new FundsConflict("RECEIPT_ALREADY_CLEARED");
          int updated =
              sql.execute(
                  "update funds.receipt set bank_reference=?,value_date=?,cleared_on=?,"
                      + "version=version+1 where id=? and cleared_on is null and status='CONFIRMED'",
                  bankReference,
                  valueDate,
                  clearedOn,
                  id);
          if (updated != 1) throw new FundsConflict("RECEIPT_ALREADY_CLEARED");
          rememberRequest(actor, command.requestId(), "RECEIPT_CLEAR", id, fingerprint);
          audit(
              actor,
              "RECEIPT_CLEARED",
              id,
              schoolId,
              row.get("amount", BigDecimal.class),
              changed(
                  List.of(
                      "bankReference=null->" + bankReference,
                      "valueDate="
                          + Objects.toString(date(row, "value_date"), "")
                          + "->"
                          + valueDate,
                      "clearedOn=null->" + clearedOn,
                      "operator=" + actor.accountId())));
          return receiptView(requireReceipt(id), student.name());
        });
  }

  @Override
  public Receipt voidReceipt(UUID id, FundsVersion command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return voidReceiptWithTrace(id, command);
    }
  }

  private Receipt voidReceiptWithTrace(UUID id, FundsVersion command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要收款和版本");
    var receipt = actors.requireAction("FUNDS_RECEIPT");
    return tx.execute(
        receipt.tenantId(),
        () -> {
          schools.lockTenant(receipt.tenantId());
          var verified = actors.requireActionInTransaction("FUNDS_RECEIPT");
          var row = requireReceiptForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的收款权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, true);
          if (!amountTypes.allows(row.get("purpose", String.class)))
            throw new AccessDeniedException("无该金额类型的收款维护权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能撤销收款");
          var student = students.require(row.get("student_id", UUID.class));
          periods.requireOpen(schoolId, row.get("occurred_on", LocalDate.class));
          lockStudent(student.id());
          if (!"CONFIRMED".equals(row.get("status", String.class)))
            throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
          if (reversedAmount(id).signum() > 0) throw new FundsConflict("RECEIPT_ALREADY_REVERSED");
          if (sql.fetchOne(
                      "select 1 from funds.receipt_review where withdrawn_at is null and receipt_id=?",
                      id)
                  != null
              || reversalApplicationRow(id) != null)
            throw new FundsConflict("RECEIPT_REQUIRES_REVERSAL");
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new FundsConflict("VERSION_CONFLICT");
          var active = activeAllocatedByReceipt(id);
          if (active.signum() > 0) throw new FundsConflict("RECEIPT_HAS_ALLOCATIONS");
          if (refundsUsingReceipt(id).signum() > 0) throw new FundsConflict("RECEIPT_HAS_REFUNDS");
          var reason = text(command.reason(), 500, "作废原因");
          if (reason == null
              && sql.fetchOne("select 1 from funds.formal_document where receipt_id=?", id) != null)
            throw new FundsConflict("RECEIPT_VOID_REASON_REQUIRED");
          int updated =
              sql.execute(
                  "update funds.receipt set status='VOIDED',version=version+1,void_reason=?"
                      + " where id=? and version=? and status='CONFIRMED'",
                  reason,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new FundsConflict("VERSION_CONFLICT");
          var amount = row.get("amount", BigDecimal.class);
          sql.execute(
              "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
                  + " values (?,?,'RECEIPT_VOID',?,?)",
              receipt.tenantId(),
              student.id(),
              amount.negate(),
              id);
          audit(receipt, "RECEIPT_VOIDED", id, schoolId, amount, "status");
          return receiptView(requireReceipt(id), student.name());
        });
  }

  @Override
  public List<ReceiptReversal> receiptReversals(UUID receiptId) {
    var scope = actors.requireResourceScope("FUNDS");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var receipt = requireReceipt(receiptId);
          var schoolId = receipt.get("school_id", UUID.class);
          if (!scope.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该收款的资金读取权限");
          actors.requireAmountTypeScopeInTransaction(schoolId, false);
          return sql.fetch(
                  "select id,school_id,student_id,receipt_id,amount,reason,period,reversed_at"
                      + " from funds.receipt_reversal where receipt_id=? order by reversed_at,id",
                  receiptId)
              .map(this::reversalView);
        });
  }

  private Record reversalApplicationRow(UUID id) {
    return sql.fetchOne(
        "select requester,request_id,reason,proof from funds.reversal_application where receipt_id=?",
        id);
  }

  @Override
  public ReversalApplication reversalApplication(UUID id, ReversalApplication command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction("RECEIPT_REVERSE");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("RECEIPT_REVERSE");
            var receipt = requireReceiptForUpdate(id);
            var school = receipt.get("school_id", UUID.class);
            if (!verified.schools().contains(school)
                || !actors
                    .requireAmountTypeScopeInTransaction(school, true)
                    .allows(receipt.get("purpose", String.class)))
              throw new AccessDeniedException("无该收款权限");
            students.require(receipt.get("student_id", UUID.class));
            if (!schools.require(school).active()) throw new AccessDeniedException("学校已停用");
            if (command != null
                && sql.fetchOne("select 1 from funds.payment_recovery where receipt_id=?", id)
                    != null) throw new FundsConflict("RECOVERY_ALREADY_RECORDED");
            var prior = reversalApplicationRow(id);
            if (command == null)
              return prior == null
                  ? null
                  : new ReversalApplication(
                      prior.get("request_id", UUID.class),
                      prior.get("reason", String.class),
                      prior.get("proof", String.class));
            var reason = text(command.reason(), 500, "冲正原因");
            var proof = text(command.proof(), 200, "凭证编号");
            if (command.requestId() == null || reason == null || proof == null)
              throw new IllegalArgumentException("请填写冲正原因及凭证编号");
            if (prior != null) {
              if (!verified.accountId().equals(prior.get("requester", UUID.class))
                  || !command.requestId().equals(prior.get("request_id", UUID.class))
                  || !reason.equals(prior.get("reason"))
                  || !proof.equals(prior.get("proof")))
                throw new FundsConflict("REVERSAL_ALREADY_REQUESTED");
              return command;
            }
            if (!"CASH".equals(receipt.get("method"))) throw new FundsConflict("RECEIPT_NOT_CASH");
            if (!"CONFIRMED".equals(receipt.get("status")))
              throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
            if (reversedAmount(id).signum() > 0)
              throw new FundsConflict("RECEIPT_ALREADY_REVERSED");
            requireClearReversal(id);
            if (sql.execute(
                    "insert into funds.reversal_application(tenant_id,receipt_id,request_id,requester,reason,proof) values (?,?,?,?,?,?) on conflict do nothing",
                    actor.tenantId(),
                    id,
                    command.requestId(),
                    actor.accountId(),
                    reason,
                    proof)
                != 1) throw new FundsConflict("IDEMPOTENCY_MISMATCH");
            return new ReversalApplication(command.requestId(), reason, proof);
          });
    }
  }

  private void requireClearReversal(UUID id) {
    if (activeAllocatedByReceipt(id).signum() > 0)
      throw new FundsConflict("RECEIPT_HAS_ALLOCATIONS");
    if (refundsUsingReceipt(id).signum() > 0) throw new FundsConflict("RECEIPT_HAS_REFUNDS");
    for (var entry :
        sql.fetch(
            "select enrollment_id from funds.allocation where receipt_id=? union select intended_enrollment_id from funds.receipt where id=? and intended_enrollment_id is not null",
            id,
            id)) {
      var enrollment = entry.get(0, UUID.class);
      if (enrollment == null) throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
      var used = consumption.consumed(enrollment);
      if (used.hours().signum() != 0
          || used.amount().signum() != 0
          || refundedAmount(enrollment).signum() != 0
          || enrollments.require(enrollment).serviceFeeRefunded().signum() > 0)
        throw new FundsConflict("REVERSAL_MANUAL_REVIEW");
    }
  }

  @Override
  public ReceiptReversal reverseReceipt(UUID id, ReverseReceipt command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return reverseReceiptWithTrace(id, command);
    }
  }

  /**
   * 现金已付纠错：冲正 + 重录。
   *
   * <p>原收款保持 CONFIRMED、金额不变；新增一条冲正记录和一条负向流水，使余额净额归零，再由用户重新登记正确收款。 冲正记在原收款所属月份：该月已锁定时返回
   * PERIOD_LOCKED，必须先按 DEC-036 解锁，不做“记到当前月”的兜底。
   */
  private ReceiptReversal reverseReceiptWithTrace(UUID id, ReverseReceipt command) {
    if (id == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要收款、冲正原因和请求身份");
    var reason = text(command.reason(), 500, "冲正原因");
    if (reason == null) throw new IllegalArgumentException("需要冲正原因");
    var actor = actors.requireAction("RECEIPT_REVERSE");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("RECEIPT_REVERSE");
          var row = requireReceiptForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的收款冲正权限");
          var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, true);
          if (!amountTypes.allows(row.get("purpose", String.class)))
            throw new AccessDeniedException("无该金额类型的收款冲正权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能冲正收款");
          var student = students.require(row.get("student_id", UUID.class));
          var digest = fingerprint("RECEIPT_REVERSAL", id.toString(), reason);
          var previous = previousRequest(verified, command.requestId(), digest, "RECEIPT_REVERSAL");
          if (previous != null) return reversalView(requireReversalByReceipt(id));
          if (!"CASH".equals(row.get("method", String.class)))
            throw new FundsConflict("RECEIPT_NOT_CASH");
          if (!"CONFIRMED".equals(row.get("status", String.class)))
            throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
          if (reversedAmount(id).signum() > 0) throw new FundsConflict("RECEIPT_ALREADY_REVERSED");
          requireClearReversal(id);
          var occurredOn = row.get("occurred_on", LocalDate.class);
          periods.requireOpen(schoolId, occurredOn);
          lockStudent(student.id());
          var application = reversalApplicationRow(id);
          if (application == null || !reason.equals(application.get("reason")))
            throw new FundsConflict("REVERSAL_APPLICATION_REQUIRED");
          if (application.get("requester").equals(verified.accountId()))
            throw new FundsConflict("REVERSAL_SELF_APPROVAL");
          if (!actors
              .requireActionInTransaction("RECEIPT_REVERSAL_APPROVE")
              .schools()
              .contains(schoolId)) throw new AccessDeniedException("需要财务主管冲正审批权限");
          var amount = row.get("amount", BigDecimal.class);
          var reversalId = UUID.randomUUID();
          sql.execute(
              "insert into funds.receipt_reversal(id,tenant_id,school_id,student_id,receipt_id,"
                  + "amount,reason,period,reversed_by) values (?,?,?,?,?,?,?,?,?)",
              reversalId,
              actor.tenantId(),
              schoolId,
              student.id(),
              id,
              amount,
              reason,
              occurredOn.toString().substring(0, 7),
              actor.accountId());
          sql.execute(
              "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
                  + " values (?,?,'RECEIPT_REVERSAL',?,?)",
              actor.tenantId(),
              student.id(),
              amount.negate(),
              reversalId);
          rememberRequest(verified, command.requestId(), "RECEIPT_REVERSAL", id, digest);
          var changed =
              "reversed_amount="
                  + money(BigDecimal.ZERO)
                  + "->"
                  + money(amount)
                  + ";reason="
                  + reason;
          audit(verified, "RECEIPT_REVERSED", id, schoolId, amount, changed);
          return reversalView(requireReversalByReceipt(id));
        });
  }

  @Override
  public Allocation allocate(AllocateReceipt command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return allocateWithTrace(command);
    }
  }

  private Allocation allocateWithTrace(AllocateReceipt command) {
    if (command == null || command.receiptId() == null || command.enrollmentId() == null)
      throw new IllegalArgumentException("需要收款和报名");
    var amount = moneyAmount(command.amount(), "分配金额");
    var allocate = actors.requireAction("FUNDS_ALLOCATE");
    return tx.execute(
        allocate.tenantId(),
        () -> {
          schools.lockTenant(allocate.tenantId());
          var verified = actors.requireActionInTransaction("FUNDS_ALLOCATE");
          var receipt = requireReceiptForUpdate(command.receiptId());
          var enrollment = enrollments.require(command.enrollmentId());
          var schoolId = receipt.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的分配权限");
          var amountTypes =
              actors.requireAmountTypeScopeInTransaction(schoolId, "FUNDS_ALLOCATE", true);
          if (!amountTypes.allows(receipt.get("purpose", String.class)))
            throw new AccessDeniedException("无该金额类型的收款分配权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能分配收款");
          var studentId = receipt.get("student_id", UUID.class);
          periods.requireOpen(schoolId, receipt.get("occurred_on", LocalDate.class));
          lockStudent(studentId);
          if (!"CONFIRMED".equals(receipt.get("status", String.class)))
            throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
          if (reversedAmount(command.receiptId()).signum() > 0)
            throw new FundsConflict("RECEIPT_REVERSED");
          if (!studentId.equals(enrollment.studentId()))
            throw new FundsConflict("STUDENT_MISMATCH");
          if (!schoolId.equals(enrollment.schoolId())) throw new FundsConflict("SCHOOL_MISMATCH");
          var bankAccountId = receipt.get("bank_account_id", UUID.class);
          if (bankAccountId != null) {
            var bankAccount =
                sql.fetchOne(
                    "select school_id,status from funds.school_bank_account where id=?",
                    bankAccountId);
            if (bankAccount == null) throw new FundsConflict("BANK_ACCOUNT_NOT_FOUND");
            if (!schoolId.equals(bankAccount.get("school_id", UUID.class)))
              throw new FundsConflict("BANK_ACCOUNT_SCHOOL_MISMATCH");
            if (!"ACTIVE".equals(bankAccount.get("status", String.class)))
              throw new FundsConflict("BANK_ACCOUNT_INACTIVE");
          }
          if (!"ACTIVE".equals(enrollment.status()))
            throw new FundsConflict("ENROLLMENT_NOT_ACTIVE");
          admission.verifyAllocation(enrollment);
          var receiptAmount = receipt.get("amount", BigDecimal.class);
          var receiptRemaining =
              receiptAmount
                  .subtract(activeAllocatedByReceipt(command.receiptId()))
                  .subtract(refundsUsingReceipt(command.receiptId()))
                  .subtract(reversedAmount(command.receiptId()));
          if (amount.compareTo(receiptRemaining) > 0)
            throw new FundsConflict("RECEIPT_INSUFFICIENT");
          var outstanding = outstandingOf(command.enrollmentId());
          if (amount.compareTo(outstanding) > 0) throw new FundsConflict("ENROLLMENT_OVERPAID");
          var id = UUID.randomUUID();
          sql.execute(
              "insert into funds.allocation(id,tenant_id,receipt_id,enrollment_id,amount)"
                  + " values (?,?,?,?,?)",
              id,
              allocate.tenantId(),
              command.receiptId(),
              command.enrollmentId(),
              amount);
          sql.execute(
              "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
                  + " values (?,?,'ALLOCATION',?,?)",
              allocate.tenantId(),
              studentId,
              amount.negate(),
              id);
          audit(allocate, "ALLOCATION_CREATED", id, schoolId, amount, "");
          return allocationView(requireAllocation(id));
        });
  }

  @Override
  public Allocation releaseAllocation(UUID id) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return releaseWithTrace(id);
    }
  }

  private Allocation releaseWithTrace(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要分配");
    // 分配与释放共用同一动作：都属于把收款指向报名的操作。
    var allocate = actors.requireAction("FUNDS_ALLOCATE");
    return tx.execute(
        allocate.tenantId(),
        () -> {
          schools.lockTenant(allocate.tenantId());
          var verified = actors.requireActionInTransaction("FUNDS_ALLOCATE");
          var row = requireAllocationForUpdate(id);
          var receipt = requireReceipt(row.get("receipt_id", UUID.class));
          var schoolId = receipt.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的分配权限");
          var amountTypes =
              actors.requireAmountTypeScopeInTransaction(schoolId, "FUNDS_ALLOCATE", true);
          if (!amountTypes.allows(receipt.get("purpose", String.class)))
            throw new AccessDeniedException("无该金额类型的收款分配权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能释放分配");
          var studentId = receipt.get("student_id", UUID.class);
          periods.requireOpen(schoolId, receipt.get("occurred_on", LocalDate.class));
          lockStudent(studentId);
          if (!"ACTIVE".equals(row.get("status", String.class)))
            throw new FundsConflict("ALLOCATION_NOT_ACTIVE");
          int updated =
              sql.execute(
                  "update funds.allocation set status='RELEASED',released_at=CURRENT_TIMESTAMP"
                      + " where id=? and status='ACTIVE'",
                  id);
          if (updated != 1) throw new FundsConflict("VERSION_CONFLICT");
          var amount = row.get("amount", BigDecimal.class);
          sql.execute(
              "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
                  + " values (?,?,'RELEASE',?,?)",
              allocate.tenantId(),
              studentId,
              amount,
              id);
          audit(allocate, "ALLOCATION_RELEASED", id, schoolId, amount, "status");
          return allocationView(requireAllocation(id));
        });
  }

  // ---------------------------------------------------------------- 退款

  @Override
  public List<CashRefundView> cashRefunds(UUID enrollmentId) {
    var scope = actors.requireResourceScope("FUNDS");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          if (!scope.readableSchoolIds().contains(enrollment.schoolId()))
            throw new AccessDeniedException("无该报名的资金读取权限");
          var amountTypes =
              actors.requireAmountTypeScopeInTransaction(enrollment.schoolId(), false);
          var query =
              "select f.id,f.enrollment_id,f.student_id,f.amount,f.status,f.reference,f.prepared_at,"
                  + "f.paid_at,f.confirmed_at,f.version,f.source_receipt_id,f.approval_id,f.phase,f.payee,f.channel,f.original_payer,f.bank_tail,f.group_payment_id from funds.cash_refund f "
                  + "left join funds.receipt r on r.id=f.source_receipt_id "
                  + "where f.enrollment_id=?"
                  + codedValueFilterAllowingMissing("r.purpose", amountTypes)
                  + " order by f.prepared_at,f.id";
          var bindings = new ArrayList<Object>();
          bindings.add(enrollmentId);
          addCodedValueBindings(bindings, amountTypes);
          return sql.fetch(query, bindings.toArray()).map(this::cashRefundView);
        });
  }

  @Override
  public List<ServiceFeeRefundView> serviceFeeRefunds(UUID enrollmentId) {
    var scope = actors.requireResourceScope("FUNDS");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var enrollment = enrollments.require(enrollmentId);
          if (!scope.readableSchoolIds().contains(enrollment.schoolId()))
            throw new AccessDeniedException("无该报名的资金读取权限");
          return sql.fetch(
                  "select r.id,r.enrollment_id,r.amount,r.reason,r.refunded_at,"
                      + "exists(select 1 from enrollment.service_fee_refund_reversal v where v.tenant_id=r.tenant_id and v.refund_id=r.id) as reversed"
                      + " from enrollment.service_fee_refund r where r.enrollment_id=?"
                      + " order by r.refunded_at,r.id",
                  enrollmentId)
              .map(
                  row ->
                      new ServiceFeeRefundView(
                          row.get("id", UUID.class),
                          row.get("enrollment_id", UUID.class),
                          money(row.get("amount", BigDecimal.class)),
                          row.get("reason", String.class),
                          row.get("reversed", Boolean.class),
                          row.get("refunded_at", java.time.OffsetDateTime.class).toString()));
        });
  }

  @Override
  public RefundResult cancelHoursAndReturnToAccount(
      UUID enrollmentId, CancelHoursAndReturnCommand command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return cancelHoursWithTrace(enrollmentId, command);
    }
  }

  /**
   * 退课时并退到账户。
   *
   * <p>顺序：校验可退课时（购买 − 已消 − 已退）→ 报名记录本次退量与应收减项 → 把分配调整到新的净应收， 差额留在学员账户。账户变化等于「释放的分配 −
   * 重新分配的金额」，等价于本次退费金额。
   */
  private RefundResult cancelHoursWithTrace(
      UUID enrollmentId, CancelHoursAndReturnCommand command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、课时与请求身份");
    var hours = moneyAmount(command.hours(), "退课时");
    var reason = text(command.reason(), 200, "退课时原因");
    var requestedAmount =
        command.amount() == null || command.amount().isBlank()
            ? null
            : moneyAmount(command.amount(), "退费额");
    var refund = actors.requireAction("REFUND_APPLY");
    return tx.execute(
        refund.tenantId(),
        () -> {
          schools.lockTenant(refund.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_APPLY");
          var enrollment = enrollments.require(enrollmentId);
          var schoolId = enrollment.schoolId();
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校的退课时权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能退课时");
          if (!"ACTIVE".equals(enrollment.status()))
            throw new FundsConflict("ENROLLMENT_NOT_ACTIVE");
          var mode = enrollment.settlementMode();
          // 模式 0（自动）必须先由进班确定班型并解析成 1/2，否则退费口径不明。
          if (mode == 0) throw new FundsConflict("SETTLEMENT_MODE_UNRESOLVED");
          if (mode < 1 || mode > 5) throw new FundsConflict("SETTLEMENT_MODE_UNSUPPORTED");
          var courseId = command.curriculumId();
          if (courseId == null && (enrollment.courses().size() > 1 || (mode != 1 && mode != 4)))
            throw new FundsConflict("CURRICULUM_REQUIRED");
          if (courseId == null && enrollment.courses().size() == 1)
            courseId = enrollment.courses().get(0).curriculumId();
          lockStudent(enrollment.studentId());
          var fingerprint =
              fingerprint(
                  "REFUND",
                  enrollmentId.toString(),
                  hours.toPlainString(),
                  String.valueOf(reason),
                  String.valueOf(command.curriculumId()),
                  requestedAmount == null ? "DEFAULT" : requestedAmount.toPlainString(),
                  String.valueOf(command.approvalId()));
          var previous = previousRequest(refund, command.requestId(), fingerprint, "REFUND");
          if (previous != null) return refundResult(enrollmentId);
          periods.requireOpen(schoolId, businessDate());
          var consumed = consumption.consumed(enrollmentId).hours();
          var refundable =
              enrollment.hours().subtract(consumed).subtract(enrollment.cancelledHours());
          if (hours.compareTo(refundable) > 0) throw new FundsConflict("HOURS_EXCEED_REFUNDABLE");
          var calculated = cancellationAmount(enrollment, hours, courseId, requestedAmount);
          var refundAmount = requestedAmount == null ? calculated : requestedAmount;
          // 累计上限按「应收 − 优惠 − 已消费 − 已退」：单次单价正确也不能突破整体净应收。
          if (refundAmount.compareTo(refundableMoney(enrollment)) > 0)
            throw new FundsConflict("HOURS_EXCEED_REFUNDABLE");
          UUID reviewer = null;
          if (refundAmount.compareTo(calculated) != 0) {
            if (reason == null || reason.isBlank())
              throw new IllegalArgumentException("特殊退费必须填写原因");
            if (!actors.requireActionInTransaction("REFUND_OVERRIDE").schools().contains(schoolId))
              throw new AccessDeniedException("无特殊退费权限");
            reviewer =
                approvals.consumeOverride(
                    schoolId, enrollmentId, refundAmount, command.approvalId(), hours);
          } else {
            var daily =
                sql.fetchOne(
                    "select coalesce(sum(amount),0) total,coalesce(sum(hours),0) qty from enrollment.hours_cancellation where enrollment_id=? and exempt and (applied_at at time zone 'Asia/Shanghai')::date=?",
                    enrollmentId,
                    businessDate());
            var discounts = enrollments.discounts(enrollmentId);
            boolean partial =
                hours.compareTo(refundable) < 0
                    && discounts.special().signum() == 0
                    && discounts.standard().signum() == 0
                    && discountOf(enrollment).compareTo(discounts.manual()) == 0
                    && enrollment.courses().stream()
                        .noneMatch(c -> c.amount().signum() == 0 && c.hours().signum() > 0);
            if (enrollment.courses().size() > 1) {
              for (var course : enrollment.courses())
                if (course.curriculumId().equals(courseId))
                  partial =
                      partial
                          && hours.compareTo(
                                  course
                                      .hours()
                                      .subtract(course.cancelledHours())
                                      .subtract(
                                          consumption.consumed(enrollmentId, courseId).hours()))
                              < 0;
            }
            reviewer =
                approvals.consumeHours(
                    schoolId,
                    enrollmentId,
                    refundAmount,
                    hours,
                    partial,
                    daily.get("total", BigDecimal.class),
                    daily.get("qty", BigDecimal.class),
                    command.approvalId());
          }
          approvals.verifyRefundSubject(command.approvalId(), enrollmentId, courseId, null);
          var cancellation =
              enrollmentCommands.cancelHours(
                  enrollmentId,
                  new CancelHours(
                      command.hours(),
                      reason,
                      courseId,
                      refundAmount.toPlainString(),
                      calculated,
                      reviewer == null ? null : command.approvalId(),
                      reviewer));
          recordReturn(
              refund,
              enrollment,
              cancellation.id(),
              hours,
              new BigDecimal(cancellation.amount()),
              new BigDecimal(cancellation.netAmount()),
              "HOURS");
          releaseExcess(
              cancellation.id(),
              refund,
              enrollmentId,
              schoolId,
              enrollment.studentId(),
              new BigDecimal(cancellation.netAmount()));
          rememberRequest(refund, command.requestId(), "REFUND", enrollmentId, fingerprint);
          audit(
              refund,
              "REFUND_REBALANCED",
              enrollmentId,
              schoolId,
              new BigDecimal(cancellation.amount()),
              "");
          return refundResult(enrollmentId);
        });
  }

  private void recordReturn(
      Actor actor,
      EnrollmentAccess.EnrollmentRef enrollment,
      UUID original,
      BigDecimal hours,
      BigDecimal amount,
      BigDecimal netAfter,
      String kind) {
    var enrollmentId = enrollment.id();
    var schoolId = enrollment.schoolId();
    var usage = consumption.consumed(enrollmentId);

    sql.execute(
        "insert into funds.hours_return(tenant_id,id,enrollment_id,student_id,school_id,operator_id,hours,amount,net,consumed,consumed_amount,released,business_date,kind) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        original,
        enrollmentId,
        enrollment.studentId(),
        schoolId,
        actor.accountId(),
        hours,
        amount,
        netAfter,
        usage.hours(),
        usage.amount(),
        activeAllocatedByEnrollment(enrollmentId)
            .subtract(netAfter.max(BigDecimal.ZERO))
            .max(BigDecimal.ZERO),
        businessDate(),
        kind);
  }

  private LocalDate businessDate() {
    return sql.fetchOne("select (current_timestamp at time zone 'Asia/Shanghai')::date as today")
        .get("today", LocalDate.class);
  }

  // 退费只从原分配释放差额，保留未收欠款，不使用其他收款补足。
  private void releaseExcess(
      UUID original,
      Actor actor,
      UUID enrollmentId,
      UUID schoolId,
      UUID studentId,
      BigDecimal target) {
    var excess = activeAllocatedByEnrollment(enrollmentId).subtract(target.max(BigDecimal.ZERO));
    if (excess.signum() <= 0) return;
    var rows =
        sql.fetch(
            "select a.id,a.amount,a.receipt_id from funds.allocation a join funds.receipt r on r.id=a.receipt_id where a.enrollment_id=? and a.status='ACTIVE' and r.school_id=? and r.student_id=? order by r.occurred_on desc,a.id for update of a",
            enrollmentId,
            schoolId,
            studentId);
    for (var row : rows) {
      var amount = row.get("amount", BigDecimal.class);
      var release = amount.min(excess);
      if (original != null)
        sql.execute(
            "insert into funds.hours_source(tenant_id,cancellation_id,allocation_id,amount) values (?,?,?,?)",
            actor.tenantId(),
            original,
            row.get("id", UUID.class),
            release);
      sql.execute(
          "update funds.allocation set status='RELEASED',released_at=CURRENT_TIMESTAMP"
              + " where id=? and status='ACTIVE'",
          row.get("id", UUID.class));
      sql.execute(
          "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
              + " values (?,?,'RELEASE',?,?)",
          actor.tenantId(),
          studentId,
          amount,
          row.get("id", UUID.class));
      audit(actor, "ALLOCATION_RELEASED", enrollmentId, schoolId, release, "refund");
      var take = amount.subtract(release);
      if (take.signum() > 0) {
        var allocationId = UUID.randomUUID();
        sql.execute(
            "insert into funds.allocation(id,tenant_id,receipt_id,enrollment_id,amount)"
                + " values (?,?,?,?,?)",
            allocationId,
            actor.tenantId(),
            row.get("receipt_id", UUID.class),
            enrollmentId,
            take);
        sql.execute(
            "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
                + " values (?,?,'ALLOCATION',?,?)",
            actor.tenantId(),
            studentId,
            take.negate(),
            allocationId);
        audit(actor, "ALLOCATION_CREATED", allocationId, schoolId, take, "refund");
      }
      excess = excess.subtract(release);
      if (excess.signum() == 0) return;
    }
    throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
  }

  /**
   * 把某条报名的有效分配调整到目标金额。
   *
   * <p>先释放在用的全部分配（账户增加），再从可用收款里按时间倒序重新分配目标金额（账户减少）。 净效果是把多收的部分退回账户，未收部分继续挂在应收上。
   */
  private void rebalance(
      Actor actor, UUID enrollmentId, UUID schoolId, UUID studentId, BigDecimal target) {
    var active =
        sql.fetch(
            "select id,amount from funds.allocation where enrollment_id=? and status='ACTIVE' for update",
            enrollmentId);
    var released = BigDecimal.ZERO;
    for (var row : active) {
      var amount = row.get("amount", BigDecimal.class);
      sql.execute(
          "update funds.allocation set status='RELEASED',released_at=CURRENT_TIMESTAMP"
              + " where id=? and status='ACTIVE'",
          row.get("id", UUID.class));
      sql.execute(
          "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
              + " values (?,?,'RELEASE',?,?)",
          actor.tenantId(),
          studentId,
          amount,
          row.get("id", UUID.class));
      released = released.add(amount);
    }
    if (released.signum() > 0)
      audit(actor, "ALLOCATION_RELEASED", enrollmentId, schoolId, released, "refund");
    var remaining = target;
    if (remaining.signum() <= 0) return;
    var receipts =
        sql.fetch(
            "select r.id,r.amount,(select coalesce(sum(a.amount),0) from funds.allocation a"
                + " where a.receipt_id=r.id and a.status='ACTIVE') as allocated"
                + " from funds.receipt r where r.student_id=? and r.status='CONFIRMED'"
                + " order by r.occurred_on desc, r.id",
            studentId);
    for (var receipt : receipts) {
      if (remaining.signum() <= 0) break;
      var receiptId = receipt.get("id", UUID.class);
      // 已冲正或已发生退款的收款不能再被重新分配，否则会把冲正的净额再次计入账户。
      var available =
          receipt
              .get("amount", BigDecimal.class)
              .subtract(receipt.get("allocated", BigDecimal.class))
              .subtract(reversedAmount(receiptId))
              .subtract(refundsUsingReceipt(receiptId));
      if (available.signum() <= 0) continue;
      var take = remaining.min(available);
      var allocationId = UUID.randomUUID();
      sql.execute(
          "insert into funds.allocation(id,tenant_id,receipt_id,enrollment_id,amount)"
              + " values (?,?,?,?,?)",
          allocationId,
          actor.tenantId(),
          receipt.get("id", UUID.class),
          enrollmentId,
          take);
      sql.execute(
          "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
              + " values (?,?,'ALLOCATION',?,?)",
          actor.tenantId(),
          studentId,
          take.negate(),
          allocationId);
      audit(actor, "ALLOCATION_CREATED", allocationId, schoolId, take, "refund");
      remaining = remaining.subtract(take);
    }
  }

  @Override
  public ServiceFeeRefundResult refundServiceFee(
      UUID enrollmentId, RefundServiceFeeCommand command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return refundServiceFeeWithTrace(enrollmentId, command);
    }
  }

  private ServiceFeeRefundResult refundServiceFeeWithTrace(
      UUID enrollmentId, RefundServiceFeeCommand command) {
    if (enrollmentId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要报名、退费请求身份和金额");
    var amount = moneyAmount(command.amount(), "服务费退费额");
    var reason = text(command.reason(), 200, "服务费退费原因");
    var actor = actors.requireAction("REFUND_APPLY");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_APPLY");
          var enrollment = enrollments.require(enrollmentId);
          if (!verified.schools().contains(enrollment.schoolId()))
            throw new AccessDeniedException("无该学校的服务费退费权限");
          if (!schools.require(enrollment.schoolId()).active())
            throw new AccessDeniedException("学校已停用，不能退服务费");
          if (!"ACTIVE".equals(enrollment.status()))
            throw new FundsConflict("ENROLLMENT_NOT_ACTIVE");
          lockStudent(enrollment.studentId());
          var digest =
              fingerprint(
                  "SERVICE_FEE_REFUND",
                  enrollmentId.toString(),
                  amount.toPlainString(),
                  String.valueOf(command.additionalConsume()),
                  String.valueOf(reason),
                  command.itemId() == null
                      ? String.valueOf(command.approvalId())
                      : command.approvalId() + ":" + command.itemId());
          var previous =
              previousRequest(verified, command.requestId(), digest, "SERVICE_FEE_REFUND");
          if (previous != null)
            return serviceFeeRefundResult(enrollmentId, command.requestId(), amount);
          periods.requireOpen(enrollment.schoolId(), businessDate());
          approvals.verifyRefundSubject(
              command.approvalId(), enrollmentId, command.itemId(), command.additionalConsume());
          enrollmentCommands.cancelServiceFee(
              enrollmentId,
              new CancelServiceFee(
                  command.amount(),
                  command.additionalConsume(),
                  reason,
                  command.requestId(),
                  command.itemId()));
          approvals.consume(
              "SERVICE_FEE_REFUND",
              enrollment.schoolId(),
              enrollmentId,
              amount,
              command.approvalId());
          recordReturn(
              verified,
              enrollment,
              command.requestId(),
              BigDecimal.ZERO,
              amount,
              enrollments.require(enrollmentId).netAmount(),
              "SERVICE");
          releaseExcess(
              command.requestId(),
              verified,
              enrollmentId,
              enrollment.schoolId(),
              enrollment.studentId(),
              enrollments.require(enrollmentId).netAmount());
          rememberRequest(
              verified, command.requestId(), "SERVICE_FEE_REFUND", enrollmentId, digest);
          audit(
              verified,
              "REFUND_REBALANCED",
              enrollmentId,
              enrollment.schoolId(),
              amount,
              "service_fee_refund");
          return serviceFeeRefundResult(enrollmentId, command.requestId(), amount);
        });
  }

  @Override
  public ServiceFeeRefundResult reverseServiceFeeRefund(
      UUID enrollmentId, ReverseServiceFeeRefundCommand command) {
    // 旧接口不得绕过原单核实、审批及执行分岗。
    throw new FundsConflict("USE_STAGED_SERVICE_REVERSAL");
  }

  private ServiceFeeRefundResult serviceFeeRefundResult(
      UUID enrollmentId, UUID refundId, BigDecimal amount) {
    var enrollment = enrollments.require(enrollmentId);
    return new ServiceFeeRefundResult(
        enrollmentId,
        refundId,
        money(amount),
        money(enrollment.serviceFeeRefunded()),
        money(enrollment.netAmount()),
        money(activeAllocatedByEnrollment(enrollmentId)),
        money(accountTotal(enrollment.studentId())),
        money(availableBalance(enrollment.studentId())));
  }

  @Override
  public CashRefundView prepareCashRefund(PrepareCashRefund command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return prepareWithTrace(command);
    }
  }

  // 兼容旧入口，只能读取已审批且已冻结的单据，绝不另建冻结。
  private CashRefundView prepareWithTrace(PrepareCashRefund command) {
    if (command == null || command.requestId() == null || command.enrollmentId() == null)
      throw new IllegalArgumentException("需要请求身份和报名");
    var actor = actors.requireAction("REFUND_PAY");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var enrollment = enrollments.require(command.enrollmentId());
          if (!actors
              .requireActionInTransaction("REFUND_PAY")
              .schools()
              .contains(enrollment.schoolId())) throw new AccessDeniedException("无退款权限");
          if (command.approvalId() == null)
            throw new org.teraschool.approval.api.ApprovalConflict("APPROVAL_REQUIRED");
          var rows =
              sql.fetch(
                  "select id from funds.cash_refund where approval_id=? and enrollment_id=? and amount=? and (?::uuid is null or source_receipt_id=?) and phase='READY' and status='PREPARED'",
                  command.approvalId(),
                  command.enrollmentId(),
                  moneyAmount(command.amount(), "金额"),
                  command.sourceReceiptId(),
                  command.sourceReceiptId());
          if (rows.size() != 1) throw new FundsConflict("REFUND_APPROVAL_MISMATCH");
          return cashRefundView(requireCashRefund(rows.getFirst().get(0, UUID.class)));
        });
  }

  @Override
  public java.util.Map<UUID, java.util.List<Payment>> payments(java.util.List<UUID> approvals) {
    if (approvals.isEmpty()) return java.util.Map.of();
    var result = new java.util.HashMap<UUID, java.util.List<Payment>>();
    for (var r :
        sql.fetch(
            "select id,approval_id,status,phase from funds.cash_refund where approval_id=any(?::uuid[]) order by prepared_at,id",
            (Object) approvals.toArray(UUID[]::new))) {
      String state = r.get("status", String.class);
      result
          .computeIfAbsent(r.get("approval_id", UUID.class), key -> new java.util.ArrayList<>())
          .add(
              new Payment(
                  r.get("id", UUID.class),
                  "PREPARED".equals(state) ? r.get("phase", String.class) : state));
    }
    return result;
  }

  @Override
  public void reserve(
      UUID approvalId,
      org.teraschool.approval.api.CreateApprovalRequest command,
      BigDecimal amount) {
    var actor = actors.requireActionInTransaction("REFUND_APPLY");
    var e = enrollments.require(command.enrollmentId());
    if (!actor.schools().contains(e.schoolId())) throw new AccessDeniedException("无退款申请权限");
    lockStudent(e.studentId());
    if (command.refundSources() != null
        && command.refundSources().stream()
            .anyMatch(x -> x != null && x.groupPaymentId() != null)) {
      if (command.destination() != null || amount == null || amount.signum() <= 0)
        throw new FundsConflict("REFUND_DESTINATION_INVALID");
      var seenGroups = new HashSet<UUID>();
      var totalGroup = BigDecimal.ZERO;
      UUID room = null;
      for (var part : command.refundSources()) {
        if (part == null || part.groupPaymentId() == null || !seenGroups.add(part.groupPaymentId()))
          throw new FundsConflict("REFUND_SOURCE_REQUIRED");
        var value = moneyAmount(part.amount(), "团培原路金额");
        var id = UUID.randomUUID();
        var source = groupRefunds.hold(part.groupPaymentId(), e.id(), id, value);
        if (!java.util.Objects.equals(source.receiptId(), part.receiptId())
            || room != null && !room.equals(source.classId()))
          throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
        room = source.classId();
        String channel = source.method();
        if (source.receiptId() != null) {
          refundSource(e, source.receiptId(), value);
          var receipt = requireReceiptForUpdate(source.receiptId());
          if ("DEPOSIT".equals(receipt.get("purpose"))
              || availableBalance(e.studentId()).compareTo(value) < 0)
            throw new FundsConflict("INSUFFICIENT_AVAILABLE");
          channel = receipt.get("method", String.class);
        }
        var reservation = UUID.randomUUID();
        sql.execute(
            "insert into funds.reservation(id,tenant_id,student_id,amount,refund_id,group_only) values (?,?,?,?,?,?)",
            reservation,
            actor.tenantId(),
            e.studentId(),
            value,
            id,
            source.receiptId() == null);
        sql.execute(
            "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,reservation_id,amount,source_receipt_id,approval_id,applicant,payee,channel,group_payment_id,phase) values (?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING')",
            id,
            actor.tenantId(),
            e.schoolId(),
            e.studentId(),
            e.id(),
            reservation,
            value,
            source.receiptId(),
            approvalId,
            actor.accountId(),
            source.payer(),
            channel,
            part.groupPaymentId());
        audit(
            actor,
            "RESERVATION_CREATED",
            id,
            e.schoolId(),
            value,
            "group:" + part.groupPaymentId());
        totalGroup = totalGroup.add(value);
      }
      if (totalGroup.compareTo(amount) != 0)
        throw new FundsConflict("REFUND_SOURCE_TOTAL_MISMATCH");
      return;
    }
    if (amount == null
        || amount.signum() <= 0
        || amount.compareTo(availableBalance(e.studentId())) > 0)
      throw new FundsConflict("INSUFFICIENT_AVAILABLE");
    var payee = text(command.payee(), 100, "原收款人");
    if (payee == null) throw new IllegalArgumentException("需要核实原付款人");
    var sources = command.refundSources();
    if (sources == null || sources.isEmpty()) {
      var candidates =
          sql.fetch(
              "select r.id from funds.unreversed_receipt r where r.school_id=? and r.student_id=? and r.status='CONFIRMED' and r.purpose<>'DEPOSIT' and (r.intended_enrollment_id=? or exists(select 1 from funds.allocation a where a.receipt_id=r.id and a.enrollment_id=?))",
              e.schoolId(),
              e.studentId(),
              e.id(),
              e.id());
      if (candidates.size() != 1) throw new FundsConflict("REFUND_SOURCE_REQUIRED");
      sources =
          List.of(
              new org.teraschool.approval.api.CreateApprovalRequest.RefundSource(
                  candidates.getFirst().get(0, UUID.class), amount.toPlainString()));
    }
    var total = BigDecimal.ZERO;
    var seen = new HashSet<UUID>();
    for (var part : sources) {
      if (part == null || part.receiptId() == null || !seen.add(part.receiptId()))
        throw new FundsConflict("REFUND_SOURCE_REQUIRED");
      var value = moneyAmount(part.amount(), "来源金额");
      if (groupRefunds.groupReceipt(part.receiptId()))
        throw new FundsConflict("GROUP_REFUND_REQUIRED");
      var source = refundSource(e, part.receiptId(), value);
      var receipt = requireReceiptForUpdate(source);
      if ("DEPOSIT".equals(receipt.get("purpose"))
          || (!e.id().equals(receipt.get("intended_enrollment_id"))
              && sql.fetchOne(
                      "select 1 from funds.allocation where receipt_id=? and enrollment_id=? limit 1",
                      source,
                      e.id())
                  == null)) throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
      var d = command.destination();
      if (sql.fetchOne(
              "select 1 from funds.cash_refund where source_receipt_id=? and status='PREPARED' and (? or original_payer is not null or payee is distinct from ?) limit 1",
              source,
              d != null,
              payee)
          != null) throw new FundsConflict("REFUND_DESTINATION_PENDING");
      var id = UUID.randomUUID();
      var reservation = UUID.randomUUID();
      sql.execute(
          "insert into funds.reservation(id,tenant_id,student_id,amount,refund_id) values (?,?,?,?,?)",
          reservation,
          actor.tenantId(),
          e.studentId(),
          value,
          id);
      sql.execute(
          "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,reservation_id,amount,source_receipt_id,approval_id,applicant,payee,channel,original_payer,bank_tail,phase) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING')",
          id,
          actor.tenantId(),
          e.schoolId(),
          e.studentId(),
          e.id(),
          reservation,
          value,
          source,
          approvalId,
          actor.accountId(),
          d == null ? payee : d.recipient().trim(),
          d == null ? receipt.get("method", String.class) : d.channel(),
          d == null ? null : payee,
          d == null ? null : d.bankTail());
      audit(actor, "RESERVATION_CREATED", id, e.schoolId(), value, "approval");
      total = total.add(value);
    }
    if (total.compareTo(amount) != 0) throw new FundsConflict("REFUND_SOURCE_TOTAL_MISMATCH");
  }

  @Override
  public void resolve(UUID approvalId, boolean approved) {
    var actor = actors.requireIdentityInTransaction();
    var rows =
        sql.fetch(
            "select id,student_id,school_id,reservation_id,amount,group_payment_id from funds.cash_refund where approval_id=? and phase='PENDING' and status='PREPARED' for update",
            approvalId);
    if (rows.isEmpty() && approved) throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
    for (var row : rows) {
      var id = row.get("id", UUID.class);
      lockStudent(row.get("student_id", UUID.class));
      if (approved)
        sql.execute("update funds.cash_refund set phase='READY',version=version+1 where id=?", id);
      else {
        sql.execute(
            "update funds.cash_refund set status='CANCELLED',version=version+1 where id=?", id);
        settleHold(row, "RELEASED");
        audit(
            actor,
            "RESERVATION_RELEASED",
            id,
            row.get("school_id", UUID.class),
            row.get("amount", BigDecimal.class),
            "approval");
      }
    }
  }

  private void settleHold(Record row, String status) {
    if (row.get("group_payment_id") != null)
      groupRefunds.resolveGroupHold(row.get("id", UUID.class), status);
    if (sql.execute(
            "update funds.reservation set status=? where id=? and refund_id=? and amount=? and status='ACTIVE'",
            status,
            row.get("reservation_id", UUID.class),
            row.get("id", UUID.class),
            row.get("amount", BigDecimal.class))
        != 1) throw new FundsConflict("RESERVATION_NOT_ACTIVE");
  }

  private void checkPayer(Record row, Actor actor, UUID school) {
    boolean combined = false;
    try {
      combined =
          actors.requireActionInTransaction("REFUND_COMBINED_PAY").schools().contains(school);
    } catch (AccessDeniedException denied) {
      /* 默认三人分岗 */
    }
    approvals.checkPayer(row.get("approval_id", UUID.class), school, actor.accountId(), combined);
  }

  @Override
  public CashRefundView confirmCashRefundPaid(UUID id, ConfirmCashRefund command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return confirmPaidWithTrace(id, command);
    }
  }

  private CashRefundView confirmPaidWithTrace(UUID id, ConfirmCashRefund command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要退款单和版本");
    var reference = text(command.reference(), 100, "支付凭据");
    if (reference == null) throw new IllegalArgumentException("需要实际支付凭据");
    var result = command.result() == null ? "PAID" : command.result();
    var executing = "EXECUTE".equals(result);
    var paidAt = command.paidAt();
    if (paidAt != null && !Set.of("PAID", "VERIFIED_PAID").contains(result))
      throw new IllegalArgumentException("非支付成功结果不能填写实付时间");
    var pay =
        executing ? actors.requireAction("REFUND_EXECUTE") : actors.requireAction("REFUND_PAY");
    return tx.execute(
        pay.tenantId(),
        () -> {
          schools.lockTenant(pay.tenantId());
          var verified =
              executing
                  ? actors.requireActionInTransaction("REFUND_EXECUTE")
                  : actors.requireActionInTransaction("REFUND_PAY");
          var row = requireCashRefundForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的现金退款权限");
          if (!schools.require(schoolId).active())
            throw new AccessDeniedException("学校已停用，不能确认退款已付");
          if (!"PREPARED".equals(row.get("status", String.class)))
            throw new FundsConflict("CASH_REFUND_NOT_PREPARED");
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new FundsConflict("VERSION_CONFLICT");
          var amount = row.get("amount", BigDecimal.class);
          checkPayer(row, verified, schoolId);
          var phase = row.get("phase", String.class);
          var executor = row.get("executor_id", UUID.class);
          if (executing) {
            if (!Set.of("READY", "FAILED").contains(phase))
              throw new FundsConflict(
                  "UNKNOWN".equals(phase) ? "REFUND_RESULT_UNKNOWN" : "REFUND_RESULT_INVALID");
            periods.requireOpen(schoolId, businessDate());
            if (row.get("group_payment_id") != null) groupRefunds.checkGroupHold(id);
          } else {
            if ("UNKNOWN".equals(phase)) {
              if (!Set.of("VERIFIED_PAID", "VERIFIED_UNPAID").contains(result))
                throw new FundsConflict("REFUND_RESULT_UNKNOWN");
              if (!actors
                  .requireActionInTransaction("REFUND_RECONCILE")
                  .schools()
                  .contains(schoolId)) throw new AccessDeniedException("需要退款对账权限");
              // 旧待对账单只能从原事件追溯经办人，不能以当前核实人代填。
              if (executor == null) {
                var event =
                    sql.fetchOne(
                        "select actor_id from funds.refund_result_event where refund_id=? and result='UNKNOWN' order by created_at desc,id desc limit 1",
                        id);
                if (event != null) executor = event.get(0, UUID.class);
              }
            } else if (!"EXECUTING".equals(phase)
                || !Set.of("PAID", "FAILED", "UNKNOWN").contains(result))
              throw new FundsConflict("REFUND_RESULT_INVALID");
            if (executor == null) throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
            if (verified.accountId().equals(executor)
                && (!executor.equals(row.get("applicant")) || "UNKNOWN".equals(phase)))
              throw new FundsConflict("REFUND_ROLE_CONFLICT");
          }
          sql.execute(
              "insert into funds.refund_result_event(tenant_id,refund_id,actor_id,result,evidence) values (?,?,?,?,?)",
              pay.tenantId(),
              id,
              pay.accountId(),
              result,
              reference);
          if (executing) {
            sql.execute(
                "update funds.cash_refund set phase='EXECUTING',executor_id=?,reference=?,version=version+1 where id=?",
                verified.accountId(),
                reference,
                id);
            return cashRefundView(requireCashRefund(id));
          }
          if (!result.equals("PAID") && !result.equals("VERIFIED_PAID")) {
            sql.execute(
                "update funds.cash_refund set phase=?,reference=?,version=version+1 where id=?",
                result.equals("UNKNOWN") ? "UNKNOWN" : "FAILED",
                reference,
                id);
            return cashRefundView(requireCashRefund(id));
          }
          var studentId = row.get("student_id", UUID.class);
          if (paidAt == null) throw new IllegalArgumentException("须按回单填写实际付款时间");
          var times =
              sql.fetchOne(
                  "select clock_timestamp() as confirmed,max(created_at) as started from funds.refund_result_event where refund_id=? and result='EXECUTE'",
                  id);
          var confirmed = times.get("confirmed", java.time.OffsetDateTime.class);
          var started = times.get("started", java.time.OffsetDateTime.class);
          if (started == null) started = row.get("prepared_at", java.time.OffsetDateTime.class);
          if (started == null || paidAt.isBefore(started.withNano(0)) || paidAt.isAfter(confirmed))
            throw new FundsConflict("REFUND_PAYMENT_TIME_INVALID");
          periods.requireOpen(
              schoolId,
              paidAt.atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate());
          lockStudent(studentId);
          int updated =
              sql.execute(
                  "update funds.cash_refund set status='PAID',reference=?,paid_at=?::timestamptz,confirmed_at=?::timestamptz,"
                      + "paid_by=?,version=version+1 where id=? and version=? and status='PREPARED'",
                  reference,
                  paidAt,
                  confirmed,
                  executor,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new FundsConflict("VERSION_CONFLICT");
          settleHold(row, "SETTLED");
          if (row.get("group_payment_id") == null || row.get("source_receipt_id") != null)
            sql.execute(
                "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id)"
                    + " values (?,?,'CASH_REFUND',?,?)",
                pay.tenantId(),
                studentId,
                amount.negate(),
                id);
          audit(pay, "CASH_REFUND_PAID", id, schoolId, amount, "paid");
          return cashRefundView(requireCashRefund(id));
        });
  }

  @Override
  public CashRefundView cancelCashRefund(UUID id, FundsVersion command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return cancelRefundWithTrace(id, command);
    }
  }

  private CashRefundView cancelRefundWithTrace(UUID id, FundsVersion command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要退款单和版本");
    var pay = actors.requireAction("REFUND_CANCEL");
    return tx.execute(
        pay.tenantId(),
        () -> {
          schools.lockTenant(pay.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_CANCEL");
          var row = requireCashRefundForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的现金退款权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能取消退款");
          if (!"PREPARED".equals(row.get("status", String.class)))
            throw new FundsConflict("CASH_REFUND_NOT_PREPARED");
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new FundsConflict("VERSION_CONFLICT");
          if (!Set.of("READY", "FAILED").contains(row.get("phase")))
            throw new FundsConflict("REFUND_CANCEL_BLOCKED");
          checkPayer(row, verified, schoolId);
          int updated =
              sql.execute(
                  "update funds.cash_refund set status='CANCELLED',version=version+1"
                      + " where id=? and version=? and status='PREPARED'",
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new FundsConflict("VERSION_CONFLICT");
          settleHold(row, "RELEASED");
          audit(
              pay,
              "RESERVATION_RELEASED",
              id,
              schoolId,
              row.get("amount", BigDecimal.class),
              "cancelled");
          return cashRefundView(requireCashRefund(id));
        });
  }

  private RefundResult refundResult(UUID enrollmentId) {
    var enrollment = enrollments.require(enrollmentId);
    var allocated = activeAllocatedByEnrollment(enrollmentId);
    return new RefundResult(
        enrollmentId,
        hours(enrollment.cancelledHours()),
        money(refundedAmount(enrollmentId)),
        money(enrollment.netAmount()),
        money(allocated),
        money(accountTotal(enrollment.studentId())),
        money(availableBalance(enrollment.studentId())));
  }

  private BigDecimal activeAllocatedByEnrollment(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from funds.allocation"
                    + " where enrollment_id=? and status='ACTIVE'",
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private Record requireCashRefund(UUID id) {
    var row =
        sql.fetchOne(
            "select id,enrollment_id,student_id,school_id,reservation_id,amount,status,reference,"
                + "prepared_at,paid_at,confirmed_at,version,source_receipt_id,approval_id,phase,payee,channel,original_payer,bank_tail,group_payment_id from funds.cash_refund where id=?",
            id);
    if (row == null) throw new AccessDeniedException("退款单不存在或不可访问");
    return row;
  }

  private Record requireCashRefundForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,enrollment_id,student_id,school_id,reservation_id,amount,status,reference,"
                + "prepared_at,paid_at,confirmed_at,version,source_receipt_id,approval_id,phase,payee,channel,original_payer,bank_tail,executor_id,applicant,group_payment_id from funds.cash_refund where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("退款单不存在或不可访问");
    return row;
  }

  private CashRefundView cashRefundView(Record row) {
    var links =
        sql.fetch(
            "select p.receipt_id,r.amount from funds.payment_recovery p join funds.receipt r on r.id=p.receipt_id where p.refund_id=? and r.status='CONFIRMED' order by p.created_at,p.receipt_id",
            row.get("id", UUID.class));
    var ids = links.getValues("receipt_id", UUID.class);
    var total =
        links.getValues("amount", BigDecimal.class).stream()
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    return new CashRefundView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("student_id", UUID.class),
        money(row.get("amount", BigDecimal.class)),
        "PREPARED".equals(row.get("status")) && !"READY".equals(row.get("phase"))
            ? row.get("phase", String.class)
            : row.get("status", String.class),
        row.get("reference", String.class),
        instant(row.get("prepared_at", java.time.OffsetDateTime.class)),
        instant(row.get("paid_at", java.time.OffsetDateTime.class)),
        instant(row.get("confirmed_at", java.time.OffsetDateTime.class)),
        row.get("version", Long.class),
        row.get("source_receipt_id", UUID.class),
        row.get("approval_id", UUID.class),
        row.get("payee", String.class),
        row.get("channel", String.class),
        row.get("original_payer", String.class),
        row.get("bank_tail", String.class),
        ids.size() == 1 && total.compareTo(row.get("amount", BigDecimal.class)) == 0
            ? ids.getFirst()
            : null,
        money(total),
        ids,
        row.get("group_payment_id", UUID.class));
  }

  private String instant(java.time.OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  // 退课按原成交价分摊，消课仍按结算模式。累计折扣取整后作差，尾分只分配一次。
  private BigDecimal cancellationAmount(
      EnrollmentAccess.EnrollmentRef e, BigDecimal hours, UUID courseId, BigDecimal requested) {
    var total = consumption.consumed(e.id());
    var purchased = e.hours();
    var available = purchased.subtract(total.hours()).subtract(e.cancelledHours());
    var net = e.price().subtract(discountOf(e));
    var balance = refundableMoney(e);
    if (courseId != null) {
      var selected =
          e.courses().stream()
              .filter(c -> courseId.equals(c.curriculumId()))
              .findFirst()
              .orElseThrow(() -> new FundsConflict("CURRICULUM_NOT_IN_ENROLLMENT"));
      if (e.courses().size() > 1) {
        var gross =
            e.courses().stream()
                .map(EnrollmentAccess.CourseRef::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (gross.signum() <= 0 || gross.compareTo(e.price()) != 0)
          throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
        var prefix = BigDecimal.ZERO;
        var allocatedDiscount = BigDecimal.ZERO;
        var unknownHours = total.hours();
        var unknownAmount = total.amount();
        var unknownCancelled = e.cancelledHours();
        for (var course : e.courses()) {
          prefix = prefix.add(course.amount());
          var discount = discountOf(e).multiply(prefix).divide(gross, 2, RoundingMode.HALF_UP);
          var used = consumption.consumed(e.id(), course.curriculumId());
          unknownHours = unknownHours.subtract(used.hours());
          unknownAmount = unknownAmount.subtract(used.amount());
          unknownCancelled = unknownCancelled.subtract(course.cancelledHours());
          if (course == selected) {
            purchased = course.hours();
            available = purchased.subtract(course.cancelledHours()).subtract(used.hours());
            net = course.amount().subtract(discount.subtract(allocatedDiscount));
            balance = net.subtract(used.amount()).subtract(course.cancelledAmount());
          }
          allocatedDiscount = discount;
        }
        if (unknownHours.signum() != 0
            || unknownAmount.signum() != 0
            || unknownCancelled.signum() != 0) throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
      }
    }
    if (hours.compareTo(available) > 0 || purchased.signum() <= 0)
      throw new FundsConflict("HOURS_EXCEED_REFUNDABLE");
    var calculated =
        hours.compareTo(available) == 0
            ? balance
            : net.multiply(hours).divide(purchased, 2, RoundingMode.HALF_UP);
    if (calculated.signum() <= 0
        || calculated.compareTo(balance) > 0
        || (requested != null && requested.compareTo(balance) > 0))
      throw new FundsConflict("HOURS_EXCEED_REFUNDABLE");
    return calculated;
  }

  private BigDecimal discountOf(EnrollmentAccess.EnrollmentRef enrollment) {
    return enrollment.discount() == null ? BigDecimal.ZERO : enrollment.discount();
  }

  /** 净应收内尚未消耗、尚未退出的金额，是任何一次退费的累计上限。 */
  private BigDecimal refundableMoney(EnrollmentAccess.EnrollmentRef enrollment) {
    var gross =
        enrollment.settlementMode() == 1 || enrollment.settlementMode() == 4
            ? enrollment.price()
            : enrollment.courses().stream()
                .map(EnrollmentAccess.CourseRef::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    var net = gross.subtract(discountOf(enrollment));
    var consumed = consumption.consumed(enrollment.id()).amount();
    return net.subtract(consumed).subtract(refundedAmount(enrollment.id()));
  }

  /** 历史项目冲销才回查原收款月。 */
  private LocalDate originalReceiptDate(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select max(r.occurred_on) as occurred_on from funds.allocation a"
                    + " join funds.receipt r on r.id=a.receipt_id"
                    + " where a.enrollment_id=?",
                enrollmentId)
            .get("occurred_on", LocalDate.class);
    if (value == null) value = receiptDateOfEnrollment(enrollmentId);
    return value == null ? LocalDate.now() : value;
  }

  private LocalDate receiptDateOfEnrollment(UUID enrollmentId) {
    return sql.fetchOne(
            "select max(occurred_on) as occurred_on from funds.receipt"
                + " where intended_enrollment_id=? and status='CONFIRMED'",
            enrollmentId)
        .get("occurred_on", LocalDate.class);
  }

  private BigDecimal refundedAmount(UUID enrollmentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from enrollment.hours_cancellation"
                    + " where enrollment_id=?",
                enrollmentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  @Override
  public String exportReceiptsCsv(UUID schoolId, String from, String to) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("FUNDS");
      if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
        throw new AccessDeniedException("无该学校的收款读取权限");
      var start =
          from == null || from.isBlank()
              ? LocalDate.now().minusDays(30)
              : businessDate(from, "开始日期");
      var end = to == null || to.isBlank() ? LocalDate.now() : businessDate(to, "结束日期");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            if (!actors
                    .requireResourceScopeInTransaction("FUNDS")
                    .readableSchoolIds()
                    .contains(schoolId)
                || !actors
                    .requireActionInTransaction("RECEIPTS_EXPORT")
                    .schools()
                    .contains(schoolId)) throw new AccessDeniedException("无本校导出权限");

            var verified = actors.requireResourceScopeInTransaction("FUNDS");
            if (!verified.readableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("无该学校的收款读取权限");
            var amountTypes = actors.requireAmountTypeScopeInTransaction(schoolId, false);
            var query =
                "select s.student_no,s.name as student_name,r.amount,r.method,r.occurred_on,"
                    + "r.status from funds.receipt r"
                    + " join archive.student s on s.id=r.student_id and s.tenant_id=r.tenant_id"
                    + " where r.school_id=? and r.occurred_on between ? and ?"
                    + codedValueFilter("r.purpose", amountTypes)
                    + " order by r.occurred_on, r.id limit 5001";
            var bindings = new ArrayList<Object>();
            bindings.add(schoolId);
            bindings.add(start);
            bindings.add(end);
            addCodedValueBindings(bindings, amountTypes);
            var rows = sql.fetch(query, bindings.toArray());
            org.teraschool.platform.api.CsvExport.requireComplete(rows.size());
            var csv = new StringBuilder();
            csv.append("学员号,学员姓名,金额,方式,收款日期,状态").append(NEWLINE);
            for (var row : rows) {
              csv.append(cell(row.get("student_no", String.class)))
                  .append(',')
                  .append(cell(row.get("student_name", String.class)))
                  .append(',')
                  .append(cell(money(row.get("amount", BigDecimal.class))))
                  .append(',')
                  .append(cell(row.get("method", String.class)))
                  .append(',')
                  .append(row.get("occurred_on", LocalDate.class))
                  .append(',')
                  .append(cell(row.get("status", String.class)))
                  .append(NEWLINE);
            }
            audit(scope, "RECEIPTS_EXPORTED", schoolId, schoolId, "rows=" + rows.size());
            return csv.toString();
          });
    }
  }

  private static final char NEWLINE = (char) 10;

  private static String codedValueFilter(String column, CodedValueScope scope) {
    if (scope.unrestricted()) return "";
    if (scope.itemCodes().isEmpty()) return " and false";
    return " and "
        + column
        + " in ("
        + String.join(",", Collections.nCopies(scope.itemCodes().size(), "?"))
        + ")";
  }

  /** 未关联原收款的存量退款不应被金额类型过滤掉：收据缺失时仍然可见。 */
  private static String codedValueFilterAllowingMissing(String column, CodedValueScope scope) {
    if (scope.unrestricted()) return "";
    if (scope.itemCodes().isEmpty()) return " and false";
    return " and ("
        + column
        + " is null or "
        + column
        + " in ("
        + String.join(",", Collections.nCopies(scope.itemCodes().size(), "?"))
        + "))";
  }

  private static void addCodedValueBindings(List<Object> bindings, CodedValueScope scope) {
    if (!scope.unrestricted()) bindings.addAll(new TreeSet<>(scope.itemCodes()));
  }

  private String cell(String value) {
    return org.teraschool.platform.api.CsvExport.cell(value);
  }

  private String hours(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private String requiredText(String value, int max, String label) {
    var text = text(value, max, label);
    if (text == null) throw new IllegalArgumentException(label + "必填");
    return text;
  }

  private String accountNumber(String value) {
    var text = requiredText(value, 40, "银行账号");
    var normalized = text.replace(" ", "").replace("-", "").toUpperCase(Locale.ROOT);
    if (!normalized.matches("[0-9A-Z]{4,40}"))
      throw new IllegalArgumentException("银行账号须为 4-40 位数字或字母");
    return normalized;
  }

  private String currency(String value) {
    var text = value == null || value.isBlank() ? "CNY" : value.strip().toUpperCase(Locale.ROOT);
    if (!"CNY".equals(text)) throw new IllegalArgumentException("银行账号币种暂只支持 CNY");
    return text;
  }

  private String bankAccountStatus(String value) {
    var text = value.strip().toUpperCase(Locale.ROOT);
    if (!BANK_ACCOUNT_STATUSES.contains(text)) throw new IllegalArgumentException("银行账号状态无效");
    return text;
  }

  private boolean bankAccountNumberExists(UUID schoolId, String accountNumber, UUID exceptId) {
    var row =
        exceptId == null
            ? sql.fetchOne(
                "select 1 from funds.school_bank_account where school_id=? and account_number=?",
                schoolId,
                accountNumber)
            : sql.fetchOne(
                "select 1 from funds.school_bank_account where school_id=? and account_number=?"
                    + " and id<>?",
                schoolId,
                accountNumber,
                exceptId);
    return row != null;
  }

  private List<UUID> clearDefaultAccounts(UUID schoolId, UUID exceptId) {
    var rows =
        exceptId == null
            ? sql.fetch(
                "select id from funds.school_bank_account where school_id=? and is_default"
                    + " for update",
                schoolId)
            : sql.fetch(
                "select id from funds.school_bank_account where school_id=? and is_default"
                    + " and id<>? for update",
                schoolId,
                exceptId);
    var ids = rows.getValues("id", UUID.class);
    for (var id : ids) {
      sql.execute(
          "update funds.school_bank_account set is_default=false,version=version+1,"
              + "updated_at=CURRENT_TIMESTAMP where id=?",
          id);
    }
    return ids;
  }

  private void addChange(List<String> changes, String field, Object before, Object after) {
    if (Objects.equals(Objects.toString(before, ""), Objects.toString(after, ""))) return;
    changes.add(field + "=" + Objects.toString(before, "") + "->" + Objects.toString(after, ""));
  }

  private String changed(List<String> changes) {
    var text = String.join(";", changes);
    return text.length() <= 400 ? text : text.substring(0, 400);
  }

  // ---------------------------------------------------------------- 内部

  private Set<UUID> schoolsOf(String action) {
    try {
      return actors.requireAction(action).schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  private void lockStudent(UUID studentId) {
    // 同一学员的资金动作串行，避免并发分配或撤销把同一笔钱用两次。
    sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", "funds:" + studentId);
  }

  private BigDecimal accountTotal(UUID studentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from funds.account_entry where student_id=?",
                studentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private BigDecimal reservedTotal(UUID studentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from funds.reservation"
                    + " where student_id=? and status='ACTIVE' and not group_only",
                studentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private BigDecimal availableBalance(UUID studentId) {
    return accountTotal(studentId).subtract(reservedTotal(studentId));
  }

  private BigDecimal activeAllocated(UUID studentId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(a.amount),0) as total from funds.allocation a"
                    + " join funds.receipt r on r.id=a.receipt_id"
                    + " where r.student_id=? and a.status='ACTIVE'",
                studentId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private BigDecimal activeAllocatedByReceipt(UUID receiptId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from funds.allocation"
                    + " where receipt_id=? and status='ACTIVE'",
                receiptId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private BigDecimal outstandingOf(UUID enrollmentId) {
    return enrollments
        .require(enrollmentId)
        .netAmount()
        .subtract(paymentEvidence.allocated(enrollmentId));
  }

  private UUID refundSource(
      EnrollmentAccess.EnrollmentRef enrollment, UUID source, BigDecimal amount) {
    return refundSource(enrollment, source, amount, false);
  }

  private UUID refundSource(
      EnrollmentAccess.EnrollmentRef enrollment,
      UUID source,
      BigDecimal amount,
      boolean restoring) {
    if (source == null) throw new FundsConflict("REFUND_SOURCE_REQUIRED");
    var chosen = source;
    var receipt = requireReceiptForUpdate(chosen);
    if (!enrollment.schoolId().equals(receipt.get("school_id", UUID.class))
        || !enrollment.studentId().equals(receipt.get("student_id", UUID.class)))
      throw new AccessDeniedException("原收款不属于本校学员");
    if (!"CONFIRMED".equals(receipt.get("status", String.class)))
      throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
    var remaining =
        receipt
            .get("amount", BigDecimal.class)
            .subtract(activeAllocatedByReceipt(chosen))
            .subtract(refundsUsingReceipt(chosen, restoring))
            .subtract(reversedAmount(chosen));
    if (remaining.compareTo(amount) < 0) throw new FundsConflict("REFUND_SOURCE_INSUFFICIENT");
    return chosen;
  }

  private BigDecimal refundsUsingReceipt(UUID receiptId) {
    return refundsUsingReceipt(receiptId, false);
  }

  private BigDecimal refundsUsingReceipt(UUID receiptId, boolean restoring) {
    if (!restoring) {
      var reserved =
          sql.fetchOne(
              "select r.amount from funds.payment_recovery p join funds.receipt r on r.id=p.receipt_id where p.receipt_id=? and not exists(select 1 from funds.allocation a where a.receipt_id=r.id)",
              receiptId);
      if (reserved != null) return reserved.get(0, BigDecimal.class);
    }
    return sql.fetchOne(
            "select coalesce(sum(amount),0) from funds.cash_refund"
                + " where source_receipt_id=? and status in ('PREPARED','PAID')",
            receiptId)
        .get(0, BigDecimal.class);
  }

  private Record requireBankAccount(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,account_name,bank_name,branch_name,account_number,currency,"
                + "is_default,status,version from funds.school_bank_account where id=?",
            id);
    if (row == null) throw new AccessDeniedException("银行账号不存在或不可访问");
    return row;
  }

  private Record requireBankAccountForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,account_name,bank_name,branch_name,account_number,currency,"
                + "is_default,status,version from funds.school_bank_account where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("银行账号不存在或不可访问");
    return row;
  }

  private Record requireReceipt(UUID id) {
    var row =
        sql.fetchOne(
            "select r.id,r.school_id,r.student_id,r.amount,r.method,r.method_label_snapshot,"
                + "r.occurred_on,r.status,r.version,r.purpose,r.purpose_label_snapshot,"
                + "r.intended_enrollment_id,r.void_reason,r.bank_account_id,r.bank_reference,"
                + "r.value_date,r.cleared_on,b.bank_name as bank_name,"
                + "b.account_number as bank_account_number"
                + " from funds.receipt r left join funds.school_bank_account b"
                + " on b.tenant_id=r.tenant_id and b.id=r.bank_account_id where r.id=?",
            id);
    if (row == null) throw new AccessDeniedException("收款不存在或不可访问");
    return row;
  }

  private Record requireReceiptForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select r.id,r.school_id,r.student_id,r.amount,r.method,r.method_label_snapshot,"
                + "r.occurred_on,r.status,r.version,r.purpose,r.purpose_label_snapshot,"
                + "r.intended_enrollment_id,r.void_reason,r.bank_account_id,r.bank_reference,"
                + "r.value_date,r.cleared_on,b.bank_name as bank_name,"
                + "b.account_number as bank_account_number"
                + " from funds.receipt r left join funds.school_bank_account b"
                + " on b.tenant_id=r.tenant_id and b.id=r.bank_account_id where r.id=?"
                + " for update of r",
            id);
    if (row == null) throw new AccessDeniedException("收款不存在或不可访问");
    return row;
  }

  private BigDecimal reversedAmount(UUID receiptId) {
    var value =
        sql.fetchOne(
                "select coalesce(sum(amount),0) as total from funds.receipt_reversal"
                    + " where receipt_id=?",
                receiptId)
            .get("total", BigDecimal.class);
    return value == null ? BigDecimal.ZERO : value;
  }

  private Record requireReversalByReceipt(UUID receiptId) {
    var row =
        sql.fetchOne(
            "select id,school_id,student_id,receipt_id,amount,reason,period,reversed_at"
                + " from funds.receipt_reversal where receipt_id=?",
            receiptId);
    if (row == null) throw new AccessDeniedException("收款冲正记录不存在或不可访问");
    return row;
  }

  private ReceiptReversal reversalView(Record row) {
    return new ReceiptReversal(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("student_id", UUID.class),
        row.get("receipt_id", UUID.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("reason", String.class),
        row.get("period", String.class),
        instant(row.get("reversed_at", java.time.OffsetDateTime.class)));
  }

  private Record requireAllocation(UUID id) {
    var row =
        sql.fetchOne(
            "select id,receipt_id,enrollment_id,amount,status,created_at from funds.allocation where id=?",
            id);
    if (row == null) throw new AccessDeniedException("分配不存在或不可访问");
    return row;
  }

  private Record requireAllocationForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,receipt_id,enrollment_id,amount,status from funds.allocation where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("分配不存在或不可访问");
    return row;
  }

  private Receipt receiptView(Record row, String studentName) {
    var amount = row.get("amount", BigDecimal.class);
    var allocated = activeAllocatedByReceipt(row.get("id", UUID.class));
    return new Receipt(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("student_id", UUID.class),
        studentName,
        money(amount),
        money(allocated),
        money(
            amount
                .subtract(allocated)
                .subtract(refundsUsingReceipt(row.get("id", UUID.class)))
                .subtract(reversedAmount(row.get("id", UUID.class)))),
        row.get("method", String.class),
        row.get("occurred_on", LocalDate.class).toString(),
        row.get("status", String.class),
        row.get("version", Long.class),
        row.get("purpose", String.class),
        row.get("intended_enrollment_id", UUID.class),
        row.get("void_reason", String.class),
        row.get("method_label_snapshot", String.class),
        row.get("purpose_label_snapshot", String.class),
        row.get("bank_account_id", UUID.class),
        bankAccountLabel(
            row.get("bank_name", String.class), row.get("bank_account_number", String.class)),
        row.get("bank_reference", String.class),
        date(row, "value_date"),
        date(row, "cleared_on"));
  }

  private BankAccount bankAccountView(Record row) {
    return new BankAccount(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("account_name", String.class),
        row.get("bank_name", String.class),
        row.get("branch_name", String.class),
        row.get("account_number", String.class),
        row.get("currency", String.class),
        row.get("is_default", Boolean.class),
        row.get("status", String.class),
        row.get("version", Long.class));
  }

  private String date(Record row, String column) {
    var value = row.get(column, LocalDate.class);
    return value == null ? null : value.toString();
  }

  private String bankAccountLabel(String bankName, String accountNumber) {
    if (accountNumber == null) return null;
    var tail =
        accountNumber.length() <= 4
            ? accountNumber
            : accountNumber.substring(accountNumber.length() - 4);
    return (bankName == null || bankName.isBlank() ? "" : bankName + " ") + "****" + tail;
  }

  private Allocation allocationView(Record row) {
    return new Allocation(
        row.get("id", UUID.class),
        row.get("receipt_id", UUID.class),
        row.get("enrollment_id", UUID.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("status", String.class),
        row.get("created_at", java.time.OffsetDateTime.class) == null
            ? null
            : row.get("created_at", java.time.OffsetDateTime.class).toInstant().toString());
  }

  private String method(String value) {
    var text = value == null ? "CASH" : value.strip().toUpperCase(Locale.ROOT);
    if (!METHODS.contains(text)) throw new IllegalArgumentException("收款方式无效");
    return text;
  }

  private String configuredLabel(
      UUID schoolId, String dictionaryCode, String itemCode, String fallback, String label) {
    for (var item : dictionaries.list(schoolId, dictionaryCode, true)) {
      if (!itemCode.equals(item.itemCode())) continue;
      if (!item.active()) throw new IllegalArgumentException(label + "已停用，请重新选择");
      return item.label();
    }
    return fallback;
  }

  private static String defaultMethodLabel(String method) {
    return switch (method) {
      case "CASH" -> "现金";
      case "BANK" -> "银行转账";
      default -> "其他";
    };
  }

  private static String defaultPurposeLabel(String purpose) {
    return switch (purpose) {
      case "DEPOSIT" -> "定金";
      case "TUITION" -> "学费";
      default -> "预收或历史收款";
    };
  }

  private BigDecimal moneyAmount(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "必填");
    var text = value.strip();
    if (!DECIMAL.matcher(text).matches())
      throw new IllegalArgumentException(label + "须为最多两位小数的十进制数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() <= 0) throw new IllegalArgumentException(label + "必须大于零");
    return amount;
  }

  private LocalDate businessDate(String value, String label) {
    if (value == null || value.isBlank()) return LocalDate.now();
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  private UUID previousRequest(Actor actor, UUID requestId, String fingerprint) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint from funds.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class)))
      throw new FundsConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private UUID previousRequest(Actor actor, UUID requestId, String fingerprint, String kind) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint,kind from funds.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class))
        || !kind.equals(row.get("kind", String.class)))
      throw new FundsConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(Actor actor, UUID requestId, UUID resource, String fingerprint) {
    rememberRequest(actor, requestId, "RECEIPT", resource, fingerprint);
  }

  private void rememberRequest(
      Actor actor, UUID requestId, String kind, UUID resource, String fingerprint) {
    sql.execute(
        "insert into funds.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        requestId,
        kind,
        resource,
        fingerprint);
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

  private String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private void audit(
      Actor actor, String action, UUID resource, UUID school, BigDecimal amount, String fields) {
    sql.execute(
        "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,amount,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        amount,
        fields,
        RequestTrace.id());
  }

  private void audit(
      ResourceScope scope, String action, UUID resource, UUID school, String fields) {
    audit(scope.reader(), action, resource, school, null, fields);
  }

  private List<HoursReversal> returnsFor(UUID id) {
    return sql.fetch(
            "select h.*,coalesce(c.attempt,0)+1 round_no,c.outcome,c.reason,coalesce((select max(stage) from funds.hours_step where cancellation_id=h.id and attempt=coalesce(c.attempt,0)+1),0) stage,(select note from funds.hours_step where cancellation_id=h.id and attempt=coalesce(c.attempt,0)+1 and stage=1) proof from funds.hours_return h left join lateral (select attempt,outcome,reason from funds.correction_closed where cancellation_id=h.id order by attempt desc limit 1)c on true where h.enrollment_id=? order by h.created_at desc",
            id)
        .map(
            r ->
                new HoursReversal(
                    r.get("id", UUID.class),
                    r.get("business_date", LocalDate.class).toString(),
                    hours(r.get("hours", BigDecimal.class)),
                    money(r.get("amount", BigDecimal.class)),
                    money(r.get("released", BigDecimal.class)),
                    r.get("stage", Integer.class),
                    r.get("proof", String.class),
                    r.get("kind", String.class),
                    r.get("round_no", Integer.class),
                    r.get("outcome", String.class),
                    r.get("reason", String.class)));
  }

  public List<HoursReversal> hoursReversals(UUID id) {
    var scope = actors.requireResourceScope("FUNDS");
    return tx.execute(
        scope.tenantId(),
        () -> {
          if (!actors
              .requireResourceScopeInTransaction("FUNDS")
              .readableSchoolIds()
              .contains(enrollments.require(id).schoolId()))
            throw new AccessDeniedException("无资金查看权限");
          return returnsFor(id);
        });
  }

  public HoursReversal advanceHours(UUID id, UUID original, HoursReversal.ReversalStep step) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return advanceWithTrace(id, original, step);
    }
  }

  private HoursReversal advanceWithTrace(UUID id, UUID original, HoursReversal.ReversalStep step) {
    if (step == null || step.action() == null) throw new IllegalArgumentException("请选择操作");
    var note = text(step.note(), 200, "冲正依据");
    if (note == null || note.isBlank()) throw new IllegalArgumentException("请填写冲正依据");
    int stage = List.of("SUBMIT", "VERIFY", "APPROVE", "EXECUTE").indexOf(step.action()) + 1;
    boolean close = Set.of("WITHDRAW", "REJECT_VERIFY", "REJECT_APPROVE").contains(step.action());
    if (close)
      stage =
          switch (step.action()) {
            case "WITHDRAW" -> 1;
            case "REJECT_VERIFY" -> 2;
            default -> 3;
          };
    final int nextStage = stage;
    var actor =
        switch (stage) {
          case 1 -> actors.requireAction("REFUND_APPLY");
          case 2 -> actors.requireAction("HOURS_REVERSAL_VERIFY");
          case 3 -> actors.requireAction("HOURS_REVERSAL_APPROVE");
          case 4 -> actors.requireAction("HOURS_REVERSAL_EXECUTE");
          default -> throw new IllegalArgumentException("冲正步骤无效");
        };
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified =
              actors.requireActionInTransaction(
                  List.of(
                          "REFUND_APPLY",
                          "HOURS_REVERSAL_VERIFY",
                          "HOURS_REVERSAL_APPROVE",
                          "HOURS_REVERSAL_EXECUTE")
                      .get(nextStage - 1));
          var e = enrollments.require(id);
          var school = e.schoolId();
          if (!verified.schools().contains(school) || !schools.require(school).active())
            throw new AccessDeniedException("无该校冲正权限");
          lockStudent(e.studentId());
          var h =
              sql.fetchOne(
                  "select * from funds.hours_return where id=? and enrollment_id=? and student_id=? and school_id=?",
                  original,
                  id,
                  e.studentId(),
                  school);
          if (h == null) throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
          var round =
              sql.fetchOne(
                      "select coalesce(max(attempt),0)+1 n from funds.correction_closed where cancellation_id=?",
                      original)
                  .get("n", Integer.class);
          if (!round.equals(step.attempt() == null ? 1 : step.attempt()))
            throw new FundsConflict("REVERSAL_STAGE_CHANGED");
          var history =
              sql.fetch(
                  "select actor_id from funds.hours_step where cancellation_id=? and attempt=? order by stage",
                  original,
                  round);
          boolean withdraw = "WITHDRAW".equals(step.action());
          if (withdraw) {
            if (history.isEmpty()
                || history.size() >= 3
                || !history.getFirst().get("actor_id").equals(actor.accountId()))
              throw new FundsConflict("REVERSAL_WITHDRAW_BLOCKED");
          } else {
            if (history.size() != nextStage - 1) throw new FundsConflict("REVERSAL_STAGE_CHANGED");
            if (history.getValues("actor_id", UUID.class).contains(actor.accountId())
                || (nextStage > 1 && actor.accountId().equals(h.get("operator_id"))))
              throw new FundsConflict("REVERSAL_INDEPENDENCE_REQUIRED");
          }
          if (close) {
            sql.execute(
                "insert into funds.correction_closed(tenant_id,cancellation_id,attempt,outcome,actor_id,reason) values (?,?,?,?,?,?)",
                actor.tenantId(),
                original,
                round,
                withdraw ? "WITHDRAW" : "REJECT",
                actor.accountId(),
                note);
            return returnsFor(id).stream()
                .filter(r -> original.equals(r.id()))
                .findFirst()
                .orElseThrow();
          }
          var date = h.get("business_date", LocalDate.class);
          periods.requireOpen(school, date);
          periods.requireOpen(school, businessDate());
          var since = h.get("created_at", java.time.OffsetDateTime.class);
          var used = consumption.consumed(id);
          if (!"ACTIVE".equals(e.status())
              || e.netAmount().compareTo(h.get("net", BigDecimal.class)) != 0
              || used.hours().compareTo(h.get("consumed", BigDecimal.class)) != 0
              || used.amount().compareTo(h.get("consumed_amount", BigDecimal.class)) != 0
              || consumption.transferredSince(id, since)
              || sql.fetchOne(
                      "select 1 from funds.allocation where enrollment_id=? and (created_at>?::timestamptz or released_at>?::timestamptz) limit 1",
                      id,
                      since,
                      since)
                  != null) throw new FundsConflict("REVERSAL_DEPENDENCIES_CHANGED");
          if (sql.fetchOne(
                  "select 1 from funds.cash_refund where enrollment_id=? and (status='PREPARED' or (status='PAID' and paid_at>=?::timestamptz and amount<>(select coalesce(sum(rr.amount),0) from funds.payment_recovery pr join funds.receipt rr on rr.id=pr.receipt_id where pr.refund_id=cash_refund.id and rr.status='CONFIRMED'))) limit 1",
                  id,
                  since)
              != null) throw new FundsConflict("REVERSAL_PAYMENT_BLOCKED");
          var released = h.get("released", BigDecimal.class);
          if (availableBalance(e.studentId()).compareTo(released) < 0)
            throw new FundsConflict("REFUND_SOURCE_INSUFFICIENT");
          var total = BigDecimal.ZERO;
          for (var source :
              sql.fetch(
                  "select a.receipt_id,sum(s.amount) amount from funds.hours_source s join funds.allocation a on a.id=s.allocation_id where s.cancellation_id=? and a.enrollment_id=? and a.status='RELEASED' group by a.receipt_id",
                  original,
                  id)) {
            var value = source.get("amount", BigDecimal.class);
            var receipt = source.get("receipt_id", UUID.class);
            var remaining = value;
            for (var recovered :
                sql.fetch(
                    "select p.receipt_id,rr.amount from funds.payment_recovery p join funds.receipt rr on rr.id=p.receipt_id and rr.status='CONFIRMED' join funds.cash_refund f on f.id=p.refund_id where f.enrollment_id=? and f.source_receipt_id=? and f.paid_at>=?::timestamptz and f.status='PAID' order by f.id",
                    id,
                    receipt,
                    since)) {
              var returned = recovered.get("amount", BigDecimal.class);
              if (returned.compareTo(remaining) > 0)
                throw new FundsConflict("REVERSAL_PAYMENT_BLOCKED");
              remaining = remaining.subtract(returned);
              restoreAllocation(
                  actor, e, recovered.get("receipt_id", UUID.class), returned, nextStage == 4);
            }
            if (sql.fetchOne(
                    "select 1 from funds.allocation where receipt_id=? and (created_at>?::timestamptz or released_at>?::timestamptz) limit 1",
                    receipt,
                    since,
                    since)
                != null) throw new FundsConflict("REVERSAL_DEPENDENCIES_CHANGED");
            total = total.add(value);
            if (remaining.signum() > 0)
              restoreAllocation(actor, e, receipt, remaining, nextStage == 4);
          }
          if (total.compareTo(released) != 0) throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
          if (nextStage == 4) {
            if ("SERVICE".equals(h.get("kind")))
              enrollmentCommands.reverseServiceFeeRefund(
                  id,
                  new ReverseServiceFeeRefund(
                      UUID.randomUUID(), original, historyNote(original, round)));
            else enrollmentCommands.reverseHours(id, original);
            if (enrollments
                    .require(id)
                    .netAmount()
                    .compareTo(e.netAmount().add(h.get("amount", BigDecimal.class)))
                != 0) throw new FundsConflict("REVERSAL_NET_MISMATCH");
          }
          sql.execute(
              "insert into funds.hours_step(tenant_id,cancellation_id,stage,actor_id,note,attempt) values (?,?,?,?,?,?)",
              actor.tenantId(),
              original,
              nextStage,
              actor.accountId(),
              note,
              round);
          return returnsFor(id).stream()
              .filter(r -> original.equals(r.id()))
              .findFirst()
              .orElseThrow();
        });
  }

  private String historyNote(UUID original, int round) {
    return sql.fetchOne(
            "select note from funds.hours_step where cancellation_id=? and attempt=? and stage=1",
            original,
            round)
        .get("note", String.class);
  }

  private void restoreAllocation(
      Actor actor,
      EnrollmentAccess.EnrollmentRef e,
      UUID receipt,
      BigDecimal value,
      boolean execute) {
    refundSource(e, receipt, value, true);
    if (reversalApplicationRow(receipt) != null)
      throw new FundsConflict("REVERSAL_DEPENDENCIES_CHANGED");
    if (!execute) return;
    var allocation = UUID.randomUUID();
    sql.execute(
        "insert into funds.allocation(id,tenant_id,receipt_id,enrollment_id,amount) values (?,?,?,?,?)",
        allocation,
        actor.tenantId(),
        receipt,
        e.id(),
        value);
    sql.execute(
        "insert into funds.account_entry(tenant_id,student_id,kind,amount,source_id) values (?,?,'ALLOCATION',?,?)",
        actor.tenantId(),
        e.studentId(),
        value.negate(),
        allocation);
    audit(actor, "ALLOCATION_CREATED", allocation, e.schoolId(), value, "refund correction");
  }

  public void recordRecovery(UUID refundId, HoursReversal.Recovery recovery) {
    if (recovery == null || recovery.receiptId() == null)
      throw new IllegalArgumentException("需提供实际追回收款单");
    var proof = requiredText(recovery.proof(), 200, "追回凭证");
    var actor = actors.requireAction("REFUND_RECONCILE");
    tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_RECONCILE");
          var payment =
              sql.fetchOne(
                  "select * from funds.cash_refund where id=? and status='PAID' and source_receipt_id is not null for update",
                  refundId);
          if (payment == null || !verified.schools().contains(payment.get("school_id", UUID.class)))
            throw new AccessDeniedException("无此笔已付退款核实权限");
          var e = enrollments.require(payment.get("enrollment_id", UUID.class));
          if (!e.schoolId().equals(payment.get("school_id"))
              || !e.studentId().equals(payment.get("student_id"))
              || !schools.require(e.schoolId()).active())
            throw new FundsConflict("REFUND_SOURCE_UNCLEAR");
          lockStudent(e.studentId());
          var receipt = recovery.receiptId();
          if (actor.accountId().equals(payment.get("paid_by"))
              || sql.fetchOne(
                      "select 1 from funds.refund_result_event where refund_id=? and actor_id=? and result in ('PAID','VERIFIED_PAID') limit 1",
                      refundId,
                      actor.accountId())
                  != null) throw new FundsConflict("REFUND_ROLE_CONFLICT");
          var matched =
              sql.fetchOne(
                  "select r.amount,r.occurred_on from funds.receipt r join funds.cash_refund f on f.id=? where r.id=? and r.student_id=f.student_id and r.school_id=f.school_id and r.id<>f.source_receipt_id and r.amount>0 and r.status='CONFIRMED' and r.purpose<>'DEPOSIT' and (r.intended_enrollment_id is null or r.intended_enrollment_id=f.enrollment_id) and r.created_at>=f.paid_at and r.occurred_on between (f.paid_at at time zone 'Asia/Shanghai')::date and ? and not exists(select 1 from funds.allocation where receipt_id=r.id)",
                  refundId,
                  receipt,
                  businessDate());
          if (matched == null || reversalApplicationRow(receipt) != null)
            throw new FundsConflict("RECOVERY_RECEIPT_MISMATCH");
          periods.requireOpen(e.schoolId(), matched.get("occurred_on", LocalDate.class));
          if (sql.fetchOne("select 1 from funds.payment_recovery where receipt_id=?", receipt)
              != null) throw new FundsConflict("RECOVERY_ALREADY_RECORDED");
          var total =
              sql.fetchOne(
                      "select coalesce(sum(r.amount),0) from funds.payment_recovery p join funds.receipt r on r.id=p.receipt_id where p.refund_id=?",
                      refundId)
                  .get(0, BigDecimal.class);
          var value = matched.get("amount", BigDecimal.class);
          if (total.add(value).compareTo(payment.get("amount", BigDecimal.class)) > 0)
            throw new FundsConflict("RECOVERY_AMOUNT_EXCEEDED");
          refundSource(e, receipt, value);
          if (sql.execute(
                  "insert into funds.payment_recovery(tenant_id,refund_id,receipt_id,reviewer,proof) values (?,?,?,?,?) on conflict do nothing",
                  actor.tenantId(),
                  refundId,
                  receipt,
                  actor.accountId(),
                  proof)
              != 1) throw new FundsConflict("RECOVERY_ALREADY_RECORDED");
          return true;
        });
  }
}
