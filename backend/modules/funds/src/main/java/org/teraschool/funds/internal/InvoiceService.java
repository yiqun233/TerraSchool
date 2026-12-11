package org.teraschool.funds.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.funds.api.CreateInvoice;
import org.teraschool.funds.api.FundsConflict;
import org.teraschool.funds.api.Invoice;
import org.teraschool.funds.api.InvoiceCommands;
import org.teraschool.funds.api.InvoiceQueries;
import org.teraschool.funds.api.InvoiceReceiptInput;
import org.teraschool.funds.api.InvoiceReceiptLink;
import org.teraschool.funds.api.InvoiceReceiptOption;
import org.teraschool.funds.api.RedFlushInvoice;
import org.teraschool.funds.api.UpdateInvoice;
import org.teraschool.funds.api.VoidInvoice;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 发票登记、修改、作废与红冲。
 *
 * <p>发票不是记账凭证：它只记录开票信息与收款关联，不改账户流水，也不改收款状态。红冲不修改原票金额， 而是新增一张负数红字票并回写原票状态，保证票据链可追溯。
 */
@Service
public class InvoiceService implements InvoiceQueries, InvoiceCommands {
  private static final java.util.regex.Pattern DECIMAL =
      java.util.regex.Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");
  private static final Set<String> TITLE_TYPES = Set.of("PERSON", "COMPANY");
  private static final Set<String> STATUSES =
      Set.of("NOT_ISSUED", "ISSUED", "VOIDED", "RED_FLUSHED");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  public InvoiceService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<Invoice> invoices(UUID schoolId, String from, String to, String status, String number) {
    var scope = actors.requireResourceScope("FUNDS");
    actors.requireAction("INVOICE_READ");
    var wantedStatus = status == null || status.isBlank() ? null : status.strip();
    if (wantedStatus != null && !STATUSES.contains(wantedStatus))
      throw new IllegalArgumentException("发票状态无效");
    var start = date(from, "开始日期");
    var end = date(to, "结束日期");
    if (start != null && end != null && end.isBefore(start))
      throw new IllegalArgumentException("结束日期不得早于开始日期");
    var keyword = number == null || number.isBlank() ? null : number.strip();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("FUNDS");
          var actor = actors.requireActionInTransaction("INVOICE_READ");
          var readable = new TreeSet<>(actor.schools());
          readable.retainAll(verified.readableSchoolIds());
          if (schoolId != null) {
            if (!readable.contains(schoolId)) throw new AccessDeniedException("无权访问该学校");
            readable.clear();
            readable.add(schoolId);
          }
          if (readable.isEmpty()) return List.<Invoice>of();
          var params = new ArrayList<Object>();
          var where = new StringBuilder(" where i.tenant_id = ?");
          params.add(scope.tenantId());
          where.append(" and i.school_id in (")
              .append(String.join(",", java.util.Collections.nCopies(readable.size(), "?")))
              .append(")");
          params.addAll(readable);
          if (start != null) {
            where.append(" and i.issued_on >= ?");
            params.add(start);
          }
          if (end != null) {
            where.append(" and i.issued_on <= ?");
            params.add(end);
          }
          if (wantedStatus != null) {
            where.append(" and i.status = ?");
            params.add(wantedStatus);
          }
          if (keyword != null) {
            where.append(" and i.invoice_number ilike ?");
            params.add("%" + keyword.replace("%", "\\%").replace("_", "\\_") + "%");
          }
          var rows =
              sql.fetch(
                  "select i.*, u.name as school_name, a.login as created_by_login"
                      + " from funds.invoice i"
                      + " join organization.unit u on u.tenant_id = i.tenant_id and u.id = i.school_id"
                      + " left join identity.account a on a.tenant_id = i.tenant_id and a.id = i.created_by"
                      + where
                      + " order by coalesce(i.issued_on, i.created_at::date) desc, i.created_at desc, i.id"
                      + " limit 500",
                  params.toArray());
          var links = linksByInvoice(scope.tenantId(), rows.map(r -> r.get("id", UUID.class)));
          return rows.map(
              r -> invoiceView(r, links.getOrDefault(r.get("id", UUID.class), List.of())));
        });
  }

  @Override
  public List<InvoiceReceiptOption> receiptOptions(UUID schoolId, String from, String to) {
    var scope = actors.requireResourceScope("FUNDS");
    actors.requireAction("INVOICE_READ");
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var start = date(from, "开始日期");
    var end = date(to, "结束日期");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireResourceScopeInTransaction("FUNDS");
          var actor = actors.requireActionInTransaction("INVOICE_READ");
          if (!actor.schools().contains(schoolId) || !verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无权访问该学校");
          var params = new ArrayList<Object>();
          params.add(scope.tenantId());
          params.add(schoolId);
          var extra = new StringBuilder();
          if (start != null) {
            extra.append(" and r.occurred_on >= ?");
            params.add(start);
          }
          if (end != null) {
            extra.append(" and r.occurred_on <= ?");
            params.add(end);
          }
          return sql.fetch(
                  "select r.id, s.name as student_name, r.amount, r.method, r.occurred_on"
                      + " from funds.receipt r"
                      + " join archive.student s on s.tenant_id = r.tenant_id and s.id = r.student_id"
                      + " where r.tenant_id = ? and r.school_id = ? and r.status = 'CONFIRMED'"
                      + " and not exists (select 1 from funds.invoice_receipt ir"
                      + "   join funds.invoice i on i.tenant_id = ir.tenant_id and i.id = ir.invoice_id"
                      + "   where ir.tenant_id = r.tenant_id and ir.receipt_id = r.id and i.status <> 'VOIDED')"
                      + extra
                      + " order by r.occurred_on desc, r.id limit 200",
                  params.toArray())
              .map(
                  r ->
                      new InvoiceReceiptOption(
                          r.get("id", UUID.class),
                          r.get("student_name", String.class),
                          money(r.get("amount", BigDecimal.class)),
                          r.get("method", String.class),
                          r.get("occurred_on", LocalDate.class).toString()));
        });
  }

  @Override
  public Invoice create(CreateInvoice command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command);
    }
  }

  private Invoice createWithTrace(CreateInvoice command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份与学校");
    var form =
        validated(
            command.titleType(),
            command.title(),
            command.taxNumber(),
            command.bankName(),
            command.bankAccount(),
            command.addressPhone(),
            command.invoiceNumber(),
            command.issuedOn(),
            command.amount(),
            command.receipts());
    var scope = actors.requireResourceScope("FUNDS");
    var actor = actors.requireAction("INVOICE_MAINTAIN");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireActionInTransaction("INVOICE_MAINTAIN");
          if (!verified.schools().contains(command.schoolId()))
            throw new AccessDeniedException("无权访问该学校");
          schools.require(command.schoolId());
          var fp = form.fingerprint(command.schoolId(), null);
          var existing =
              previousRequest(
                  scope.tenantId(), actor.accountId(), command.requestId(), fp, "INVOICE");
          if (existing != null) return view(scope.tenantId(), existing);
          requireNumberAvailable(scope.tenantId(), form.invoiceNumber, null);
          var links = requireReceipts(scope.tenantId(), command.schoolId(), form, null);
          var id = sql.fetchOne("select uuidv7()").get(0, UUID.class);
          sql.execute(
              "insert into funds.invoice(id,tenant_id,school_id,title_type,title,tax_number,bank_name,"
                  + "bank_account,address_phone,invoice_number,issued_on,amount,status,created_by)"
                  + " values(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
              id,
              scope.tenantId(),
              command.schoolId(),
              form.titleType,
              form.title,
              form.taxNumber,
              form.bankName,
              form.bankAccount,
              form.addressPhone,
              form.invoiceNumber,
              form.issuedOn,
              form.amount,
              form.status,
              actor.accountId());
          insertLinks(scope.tenantId(), id, links);
          rememberRequest(
              scope.tenantId(), actor.accountId(), command.requestId(), "INVOICE", id, fp);
          audit(
              scope.tenantId(),
              actor.accountId(),
              "INVOICE_CREATED",
              id,
              command.schoolId(),
              form.amount,
              "status:" + form.status);
          return view(scope.tenantId(), id);
        });
  }

  @Override
  public Invoice update(UpdateInvoice command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return updateWithTrace(command);
    }
  }

  private Invoice updateWithTrace(UpdateInvoice command) {
    if (command == null || command.requestId() == null || command.invoiceId() == null)
      throw new IllegalArgumentException("需要请求身份与发票");
    if (command.expectedVersion() < 0) throw new IllegalArgumentException("版本无效");
    var form =
        validated(
            command.titleType(),
            command.title(),
            command.taxNumber(),
            command.bankName(),
            command.bankAccount(),
            command.addressPhone(),
            command.invoiceNumber(),
            command.issuedOn(),
            command.amount(),
            command.receipts());
    var scope = actors.requireResourceScope("FUNDS");
    var actor = actors.requireAction("INVOICE_MAINTAIN");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireActionInTransaction("INVOICE_MAINTAIN");
          var fp = form.fingerprint(null, command.invoiceId());
          var existing =
              previousRequest(
                  scope.tenantId(),
                  actor.accountId(),
                  command.requestId(),
                  fp,
                  "INVOICE_UPDATE");
          if (existing != null) return view(scope.tenantId(), existing);
          var row = lockInvoice(scope.tenantId(), command.invoiceId());
          var schoolId = row.get("school_id", UUID.class);
          requireSchool(verified.schools(), schoolId);
          var status = row.get("status", String.class);
          if (!"NOT_ISSUED".equals(status) && !"ISSUED".equals(status))
            throw new FundsConflict("INVOICE_NOT_EDITABLE");
          if (row.get("version", Integer.class) != command.expectedVersion())
            throw new FundsConflict("VERSION_CONFLICT");
          requireNumberAvailable(scope.tenantId(), form.invoiceNumber, command.invoiceId());
          var links = requireReceipts(scope.tenantId(), schoolId, form, command.invoiceId());
          var updated =
              sql.execute(
                  "update funds.invoice set title_type=?, title=?, tax_number=?, bank_name=?,"
                      + " bank_account=?, address_phone=?, invoice_number=?, issued_on=?, amount=?,"
                      + " status=?, updated_at=CURRENT_TIMESTAMP, version=version+1"
                      + " where tenant_id=? and id=? and version=?",
                  form.titleType,
                  form.title,
                  form.taxNumber,
                  form.bankName,
                  form.bankAccount,
                  form.addressPhone,
                  form.invoiceNumber,
                  form.issuedOn,
                  form.amount,
                  form.status,
                  scope.tenantId(),
                  command.invoiceId(),
                  command.expectedVersion());
          if (updated != 1) throw new FundsConflict("VERSION_CONFLICT");
          sql.execute(
              "delete from funds.invoice_receipt where tenant_id=? and invoice_id=?",
              scope.tenantId(),
              command.invoiceId());
          insertLinks(scope.tenantId(), command.invoiceId(), links);
          rememberRequest(
              scope.tenantId(),
              actor.accountId(),
              command.requestId(),
              "INVOICE_UPDATE",
              command.invoiceId(),
              fp);
          audit(
              scope.tenantId(),
              actor.accountId(),
              "INVOICE_UPDATED",
              command.invoiceId(),
              schoolId,
              form.amount,
              "status:" + form.status);
          return view(scope.tenantId(), command.invoiceId());
        });
  }

  @Override
  public Invoice voidInvoice(VoidInvoice command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return voidWithTrace(command);
    }
  }

  private Invoice voidWithTrace(VoidInvoice command) {
    if (command == null || command.requestId() == null || command.invoiceId() == null)
      throw new IllegalArgumentException("需要请求身份与发票");
    var reason = requiredText(command.reason(), 500, "作废原因");
    var scope = actors.requireResourceScope("FUNDS");
    var actor = actors.requireAction("INVOICE_MAINTAIN");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireActionInTransaction("INVOICE_MAINTAIN");
          var fp =
              fingerprint(
                  "INVOICE_VOID",
                  command.invoiceId().toString(),
                  String.valueOf(command.expectedVersion()),
                  reason);
          var existing =
              previousRequest(
                  scope.tenantId(),
                  actor.accountId(),
                  command.requestId(),
                  fp,
                  "INVOICE_VOID");
          if (existing != null) return view(scope.tenantId(), existing);
          var row = lockInvoice(scope.tenantId(), command.invoiceId());
          var schoolId = row.get("school_id", UUID.class);
          requireSchool(verified.schools(), schoolId);
          var status = row.get("status", String.class);
          if (!"ISSUED".equals(status) && !"NOT_ISSUED".equals(status))
            throw new FundsConflict("INVOICE_NOT_VOIDABLE");
          if (row.get("version", Integer.class) != command.expectedVersion())
            throw new FundsConflict("VERSION_CONFLICT");
          sql.execute(
              "update funds.invoice set status='VOIDED', void_reason=?, version=version+1,"
                  + " updated_at=CURRENT_TIMESTAMP where tenant_id=? and id=?",
              reason,
              scope.tenantId(),
              command.invoiceId());
          rememberRequest(
              scope.tenantId(),
              actor.accountId(),
              command.requestId(),
              "INVOICE_VOID",
              command.invoiceId(),
              fp);
          audit(
              scope.tenantId(),
              actor.accountId(),
              "INVOICE_VOIDED",
              command.invoiceId(),
              schoolId,
              row.get("amount", BigDecimal.class),
              "status:" + status + "->VOIDED;reason=" + reason);
          return view(scope.tenantId(), command.invoiceId());
        });
  }

  @Override
  public Invoice redFlush(RedFlushInvoice command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return redFlushWithTrace(command);
    }
  }

  private Invoice redFlushWithTrace(RedFlushInvoice command) {
    if (command == null || command.requestId() == null || command.invoiceId() == null)
      throw new IllegalArgumentException("需要请求身份与发票");
    var reason = requiredText(command.reason(), 500, "红冲原因");
    var number = requiredText(command.invoiceNumber(), 64, "红字发票号码");
    var issued = date(command.issuedOn(), "红字发票开票日期");
    if (issued == null) issued = LocalDate.now();
    var scope = actors.requireResourceScope("FUNDS");
    var actor = actors.requireAction("INVOICE_MAINTAIN");
    var finalIssued = issued;
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireActionInTransaction("INVOICE_MAINTAIN");
          var fp =
              fingerprint(
                  "INVOICE_RED_FLUSH",
                  command.invoiceId().toString(),
                  String.valueOf(command.expectedVersion()),
                  reason,
                  number,
                  finalIssued.toString());
          var existing =
              previousRequest(
                  scope.tenantId(),
                  actor.accountId(),
                  command.requestId(),
                  fp,
                  "INVOICE_RED_FLUSH");
          if (existing != null) return view(scope.tenantId(), existing);
          var row = lockInvoice(scope.tenantId(), command.invoiceId());
          var schoolId = row.get("school_id", UUID.class);
          requireSchool(verified.schools(), schoolId);
          if (!"ISSUED".equals(row.get("status", String.class)))
            throw new FundsConflict("INVOICE_NOT_RED_FLUSHABLE");
          if (row.get("version", Integer.class) != command.expectedVersion())
            throw new FundsConflict("VERSION_CONFLICT");
          requireNumberAvailable(scope.tenantId(), number, null);
          var redId = sql.fetchOne("select uuidv7()").get(0, UUID.class);
          var redAmount = row.get("amount", BigDecimal.class).negate();
          sql.execute(
              "insert into funds.invoice(id,tenant_id,school_id,title_type,title,tax_number,bank_name,"
                  + "bank_account,address_phone,invoice_number,issued_on,amount,status,void_reason,"
                  + "red_flush_of,created_by) values(?,?,?,?,?,?,?,?,?,?,?,?,'ISSUED',?,?,?)",
              redId,
              scope.tenantId(),
              schoolId,
              row.get("title_type", String.class),
              row.get("title", String.class),
              row.get("tax_number", String.class),
              row.get("bank_name", String.class),
              row.get("bank_account", String.class),
              row.get("address_phone", String.class),
              number,
              finalIssued,
              redAmount,
              reason,
              command.invoiceId(),
              actor.accountId());
          sql.execute(
              "insert into funds.invoice_receipt(tenant_id,invoice_id,receipt_id,amount)"
                  + " select tenant_id,?,receipt_id,amount from funds.invoice_receipt"
                  + " where tenant_id=? and invoice_id=?",
              redId,
              scope.tenantId(),
              command.invoiceId());
          sql.execute(
              "update funds.invoice set status='RED_FLUSHED', void_reason=?, version=version+1,"
                  + " updated_at=CURRENT_TIMESTAMP where tenant_id=? and id=?",
              reason,
              scope.tenantId(),
              command.invoiceId());
          rememberRequest(
              scope.tenantId(),
              actor.accountId(),
              command.requestId(),
              "INVOICE_RED_FLUSH",
              redId,
              fp);
          audit(
              scope.tenantId(),
              actor.accountId(),
              "INVOICE_RED_FLUSHED",
              redId,
              schoolId,
              redAmount,
              "red_flush_of=" + command.invoiceId() + ";reason=" + reason);
          audit(
              scope.tenantId(),
              actor.accountId(),
              "INVOICE_UPDATED",
              command.invoiceId(),
              schoolId,
              row.get("amount", BigDecimal.class),
              "status:ISSUED->RED_FLUSHED;reason=" + reason);
          return view(scope.tenantId(), redId);
        });
  }

  private record Form(
      String titleType,
      String title,
      String taxNumber,
      String bankName,
      String bankAccount,
      String addressPhone,
      String invoiceNumber,
      LocalDate issuedOn,
      BigDecimal amount,
      String status,
      List<InvoiceReceiptInput> receipts) {
    String fingerprint(UUID schoolId, UUID invoiceId) {
      return InvoiceService.fingerprint(
          "INVOICE",
          schoolId == null ? "" : schoolId.toString(),
          invoiceId == null ? "" : invoiceId.toString(),
          titleType,
          title,
          taxNumber == null ? "" : taxNumber,
          bankName == null ? "" : bankName,
          bankAccount == null ? "" : bankAccount,
          addressPhone == null ? "" : addressPhone,
          invoiceNumber == null ? "" : invoiceNumber,
          issuedOn == null ? "" : issuedOn.toString(),
          amount.toPlainString(),
          receiptSignature());
    }

    private String receiptSignature() {
      var parts = new ArrayList<String>();
      for (var receipt : receipts) {
        parts.add(receipt.receiptId() + "=" + (receipt.amount() == null ? "" : receipt.amount()));
      }
      parts.sort(String::compareTo);
      return String.join(",", parts);
    }
  }

  private Form validated(
      String titleType,
      String title,
      String taxNumber,
      String bankName,
      String bankAccount,
      String addressPhone,
      String invoiceNumber,
      String issuedOn,
      String amount,
      List<InvoiceReceiptInput> receipts) {
    var type = titleType == null ? "" : titleType.strip();
    if (!TITLE_TYPES.contains(type)) throw new IllegalArgumentException("抬头类型无效");
    var titleValue = requiredText(title, 200, "发票抬头");
    var tax = text(taxNumber, 64, "税号");
    if ("COMPANY".equals(type) && tax == null)
      throw new IllegalArgumentException("单位抬头必须填写税号");
    var number = text(invoiceNumber, 64, "发票号码");
    var issued = date(issuedOn, "开票日期");
    if ((number == null) != (issued == null))
      throw new IllegalArgumentException("发票号码与开票日期必须同时填写或同时留空");
    var money = moneyAmount(amount, "发票金额");
    var inputs = receipts == null ? List.<InvoiceReceiptInput>of() : List.copyOf(receipts);
    var status = number == null ? "NOT_ISSUED" : "ISSUED";
    return new Form(
        type,
        titleValue,
        tax,
        text(bankName, 200, "开户行"),
        text(bankAccount, 64, "账号"),
        text(addressPhone, 300, "地址电话"),
        number,
        issued,
        money,
        status,
        inputs);
  }

  private Map<UUID, BigDecimal> requireReceipts(
      UUID tenant, UUID schoolId, Form form, UUID currentInvoice) {
    var amounts = new LinkedHashMap<UUID, BigDecimal>();
    if (form.receipts.isEmpty()) throw new FundsConflict("INVOICE_RECEIPTS_REQUIRED");
    var ids = new ArrayList<UUID>();
    for (var input : form.receipts) {
      if (input == null || input.receiptId() == null) throw new IllegalArgumentException("需要收款");
      if (!ids.add(input.receiptId())) throw new IllegalArgumentException("收款不能重复关联");
    }
    var rows =
        sql.fetch(
            "select r.id, r.amount, r.status, r.school_id from funds.receipt r"
                + " where r.tenant_id=? and r.id in ("
                + String.join(",", java.util.Collections.nCopies(ids.size(), "?"))
                + ")",
            concat(tenant, ids));
    if (rows.size() != ids.size()) throw new FundsConflict("RECEIPT_NOT_FOUND");
    var total = BigDecimal.ZERO;
    for (var row : rows) {
      var id = row.get("id", UUID.class);
      if (!"CONFIRMED".equals(row.get("status", String.class)))
        throw new FundsConflict("RECEIPT_NOT_CONFIRMED");
      if (!schoolId.equals(row.get("school_id", UUID.class)))
        throw new FundsConflict("RECEIPT_SCHOOL_MISMATCH");
      var input =
          form.receipts.stream().filter(i -> id.equals(i.receiptId())).findFirst().orElseThrow();
      var linkAmount =
          input.amount() == null
              ? row.get("amount", BigDecimal.class)
              : moneyAmount(input.amount(), "关联金额");
      if (linkAmount.compareTo(row.get("amount", BigDecimal.class)) > 0)
        throw new FundsConflict("RECEIPT_INVOICE_EXCEEDS");
      var linked =
          sql.fetchOne(
              "select 1 from funds.invoice_receipt ir"
                  + " join funds.invoice i on i.tenant_id=ir.tenant_id and i.id=ir.invoice_id"
                  + " where ir.tenant_id=? and ir.receipt_id=? and i.status <> 'VOIDED'"
                  + " and (?::uuid is null or i.id <> ?::uuid)",
              tenant,
              id,
              currentInvoice,
              currentInvoice);
      if (linked != null) throw new FundsConflict("RECEIPT_ALREADY_INVOICED");
      amounts.put(id, linkAmount);
      total = total.add(linkAmount);
    }
    if (total.compareTo(form.amount) != 0) throw new FundsConflict("INVOICE_AMOUNT_MISMATCH");
    return amounts;
  }

  private void insertLinks(UUID tenant, UUID invoiceId, Map<UUID, BigDecimal> links) {
    for (var entry : links.entrySet()) {
      sql.execute(
          "insert into funds.invoice_receipt(tenant_id,invoice_id,receipt_id,amount)"
              + " values(?,?,?,?)",
          tenant,
          invoiceId,
          entry.getKey(),
          entry.getValue());
    }
  }

  private Invoice view(UUID tenant, UUID invoiceId) {
    var row =
        sql.fetchOne(
            "select i.*, u.name as school_name, a.login as created_by_login"
                + " from funds.invoice i"
                + " join organization.unit u on u.tenant_id=i.tenant_id and u.id=i.school_id"
                + " left join identity.account a on a.tenant_id=i.tenant_id and a.id=i.created_by"
                + " where i.tenant_id=? and i.id=?",
            tenant,
            invoiceId);
    if (row == null) throw new FundsConflict("INVOICE_NOT_FOUND");
    return invoiceView(
        row, linksByInvoice(tenant, List.of(invoiceId)).getOrDefault(invoiceId, List.of()));
  }

  private Invoice invoiceView(Record row, List<InvoiceReceiptLink> links) {
    var issuedOn = row.get("issued_on", LocalDate.class);
    return new Invoice(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("title_type", String.class),
        row.get("title", String.class),
        row.get("tax_number", String.class),
        row.get("bank_name", String.class),
        row.get("bank_account", String.class),
        row.get("address_phone", String.class),
        row.get("invoice_number", String.class),
        issuedOn == null ? null : issuedOn.toString(),
        money(row.get("amount", BigDecimal.class)),
        row.get("status", String.class),
        row.get("void_reason", String.class),
        row.get("red_flush_of", UUID.class),
        row.get("created_by_login", String.class),
        String.valueOf(row.get("created_at")),
        String.valueOf(row.get("updated_at")),
        row.get("version", Integer.class),
        links);
  }

  private Map<UUID, List<InvoiceReceiptLink>> linksByInvoice(UUID tenant, List<UUID> invoiceIds) {
    var result = new HashMap<UUID, List<InvoiceReceiptLink>>();
    if (invoiceIds.isEmpty()) return result;
    var rows =
        sql.fetch(
            "select ir.invoice_id, ir.receipt_id, ir.amount, s.name as student_name, r.occurred_on"
                + " from funds.invoice_receipt ir"
                + " join funds.receipt r on r.tenant_id=ir.tenant_id and r.id=ir.receipt_id"
                + " join archive.student s on s.tenant_id=r.tenant_id and s.id=r.student_id"
                + " where ir.tenant_id=? and ir.invoice_id in ("
                + String.join(",", java.util.Collections.nCopies(invoiceIds.size(), "?"))
                + ")"
                + " order by r.occurred_on, ir.receipt_id",
            concat(tenant, invoiceIds));
    for (var row : rows) {
      result
          .computeIfAbsent(row.get("invoice_id", UUID.class), key -> new ArrayList<>())
          .add(
              new InvoiceReceiptLink(
                  row.get("receipt_id", UUID.class),
                  money(row.get("amount", BigDecimal.class)),
                  row.get("student_name", String.class),
                  row.get("occurred_on", LocalDate.class).toString()));
    }
    return result;
  }

  private Record lockInvoice(UUID tenant, UUID invoiceId) {
    var row =
        sql.fetchOne(
            "select * from funds.invoice where tenant_id=? and id=? for update", tenant, invoiceId);
    if (row == null) throw new FundsConflict("INVOICE_NOT_FOUND");
    return row;
  }

  private void requireNumberAvailable(UUID tenant, String number, UUID currentInvoice) {
    if (number == null) return;
    if (sql.fetchOne(
            "select 1 from funds.invoice where tenant_id=? and invoice_number=?"
                + " and (?::uuid is null or id <> ?::uuid)",
            tenant,
            number,
            currentInvoice,
            currentInvoice)
        != null) throw new FundsConflict("INVOICE_NUMBER_TAKEN");
  }

  private void requireSchool(Set<UUID> schools, UUID schoolId) {
    if (!schools.contains(schoolId)) throw new AccessDeniedException("无权访问该学校");
  }

  private UUID previousRequest(
      UUID tenant, UUID actor, UUID requestId, String fingerprint, String kind) {
    var row =
        sql.fetchOne(
            "select kind, resource_id, fingerprint from funds.invoice_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            tenant,
            actor,
            requestId);
    if (row == null) return null;
    if (!kind.equals(row.get("kind", String.class))
        || !fingerprint.equals(row.get("fingerprint", String.class)))
      throw new FundsConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      UUID tenant, UUID actor, UUID requestId, String kind, UUID resourceId, String fingerprint) {
    sql.execute(
        "insert into funds.invoice_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values(?,?,?,?,?,?)",
        tenant,
        actor,
        requestId,
        kind,
        resourceId,
        fingerprint);
  }

  private void audit(
      UUID tenant,
      UUID actor,
      String action,
      UUID resource,
      UUID school,
      BigDecimal amount,
      String fields) {
    sql.execute(
        "insert into audit.funds_event(tenant_id,actor_id,action,resource_id,school_id,amount,"
            + "changed_fields,trace_id) values(?,?,?,?,?,?,?,?)",
        tenant,
        actor,
        action,
        resource,
        school,
        amount,
        fields.length() > 400 ? fields.substring(0, 400) : fields,
        RequestTrace.id());
  }

  private static Object[] concat(UUID tenant, List<UUID> ids) {
    var params = new ArrayList<Object>();
    params.add(tenant);
    params.addAll(ids);
    return params.toArray();
  }

  private static String requiredText(String value, int max, String label) {
    var text = text(value, max, label);
    if (text == null) throw new IllegalArgumentException(label + "不能为空");
    return text;
  }

  private static String text(String value, int max, String label) {
    if (value == null) return null;
    var text = value.strip();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException(label + "过长");
    return text;
  }

  private static BigDecimal moneyAmount(String value, String label) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
    var text = value.strip();
    if (!DECIMAL.matcher(text).matches())
      throw new IllegalArgumentException(label + "最多 12 位整数与 2 位小数");
    var amount = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY);
    if (amount.signum() <= 0) throw new IllegalArgumentException(label + "必须大于零");
    return amount;
  }

  private static String money(BigDecimal value) {
    return value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private static LocalDate date(String value, String label) {
    if (value == null || value.isBlank()) return null;
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException(label + "须为 YYYY-MM-DD");
    }
  }

  static String fingerprint(String... parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : parts)
        digest.update((part == null ? "" : part).getBytes(StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
