package org.teraschool.admissions.internal;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerCommands;
import org.teraschool.admissions.api.CustomerConflict;
import org.teraschool.admissions.api.CustomerImportCommands;
import org.teraschool.admissions.api.CustomerImportQueries;
import org.teraschool.admissions.api.DuplicateScope;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationQueries;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 客户资源批量导入：先逐行校验给出预览，提交时按请求号幂等落批次，重复与非法行留痕跳过。
 *
 * <p>每一行成功创建复用 {@link CustomerCommands#create} 的既有校验、查重与审计，导入只补归属顾问与批次审计；
 * 因此本能力隐含要求录入人已具备客户维护与完整电话查看权限。
 */
@Service
class CustomerImportService implements CustomerImportCommands, CustomerImportQueries {
  private static final int MAX_ROWS = 500;
  private static final int MAX_NAME = 40;
  private static final int MAX_FILE_NAME = 200;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final CustomerCommands customers;
  private final OrganizationQueries organization;
  private final CustomerDuplicateLookup duplicateLookup;

  CustomerImportService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      CustomerCommands customers,
      OrganizationQueries organization,
      CustomerDuplicateLookup duplicateLookup) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.customers = customers;
    this.organization = organization;
    this.duplicateLookup = duplicateLookup;
  }

  @Override
  public ImportPreview preview(ImportPreviewRequest command, UUID schoolId) {
    var rows = importRows(command == null ? null : command.rows());
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireAction("CUSTOMER_IMPORT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = requireImportScope(schoolId);
          var plan = plan(verified, schoolId, rows);
          var previewRows =
              plan.stream()
                  .map(
                      row ->
                          new ImportPreviewRow(
                              row.rowNo(),
                              row.name(),
                              row.phone(),
                              row.outcome(),
                              row.errorCode(),
                              row.message(),
                              row.duplicateScope()))
                  .toList();
          int creatable = count(plan, "CREATABLE");
          int duplicate = count(plan, "DUPLICATE");
          int invalid = count(plan, "INVALID");
          return new ImportPreview(previewRows, plan.size(), creatable, duplicate, invalid);
        });
  }

  @Override
  public ImportBatchView commit(Commit command, UUID schoolId) {
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    if (schoolId == null) throw new IllegalArgumentException("需要请求身份和学校");
    var rows = importRows(command.rows());
    var fileName = fileName(command.fileName());
    var allowDuplicate = command.allowDuplicate();
    var duplicateReason = allowDuplicate ? overrideReason(command.duplicateReason()) : null;
    var fingerprint =
        fingerprint(schoolId, fileName, command.remark(), allowDuplicate, duplicateReason, rows);
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireAction("CUSTOMER_IMPORT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = requireImportScope(schoolId);
            if (allowDuplicate) requireOverrideScope(schoolId);
            var prior =
                sql.fetchOne(
                    "select id,fingerprint from admissions.customer_import_batch"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    scope.tenantId(),
                    verified.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
              return loadBatch(scope.tenantId(), prior.get("id", UUID.class), schoolId);
            }

            var batchId = UUID.randomUUID();
            var plan = plan(verified, schoolId, rows);
            var results = new ArrayList<StoredRow>(plan.size());
            int created = 0, duplicate = 0, invalid = 0;
            for (var row : plan) {
              var overridden =
                  allowDuplicate
                      && "DUPLICATE".equals(row.outcome())
                      && "DUPLICATE_EXISTING".equals(row.errorCode());
              if (!"CREATABLE".equals(row.outcome()) && !overridden) {
                results.add(store(row, row.outcome(), row.errorCode(), row.message(), null));
                if ("DUPLICATE".equals(row.outcome())) duplicate++;
                else invalid++;
                continue;
              }
              var rowRequestId =
                  UUID.nameUUIDFromBytes((command.requestId() + ":" + row.rowNo()).getBytes(UTF_8));
              var result = create(rowRequestId, schoolId, row, null, null);
              if (overridden
                  && "DUPLICATE_CONFIRMATION_REQUIRED".equals(result.status())
                  && result.confirmationToken() != null)
                result =
                    create(
                        rowRequestId, schoolId, row, result.confirmationToken(), duplicateReason);
              if ("DUPLICATE_PENDING".equals(result.status())) {
                if (sql.execute(
                        "update admissions.duplicate_review set batch_id=?,row_no=?,owner_id=? where id=? and applicant=? and batch_id is null and status='PENDING'",
                        batchId,
                        row.rowNo(),
                        row.ownerAccountId(),
                        result.confirmationToken(),
                        verified.accountId())
                    != 1) throw new CustomerConflict("IDEMPOTENCY_MISMATCH");
                results.add(store(row, "DUPLICATE", "DUPLICATE_PENDING", "已提交主管审批，尚未建档", null));
                duplicate++;
                continue;
              }
              if (!"CREATED".equals(result.status()) || result.customer() == null) {
                results.add(store(row, "DUPLICATE", "DUPLICATE_EXISTING", "校内已有相同手机号客户，已跳过", null));
                duplicate++;
                continue;
              }
              var customerId = result.customer().id();
              if (row.ownerAccountId() != null
                  && !row.ownerAccountId().equals(verified.accountId())) {
                sql.execute(
                    "update admissions.customer set owner_id=?,owner_assigned_at=now(),"
                        + "version=version+1 where tenant_id=? and id=?",
                    row.ownerAccountId(),
                    scope.tenantId(),
                    customerId);
                audit(
                    scope.tenantId(),
                    verified.accountId(),
                    schoolId,
                    customerId,
                    rowRequestId,
                    "OWNER_ASSIGNED",
                    null);
              }
              results.add(
                  store(
                      row,
                      "CREATED",
                      null,
                      overridden ? "重复手机号已按例外创建：" + duplicateReason : null,
                      customerId));
              created++;
            }

            sql.execute(
                "insert into admissions.customer_import_batch"
                    + "(id,tenant_id,school_id,actor_id,request_id,file_name,total_rows,created_rows,"
                    + "duplicate_rows,invalid_rows,duplicate_override,duplicate_override_reason,"
                    + "fingerprint) values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                batchId,
                scope.tenantId(),
                schoolId,
                verified.accountId(),
                command.requestId(),
                fileName,
                plan.size(),
                created,
                duplicate,
                invalid,
                allowDuplicate,
                duplicateReason,
                fingerprint);
            for (var row : results) {
              sql.execute(
                  "insert into admissions.customer_import_row"
                      + "(id,tenant_id,batch_id,row_no,name,phone,outcome,error_code,message,customer_id)"
                      + " values (?,?,?,?,?,?,?,?,?,?)",
                  UUID.randomUUID(),
                  scope.tenantId(),
                  batchId,
                  row.rowNo(),
                  row.name(),
                  row.phone(),
                  row.outcome(),
                  row.errorCode(),
                  row.message(),
                  row.customerId());
            }
            audit(
                scope.tenantId(),
                verified.accountId(),
                schoolId,
                null,
                command.requestId(),
                "IMPORTED",
                command.remark());
            return loadBatch(scope.tenantId(), batchId, schoolId);
          });
    }
  }

  @Override
  public ImportBatchView batch(UUID batchId, UUID schoolId) {
    if (batchId == null || schoolId == null) throw new IllegalArgumentException("需要批次和学校");
    var scope = actors.requireAction("CUSTOMER_READ");
    return tx.execute(
        scope.tenantId(),
        () -> {
          var verified = actors.requireActionInTransaction("CUSTOMER_READ");
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("无该学校客户查看权限");
          return loadBatch(verified.tenantId(), batchId, schoolId);
        });
  }

  private org.teraschool.identity.api.Actor requireImportScope(UUID schoolId) {
    var verified = actors.requireActionInTransaction("CUSTOMER_IMPORT");
    var customerScope = actors.requireResourceScopeInTransaction("CUSTOMER");
    if (!customerScope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户录入权限或学校已停用");
    if (!schools.require(schoolId).active()) throw new AccessDeniedException("无该学校客户录入权限或学校已停用");
    var phoneRead = actors.requireActionInTransaction("CUSTOMER_PHONE_READ");
    if (!phoneRead.schools().contains(schoolId))
      throw new AccessDeniedException("客户导入查重需要该学校的完整电话查看权限");
    return verified;
  }

  private List<ImportRow> importRows(List<ImportRow> rows) {
    if (rows == null || rows.isEmpty() || rows.size() > MAX_ROWS)
      throw new IllegalArgumentException("客户批量导入须包含 1 到 500 行");
    if (rows.stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("客户批量导入不能包含空行对象");
    return List.copyOf(rows);
  }

  private String fileName(String value) {
    var trimmed = value == null ? "" : value.strip();
    if (trimmed.length() > MAX_FILE_NAME) throw new IllegalArgumentException("导入文件名不能超过 200 字");
    return trimmed;
  }

  /** 逐行校验：格式、渠道、来源分类、归属顾问、库内重复、文件内重复，结论只落内存。 */
  private List<PlannedRow> plan(
      org.teraschool.identity.api.Actor verified, UUID schoolId, List<ImportRow> rows) {
    var channels = new HashMap<UUID, Boolean>();
    var sources = new HashMap<UUID, Boolean>();
    var owners = new HashMap<UUID, UUID>();
    var existing = existingPhones(verified.tenantId(), schoolId, rows);
    var otherSchools = otherSchoolScopes(verified.tenantId(), schoolId, rows);
    var seen = new HashMap<String, Integer>();
    var planned = new ArrayList<PlannedRow>(rows.size());
    for (int index = 0; index < rows.size(); index++) {
      int rowNo = index + 1;
      var row = rows.get(index);
      var name = row.name() == null ? "" : row.name().strip();
      var phone = row.phone() == null ? "" : row.phone().strip();
      var normalized = normalizedPhone(phone);
      if (name.isEmpty()) {
        planned.add(invalid(rowNo, name, phone, "NAME_REQUIRED", "姓名必填"));
        continue;
      }
      if (name.length() > MAX_NAME || name.chars().anyMatch(Character::isISOControl)) {
        planned.add(invalid(rowNo, name, phone, "NAME_INVALID", "姓名不能超过 40 字且不能包含控制字符"));
        continue;
      }
      if (!phoneValid(phone)) {
        planned.add(invalid(rowNo, name, phone, "PHONE_INVALID", "联系电话格式无效"));
        continue;
      }
      if (row.channelId() != null
          && !channels.computeIfAbsent(row.channelId(), id -> channelAvailable(schoolId, id))) {
        planned.add(invalid(rowNo, name, phone, "CHANNEL_UNAVAILABLE", "渠道不存在、已停用或不属于本校"));
        continue;
      }
      if (row.sourceCategoryId() != null
          && !sources.computeIfAbsent(
              row.sourceCategoryId(), id -> sourceAvailable(schoolId, id))) {
        planned.add(invalid(rowNo, name, phone, "SOURCE_UNAVAILABLE", "来源分类不存在、已停用或未在本校启用"));
        continue;
      }
      UUID ownerAccountId = null;
      if (row.ownerEmployeeId() != null) {
        ownerAccountId =
            owners.computeIfAbsent(
                row.ownerEmployeeId(), id -> ownerAccount(sql, schoolId, id, null));
        if (ownerAccountId == null) {
          planned.add(invalid(rowNo, name, phone, "OWNER_UNAVAILABLE", "归属顾问不是本校在职员工"));
          continue;
        }
      }
      if (existing.contains(normalized)) {
        planned.add(
            new PlannedRow(
                rowNo,
                name,
                phone,
                normalized,
                row.channelId(),
                row.sourceCategoryId(),
                ownerAccountId,
                "DUPLICATE",
                "DUPLICATE_EXISTING",
                "校内已有相同手机号客户，已跳过",
                DuplicateScope.SAME_SCHOOL));
        continue;
      }
      var first = seen.putIfAbsent(normalized, rowNo);
      if (first != null) {
        planned.add(
            new PlannedRow(
                rowNo,
                name,
                phone,
                normalized,
                row.channelId(),
                row.sourceCategoryId(),
                ownerAccountId,
                "DUPLICATE",
                "DUPLICATE_IN_FILE",
                "文件内第 " + first + " 行已使用相同手机号",
                DuplicateScope.NONE));
        continue;
      }
      planned.add(
          new PlannedRow(
              rowNo,
              name,
              phone,
              normalized,
              row.channelId(),
              row.sourceCategoryId(),
              ownerAccountId,
              "CREATABLE",
              null,
              null,
              otherSchools.getOrDefault(normalized, DuplicateScope.NONE)));
    }
    return planned;
  }

  private Set<String> existingPhones(UUID tenantId, UUID schoolId, List<ImportRow> rows) {
    var phones =
        rows.stream()
            .filter(Objects::nonNull)
            .map(ImportRow::phone)
            .filter(Objects::nonNull)
            .map(CustomerImportService::normalizedPhone)
            .filter(phone -> !phone.isEmpty())
            .collect(Collectors.toCollection(HashSet::new));
    if (phones.isEmpty()) return Set.of();
    return new HashSet<>(
        sql.fetch(
                "select normalized_phone from admissions.customer"
                    + " where tenant_id=? and school_id=? and normalized_phone=any(string_to_array(?,','))",
                tenantId,
                schoolId,
                String.join(",", phones))
            .getValues(0, String.class));
  }

  private Map<String, DuplicateScope> otherSchoolScopes(
      UUID tenantId, UUID schoolId, List<ImportRow> rows) {
    var phones =
        rows.stream()
            .filter(Objects::nonNull)
            .map(ImportRow::phone)
            .map(CustomerImportService::normalizedPhone)
            .filter(phone -> !phone.isEmpty())
            .collect(Collectors.toSet());
    return duplicateLookup.scopes(tenantId, schoolId, phones);
  }

  private boolean channelAvailable(UUID schoolId, UUID channelId) {
    return !sql.fetch(
            "select 1 from admissions.channel where school_id=? and id=? and active",
            schoolId,
            channelId)
        .isEmpty();
  }

  private boolean sourceAvailable(UUID schoolId, UUID categoryId) {
    return !sql.fetch(
            "select 1 from admissions.source_category c"
                + " join admissions.school_source_option o on o.category_id=c.id"
                + " where o.school_id=? and c.id=? and c.active",
            schoolId,
            categoryId)
        .isEmpty();
  }

  /** 归属顾问用员工标识定位其绑定账号；员工须本校在职或已共享到本校且账号启用。 */
  static UUID ownerAccount(DSLContext sql, UUID schoolId, UUID employeeId, UUID accountId) {
    var row =
        sql.fetchOne(
            "select distinct e.account_id from organization.employee e"
                + " join identity.account a on a.id=e.account_id and a.tenant_id=e.tenant_id and a.active"
                + " join organization.unit s on s.id=? and s.tenant_id=e.tenant_id and s.active"
                + " where (e.id=? or e.account_id=?) and e.active and e.account_id is not null"
                + " and (e.school_id=s.id or exists (select 1 from organization.employee_school_share sh"
                + " where sh.tenant_id=e.tenant_id and sh.employee_id=e.id and sh.target_school_id=s.id))",
            schoolId,
            employeeId,
            accountId);
    return row == null ? null : row.get("account_id", UUID.class);
  }

  private ImportBatchView loadBatch(UUID tenantId, UUID batchId, UUID schoolId) {
    var batch =
        sql.fetchOne(
            "select id,school_id,file_name,total_rows,created_rows,duplicate_rows,invalid_rows,"
                + "duplicate_override,duplicate_override_reason,actor_id,created_at"
                + " from admissions.customer_import_batch"
                + " where id=? and school_id=?",
            batchId,
            schoolId);
    if (batch == null) throw new CustomerConflict("IMPORT_BATCH_NOT_FOUND");
    var rows =
        sql.fetch(
            """
 select r.row_no,r.name,r.phone,case when v.status='CREATED' then 'CREATED' else r.outcome end outcome,
 case when v.status='CREATED' then null when v.status is not null then 'DUPLICATE_'||v.status else r.error_code end error_code,
 case v.status when 'CREATED' then '重复手机号已按例外创建：'||v.reason when 'APPROVED' then '主管已通过，待申请人建档' when 'REJECTED' then '主管已驳回' when 'CANCELLED' then '申请已撤回' else r.message end message,
 coalesce(v.customer_id,r.customer_id) customer_id
 from admissions.customer_import_row r left join admissions.duplicate_review v on v.batch_id=r.batch_id and v.row_no=r.row_no
 where r.batch_id=? order by r.row_no
 """,
            batchId);
    var views =
        rows.stream()
            .map(
                row ->
                    new ImportRowView(
                        row.get("row_no", Integer.class),
                        row.get("name", String.class),
                        row.get("phone", String.class),
                        row.get("outcome", String.class),
                        row.get("error_code", String.class),
                        row.get("message", String.class),
                        row.get("customer_id", UUID.class)))
            .toList();
    var actorId = batch.get("actor_id", UUID.class);
    var createdByName = organization.employeeDisplayName(actorId);
    if (createdByName == null || createdByName.isBlank()) {
      var account = sql.fetchOne("select login from identity.account where id=?", actorId);
      createdByName = account == null ? null : account.get("login", String.class);
    }
    var createdAt = batch.get("created_at", OffsetDateTime.class);
    return new ImportBatchView(
        batch.get("id", UUID.class),
        batch.get("school_id", UUID.class),
        batch.get("file_name", String.class),
        batch.get("total_rows", Integer.class),
        (int) views.stream().filter(x -> "CREATED".equals(x.outcome())).count(),
        (int) views.stream().filter(x -> "DUPLICATE".equals(x.outcome())).count(),
        batch.get("invalid_rows", Integer.class),
        Boolean.TRUE.equals(batch.get("duplicate_override", Boolean.class)),
        batch.get("duplicate_override_reason", String.class),
        createdByName,
        createdAt == null ? null : createdAt.toInstant(),
        views);
  }

  private void audit(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID customerId,
      UUID requestId,
      String action,
      String detail) {
    sql.execute(
        "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,detail,trace_id) values (?,?,?,?,?,?,?,?)",
        tenantId,
        actorId,
        schoolId,
        customerId,
        requestId,
        action,
        detail == null ? null : detail.substring(0, Math.min(detail.length(), 300)),
        RequestTrace.id());
  }

  private String fingerprint(
      UUID schoolId,
      String fileName,
      String remark,
      boolean allowDuplicate,
      String duplicateReason,
      List<ImportRow> rows) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      put(digest, schoolId.toString());
      put(digest, fileName);
      put(digest, remark);
      put(digest, Boolean.toString(allowDuplicate));
      put(digest, duplicateReason);
      put(digest, Integer.toString(rows.size()));
      for (var row : rows) {
        put(digest, row.name());
        put(digest, row.phone());
        put(digest, row.channelId() == null ? null : row.channelId().toString());
        put(digest, row.sourceCategoryId() == null ? null : row.sourceCategoryId().toString());
        put(digest, row.ownerEmployeeId() == null ? null : row.ownerEmployeeId().toString());
        put(digest, row.note());
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("缺少 SHA-256 实现", error);
    }
  }

  private static void put(MessageDigest digest, String value) {
    var bytes = value == null ? new byte[0] : value.getBytes(UTF_8);
    digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
    digest.update(bytes);
  }

  private static String normalizedPhone(String phone) {
    var normalized = org.teraschool.admissions.api.DuplicatePhoneNormalizer.normalize(phone);
    return normalized == null ? "" : normalized;
  }

  private static boolean phoneValid(String phone) {
    if (phone == null) return false;
    if (!phone.matches("[+0-9() -]{5,30}")) return false;
    return normalizedPhone(phone).replace("-", "").matches("\\+?[0-9]{5,20}");
  }

  private static PlannedRow invalid(
      int rowNo, String name, String phone, String errorCode, String message) {
    return new PlannedRow(
        rowNo,
        name,
        phone,
        normalizedPhone(phone),
        null,
        null,
        null,
        "INVALID",
        errorCode,
        message,
        DuplicateScope.NONE);
  }

  private static int count(List<PlannedRow> rows, String outcome) {
    return (int) rows.stream().filter(row -> outcome.equals(row.outcome())).count();
  }

  private static StoredRow store(
      PlannedRow row, String outcome, String errorCode, String message, UUID customerId) {
    return new StoredRow(
        row.rowNo(),
        row.name(),
        row.phone(),
        outcome,
        errorCode,
        message == null ? null : message.substring(0, Math.min(message.length(), 200)),
        customerId);
  }

  /** 例外导入或正常创建的单行调用；例外时第二次带上确认令牌与原因。 */
  private CustomerCommands.CustomerCreateResult create(
      UUID requestId,
      UUID schoolId,
      PlannedRow row,
      UUID confirmationToken,
      String overrideReason) {
    return customers.create(
        new CustomerCommands.CustomerCreate(
            requestId,
            schoolId,
            row.name(),
            row.phone(),
            row.channelId(),
            row.sourceCategoryId(),
            confirmationToken,
            overrideReason));
  }

  private void requireOverrideScope(UUID schoolId) {
    var scope = actors.requireActionInTransaction("CUSTOMER_DUPLICATE_OVERRIDE");
    if (!scope.schools().contains(schoolId)) throw new AccessDeniedException("无该学校重复客户例外录入权限");
  }

  private static String overrideReason(String value) {
    var reason = value == null ? "" : value.strip();
    if (reason.isEmpty()) throw new IllegalArgumentException("按例外导入重复客户时必须填写例外原因");
    if (reason.length() > 200 || reason.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("例外原因不能超过 200 字");
    return reason;
  }

  private record PlannedRow(
      int rowNo,
      String name,
      String phone,
      String normalizedPhone,
      UUID channelId,
      UUID sourceCategoryId,
      UUID ownerAccountId,
      String outcome,
      String errorCode,
      String message,
      DuplicateScope duplicateScope) {}

  private record StoredRow(
      int rowNo,
      String name,
      String phone,
      String outcome,
      String errorCode,
      String message,
      UUID customerId) {}
}
