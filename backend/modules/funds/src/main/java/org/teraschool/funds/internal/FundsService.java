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
public class FundsService implements FundsQueries, FundsCommands {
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
          var fingerprint = fingerprint(parts.toArray(String[]::new));
          var previous = previousRequest(receipt, command.requestId(), fingerprint);
          if (previous != null) return receiptView(requireReceipt(previous), student.name());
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
                  + "bank_account_id,bank_reference,value_date)"
                  + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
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
              bankAccountId == null ? null : valueDate);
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
          if (activeAllocatedByReceipt(id).signum() > 0)
            throw new FundsConflict("RECEIPT_HAS_ALLOCATIONS");
          if (refundsUsingReceipt(id).signum() > 0) throw new FundsConflict("RECEIPT_HAS_REFUNDS");
          var occurredOn = row.get("occurred_on", LocalDate.class);
          periods.requireOpen(schoolId, occurredOn);
          lockStudent(student.id());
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
                  + "f.paid_at,f.version,f.source_receipt_id from funds.cash_refund f "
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
          // 课程维度模式 2/3/5 必须指定课程；模式 1/4 按报名总额退。
          if (mode != 1 && mode != 4 && command.curriculumId() == null)
            throw new FundsConflict("CURRICULUM_REQUIRED");
          periods.requireOpen(schoolId, originalReceiptDate(enrollmentId));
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
          var consumed = consumption.consumed(enrollmentId).hours();
          var refundable =
              enrollment.hours().subtract(consumed).subtract(enrollment.cancelledHours());
          if (hours.compareTo(refundable) > 0) throw new FundsConflict("HOURS_EXCEED_REFUNDABLE");
          // 审批闸门：按策略要求校验并消耗审批单；金额由服务端计算，不接受调用方自报。
          var refundAmount =
              requestedAmount == null
                  ? cancellationAmount(enrollment, hours, command.curriculumId())
                  : requestedAmount;
          // 累计上限按「应收 − 优惠 − 已消费 − 已退」：单次单价正确也不能突破整体净应收。
          if (refundAmount.compareTo(refundableMoney(enrollment)) > 0)
            throw new FundsConflict("HOURS_EXCEED_REFUNDABLE");
          approvals.consume(
              "REFUND_HOURS", schoolId, enrollmentId, refundAmount, command.approvalId());
          var cancellation =
              enrollmentCommands.cancelHours(
                  enrollmentId,
                  new CancelHours(
                      command.hours(), reason, command.curriculumId(), command.amount()));
          rebalance(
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
          periods.requireOpen(enrollment.schoolId(), originalReceiptDate(enrollmentId));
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
          approvals.consume(
              "SERVICE_FEE_REFUND",
              enrollment.schoolId(),
              enrollmentId,
              amount,
              command.approvalId());
          enrollmentCommands.cancelServiceFee(
              enrollmentId,
              new CancelServiceFee(
                  command.amount(),
                  command.additionalConsume(),
                  reason,
                  command.requestId(),
                  command.itemId()));
          rebalance(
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
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (enrollmentId == null
          || command == null
          || command.requestId() == null
          || command.refundId() == null) throw new IllegalArgumentException("需要报名、原退费和冲正请求身份");
      var reason = text(command.reason(), 200, "冲正原因");
      var actor = actors.requireAction("REFUND_APPLY");
      return tx.execute(
          actor.tenantId(),
          () -> {
            schools.lockTenant(actor.tenantId());
            var verified = actors.requireActionInTransaction("REFUND_APPLY");
            var enrollment = enrollments.require(enrollmentId);
            if (!verified.schools().contains(enrollment.schoolId()))
              throw new AccessDeniedException("无该学校的服务费退费冲正权限");
            if (!schools.require(enrollment.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能冲正服务费退费");
            periods.requireOpen(enrollment.schoolId(), originalReceiptDate(enrollmentId));
            lockStudent(enrollment.studentId());
            var digest =
                fingerprint(
                    "SERVICE_FEE_REVERSAL",
                    enrollmentId.toString(),
                    command.refundId().toString(),
                    String.valueOf(reason),
                    String.valueOf(command.approvalId()));
            var previous =
                previousRequest(verified, command.requestId(), digest, "SERVICE_FEE_REVERSAL");
            if (previous != null) {
              var repeated =
                  enrollmentCommands.reverseServiceFeeRefund(
                      enrollmentId,
                      new ReverseServiceFeeRefund(command.requestId(), command.refundId(), reason));
              return serviceFeeRefundResult(
                  enrollmentId, command.refundId(), new BigDecimal(repeated.amount()));
            }
            var reversed =
                enrollmentCommands.reverseServiceFeeRefund(
                    enrollmentId,
                    new ReverseServiceFeeRefund(command.requestId(), command.refundId(), reason));
            var correction =
                new BigDecimal(reversed.amount())
                    .subtract(new BigDecimal(reversed.additionalConsume()));
            if (correction.signum() > 0) {
              if (availableBalance(enrollment.studentId()).compareTo(correction) < 0)
                throw new FundsConflict("INSUFFICIENT_AVAILABLE_BALANCE_FOR_REVERSAL");
            }
            var approvalAmount = correction.abs();
            if (approvalAmount.signum() == 0) approvalAmount = new BigDecimal(reversed.amount());
            approvals.consume(
                "SERVICE_FEE_REVERSAL",
                enrollment.schoolId(),
                enrollmentId,
                approvalAmount,
                command.approvalId());
            rebalance(
                verified,
                enrollmentId,
                enrollment.schoolId(),
                enrollment.studentId(),
                new BigDecimal(reversed.netAmount()));
            rememberRequest(
                verified, command.requestId(), "SERVICE_FEE_REVERSAL", enrollmentId, digest);
            audit(
                verified,
                "REFUND_REBALANCED",
                enrollmentId,
                enrollment.schoolId(),
                correction,
                "service_fee_refund_reversal");
            return serviceFeeRefundResult(
                enrollmentId, command.refundId(), new BigDecimal(reversed.amount()));
          });
    }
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

  private CashRefundView prepareWithTrace(PrepareCashRefund command) {
    if (command == null || command.requestId() == null || command.enrollmentId() == null)
      throw new IllegalArgumentException("需要请求身份和报名");
    var amount = moneyAmount(command.amount(), "退款金额");
    var pay = actors.requireAction("REFUND_PAY");
    return tx.execute(
        pay.tenantId(),
        () -> {
          schools.lockTenant(pay.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_PAY");
          var enrollment = enrollments.require(command.enrollmentId());
          var schoolId = enrollment.schoolId();
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的现金退款权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能准备退款");
          lockStudent(enrollment.studentId());
          var fingerprint =
              command.sourceReceiptId() == null
                  ? fingerprint(
                      "CASH_REFUND", command.enrollmentId().toString(), amount.toPlainString())
                  : fingerprint(
                      "CASH_REFUND",
                      command.enrollmentId().toString(),
                      amount.toPlainString(),
                      command.sourceReceiptId().toString());
          var previous = previousRequest(pay, command.requestId(), fingerprint, "CASH_REFUND");
          if (previous != null) return cashRefundView(requireCashRefund(previous));
          var available = availableBalance(enrollment.studentId());
          if (amount.compareTo(available) > 0) throw new FundsConflict("INSUFFICIENT_AVAILABLE");
          var source = refundSource(enrollment, command.sourceReceiptId(), amount);
          approvals.consume(
              "CASH_REFUND", schoolId, command.enrollmentId(), amount, command.approvalId());
          var id = UUID.randomUUID();
          var reservationId = UUID.randomUUID();
          sql.execute(
              "insert into funds.reservation(id,tenant_id,student_id,amount,refund_id)"
                  + " values (?,?,?,?,?)",
              reservationId,
              pay.tenantId(),
              enrollment.studentId(),
              amount,
              id);
          sql.execute(
              "insert into funds.cash_refund(id,tenant_id,school_id,student_id,enrollment_id,"
                  + "reservation_id,amount,source_receipt_id) values (?,?,?,?,?,?,?,?)",
              id,
              pay.tenantId(),
              schoolId,
              enrollment.studentId(),
              command.enrollmentId(),
              reservationId,
              amount,
              source);
          rememberRequest(pay, command.requestId(), "CASH_REFUND", id, fingerprint);
          audit(pay, "RESERVATION_CREATED", id, schoolId, amount, "");
          return cashRefundView(requireCashRefund(id));
        });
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
    var pay = actors.requireAction("REFUND_PAY");
    return tx.execute(
        pay.tenantId(),
        () -> {
          schools.lockTenant(pay.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_PAY");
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
          var studentId = row.get("student_id", UUID.class);
          periods.requireOpen(schoolId, receiptDate(row.get("source_receipt_id", UUID.class)));
          lockStudent(studentId);
          int updated =
              sql.execute(
                  "update funds.cash_refund set status='PAID',reference=?,paid_at=CURRENT_TIMESTAMP,"
                      + "paid_by=?,version=version+1 where id=? and version=? and status='PREPARED'",
                  reference,
                  pay.accountId(),
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new FundsConflict("VERSION_CONFLICT");
          sql.execute(
              "update funds.reservation set status='SETTLED' where id=? and status='ACTIVE'",
              row.get("reservation_id", UUID.class));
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
    var pay = actors.requireAction("REFUND_PAY");
    return tx.execute(
        pay.tenantId(),
        () -> {
          schools.lockTenant(pay.tenantId());
          var verified = actors.requireActionInTransaction("REFUND_PAY");
          var row = requireCashRefundForUpdate(id);
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校的现金退款权限");
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能取消退款");
          if (!"PREPARED".equals(row.get("status", String.class)))
            throw new FundsConflict("CASH_REFUND_NOT_PREPARED");
          if (!row.get("version", Long.class).equals(command.expectedVersion()))
            throw new FundsConflict("VERSION_CONFLICT");
          int updated =
              sql.execute(
                  "update funds.cash_refund set status='CANCELLED',version=version+1"
                      + " where id=? and version=? and status='PREPARED'",
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new FundsConflict("VERSION_CONFLICT");
          sql.execute(
              "update funds.reservation set status='RELEASED' where id=? and status='ACTIVE'",
              row.get("reservation_id", UUID.class));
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
                + "prepared_at,paid_at,version,source_receipt_id from funds.cash_refund where id=?",
            id);
    if (row == null) throw new AccessDeniedException("退款单不存在或不可访问");
    return row;
  }

  private Record requireCashRefundForUpdate(UUID id) {
    var row =
        sql.fetchOne(
            "select id,enrollment_id,student_id,school_id,reservation_id,amount,status,reference,"
                + "prepared_at,paid_at,version,source_receipt_id from funds.cash_refund where id=? for update",
            id);
    if (row == null) throw new AccessDeniedException("退款单不存在或不可访问");
    return row;
  }

  private CashRefundView cashRefundView(Record row) {
    return new CashRefundView(
        row.get("id", UUID.class),
        row.get("enrollment_id", UUID.class),
        row.get("student_id", UUID.class),
        money(row.get("amount", BigDecimal.class)),
        row.get("status", String.class),
        row.get("reference", String.class),
        instant(row.get("prepared_at", java.time.OffsetDateTime.class)),
        instant(row.get("paid_at", java.time.OffsetDateTime.class)),
        row.get("version", Long.class),
        row.get("source_receipt_id", UUID.class));
  }

  private String instant(java.time.OffsetDateTime value) {
    return value == null ? null : value.toInstant().toString();
  }

  /**
   * 本次退课时的费用减项。
   *
   * <p>模式 1 用报名总单价；模式 2/3 按指定课程的单价（该课程费用 ÷ 该课程课时）。审批闸门与退课时记录使用同一金额。
   */
  private BigDecimal cancellationAmount(
      org.teraschool.enrollment.api.EnrollmentAccess.EnrollmentRef enrollment,
      BigDecimal hours,
      UUID curriculumId) {
    var mode = enrollment.settlementMode();
    if (mode == 1 || mode == 4) {
      // 退课时按净应收单价计算：优惠先从报名总价扣除，避免把折扣部分也退给学员。
      var fee = enrollment.price().subtract(discountOf(enrollment));
      var feeHours = enrollment.hours();
      if (mode == 4) {
        // 模式 4：按"退课后实际费用"的单价退，先扣掉已退费用与已退课时。
        fee = fee.subtract(refundedAmount(enrollment.id()));
        feeHours = feeHours.subtract(enrollment.cancelledHours());
      }
      if (feeHours.signum() <= 0) throw new FundsConflict("HOURS_EXCEED_REFUNDABLE");
      var unit = fee.divide(feeHours, 6, RoundingMode.HALF_UP);
      return unit.multiply(hours).setScale(2, RoundingMode.HALF_UP);
    }
    var line =
        enrollment.courses().stream()
            .filter(course -> course.curriculumId().equals(curriculumId))
            .findFirst()
            .orElseThrow(() -> new FundsConflict("CURRICULUM_NOT_IN_ENROLLMENT"));
    var fee = line.amount();
    var feeHours = line.hours();
    if (mode == 5) {
      fee = fee.subtract(line.cancelledAmount());
      feeHours = feeHours.subtract(line.cancelledHours());
    }
    if (feeHours.signum() <= 0) throw new FundsConflict("HOURS_EXCEED_REFUNDABLE");
    var unit = fee.divide(feeHours, 6, RoundingMode.HALF_UP);
    return unit.multiply(hours).setScale(2, RoundingMode.HALF_UP);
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

  /**
   * 退款与冲正回记的月份：取该报名最近一次收款月份。
   *
   * <p>宁可拒绝在已锁月份记账，也不把跨月退费挪到发现当月（DEC-036）。
   */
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

  private LocalDate receiptDate(UUID receiptId) {
    if (receiptId == null) return LocalDate.now();
    var row = sql.fetchOne("select occurred_on from funds.receipt where id=?", receiptId);
    return row == null || row.get("occurred_on", LocalDate.class) == null
        ? LocalDate.now()
        : row.get("occurred_on", LocalDate.class);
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
                    + " where student_id=? and status='ACTIVE'",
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
    var issued =
        sql.fetch(
                "select r.id from funds.receipt r join funds.formal_document d"
                    + " on d.tenant_id=r.tenant_id and d.receipt_id=r.id where r.school_id=?"
                    + " and r.student_id=? and r.status='CONFIRMED' and (r.intended_enrollment_id=? or exists"
                    + " (select 1 from funds.allocation a where a.receipt_id=r.id and a.enrollment_id=?))",
                enrollment.schoolId(),
                enrollment.studentId(),
                enrollment.id(),
                enrollment.id())
            .getValues("id", UUID.class);
    if (source == null && issued.size() > 1) throw new FundsConflict("REFUND_SOURCE_REQUIRED");
    var chosen = source != null ? source : (issued.isEmpty() ? null : issued.getFirst());
    if (chosen == null) return null; // 存量收款未开正式凭证时保留原退款入口。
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
            .subtract(refundsUsingReceipt(chosen))
            .subtract(reversedAmount(chosen));
    if (remaining.compareTo(amount) < 0) throw new FundsConflict("REFUND_SOURCE_INSUFFICIENT");
    return chosen;
  }

  private BigDecimal refundsUsingReceipt(UUID receiptId) {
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
}
