package org.teraschool.organization.internal;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.BusinessNumbering;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.BusinessAudit;
import org.teraschool.platform.api.TenantTransactions;

/** 统一管理租户业务编号规则、版本记录、分范围计数和租户内号码唯一性。 */
@Service
public class BusinessNumberingService implements BusinessNumbering {
  private static final Pattern KIND_PATTERN = Pattern.compile("[A-Z][A-Z0-9_]{0,23}");
  private static final Pattern CODE_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,49}");
  private static final int MAX_EXAMPLES = 20;
  private static final int MAX_NUMBER_LENGTH = 160;
  private static final List<String> KIND_ORDER =
      List.of("STUDENT", "ENROLLMENT", "CONTRACT", "RECEIPT", "REFUND", "ATTENDANCE_CARD");

  private static final Map<String, Definition> DEFINITIONS =
      Map.of(
          "STUDENT", new Definition("STUDENT", "学员号", "S", 0, 6, "TENANT"),
          "ENROLLMENT", new Definition("ENROLLMENT", "报名号", "EN", 4, 6, "TENANT"),
          "CONTRACT", new Definition("CONTRACT", "合同号", "HT", 4, 6, "TENANT"),
          "RECEIPT", new Definition("RECEIPT", "收据号", "SK", 4, 6, "TENANT"),
          "REFUND", new Definition("REFUND", "退款凭证号", "TK", 4, 6, "TENANT"),
          // 听课证号按校区分段，避免各校区流水互相干扰。
          "ATTENDANCE_CARD", new Definition("ATTENDANCE_CARD", "听课证号", "XKQ", 4, 6, "CAMPUS"));

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final BusinessAudit audit;
  private final SchoolWriteGuard schoolGuard;
  private final SchoolAccess schools;

  public BusinessNumberingService(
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
  public List<RuleView> rules(UUID schoolId) {
    var actor = actors.requireOrganizationMaintainer();
    if (schoolId == null) requireTenantScope(actor);
    else requireSchool(actor, schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireOrganizationMaintainerInTransaction();
          if (schoolId == null) requireTenantScope(verified);
          else requireSchool(verified, schoolId);
          boolean canManageTenant = hasTenantScope(verified);
          return KIND_ORDER.stream()
              .map(DEFINITIONS::get)
              .map(
                  definition ->
                      view(
                          resolveRule(actor.tenantId(), schoolId, definition.kind()),
                          definition,
                          canManageTenant))
              .toList();
        });
  }

  @Override
  public RuleImpact preview(UUID schoolId, String kind, RuleChange change) {
    var actor = actors.requireOrganizationMaintainer();
    var definition = definition(kind);
    requireSupportedScope(definition, schoolId);
    if (schoolId == null) requireTenantScope(actor);
    else requireSchool(actor, schoolId);
    var input = validateChange(definition, change);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireOrganizationMaintainerInTransaction();
          if (schoolId == null) requireTenantScope(verified);
          else requireSchool(verified, schoolId);
          var current = resolveRule(actor.tenantId(), schoolId, kind);
          requireExpected(current.targetVersion(), input.expectedVersion());
          requireExpectedSource(current.sourceVersion(), input.expectedSourceVersion(), schoolId);
          var proposed =
              new EffectiveRule(
                  definition,
                  input.prefix(),
                  input.yearDigits(),
                  input.serialWidth(),
                  input.counterScope(),
                  current.targetVersion(),
                  schoolId == null ? "TENANT" : "SCHOOL",
                  current.sourceVersion(),
                  schoolId != null,
                  current.targetExists());
          var examples = previewExamples(actor.tenantId(), schoolId, proposed, LocalDate.now());
          return new RuleImpact(
              view(current, definition, hasTenantScope(verified)),
              examples.values(),
              examples.omitted(),
              "只影响此后正式生成的编号；已产生编号、原件和历史记录保持不变。",
              false);
        });
  }

  @Override
  public RuleView update(UUID schoolId, String kind, RuleChange change) {
    var actor = actors.requireOrganizationMaintainer();
    var definition = definition(kind);
    requireSupportedScope(definition, schoolId);
    if (schoolId == null) requireTenantScope(actor);
    else requireSchool(actor, schoolId);
    var input = validateChange(definition, change);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          if (schoolId == null) requireTenantScope(verified);
          else {
            requireSchool(verified, schoolId);
            schoolGuard.requireActive(schoolId);
          }
          lockPolicyForWrite(actor.tenantId(), kind, schoolId);
          var current = targetRule(actor.tenantId(), schoolId, kind, true);
          long currentVersion = current == null ? 0 : current.version();
          requireExpected(currentVersion, input.expectedVersion());
          var effectiveCurrent = resolveRule(actor.tenantId(), schoolId, kind);
          requireExpectedSource(
              effectiveCurrent.sourceVersion(), input.expectedSourceVersion(), schoolId);
          var proposed =
              new EffectiveRule(
                  definition,
                  input.prefix(),
                  input.yearDigits(),
                  input.serialWidth(),
                  input.counterScope(),
                  currentVersion + 1,
                  schoolId == null ? "TENANT" : "SCHOOL",
                  currentVersion + 1,
                  false,
                  true);
          requireRemainingCapacity(actor.tenantId(), schoolId, proposed, LocalDate.now());
          return saveRule(
              actor,
              schoolId,
              definition,
              input,
              current,
              false,
              "SET",
              null,
              hasTenantScope(verified));
        });
  }

  @Override
  public RuleView inherit(UUID schoolId, String kind, Long expectedVersion) {
    if (schoolId == null) throw new IllegalArgumentException("继承租户默认规则需要指定学校");
    var actor = actors.requireOrganizationMaintainer();
    var definition = definition(kind);
    requireSupportedScope(definition, schoolId);
    requireSchool(actor, schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          requireSchool(verified, schoolId);
          schoolGuard.requireActive(schoolId);
          lockPolicyForWrite(actor.tenantId(), kind, schoolId);
          var current = targetRule(actor.tenantId(), schoolId, kind, true);
          long currentVersion = current == null ? 0 : current.version();
          requireExpected(currentVersion, expectedVersion);
          if (current == null || current.inheritTenantDefault())
            return view(
                resolveRule(actor.tenantId(), schoolId, kind),
                definition,
                hasTenantScope(verified));
          var tenantRule = resolveRule(actor.tenantId(), null, kind);
          var inherited =
              new RuleChange(
                  currentVersion,
                  tenantRule.sourceVersion(),
                  tenantRule.prefix(),
                  tenantRule.yearDigits(),
                  tenantRule.serialWidth(),
                  tenantRule.counterScope());
          return saveRule(
              actor,
              schoolId,
              definition,
              inherited,
              current,
              true,
              "INHERIT",
              null,
              hasTenantScope(verified));
        });
  }

  @Override
  public List<RuleHistory> history(UUID schoolId, String kind) {
    var actor = actors.requireOrganizationMaintainer();
    requireSupportedScope(definition(kind), schoolId);
    if (schoolId == null) requireTenantScope(actor);
    else requireSchool(actor, schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireOrganizationMaintainerInTransaction();
          if (schoolId == null) requireTenantScope(verified);
          else requireSchool(verified, schoolId);
          String scopeKind = schoolId == null ? "TENANT" : "SCHOOL";
          UUID scopeId = schoolId == null ? actor.tenantId() : schoolId;
          return sql.fetch(
                  "select id,kind,version,action,occurred_at::text as occurred_at,restored_from,"
                      + "prefix,year_digits,serial_width,counter_scope,inherit_tenant_default"
                      + " from organization.business_number_rule_history"
                      + " where tenant_id=? and scope_kind=? and scope_id=? and kind=?"
                      + " order by version desc limit 50",
                  actor.tenantId(),
                  scopeKind,
                  scopeId,
                  kind)
              .map(
                  row ->
                      new RuleHistory(
                          row.get("id", UUID.class),
                          row.get("kind", String.class),
                          row.get("version", Long.class),
                          row.get("action", String.class),
                          row.get("occurred_at", String.class),
                          row.get("restored_from", UUID.class),
                          row.get("prefix", String.class),
                          row.get("year_digits", Integer.class),
                          row.get("serial_width", Integer.class),
                          row.get("counter_scope", String.class),
                          row.get("inherit_tenant_default", Boolean.class)));
        });
  }

  @Override
  public RuleView restore(UUID schoolId, String kind, UUID historyId, Long expectedVersion) {
    if (historyId == null) throw new IllegalArgumentException("需要历史规则版本");
    var actor = actors.requireOrganizationMaintainer();
    var definition = definition(kind);
    requireSupportedScope(definition, schoolId);
    if (schoolId == null) requireTenantScope(actor);
    else requireSchool(actor, schoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          if (schoolId == null) requireTenantScope(verified);
          else {
            requireSchool(verified, schoolId);
            schoolGuard.requireActive(schoolId);
          }
          lockPolicyForWrite(actor.tenantId(), kind, schoolId);
          var current = targetRule(actor.tenantId(), schoolId, kind, true);
          long currentVersion = current == null ? 0 : current.version();
          requireExpected(currentVersion, expectedVersion);
          String scopeKind = schoolId == null ? "TENANT" : "SCHOOL";
          UUID scopeId = schoolId == null ? actor.tenantId() : schoolId;
          var history =
              sql.fetchOne(
                  "select prefix,year_digits,serial_width,counter_scope,version,inherit_tenant_default"
                      + " from organization.business_number_rule_history"
                      + " where tenant_id=? and scope_kind=? and scope_id=? and kind=? and id=?",
                  actor.tenantId(),
                  scopeKind,
                  scopeId,
                  kind,
                  historyId);
          if (history == null) throw new OrganizationConflict("BUSINESS_NUMBER_HISTORY_MISSING");
          var change =
              new RuleChange(
                  currentVersion,
                  null,
                  history.get("prefix", String.class),
                  history.get("year_digits", Integer.class),
                  history.get("serial_width", Integer.class),
                  history.get("counter_scope", String.class));
          boolean inherit =
              Boolean.TRUE.equals(history.get("inherit_tenant_default", Boolean.class));
          if (!inherit) {
            var restored =
                new EffectiveRule(
                    definition,
                    change.prefix(),
                    change.yearDigits(),
                    change.serialWidth(),
                    change.counterScope(),
                    currentVersion + 1,
                    schoolId == null ? "TENANT" : "SCHOOL",
                    currentVersion + 1,
                    false,
                    true);
            requireRemainingCapacity(actor.tenantId(), schoolId, restored, LocalDate.now());
          }
          return saveRule(
              actor,
              schoolId,
              definition,
              validateChange(definition, change),
              current,
              inherit,
              "RESTORE",
              historyId,
              hasTenantScope(verified));
        });
  }

  @Override
  public LegacyConflictReport legacyConflicts() {
    var actor = actors.requireOrganizationMaintainer();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireOrganizationMaintainerInTransaction();
          requireTenantScope(verified);
          var rows =
              sql.fetch(
                  "select number,string_agg(origin,',' order by origin) as source_kinds,"
                      + "count(*) over() as total_conflicts"
                      + " from organization.business_number_legacy_conflict"
                      + " where tenant_id=? group by number order by number limit 500",
                  actor.tenantId());
          var conflicts =
              rows.map(
                  row ->
                      new LegacyNumberConflict(
                          row.get("number", String.class),
                          List.of(row.get("source_kinds", String.class).split(","))));
          long total = rows.isEmpty() ? 0 : rows.getFirst().get("total_conflicts", Long.class);
          return new LegacyConflictReport(conflicts, total, Math.max(0, total - conflicts.size()));
        });
  }

  @Override
  public String next(
      UUID sourceId, String requestedKind, UUID schoolId, UUID campusId, LocalDate businessDate) {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("业务编号必须与业务记录在同一事务内生成");
    if (sourceId == null || schoolId == null || businessDate == null)
      throw new IllegalArgumentException("出号需要业务记录、学校和业务日期");
    var definition = definition(requestedKind);
    UUID tenantId = transactionTenant();
    lockPolicyForRead(tenantId, definition.kind(), schoolId);
    sql.fetch(
        "select pg_advisory_xact_lock(hashtextextended(?,0))",
        "business-number-source:" + tenantId + ":" + sourceId);
    var previouslyIssued =
        sql.fetchOne(
            "select number,kind from organization.business_number_issued"
                + " where tenant_id=? and origin='GENERATED' and source_id=?",
            tenantId,
            sourceId);
    if (previouslyIssued != null) {
      if (!definition.kind().equals(previouslyIssued.get("kind", String.class)))
        throw new OrganizationConflict("BUSINESS_NUMBER_SOURCE_MISMATCH");
      return previouslyIssued.get("number", String.class);
    }
    validateOrganizationSelection(tenantId, schoolId, campusId);
    var effective = resolveRule(tenantId, schoolId, definition.kind());
    var selectedScope = scopeIdentity(tenantId, schoolId, campusId, effective.counterScope());
    if (selectedScope.blockedReason() != null)
      throw new IllegalArgumentException(selectedScope.blockedReason());
    int yearKey = effective.yearDigits() == 0 ? 0 : businessDate.getYear();
    long serial = nextSerial(tenantId, definition.kind(), yearKey, selectedScope);
    long maximum = maxSerial(effective.serialWidth());
    for (int skipped = 0; skipped < 100_000; skipped++) {
      if (serial > maximum) throw new OrganizationConflict("BUSINESS_NUMBER_SEQUENCE_EXHAUSTED");
      String number = formatNumber(effective, selectedScope, businessDate, serial);
      if (number.length() > MAX_NUMBER_LENGTH)
        throw new IllegalArgumentException("编号规则生成的号码超过系统长度上限");
      var inserted =
          sql.fetchOne(
              "insert into organization.business_number_issued"
                  + " (tenant_id,number,kind,counter_scope,scope_id,scope_identifier,year_key,"
                  + "sequence_number,rule_version,origin,source_id)"
                  + " values (?,?,?,?,?,?,?,?,?,'GENERATED',?)"
                  + " on conflict (tenant_id,number) do nothing returning number",
              tenantId,
              number,
              definition.kind(),
              effective.counterScope(),
              selectedScope.id(),
              selectedScope.identifier(),
              yearKey,
              serial,
              effective.sourceVersion(),
              sourceId);
      if (inserted != null) return number;
      serial = nextSerial(tenantId, definition.kind(), yearKey, selectedScope);
    }
    throw new OrganizationConflict("BUSINESS_NUMBER_COLLISION_LIMIT");
  }

  private RuleView saveRule(
      Actor actor,
      UUID schoolId,
      Definition definition,
      RuleChange input,
      StoredRule current,
      boolean inherit,
      String action,
      UUID restoredFrom,
      boolean canManageTenant) {
    String scopeKind = schoolId == null ? "TENANT" : "SCHOOL";
    UUID scopeId = schoolId == null ? actor.tenantId() : schoolId;
    long nextVersion = current == null ? 1 : current.version() + 1;
    UUID ruleId;
    if (current == null) {
      ruleId =
          sql.fetchOne(
                  "insert into organization.business_number_rule"
                      + " (tenant_id,scope_kind,scope_id,kind,prefix,year_digits,serial_width,"
                      + "counter_scope,version,inherit_tenant_default,updated_by)"
                      + " values (?,?,?,?,?,?,?,?,?,?,?) returning id",
                  actor.tenantId(),
                  scopeKind,
                  scopeId,
                  definition.kind(),
                  input.prefix(),
                  input.yearDigits(),
                  input.serialWidth(),
                  input.counterScope(),
                  nextVersion,
                  inherit,
                  actor.accountId())
              .get("id", UUID.class);
    } else {
      ruleId = current.id();
      int changed =
          sql.execute(
              "update organization.business_number_rule set prefix=?,year_digits=?,serial_width=?,"
                  + "counter_scope=?,version=?,inherit_tenant_default=?,updated_by=?,updated_at=CURRENT_TIMESTAMP"
                  + " where tenant_id=? and scope_kind=? and scope_id=? and kind=? and version=?",
              input.prefix(),
              input.yearDigits(),
              input.serialWidth(),
              input.counterScope(),
              nextVersion,
              inherit,
              actor.accountId(),
              actor.tenantId(),
              scopeKind,
              scopeId,
              definition.kind(),
              current.version());
      if (changed != 1) throw new OrganizationConflict("BUSINESS_NUMBER_RULE_STALE");
    }
    appendHistory(
        actor, scopeKind, scopeId, definition, nextVersion, input, inherit, action, restoredFrom);
    audit.append(
        actor.tenantId(),
        actor.accountId(),
        "BUSINESS_NUMBER_RULE_UPDATE",
        ruleId,
        schoolId,
        current == null ? null : current.prefix(),
        input.prefix(),
        current == null ? null : ruleDetail(current),
        ruleDetail(input, inherit));
    return view(
        resolveRule(actor.tenantId(), schoolId, definition.kind()), definition, canManageTenant);
  }

  private void appendHistory(
      Actor actor,
      String scopeKind,
      UUID scopeId,
      Definition definition,
      long version,
      RuleChange change,
      boolean inherit,
      String action,
      UUID restoredFrom) {
    sql.execute(
        "insert into organization.business_number_rule_history"
            + " (tenant_id,scope_kind,scope_id,kind,version,prefix,year_digits,serial_width,"
            + "counter_scope,inherit_tenant_default,action,restored_from,actor_id)"
            + " values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        actor.tenantId(),
        scopeKind,
        scopeId,
        definition.kind(),
        version,
        change.prefix(),
        change.yearDigits(),
        change.serialWidth(),
        change.counterScope(),
        inherit,
        action,
        restoredFrom,
        actor.accountId());
  }

  private EffectiveRule resolveRule(UUID tenantId, UUID schoolId, String kind) {
    var schoolRule = schoolId == null ? null : targetRule(tenantId, schoolId, kind, false);
    if (schoolRule != null && !schoolRule.inheritTenantDefault())
      return fromStored(schoolRule, schoolRule.version(), "SCHOOL", schoolRule.version(), false);
    var tenantRule = targetRule(tenantId, null, kind, false);
    if (tenantRule != null)
      return fromStored(
          tenantRule,
          schoolId == null ? tenantRule.version() : schoolRule == null ? 0 : schoolRule.version(),
          "TENANT",
          tenantRule.version(),
          schoolId != null);
    var defaults = definition(kind);
    return new EffectiveRule(
        defaults,
        defaults.prefix(),
        defaults.yearDigits(),
        defaults.serialWidth(),
        defaults.counterScope(),
        schoolRule == null ? 0 : schoolRule.version(),
        "SYSTEM_DEFAULT",
        0,
        schoolId != null,
        schoolRule != null);
  }

  private EffectiveRule fromStored(
      StoredRule rule,
      long targetVersion,
      String sourceScope,
      long sourceVersion,
      boolean inherited) {
    return new EffectiveRule(
        definition(rule.kind()),
        rule.prefix(),
        rule.yearDigits(),
        rule.serialWidth(),
        rule.counterScope(),
        targetVersion,
        sourceScope,
        sourceVersion,
        inherited,
        true);
  }

  private StoredRule targetRule(UUID tenantId, UUID schoolId, String kind, boolean lock) {
    String scopeKind = schoolId == null ? "TENANT" : "SCHOOL";
    UUID scopeId = schoolId == null ? tenantId : schoolId;
    var row =
        sql.fetchOne(
            "select id,kind,prefix,year_digits,serial_width,counter_scope,version,inherit_tenant_default"
                + " from organization.business_number_rule"
                + " where tenant_id=? and scope_kind=? and scope_id=? and kind=?"
                + (lock ? " for update" : ""),
            tenantId,
            scopeKind,
            scopeId,
            kind);
    if (row == null) return null;
    return new StoredRule(
        row.get("id", UUID.class),
        row.get("kind", String.class),
        row.get("prefix", String.class),
        row.get("year_digits", Integer.class),
        row.get("serial_width", Integer.class),
        row.get("counter_scope", String.class),
        row.get("version", Long.class),
        row.get("inherit_tenant_default", Boolean.class));
  }

  private RuleView view(EffectiveRule rule, Definition definition, boolean canManageTenant) {
    return new RuleView(
        definition.kind(),
        definition.label(),
        rule.prefix(),
        rule.yearDigits(),
        rule.serialWidth(),
        rule.counterScope(),
        rule.targetVersion(),
        rule.sourceScope(),
        rule.sourceVersion(),
        rule.inherited(),
        canManageTenant);
  }

  private RuleChange validateChange(Definition definition, RuleChange change) {
    if (change == null || change.expectedVersion() == null)
      throw new IllegalArgumentException("需要规则版本");
    String prefix = change.prefix() == null ? "" : change.prefix().strip().toUpperCase(Locale.ROOT);
    if (!prefix.matches("[A-Z0-9][A-Z0-9_-]{0,23}"))
      throw new IllegalArgumentException("编号前缀须为1至24位大写英文字母、数字、下划线或连字符");
    Integer yearDigits = change.yearDigits();
    if (yearDigits == null || !List.of(0, 2, 4).contains(yearDigits))
      throw new IllegalArgumentException("年份位数只能为0、2或4");
    Integer serialWidth = change.serialWidth();
    if (serialWidth == null || serialWidth < 1 || serialWidth > 12)
      throw new IllegalArgumentException("流水位数须为1至12位");
    String counterScope = change.counterScope();
    if (counterScope == null || !List.of("TENANT", "SCHOOL", "CAMPUS").contains(counterScope))
      throw new IllegalArgumentException("流水范围无效");
    if ("STUDENT".equals(definition.kind()) && (yearDigits != 0 || !"TENANT".equals(counterScope)))
      throw new IllegalArgumentException("学员号按租户统一递增，不包含年份");
    if (change.expectedVersion() < 0) throw new IllegalArgumentException("规则版本无效");
    if (change.expectedSourceVersion() != null && change.expectedSourceVersion() < 0)
      throw new IllegalArgumentException("来源规则版本无效");
    return new RuleChange(
        change.expectedVersion(),
        change.expectedSourceVersion(),
        prefix,
        yearDigits,
        serialWidth,
        counterScope);
  }

  private PreviewExamples previewExamples(
      UUID tenantId, UUID targetSchoolId, EffectiveRule rule, LocalDate date) {
    var result = new ArrayList<NumberExample>();
    if ("TENANT".equals(rule.counterScope())) {
      var scope = new ScopeIdentity("TENANT", tenantId, "", "租户", null, null);
      boolean exhausted = remainingCapacityExhausted(tenantId, rule, scope, date);
      result.add(
          new NumberExample(
              null,
              "租户",
              null,
              null,
              exhausted ? null : sampleNumber(tenantId, rule, scope, date),
              exhausted ? "当前流水已达到新规则位数上限，需增加流水位数" : null));
      return new PreviewExamples(result, 0);
    }
    var units =
        "SCHOOL".equals(rule.counterScope())
            ? schoolUnits(tenantId, targetSchoolId)
            : campusUnits(tenantId, targetSchoolId);
    if (units.isEmpty()) {
      String reason = "SCHOOL".equals(rule.counterScope()) ? "当前范围没有可用于预览的学校" : "当前范围没有可用于预览的校区";
      result.add(new NumberExample(targetSchoolId, null, null, null, null, reason));
      return new PreviewExamples(result, 0);
    }
    for (var unit : units.stream().limit(MAX_EXAMPLES).toList()) {
      var scope = scopeIdentity(tenantId, unit.schoolId(), unit.campusId(), rule.counterScope());
      String blocked = scope.blockedReason();
      if (blocked == null && remainingCapacityExhausted(tenantId, rule, scope, date))
        blocked = "当前流水已达到新规则位数上限，需增加流水位数";
      result.add(
          new NumberExample(
              unit.schoolId(),
              unit.schoolName(),
              unit.campusId(),
              unit.campusName(),
              blocked == null ? sampleNumber(tenantId, rule, scope, date) : null,
              blocked));
    }
    return new PreviewExamples(result, Math.max(0, units.size() - result.size()));
  }

  private List<UnitDetails> schoolUnits(UUID tenantId, UUID targetSchoolId) {
    var rows =
        targetSchoolId == null
            ? sql.fetch(
                "select id,name,code from organization.unit"
                    + " where tenant_id=? and kind='SCHOOL' and active and deleted_at is null"
                    + " order by name,id",
                tenantId)
            : sql.fetch(
                "select id,name,code from organization.unit"
                    + " where tenant_id=? and id=? and kind='SCHOOL' and active "
                    + "and deleted_at is null",
                tenantId,
                targetSchoolId);
    return rows.map(
        row ->
            new UnitDetails(
                row.get("id", UUID.class),
                row.get("name", String.class),
                row.get("code", String.class),
                null,
                null,
                null));
  }

  private List<UnitDetails> campusUnits(UUID tenantId, UUID targetSchoolId) {
    var rows =
        targetSchoolId == null
            ? sql.fetch(
                "select campus.id as campus_id,campus.name as campus_name,campus.code as campus_code,"
                    + "school.id as school_id,school.name as school_name,school.code as school_code"
                    + " from organization.unit campus join organization.unit school"
                    + " on school.tenant_id=campus.tenant_id and school.id=campus.school_id"
                    + " where campus.tenant_id=? and campus.kind='CAMPUS' and campus.active"
                    + " and school.kind='SCHOOL' and school.active and school.deleted_at is null"
                    + " order by school.name,campus.name,campus.id",
                tenantId)
            : sql.fetch(
                "select campus.id as campus_id,campus.name as campus_name,campus.code as campus_code,"
                    + "school.id as school_id,school.name as school_name,school.code as school_code"
                    + " from organization.unit campus join organization.unit school"
                    + " on school.tenant_id=campus.tenant_id and school.id=campus.school_id"
                    + " where campus.tenant_id=? and campus.school_id=? and campus.kind='CAMPUS'"
                    + " and campus.active and school.kind='SCHOOL' and school.active"
                    + " and school.deleted_at is null"
                    + " order by campus.name,campus.id",
                tenantId,
                targetSchoolId);
    return rows.map(
        row ->
            new UnitDetails(
                row.get("school_id", UUID.class),
                row.get("school_name", String.class),
                row.get("school_code", String.class),
                row.get("campus_id", UUID.class),
                row.get("campus_name", String.class),
                row.get("campus_code", String.class)));
  }

  private ScopeIdentity scopeIdentity(
      UUID tenantId, UUID schoolId, UUID campusId, String counterScope) {
    if ("TENANT".equals(counterScope))
      return new ScopeIdentity("TENANT", tenantId, "", "租户", null, null);
    if (schoolId == null) throw new IllegalArgumentException("学校编号规则需要学校");
    var school =
        sql.fetchOne(
            "select id,name,code from organization.unit"
                + " where tenant_id=? and id=? and kind='SCHOOL' and active and deleted_at is null",
            tenantId,
            schoolId);
    if (school == null) throw new AccessDeniedException("学校不存在、已停用或不属于当前租户");
    String schoolCode = codeForNumber(school.get("code", String.class));
    if (schoolCode == null)
      return new ScopeIdentity(
          "SCHOOL".equals(counterScope) ? "SCHOOL" : "CAMPUS",
          "SCHOOL".equals(counterScope) ? schoolId : campusId,
          null,
          school.get("name", String.class),
          null,
          "先维护学校编码，再按学校或校区计数");
    if ("SCHOOL".equals(counterScope))
      return new ScopeIdentity(
          "SCHOOL", schoolId, schoolCode, school.get("name", String.class), null, null);
    if (campusId == null)
      return new ScopeIdentity(
          "CAMPUS", null, null, school.get("name", String.class), null, "当前业务未指定校区");
    var campus =
        sql.fetchOne(
            "select id,name,code from organization.unit"
                + " where tenant_id=? and id=? and school_id=? and kind='CAMPUS'",
            tenantId,
            campusId,
            schoolId);
    if (campus == null) throw new AccessDeniedException("校区不存在或不属于该学校");
    String campusCode = codeForNumber(campus.get("code", String.class));
    if (campusCode == null)
      return new ScopeIdentity(
          "CAMPUS",
          campusId,
          null,
          school.get("name", String.class),
          campus.get("name", String.class),
          "先维护校区编码，再按校区计数");
    return new ScopeIdentity(
        "CAMPUS",
        campusId,
        schoolCode + "~" + campusCode,
        school.get("name", String.class),
        campus.get("name", String.class),
        null);
  }

  private void validateOrganizationSelection(UUID tenantId, UUID schoolId, UUID campusId) {
    var school =
        sql.fetchOne(
            "select id from organization.unit"
                + " where tenant_id=? and id=? and kind='SCHOOL' and active and deleted_at is null",
            tenantId,
            schoolId);
    if (school == null) throw new AccessDeniedException("学校不存在、已停用或不属于当前租户");
    if (campusId == null) return;
    if (sql.fetchOne(
            "select id from organization.unit"
                + " where tenant_id=? and id=? and school_id=? and kind='CAMPUS'",
            tenantId,
            campusId,
            schoolId)
        == null) throw new AccessDeniedException("校区不存在或不属于该学校");
  }

  private String codeForNumber(String code) {
    if (code == null || !CODE_PATTERN.matcher(code.strip()).matches()) return null;
    return code.strip().toUpperCase(Locale.ROOT);
  }

  private String sampleNumber(
      UUID tenantId, EffectiveRule rule, ScopeIdentity scope, LocalDate date) {
    int yearKey = rule.yearDigits() == 0 ? 0 : date.getYear();
    long last = currentLastNumber(tenantId, rule.definition().kind(), yearKey, scope);
    long serial = last + 1;
    for (int skipped = 0; skipped < 100_000; skipped++, serial++) {
      String candidate = formatNumber(rule, scope, date, serial);
      if (candidate.length() > MAX_NUMBER_LENGTH) return null;
      if (sql.fetchOne(
              "select 1 from organization.business_number_issued where tenant_id=? and number=?",
              tenantId,
              candidate)
          == null) return candidate;
    }
    return null;
  }

  private void requireRemainingCapacity(
      UUID tenantId, UUID targetSchoolId, EffectiveRule rule, LocalDate date) {
    var scopes = new ArrayList<ScopeIdentity>();
    if ("TENANT".equals(rule.counterScope())) {
      scopes.add(new ScopeIdentity("TENANT", tenantId, "", "租户", null, null));
    } else {
      var units =
          "SCHOOL".equals(rule.counterScope())
              ? schoolUnits(tenantId, targetSchoolId)
              : campusUnits(tenantId, targetSchoolId);
      for (var unit : units) {
        var scope = scopeIdentity(tenantId, unit.schoolId(), unit.campusId(), rule.counterScope());
        if (scope.blockedReason() == null) scopes.add(scope);
      }
    }
    if (scopes.stream().anyMatch(scope -> remainingCapacityExhausted(tenantId, rule, scope, date)))
      throw new IllegalArgumentException("现有流水超出新规则位数上限，请增加流水位数");
  }

  private boolean remainingCapacityExhausted(
      UUID tenantId, EffectiveRule rule, ScopeIdentity scope, LocalDate date) {
    int yearKey = rule.yearDigits() == 0 ? 0 : date.getYear();
    return currentLastNumber(tenantId, rule.definition().kind(), yearKey, scope)
        >= maxSerial(rule.serialWidth());
  }

  private long currentLastNumber(UUID tenantId, String kind, int yearKey, ScopeIdentity scope) {
    var row =
        sql.fetchOne(
            "select greatest(coalesce((select last_number from organization.business_number_counter"
                + " where tenant_id=? and kind=? and year_key=? and counter_scope=? and scope_id=?),0),"
                + "coalesce((select max(sequence_number) from organization.business_number_issued"
                + " where tenant_id=? and kind=? and year_key=? and counter_scope=? and scope_identifier=?),0))"
                + " as last_number",
            tenantId,
            kind,
            yearKey,
            scope.kind(),
            scope.id(),
            tenantId,
            kind,
            yearKey,
            scope.kind(),
            scope.identifier());
    return row.get("last_number", Long.class);
  }

  private long nextSerial(UUID tenantId, String kind, int yearKey, ScopeIdentity scope) {
    long legacyOrPrior =
        sql.fetchOne(
                "select coalesce(max(sequence_number),0) from organization.business_number_issued"
                    + " where tenant_id=? and kind=? and year_key=? and counter_scope=? and scope_identifier=?",
                tenantId,
                kind,
                yearKey,
                scope.kind(),
                scope.identifier())
            .get(0, Long.class);
    var row =
        sql.fetchOne(
            "insert into organization.business_number_counter"
                + " (tenant_id,kind,year_key,counter_scope,scope_id,scope_identifier,last_number)"
                + " values (?,?,?,?,?,?,greatest(1,?+1))"
                + " on conflict (tenant_id,kind,year_key,counter_scope,scope_id)"
                + " do update set last_number=greatest(organization.business_number_counter.last_number,"
                + "excluded.last_number-1)+1,scope_identifier=excluded.scope_identifier"
                + " returning last_number",
            tenantId,
            kind,
            yearKey,
            scope.kind(),
            scope.id(),
            scope.identifier(),
            legacyOrPrior);
    return row.get("last_number", Long.class);
  }

  private String formatNumber(
      EffectiveRule rule, ScopeIdentity scope, LocalDate date, long serial) {
    if (serial > maxSerial(rule.serialWidth()))
      throw new OrganizationConflict("BUSINESS_NUMBER_SEQUENCE_EXHAUSTED");
    String suffix = String.format(Locale.ROOT, "%0" + rule.serialWidth() + "d", serial);
    if ("STUDENT".equals(rule.definition().kind())) return rule.prefix() + suffix;
    var parts = new ArrayList<String>();
    parts.add(rule.prefix());
    if ("SCHOOL".equals(rule.counterScope())) parts.add(scope.identifier());
    if ("CAMPUS".equals(rule.counterScope())) parts.add(scope.identifier());
    if (rule.yearDigits() > 0) {
      int year = date.getYear();
      parts.add(
          rule.yearDigits() == 2
              ? String.format(Locale.ROOT, "%02d", year % 100)
              : String.format(Locale.ROOT, "%04d", year));
    }
    parts.add(suffix);
    return String.join("-", parts);
  }

  private long maxSerial(int width) {
    long maximum = 1;
    for (int digit = 0; digit < width; digit++) maximum *= 10;
    return maximum - 1;
  }

  private void lockPolicyForRead(UUID tenantId, String kind, UUID schoolId) {
    sql.fetch(
        "select pg_advisory_xact_lock_shared(hashtextextended(?,0))",
        policyLockKey(tenantId, kind, null));
    if (schoolId != null)
      sql.fetch(
          "select pg_advisory_xact_lock_shared(hashtextextended(?,0))",
          policyLockKey(tenantId, kind, schoolId));
  }

  private void lockPolicyForWrite(UUID tenantId, String kind, UUID schoolId) {
    if (schoolId == null) {
      sql.fetch(
          "select pg_advisory_xact_lock(hashtextextended(?,0))",
          policyLockKey(tenantId, kind, null));
      return;
    }
    sql.fetch(
        "select pg_advisory_xact_lock_shared(hashtextextended(?,0))",
        policyLockKey(tenantId, kind, null));
    sql.fetch(
        "select pg_advisory_xact_lock(hashtextextended(?,0))",
        policyLockKey(tenantId, kind, schoolId));
  }

  private String policyLockKey(UUID tenantId, String kind, UUID schoolId) {
    return "business-number:"
        + tenantId
        + ":"
        + kind
        + ":"
        + (schoolId == null ? "TENANT" : schoolId);
  }

  private String transactionTenantText() {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("业务编号只能在租户事务中生成");
    var row = sql.fetchOne("select nullif(current_setting('app.tenant_id',true),'') as tenant_id");
    var tenant = row == null ? null : row.get("tenant_id", String.class);
    if (tenant == null) throw new AccessDeniedException("缺少租户事务上下文");
    return tenant;
  }

  private UUID transactionTenant() {
    return UUID.fromString(transactionTenantText());
  }

  private String ruleDetail(StoredRule rule) {
    return rule == null
        ? ""
        : "{\"yearDigits\":"
            + rule.yearDigits()
            + ",\"serialWidth\":"
            + rule.serialWidth()
            + ",\"counterScope\":\""
            + rule.counterScope()
            + "\"}";
  }

  private String ruleDetail(RuleChange rule, boolean inherit) {
    return "{\"yearDigits\":"
        + rule.yearDigits()
        + ",\"serialWidth\":"
        + rule.serialWidth()
        + ",\"counterScope\":\""
        + rule.counterScope()
        + "\",\"inheritTenantDefault\":"
        + inherit
        + "}";
  }

  private Definition definition(String kind) {
    if (kind == null || !KIND_PATTERN.matcher(kind).matches())
      throw new IllegalArgumentException("业务编号类型无效");
    var definition = DEFINITIONS.get(kind);
    if (definition == null) throw new IllegalArgumentException("不支持的业务编号类型");
    return definition;
  }

  private boolean hasTenantScope(Actor actor) {
    return actor.schools().containsAll(schools.allSchoolIds());
  }

  private void requireTenantScope(Actor actor) {
    if (!hasTenantScope(actor)) throw new AccessDeniedException("维护租户默认编号规则需要覆盖全部学校");
  }

  private static void requireSupportedScope(Definition definition, UUID schoolId) {
    if ("STUDENT".equals(definition.kind()) && schoolId != null)
      throw new IllegalArgumentException("学员号规则只能在租户范围维护");
  }

  private static void requireSchool(Actor actor, UUID schoolId) {
    if (schoolId == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("无该学校编号规则维护权限");
  }

  private static void requireExpected(long currentVersion, Long expectedVersion) {
    if (expectedVersion == null || expectedVersion != currentVersion)
      throw new OrganizationConflict("BUSINESS_NUMBER_RULE_STALE");
  }

  private static void requireExpectedSource(
      long currentSourceVersion, Long expectedSourceVersion, UUID schoolId) {
    if (schoolId != null
        && (expectedSourceVersion == null || expectedSourceVersion != currentSourceVersion))
      throw new OrganizationConflict("BUSINESS_NUMBER_RULE_SOURCE_STALE");
  }

  private record Definition(
      String kind,
      String label,
      String prefix,
      int yearDigits,
      int serialWidth,
      String counterScope) {}

  private record EffectiveRule(
      Definition definition,
      String prefix,
      int yearDigits,
      int serialWidth,
      String counterScope,
      long targetVersion,
      String sourceScope,
      long sourceVersion,
      boolean inherited,
      boolean targetExists) {}

  private record StoredRule(
      UUID id,
      String kind,
      String prefix,
      int yearDigits,
      int serialWidth,
      String counterScope,
      long version,
      boolean inheritTenantDefault) {}

  private record ScopeIdentity(
      String kind,
      UUID id,
      String identifier,
      String schoolName,
      String campusName,
      String blockedReason) {}

  private record UnitDetails(
      UUID schoolId,
      String schoolName,
      String schoolCode,
      UUID campusId,
      String campusName,
      String campusCode) {}

  private record PreviewExamples(List<NumberExample> values, int omitted) {}
}
