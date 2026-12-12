package org.teraschool.product.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.product.api.ClassModel;
import org.teraschool.product.api.ClassModelAccess;
import org.teraschool.product.api.ClassModelCommands;
import org.teraschool.product.api.ClassModelQueries;
import org.teraschool.product.api.CreateClassModel;
import org.teraschool.product.api.ExpectedVersion;
import org.teraschool.product.api.ImportClassModels;
import org.teraschool.product.api.ProductConflict;
import org.teraschool.product.api.UpdateClassModel;

/**
 * 班型目录：名称、默认容量、结算模式映射、状态与说明。
 *
 * <p>班型编码是班级引用的键，只允许新增与改名，不允许改写编码；被班级引用的班型不能删除，只能停用。
 */
@Service
public class ClassModelService implements ClassModelCommands, ClassModelQueries, ClassModelAccess {
  private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_]{1,20}");
  private static final int MAX_ROWS = 500;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  public ClassModelService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<ClassModel> classModels(UUID schoolId) {
    var scope = actors.requireResourceScope("PRODUCT");
    if (schoolId == null || !scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的班型目录读取权限");
    return tx.execute(scope.tenantId(), () -> rows(schoolId));
  }

  @Override
  public ClassModel createClassModel(CreateClassModel command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return createWithTrace(command);
    }
  }

  private ClassModel createWithTrace(CreateClassModel command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    var code = code(command.code());
    var name = required(command.name(), 50, "班型名称");
    var capacity = capacity(command.defaultCapacity());
    var mode = settlementMode(command.settlementMode(), defaultMode(code));
    var active = command.active() == null || command.active();
    var memo = text(command.memo(), 200, "班型说明");
    var scope = actors.requireResourceScope("PRODUCT");
    requireMaintainable(scope, command.schoolId());
    var print = fingerprint("CLASS_MODEL", code, name, "" + capacity, "" + mode, "" + active, memo);
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("PRODUCT");
          requireMaintainable(verified, command.schoolId());
          var school = schools.require(command.schoolId());
          if (!school.active()) throw new AccessDeniedException("学校已停用，不能新增班型");
          var previous = previousRequest(scope, command.requestId(), print, "CLASS_MODEL");
          if (previous != null) return view(previous, school.name());
          var id = UUID.randomUUID();
          try {
            sql.execute(
                "insert into product.class_model(id,tenant_id,school_id,code,name,default_capacity,"
                    + "settlement_mode,active,memo) values (?,?,?,?,?,?,?,?,?)",
                id,
                scope.tenantId(),
                command.schoolId(),
                code,
                name,
                capacity,
                mode,
                active,
                memo == null ? "" : memo);
          } catch (RuntimeException error) {
            if (uniqueViolation(error)) throw new ProductConflict("DUPLICATE_CLASS_MODEL_CODE");
            throw error;
          }
          rememberRequest(scope, command.requestId(), "CLASS_MODEL", id, print);
          audit(scope, "CLASS_MODEL_CREATED", id, command.schoolId(), "");
          return view(id, school.name());
        });
  }

  @Override
  public ClassModel updateClassModel(UUID id, UpdateClassModel command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return updateWithTrace(id, command);
    }
  }

  private ClassModel updateWithTrace(UUID id, UpdateClassModel command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要班型和版本");
    var name = required(command.name(), 50, "班型名称");
    var capacity = capacity(command.defaultCapacity());
    var memo = text(command.memo(), 200, "班型说明");
    var scope = actors.requireResourceScope("PRODUCT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("PRODUCT");
          var current = requireModel(verified, id);
          var schoolId = current.get("school_id", UUID.class);
          if (!schools.require(schoolId).active()) throw new AccessDeniedException("学校已停用，不能修改班型");
          if (!current.get("version", Long.class).equals(command.expectedVersion()))
            throw new ProductConflict("VERSION_CONFLICT");
          var mode =
              settlementMode(
                  command.settlementMode(), current.get("settlement_mode", Integer.class));
          var active =
              command.active() == null ? current.get("active", Boolean.class) : command.active();
          var updated =
              sql.execute(
                  "update product.class_model set name=?,default_capacity=?,settlement_mode=?,active=?,memo=?,"
                      + "version=version+1 where id=? and version=?",
                  name,
                  capacity,
                  mode,
                  active,
                  memo == null ? "" : memo,
                  id,
                  command.expectedVersion());
          if (updated != 1) throw new ProductConflict("VERSION_CONFLICT");
          var changed = new LinkedHashSet<String>();
          if (!Objects.equals(current.get("name", String.class), name)) changed.add("name");
          if (current.get("default_capacity", Integer.class) != capacity)
            changed.add("default_capacity");
          if (current.get("settlement_mode", Integer.class) != mode) changed.add("settlement_mode");
          if (!current.get("active", Boolean.class).equals(active)) changed.add("active");
          if (!Objects.equals(current.get("memo", String.class), memo == null ? "" : memo))
            changed.add("memo");
          audit(scope, "CLASS_MODEL_UPDATED", id, schoolId, String.join(",", changed));
          return view(id, schools.require(schoolId).name());
        });
  }

  @Override
  public List<ClassModel> importClassModels(ImportClassModels command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return importWithTrace(command);
    }
  }

  private List<ClassModel> importWithTrace(ImportClassModels command) {
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    if (command.rows().size() > 200) throw new IllegalArgumentException("单次导入班型不能超过 200 条");
    var parsed = new ArrayList<ImportClassModels.ClassModelRow>();
    var codes = new HashSet<String>();
    for (var row : command.rows()) {
      if (row == null) throw new IllegalArgumentException("导入班型不能为空行");
      var code = code(row.code());
      if (!codes.add(code)) throw new IllegalArgumentException("导入班型编码重复：" + code);
      parsed.add(
          new ImportClassModels.ClassModelRow(
              code,
              required(row.name(), 50, "班型名称"),
              capacity(row.defaultCapacity()),
              settlementMode(row.settlementMode(), defaultMode(code)),
              row.active() == null || row.active(),
              text(row.memo(), 200, "班型说明")));
    }
    var scope = actors.requireResourceScope("PRODUCT");
    requireMaintainable(scope, command.schoolId());
    var print =
        fingerprint(
            "CLASS_MODEL_IMPORT",
            parsed.stream()
                .map(
                    row ->
                        String.join(
                            "/",
                            row.code(),
                            row.name(),
                            "" + row.defaultCapacity(),
                            "" + row.settlementMode(),
                            "" + row.active(),
                            String.valueOf(row.memo())))
                .reduce("", (left, right) -> left + right + "\u001e"));
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("PRODUCT");
          requireMaintainable(verified, command.schoolId());
          var school = schools.require(command.schoolId());
          if (!school.active()) throw new AccessDeniedException("学校已停用，不能导入班型");
          var previous = previousRequest(scope, command.requestId(), print, "CLASS_MODEL_IMPORT");
          if (previous != null) return rows(command.schoolId());
          var created = 0;
          for (var row : parsed) {
            created +=
                sql.execute(
                    "insert into product.class_model(id,tenant_id,school_id,code,name,default_capacity,"
                        + "settlement_mode,active,memo) select ?,?,?,?,?,?,?,?,?"
                        + " where not exists (select 1 from product.class_model"
                        + " where tenant_id=? and school_id=? and code=?)",
                    UUID.randomUUID(),
                    scope.tenantId(),
                    command.schoolId(),
                    row.code(),
                    row.name(),
                    row.defaultCapacity(),
                    row.settlementMode(),
                    row.active(),
                    row.memo() == null ? "" : row.memo(),
                    scope.tenantId(),
                    command.schoolId(),
                    row.code());
          }
          rememberRequest(
              scope, command.requestId(), "CLASS_MODEL_IMPORT", command.schoolId(), print);
          audit(
              scope,
              "CLASS_MODELS_IMPORTED",
              command.schoolId(),
              command.schoolId(),
              "created=" + created);
          return rows(command.schoolId());
        });
  }

  @Override
  public ClassModel deleteClassModel(UUID id, ExpectedVersion command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return deleteWithTrace(id, command);
    }
  }

  private ClassModel deleteWithTrace(UUID id, ExpectedVersion command) {
    if (id == null || command == null || command.expectedVersion() == null)
      throw new IllegalArgumentException("需要班型和版本");
    var scope = actors.requireResourceScope("PRODUCT");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("PRODUCT");
          var current = requireModel(verified, id);
          var schoolId = current.get("school_id", UUID.class);
          if (!current.get("version", Long.class).equals(command.expectedVersion()))
            throw new ProductConflict("VERSION_CONFLICT");
          var referenced =
              sql.fetchOne(
                  "select 1 from teaching.class where school_id=? and class_type=? limit 1",
                  schoolId,
                  current.get("code", String.class));
          if (referenced != null) throw new ProductConflict("CLASS_MODEL_IN_USE");
          var removed = view(id, schools.require(schoolId).name());
          sql.execute(
              "delete from product.class_model where id=? and version=?",
              id,
              command.expectedVersion());
          audit(scope, "CLASS_MODEL_DELETED", id, schoolId, "");
          return removed;
        });
  }

  @Override
  public Optional<ClassModelSpec> find(UUID schoolId, String code) {
    if (schoolId == null || code == null) return Optional.empty();
    var row =
        sql.fetchOne(
            "select code,name,default_capacity,settlement_mode,active from product.class_model"
                + " where school_id=? and code=?",
            schoolId,
            code.strip().toUpperCase(Locale.ROOT));
    if (row == null) return Optional.empty();
    return Optional.of(
        new ClassModelSpec(
            row.get("code", String.class),
            row.get("name", String.class),
            row.get("default_capacity", Integer.class),
            row.get("settlement_mode", Integer.class),
            row.get("active", Boolean.class)));
  }

  @Override
  public List<String> listCodes(UUID schoolId) {
    if (schoolId == null) return List.of();
    return sql.fetch(
            "select code from product.class_model where school_id=? and active order by code",
            schoolId)
        .getValues(0, String.class);
  }

  private List<ClassModel> rows(UUID schoolId) {
    return sql.fetch(
            "select m.id,m.school_id,m.code,m.name,m.default_capacity,m.settlement_mode,m.active,m.memo,"
                + "m.version,u.name as school_name from product.class_model m"
                + " join organization.unit u on u.id=m.school_id and u.tenant_id=m.tenant_id"
                + " where m.school_id=? order by m.code,m.id limit ?",
            schoolId,
            MAX_ROWS)
        .map(row -> modelView(row));
  }

  private ClassModel modelView(Record row) {
    return new ClassModel(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        row.get("code", String.class),
        row.get("name", String.class),
        row.get("default_capacity", Integer.class),
        row.get("settlement_mode", Integer.class),
        row.get("active", Boolean.class),
        row.get("memo", String.class),
        row.get("version", Long.class));
  }

  private ClassModel view(UUID id, String schoolName) {
    var row =
        sql.fetchOne(
            "select id,school_id,code,name,default_capacity,settlement_mode,active,memo,version"
                + " from product.class_model where id=?",
            id);
    if (row == null) throw new AccessDeniedException("班型不存在或不可访问");
    return new ClassModel(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        schoolName,
        row.get("code", String.class),
        row.get("name", String.class),
        row.get("default_capacity", Integer.class),
        row.get("settlement_mode", Integer.class),
        row.get("active", Boolean.class),
        row.get("memo", String.class),
        row.get("version", Long.class));
  }

  private Record requireModel(ResourceScope scope, UUID id) {
    var row =
        sql.fetchOne(
            "select id,school_id,code,name,default_capacity,settlement_mode,active,memo,version"
                + " from product.class_model where id=?",
            id);
    if (row == null || !scope.readableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("班型不存在或不可访问");
    if (!scope.maintainableSchoolIds().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("无该学校的班型维护权限");
    return row;
  }

  private void requireMaintainable(ResourceScope scope, UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的班型读取权限");
    if (!scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的班型维护权限");
  }

  private String code(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("班型编码必填");
    var code = value.strip().toUpperCase(Locale.ROOT);
    if (!CODE.matcher(code).matches()) throw new IllegalArgumentException("班型编码须为 1–20 位字母、数字或下划线");
    return code;
  }

  private String required(String value, int max, String label) {
    var text = text(value, max, label);
    if (text == null) throw new IllegalArgumentException(label + "必填");
    return text;
  }

  private String text(String value, int max, String label) {
    if (value == null || value.isBlank()) return null;
    var text = value.strip();
    if (text.length() > max || text.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "超出长度或含控制字符");
    return text;
  }

  private int capacity(Integer value) {
    if (value == null) return 0;
    if (value < 0 || value > 1000) throw new IllegalArgumentException("默认容量须为 0–1000");
    return value;
  }

  private int settlementMode(Integer value, int fallback) {
    if (value == null) return fallback;
    if (value < 0 || value > 5) throw new IllegalArgumentException("结算模式须为 0–5");
    return value;
  }

  private int defaultMode(String code) {
    return "VIP".equals(code) || "ONE_ON_ONE".equals(code) ? 1 : 2;
  }

  private UUID previousRequest(
      ResourceScope scope, UUID requestId, String fingerprint, String kind) {
    var row =
        sql.fetchOne(
            "select resource_id,fingerprint,kind from product.creation_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            scope.tenantId(),
            scope.accountId(),
            requestId);
    if (row == null) return null;
    if (!fingerprint.equals(row.get("fingerprint", String.class))
        || !kind.equals(row.get("kind", String.class)))
      throw new ProductConflict("IDEMPOTENCY_MISMATCH");
    return row.get("resource_id", UUID.class);
  }

  private void rememberRequest(
      ResourceScope scope, UUID requestId, String kind, UUID resource, String fingerprint) {
    sql.execute(
        "insert into product.creation_request(tenant_id,actor_id,request_id,kind,resource_id,fingerprint)"
            + " values (?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        requestId,
        kind,
        resource,
        fingerprint);
  }

  private boolean uniqueViolation(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof SQLException sqlError && "23505".equals(sqlError.getSQLState()))
        return true;
    return false;
  }

  private String fingerprint(String kind, String... parts) {
    var text = kind + "\u001f" + String.join("\u001f", parts);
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

  private void audit(
      ResourceScope scope, String action, UUID resource, UUID school, String fields) {
    sql.execute(
        "insert into audit.product_event(tenant_id,actor_id,action,resource_id,school_id,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        scope.tenantId(),
        scope.accountId(),
        action,
        resource,
        school,
        fields,
        RequestTrace.id());
  }
}
