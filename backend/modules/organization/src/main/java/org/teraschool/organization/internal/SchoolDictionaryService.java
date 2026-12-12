package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.DataDictionaries;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessAudit;
import org.teraschool.platform.api.TenantTransactions;

/** 租户默认及学校补充字典：代码稳定、记录软停用、并发更新使用版本号。 */
@Service
public class SchoolDictionaryService implements DataDictionaries {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final BusinessAudit audit;
  private final SchoolWriteGuard schoolGuard;
  private final SchoolAccess schools;

  public SchoolDictionaryService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      BusinessAudit audit,
      SchoolWriteGuard schoolGuard,
      SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.audit = audit;
    this.schoolGuard = schoolGuard;
    this.schools = schools;
  }

  @Override
  public List<Item> list(UUID schoolId, String dictionaryCode, boolean includeInactive) {
    var code = validCode(dictionaryCode, "字典代码");
    var actor = dictionaryReader(schoolId, code);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.requireActive(schoolId);
          return sql.fetch(
                  "select id,school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version "
                      + "from organization.dictionary_item where tenant_id=? and school_id=? "
                      + "and dictionary_code=? and (? or active) "
                      + "union all "
                      + "select id,school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version "
                      + "from organization.dictionary_item where tenant_id=? and scope_kind='TENANT' "
                      + "and dictionary_code=? and (? or active) "
                      + "order by sort_order,item_code,id",
                  actor.tenantId(),
                  schoolId,
                  code,
                  includeInactive,
                  actor.tenantId(),
                  code,
                  includeInactive)
              .map(SchoolDictionaryService::view);
        });
  }

  private Actor dictionaryReader(UUID schoolId, String dictionaryCode) {
    var permissions = actors.permissions();
    if (permissions.canReadOrganizations()) {
      var actor = actors.requireOrganizationReader();
      requireSchool(actor, schoolId);
      return actor;
    }
    if ("ENROLLMENT_REASON".equals(dictionaryCode)
        && permissions.grantedActions().contains("TEACHING_MAINTAIN")) {
      var teachingMaintainer = actors.requireAction("TEACHING_MAINTAIN");
      requireSchool(teachingMaintainer, schoolId);
      return teachingMaintainer;
    }
    if (Set.of("PAYMENT_METHOD", "AMOUNT_TYPE").contains(dictionaryCode)) {
      for (var action : List.of("FUNDS_READ", "FUNDS_HISTORY", "FUNDS_RECEIPT")) {
        if (!permissions.grantedActions().contains(action)) continue;
        var fundsActor = actors.requireAction(action);
        if (fundsActor.schools().contains(schoolId)) return fundsActor;
      }
    }
    if (Set.of("CUSTOMER_TYPE", "CUSTOMER_NO_SIGN_REASON").contains(dictionaryCode)) {
      var customerReader = actors.requireAction("CUSTOMER_READ");
      requireSchool(customerReader, schoolId);
      return customerReader;
    }
    if (!"ATTENDANCE_REASON".equals(dictionaryCode)) throw new AccessDeniedException("无该业务字典查询权限");

    if (permissions.grantedActions().contains("TEACHING_READ")) {
      var teaching = actors.requireResourceScope("TEACHING");
      if (teaching.readableSchoolIds().contains(schoolId)) return teaching.reader();
    }
    if (permissions.grantedActions().contains("ATTENDANCE_RECORD")) {
      var attendance = actors.requireAction("ATTENDANCE_RECORD");
      requireSchool(attendance, schoolId);
      return attendance;
    }
    throw new AccessDeniedException("无该业务字典查询权限");
  }

  @Override
  public TenantCapabilities tenantCapabilities() {
    var actor = actors.requireOrganizationMaintainer();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireOrganizationMaintainerInTransaction();
          return new TenantCapabilities(hasTenantScope(verified));
        });
  }

  @Override
  public List<Item> tenantItems(String dictionaryCode, boolean includeInactive) {
    var actor = actors.requireOrganizationReader();
    var code = validCode(dictionaryCode, "字典代码");
    return tx.execute(
        actor.tenantId(),
        () -> {
          actors.requireOrganizationMaintainerInTransaction();
          return sql.fetch(
                  "select id,school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version "
                      + "from organization.dictionary_item where tenant_id=? and scope_kind='TENANT' "
                      + "and dictionary_code=? and (? or active) order by sort_order,item_code,id",
                  actor.tenantId(),
                  code,
                  includeInactive)
              .map(SchoolDictionaryService::view);
        });
  }

  @Override
  public Item create(UUID schoolId, String dictionaryCode, CreateItem command) {
    var actor = actors.requireOrganizationMaintainer();
    if (schoolId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要学校、字典项和请求身份");
    var category = validCode(dictionaryCode, "字典代码");
    var itemCode = validCode(command.itemCode(), "字典项代码");
    var label = validLabel(command.label());
    int sortOrder = command.sortOrder() == null ? 0 : command.sortOrder();
    if (sortOrder < 0 || sortOrder > 1_000_000)
      throw new IllegalArgumentException("排序值须在0至1000000之间");
    requireSchool(actor, schoolId);
    String requestHash =
        hash(schoolId + "|" + category + "|" + itemCode + "|" + label + "|" + sortOrder);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          requireSchool(verified, schoolId);
          schoolGuard.requireActive(schoolId);
          if (sql.fetchOne(
                  "select 1 from organization.dictionary_item where tenant_id=? "
                      + "and scope_kind='TENANT' and dictionary_code=? and item_code=?",
                  actor.tenantId(),
                  category,
                  itemCode)
              != null) throw new OrganizationConflict("DICTIONARY_ITEM_EXISTS");
          var requestKey = actor.tenantId() + ":" + actor.accountId() + ":" + command.requestId();
          sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", requestKey);
          var prior =
              sql.fetchOne(
                  "select request_hash,item_id from organization.dictionary_item_request "
                      + "where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (prior != null) {
            if (!requestHash.equals(prior.get("request_hash", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            var existing =
                sql.fetchOne(
                    "select id,school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version "
                        + "from organization.dictionary_item where tenant_id=? and school_id=? and id=?",
                    actor.tenantId(),
                    schoolId,
                    prior.get("item_id", UUID.class));
            if (existing == null) throw new OrganizationConflict("DICTIONARY_ITEM_MISSING");
            return view(existing);
          }
          var inserted =
              sql.fetchOne(
                  "insert into organization.dictionary_item(tenant_id,school_id,scope_kind,dictionary_code,item_code,label,sort_order) "
                      + "values (?,?,'SCHOOL',?,?,?,?) on conflict do nothing "
                      + "returning id,school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version",
                  actor.tenantId(),
                  schoolId,
                  category,
                  itemCode,
                  label,
                  sortOrder);
          if (inserted == null) throw new OrganizationConflict("DICTIONARY_ITEM_EXISTS");
          sql.execute(
              "insert into organization.dictionary_item_request(tenant_id,actor_id,request_id,request_hash,item_id) values (?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              requestHash,
              inserted.get("id", UUID.class));
          audit.append(
              actor.tenantId(),
              actor.accountId(),
              "ORGANIZATION_DICTIONARY_ITEM_CREATED",
              inserted.get("id", UUID.class),
              schoolId,
              null,
              itemCode,
              null,
              "{\"dictionaryCode\":\""
                  + category
                  + "\",\"itemCode\":\""
                  + itemCode
                  + "\",\"label\":\""
                  + auditText(label)
                  + "\"}");
          return view(inserted);
        });
  }

  @Override
  public Item createTenant(String dictionaryCode, CreateItem command) {
    var actor = actors.requireOrganizationMaintainer();
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要租户字典项和请求身份");
    var category = validCode(dictionaryCode, "字典代码");
    var itemCode = validCode(command.itemCode(), "字典项代码");
    var label = validLabel(command.label());
    int sortOrder = command.sortOrder() == null ? 0 : command.sortOrder();
    if (sortOrder < 0 || sortOrder > 1_000_000)
      throw new IllegalArgumentException("排序值须在0至1000000之间");
    String requestHash =
        hash(
            "TENANT|"
                + actor.tenantId()
                + "|"
                + category
                + "|"
                + itemCode
                + "|"
                + label
                + "|"
                + sortOrder);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          requireTenantScope(verified);
          var requestKey = actor.tenantId() + ":" + actor.accountId() + ":" + command.requestId();
          sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", requestKey);
          var prior =
              sql.fetchOne(
                  "select request_hash,item_id from organization.dictionary_item_request "
                      + "where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (prior != null) {
            if (!requestHash.equals(prior.get("request_hash", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            var existing =
                sql.fetchOne(
                    "select id,school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version "
                        + "from organization.dictionary_item where tenant_id=? and id=?",
                    actor.tenantId(),
                    prior.get("item_id", UUID.class));
            if (existing == null) throw new OrganizationConflict("DICTIONARY_ITEM_MISSING");
            return view(existing);
          }
          if (sql.fetchOne(
                  "select 1 from organization.dictionary_item where tenant_id=? "
                      + "and dictionary_code=? and item_code=?",
                  actor.tenantId(),
                  category,
                  itemCode)
              != null) throw new OrganizationConflict("DICTIONARY_ITEM_EXISTS");
          var inserted =
              sql.fetchOne(
                  "insert into organization.dictionary_item(tenant_id,school_id,scope_kind,dictionary_code,item_code,label,sort_order) "
                      + "values (?,null,'TENANT',?,?,?,?) on conflict do nothing "
                      + "returning id,school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version",
                  actor.tenantId(),
                  category,
                  itemCode,
                  label,
                  sortOrder);
          if (inserted == null) throw new OrganizationConflict("DICTIONARY_ITEM_EXISTS");
          sql.execute(
              "insert into organization.dictionary_item_request(tenant_id,actor_id,request_id,request_hash,item_id) values (?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              requestHash,
              inserted.get("id", UUID.class));
          audit.append(
              actor.tenantId(),
              actor.accountId(),
              "ORGANIZATION_DICTIONARY_ITEM_CREATED",
              inserted.get("id", UUID.class),
              null,
              null,
              itemCode,
              null,
              "{\"scope\":\"TENANT\",\"dictionaryCode\":\""
                  + category
                  + "\",\"itemCode\":\""
                  + itemCode
                  + "\",\"label\":\""
                  + auditText(label)
                  + "\"}");
          return view(inserted);
        });
  }

  @Override
  public ImportResult importItems(UUID schoolId, String dictionaryCode, ImportRequest command) {
    return importRows(schoolId, dictionaryCode, command, false);
  }

  @Override
  public ImportResult importTenant(String dictionaryCode, ImportRequest command) {
    return importRows(null, dictionaryCode, command, true);
  }

  private ImportResult importRows(
      UUID schoolId, String dictionaryCode, ImportRequest command, boolean tenantDefault) {
    var actor = actors.requireOrganizationMaintainer();
    if (command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要字典导入内容和请求身份");
    var category = validCode(dictionaryCode, "字典代码");
    var rows = validImportRows(command.rows());
    if (!tenantDefault) requireSchool(actor, schoolId);
    String requestHash = importHash(actor.tenantId(), schoolId, category, rows, tenantDefault);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          if (tenantDefault) requireTenantScope(verified);
          else {
            requireSchool(verified, schoolId);
            schoolGuard.requireActive(schoolId);
          }
          var requestKey = actor.tenantId() + ":" + actor.accountId() + ":" + command.requestId();
          sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", requestKey);
          var prior =
              sql.fetchOne(
                  "select request_hash,imported_count from organization.dictionary_item_import_request "
                      + "where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (prior != null) {
            if (!requestHash.equals(prior.get("request_hash", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            return new ImportResult(prior.get("imported_count", Integer.class), true);
          }

          for (var row : rows) {
            var existing =
                tenantDefault
                    ? sql.fetchOne(
                        "select 1 from organization.dictionary_item where tenant_id=? "
                            + "and dictionary_code=? and item_code=?",
                        actor.tenantId(),
                        category,
                        row.itemCode())
                    : sql.fetchOne(
                        "select 1 from organization.dictionary_item where tenant_id=? "
                            + "and dictionary_code=? and item_code=? "
                            + "and (scope_kind='TENANT' or (scope_kind='SCHOOL' and school_id=?))",
                        actor.tenantId(),
                        category,
                        row.itemCode(),
                        schoolId);
            if (existing != null) throw new OrganizationConflict("DICTIONARY_ITEM_EXISTS");
          }

          for (var row : rows) {
            var inserted =
                tenantDefault
                    ? sql.fetchOne(
                        "insert into organization.dictionary_item(tenant_id,school_id,scope_kind,dictionary_code,item_code,label,sort_order) "
                            + "values (?,null,'TENANT',?,?,?,?) on conflict do nothing "
                            + "returning id",
                        actor.tenantId(),
                        category,
                        row.itemCode(),
                        row.label(),
                        row.sortOrder())
                    : sql.fetchOne(
                        "insert into organization.dictionary_item(tenant_id,school_id,scope_kind,dictionary_code,item_code,label,sort_order) "
                            + "values (?,?,'SCHOOL',?,?,?,?) on conflict do nothing "
                            + "returning id",
                        actor.tenantId(),
                        schoolId,
                        category,
                        row.itemCode(),
                        row.label(),
                        row.sortOrder());
            if (inserted == null) throw new OrganizationConflict("DICTIONARY_ITEM_EXISTS");
            UUID itemId = inserted.get("id", UUID.class);
            audit.append(
                actor.tenantId(),
                actor.accountId(),
                "ORGANIZATION_DICTIONARY_ITEM_CREATED",
                itemId,
                schoolId,
                null,
                row.itemCode(),
                null,
                "{\"scope\":\""
                    + (tenantDefault ? "TENANT" : "SCHOOL")
                    + "\",\"dictionaryCode\":\""
                    + category
                    + "\",\"itemCode\":\""
                    + row.itemCode()
                    + "\",\"label\":\""
                    + auditText(row.label())
                    + "\"}");
          }
          sql.execute(
              "insert into organization.dictionary_item_import_request(tenant_id,actor_id,request_id,request_hash,imported_count) "
                  + "values (?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              requestHash,
              rows.size());
          return new ImportResult(rows.size(), false);
        });
  }

  private static List<ImportItem> validImportRows(List<ImportItem> input) {
    if (input == null || input.isEmpty() || input.size() > 500)
      throw new IllegalArgumentException("批量导入须包含1至500行");
    var codes = new HashSet<String>();
    var rows = new java.util.ArrayList<ImportItem>(input.size());
    for (var row : input) {
      if (row == null) throw new IllegalArgumentException("批量导入不能包含空行");
      var itemCode = validCode(row.itemCode(), "字典项代码");
      var label = validLabel(row.label());
      int sortOrder = row.sortOrder() == null ? 0 : row.sortOrder();
      if (sortOrder < 0 || sortOrder > 1_000_000)
        throw new IllegalArgumentException("排序值须在0至1000000之间");
      if (!codes.add(itemCode)) throw new IllegalArgumentException("导入文件含重复字典代码");
      rows.add(new ImportItem(itemCode, label, sortOrder));
    }
    return List.copyOf(rows);
  }

  private static String importHash(
      UUID tenantId, UUID schoolId, String category, List<ImportItem> rows, boolean tenantDefault) {
    var value =
        new StringBuilder()
            .append(tenantDefault ? "TENANT" : "SCHOOL")
            .append('|')
            .append(tenantId)
            .append('|')
            .append(schoolId)
            .append('|')
            .append(category);
    for (var row : rows)
      value
          .append('\n')
          .append(row.itemCode().length())
          .append(':')
          .append(row.itemCode())
          .append(row.label().length())
          .append(':')
          .append(row.label())
          .append(row.sortOrder());
    return hash(value.toString());
  }

  @Override
  public Item update(UUID id, UpdateItem command) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null
        || command == null
        || command.expectedVersion() == null
        || command.expectedVersion() < 0
        || command.active() == null) throw new IllegalArgumentException("需要字典项、版本及启停状态");
    var label = validLabel(command.label());
    int sortOrder = command.sortOrder() == null ? 0 : command.sortOrder();
    if (sortOrder < 0 || sortOrder > 1_000_000)
      throw new IllegalArgumentException("排序值须在0至1000000之间");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          var current =
              sql.fetchOne(
                  "select school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version "
                      + "from organization.dictionary_item where tenant_id=? and id=? for update",
                  actor.tenantId(),
                  id);
          if (current == null) throw new AccessDeniedException("字典项不可访问");
          UUID schoolId = current.get("school_id", UUID.class);
          boolean tenantDefault = "TENANT".equals(current.get("scope_kind", String.class));
          if (tenantDefault) requireTenantScope(verified);
          else {
            requireSchool(verified, schoolId);
            schoolGuard.requireActive(schoolId);
          }
          if (!current.get("version", Long.class).equals(command.expectedVersion()))
            throw new OrganizationConflict("VERSION_CONFLICT");
          var updated =
              sql.fetchOne(
                  "update organization.dictionary_item set label=?,sort_order=?,active=?,"
                      + "disabled_at=case when ? then null else coalesce(disabled_at,CURRENT_TIMESTAMP) end,"
                      + "disabled_by=case when ? then null else coalesce(disabled_by,?) end,"
                      + "version=version+1"
                      + " where tenant_id=? and id=? and version=? "
                      + "returning id,school_id,scope_kind,dictionary_code,item_code,label,sort_order,active,version",
                  label,
                  sortOrder,
                  command.active(),
                  command.active(),
                  command.active(),
                  actor.accountId(),
                  actor.tenantId(),
                  id,
                  command.expectedVersion());
          if (updated == null) throw new OrganizationConflict("VERSION_CONFLICT");
          audit.append(
              actor.tenantId(),
              actor.accountId(),
              "ORGANIZATION_DICTIONARY_ITEM_UPDATED",
              id,
              schoolId,
              current.get("label", String.class),
              label,
              "{\"active\":" + current.get("active", Boolean.class) + "}",
              // 停用时间由数据库写，审计只记启停意图与排序，历史条目仍可读。
              "{\"active\":"
                  + command.active()
                  + ",\"sortOrder\":"
                  + sortOrder
                  + ",\"disabled\":"
                  + !command.active()
                  + "}");
          return view(updated);
        });
  }

  private static Item view(org.jooq.Record row) {
    return new Item(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("dictionary_code", String.class),
        row.get("item_code", String.class),
        row.get("label", String.class),
        row.get("sort_order", Integer.class),
        row.get("active", Boolean.class),
        row.get("version", Long.class),
        "TENANT".equals(row.get("scope_kind", String.class)));
  }

  private boolean hasTenantScope(Actor actor) {
    var allSchools = schools.allSchoolIds();
    return actor.schools().containsAll(allSchools);
  }

  private void requireTenantScope(Actor actor) {
    if (!hasTenantScope(actor)) throw new AccessDeniedException("需要覆盖租户全部学校的字典维护权限");
  }

  private static void requireSchool(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无学校字典维护或读取权限");
  }

  private static String validCode(String input, String field) {
    if (input == null || !input.matches("[A-Z][A-Z0-9_]{0,63}"))
      throw new IllegalArgumentException(field + "须为大写字母开头的ASCII稳定代码");
    return input;
  }

  private static String validLabel(String input) {
    if (input == null
        || input.isBlank()
        || input.length() > 100
        || input.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("显示名称须为1至100字符且不含控制字符");
    return input.strip();
  }

  private static String hash(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String auditText(String text) {
    return text.replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r");
  }
}
