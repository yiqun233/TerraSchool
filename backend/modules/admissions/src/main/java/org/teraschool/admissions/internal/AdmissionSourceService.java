package org.teraschool.admissions.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.*;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.identity.api.ResourceScope;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/** 租户级招生来源树；学校渠道实体仍由 ChannelService 单独维护。 */
@Service
class AdmissionSourceService implements AdmissionSourceQueries {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;
  private final CustomerQueries customers;

  AdmissionSourceService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolAccess schools,
      CustomerQueries customers) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
    this.customers = customers;
  }

  @Override
  public AdmissionSourceTreeView tree(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("CHANNEL");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校来源分类查看权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CHANNEL");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校来源分类查看权限");
          var configuration =
              sql.fetchOne(
                  "select version from admissions.school_source_configuration where school_id=?",
                  schoolId);
          var rows =
              sql.fetch(
                  "select c.id,c.parent_id,c.level,c.code,c.name,c.display_order,c.active,c.version,"
                      + "(o.category_id is not null and c.active) as available_in_school "
                      + "from admissions.source_category c left join admissions.school_source_option o "
                      + "on o.school_id=? and o.category_id=c.id "
                      + "order by c.level,c.display_order,lower(c.name),c.id",
                  schoolId);
          return new AdmissionSourceTreeView(
              rows.stream().map(this::view).toList(),
              configuration == null ? 0 : configuration.get("version", Long.class),
              canManageCatalog(verified));
        });
  }

  @Override
  public List<CustomerSourceOption> customerOptions(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("CUSTOMER");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校客户来源查看权限");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          if (!verified.readableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校客户来源查看权限");
          var options =
              sql
                  .fetch(
                      "select c.id,c.parent_id,c.level,c.code,c.name from admissions.school_source_option o "
                          + "join admissions.source_category c on c.tenant_id=o.tenant_id and c.id=o.category_id "
                          + "where o.school_id=? and c.active order by c.level,c.display_order,lower(c.name),c.id",
                      schoolId)
                  .stream()
                  .map(
                      row ->
                          new CustomerSourceOption(
                              row.get("id", UUID.class),
                              row.get("parent_id", UUID.class),
                              row.get("level", Short.class),
                              row.get("code", String.class),
                              row.get("name", String.class)))
                  .toList();
          var permitted =
              Set.copyOf(
                  customers.readableSourceCategoryIds(
                      schoolId, options.stream().map(CustomerSourceOption::id).toList()));
          return options.stream().filter(option -> permitted.contains(option.id())).toList();
        });
  }

  @Override
  public List<CustomerSourceOption> roleCustomerOptions(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var permissions = actors.permissions();
    if (!permissions.canManageAuthorizations()
        || !permissions.manageableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校授权管理权限");
    return tx.execute(
        permissions.tenantId(),
        () -> {
          schools.lockTenant(permissions.tenantId());
          var verified = actors.permissions();
          if (!verified.canManageAuthorizations()
              || !verified.manageableSchoolIds().contains(schoolId))
            throw new AccessDeniedException("无该学校授权管理权限");
          return sql
              .fetch(
                  "select c.id,c.parent_id,c.level,c.code,c.name from admissions.school_source_option o "
                      + "join admissions.source_category c on c.tenant_id=o.tenant_id and c.id=o.category_id "
                      + "where o.tenant_id=? and o.school_id=? and c.active "
                      + "order by c.level,c.display_order,lower(c.name),c.id",
                  permissions.tenantId(),
                  schoolId)
              .stream()
              .map(
                  row ->
                      new CustomerSourceOption(
                          row.get("id", UUID.class),
                          row.get("parent_id", UUID.class),
                          row.get("level", Short.class),
                          row.get("code", String.class),
                          row.get("name", String.class)))
              .toList();
        });
  }

  @Override
  public CategoryMoveImpact previewMove(UUID id, UUID targetParentId) {
    if (id == null) throw new IllegalArgumentException("需要来源分类");
    var scope = actors.requireResourceScope("CHANNEL");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CHANNEL");
          requireCatalogWrite(verified);
          return assessMove(scope.tenantId(), id, targetParentId);
        });
  }

  @Override
  public CustomerSourceReassignmentImpact previewCustomerReassignment(
      UUID sourceCategoryId, UUID targetCategoryId) {
    if (sourceCategoryId == null
        || targetCategoryId == null
        || sourceCategoryId.equals(targetCategoryId))
      throw new IllegalArgumentException("需要不同的原来源分类和目标来源分类");
    var scope = actors.requireResourceScope("CHANNEL");
    actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CHANNEL");
          var verifiedCustomers = actors.requireResourceScopeInTransaction("CUSTOMER");
          requireCatalogWrite(verified);
          requireTenantCustomerWrite(verifiedCustomers);
          if (!customers.canReassignAllCustomersWithinCurrentScope(
              sourceCategoryId, targetCategoryId))
            throw new AccessDeniedException("当前账号不能维护该来源分类涉及的全部客户");
          var impact =
              assessCustomerReassignment(scope.tenantId(), sourceCategoryId, targetCategoryId);
          return new CustomerSourceReassignmentImpact(
              impact.affectedCustomerCount(),
              impact.unavailableSchoolCustomerCount(),
              impact.sourceCategoryVersion(),
              impact.targetCategoryVersion());
        });
  }

  @Override
  public SourceCategoryImportPreview previewImport(SourceCategoryImportPreviewRequest request) {
    var rows = importRows(request == null ? null : request.rows());
    var scope = actors.requireResourceScope("CHANNEL");
    actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CHANNEL");
          var verifiedCustomers = actors.requireResourceScopeInTransaction("CUSTOMER");
          requireCatalogWrite(verified);
          requireTenantCustomerWrite(verifiedCustomers);
          var catalog = sourceCatalog();
          var validation = validateImport(rows, catalog);
          return importPreview(rows, catalog, validation, scope.tenantId());
        });
  }

  public SourceCategoryImportResult importCategories(
      AdmissionSourceCommands.SourceCategoryImport command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.requestId() == null || command.previewToken() == null)
        throw new IllegalArgumentException("需要请求身份和有效的导入预览");
      var rows = importRows(command.rows());
      var fingerprint = importFingerprint(rows);
      var scope = actors.requireResourceScope("CHANNEL");
      actors.requireResourceScope("CUSTOMER");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CHANNEL");
            var verifiedCustomers = actors.requireResourceScopeInTransaction("CUSTOMER");
            requireCatalogWrite(verified);
            requireTenantCustomerWrite(verifiedCustomers);
            var prior =
                sql.fetchOne(
                    "select fingerprint,imported_count from admissions.source_category_import_request "
                        + "where actor_id=? and request_id=?",
                    scope.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new AdmissionSourceConflict("IDEMPOTENCY_MISMATCH");
              return new SourceCategoryImportResult(
                  prior.get("imported_count", Integer.class), true);
            }
            var catalog = sourceCatalog();
            var validation = validateImport(rows, catalog);
            var preview = importPreview(rows, catalog, validation, scope.tenantId());
            if (!preview.previewToken().equals(command.previewToken()))
              throw new AdmissionSourceConflict("IMPORT_PREVIEW_STALE");
            if (validation.stream().anyMatch(item -> !item.issues().isEmpty()))
              throw new IllegalArgumentException("导入预览存在错误行，整批未写入");
            if (command.confirmedRows() == null || command.confirmedRows() != rows.size())
              throw new IllegalArgumentException("确认数量与预览行数不一致，整批未写入");

            var idsByCode = new HashMap<String, UUID>();
            catalog.items().forEach(item -> idsByCode.put(item.code(), item.id()));
            for (var item : validation) {
              var id = UUID.randomUUID();
              UUID parentId = item.parentCode() == null ? null : idsByCode.get(item.parentCode());
              sql.execute(
                  "insert into admissions.source_category(id,tenant_id,parent_id,level,code,name,display_order) values (?,?,?,?,?,?,?)",
                  id,
                  scope.tenantId(),
                  parentId,
                  item.level(),
                  item.code(),
                  item.name(),
                  item.displayOrder());
              idsByCode.put(item.code(), id);
              audit(
                  verified,
                  null,
                  id,
                  "CATEGORY_CREATED",
                  "parent_id,level,code,name,display_order,batch_import");
            }
            sql.execute(
                "insert into admissions.source_category_import_request(tenant_id,actor_id,request_id,fingerprint,imported_count) values (?,?,?,?,?)",
                scope.tenantId(),
                scope.accountId(),
                command.requestId(),
                fingerprint,
                validation.size());
            return new SourceCategoryImportResult(validation.size(), false);
          });
    }
  }

  private List<SourceCategoryImportRow> importRows(List<SourceCategoryImportRow> rows) {
    if (rows == null || rows.isEmpty() || rows.size() > 500)
      throw new IllegalArgumentException("批量导入须包含 1 到 500 行");
    if (rows.stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("批量导入不能包含空行对象");
    return List.copyOf(rows);
  }

  private record ExistingSource(
      UUID id, UUID parentId, String code, String name, int level, boolean active) {}

  private record SourceCatalog(List<ExistingSource> items, String fingerprint) {}

  private record ValidatedSourceRow(
      int rowNumber,
      String code,
      String parentCode,
      String name,
      int displayOrder,
      Integer level,
      List<String> issues) {}

  private SourceCatalog sourceCatalog() {
    var records =
        sql.fetch(
            "select id,parent_id,level,code,name,active,version,display_order from admissions.source_category order by id");
    var items =
        records.stream()
            .map(
                row ->
                    new ExistingSource(
                        row.get("id", UUID.class),
                        row.get("parent_id", UUID.class),
                        row.get("code", String.class),
                        row.get("name", String.class),
                        row.get("level", Short.class),
                        row.get("active", Boolean.class)))
            .toList();
    var tokenParts =
        records.stream()
            .map(
                row ->
                    row.get("id", UUID.class)
                        + "|"
                        + row.get("parent_id", UUID.class)
                        + "|"
                        + row.get("level", Short.class)
                        + "|"
                        + row.get("code", String.class)
                        + "|"
                        + row.get("name", String.class)
                        + "|"
                        + row.get("active", Boolean.class)
                        + "|"
                        + row.get("version", Long.class)
                        + "|"
                        + row.get("display_order", Integer.class))
            .toList();
    return new SourceCatalog(items, digest(String.join("\n", tokenParts)));
  }

  private List<ValidatedSourceRow> validateImport(
      List<SourceCategoryImportRow> rows, SourceCatalog catalog) {
    var existingByCode = new HashMap<String, ExistingSource>();
    var existingById = new HashMap<UUID, ExistingSource>();
    catalog
        .items()
        .forEach(
            item -> {
              existingByCode.put(item.code(), item);
              existingById.put(item.id(), item);
            });
    var allFileCodes = new HashMap<String, Integer>();
    for (int index = 0; index < rows.size(); index++) {
      var row = rows.get(index);
      var rawCode = row.code() == null ? "" : row.code().strip();
      if (!rawCode.isEmpty()) allFileCodes.putIfAbsent(rawCode, index + 1);
    }
    var accepted = new HashMap<String, Integer>();
    var siblingNames = new HashSet<String>();
    for (var existing : catalog.items()) {
      var parent = existing.parentId() == null ? "" : existingById.get(existing.parentId()).code();
      siblingNames.add(parent + "\u0000" + existing.name().toLowerCase(Locale.ROOT));
    }
    var validated = new ArrayList<ValidatedSourceRow>();
    var seenCodes = new HashSet<String>();
    for (int index = 0; index < rows.size(); index++) {
      var row = rows.get(index);
      var issues = new ArrayList<String>();
      String normalizedCode = row.code() == null ? "" : row.code().strip();
      String normalizedName = row.name() == null ? "" : row.name().strip();
      String parentCode =
          row.parentCode() == null || row.parentCode().isBlank() ? null : row.parentCode().strip();
      int order = 0;
      if (row.displayOrder() != null && !row.displayOrder().isBlank()) {
        try {
          order = Integer.parseInt(row.displayOrder().strip());
        } catch (NumberFormatException invalid) {
          issues.add("排序值须为整数");
        }
      }
      try {
        normalizedCode = code(row.code());
      } catch (IllegalArgumentException invalid) {
        issues.add(invalid.getMessage());
      }
      try {
        normalizedName = name(row.name());
      } catch (IllegalArgumentException invalid) {
        issues.add(invalid.getMessage());
      }
      if (order < 0 || order > 100000) issues.add("排序值须在 0 到 100000 之间");
      if (!seenCodes.add(normalizedCode)) issues.add("导入文件内来源编码重复");
      if (existingByCode.containsKey(normalizedCode)) issues.add("来源编码已存在");

      Integer level = parentCode == null ? 1 : null;
      if (parentCode != null) {
        if (parentCode.equals(normalizedCode)) {
          issues.add("分类不能以自身作为上级");
        } else if (accepted.containsKey(parentCode)) {
          level = accepted.get(parentCode) + 1;
        } else if (existingByCode.containsKey(parentCode)) {
          var parent = existingByCode.get(parentCode);
          if (!parent.active()) issues.add("上级分类已停用");
          else level = parent.level() + 1;
        } else if (allFileCodes.containsKey(parentCode)
            && allFileCodes.get(parentCode) > index + 1) {
          issues.add("上级分类须排在子级之前");
        } else {
          issues.add("上级分类编码不存在或未通过校验");
        }
      }
      if (level != null && level > 3) issues.add("来源分类最多三级");
      var siblingKey =
          (parentCode == null ? "" : parentCode)
              + "\u0000"
              + normalizedName.toLowerCase(Locale.ROOT);
      if (!normalizedName.isEmpty() && !siblingNames.add(siblingKey)) issues.add("同一上级下来源分类名称重复");
      if (issues.isEmpty()) accepted.put(normalizedCode, level);
      validated.add(
          new ValidatedSourceRow(
              index + 1,
              normalizedCode,
              parentCode,
              normalizedName,
              order,
              level,
              List.copyOf(issues)));
    }
    return List.copyOf(validated);
  }

  private SourceCategoryImportPreview importPreview(
      List<SourceCategoryImportRow> rows,
      SourceCatalog catalog,
      List<ValidatedSourceRow> validation,
      UUID tenantId) {
    var valid = (int) validation.stream().filter(item -> item.issues().isEmpty()).count();
    var token = digest(tenantId + "|" + catalog.fingerprint() + "|" + importFingerprint(rows));
    var resultRows =
        validation.stream()
            .map(
                row ->
                    new SourceCategoryImportRowResult(
                        row.rowNumber(),
                        row.code(),
                        Objects.toString(row.parentCode(), ""),
                        row.name(),
                        row.displayOrder(),
                        row.level(),
                        row.issues()))
            .toList();
    return new SourceCategoryImportPreview(
        rows.size(), valid, rows.size() - valid, token, resultRows);
  }

  private String importFingerprint(List<SourceCategoryImportRow> rows) {
    var value = new StringBuilder().append(rows.size()).append('\n');
    for (var row : rows) {
      appendFingerprintPart(value, row.code());
      appendFingerprintPart(value, row.parentCode());
      appendFingerprintPart(value, row.name());
      appendFingerprintPart(value, row.displayOrder());
      value.append('\n');
    }
    return digest(value.toString());
  }

  private void appendFingerprintPart(StringBuilder value, String part) {
    if (part == null) value.append("-1:");
    else value.append(part.length()).append(':').append(part);
    value.append('|');
  }

  private String digest(String value) {
    try {
      var bytes =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(bytes);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 不可用", impossible);
    }
  }

  public AdmissionSourceCategoryView create(
      AdmissionSourceCommands.AdmissionSourceCategoryCreate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.requestId() == null)
        throw new IllegalArgumentException("需要来源分类请求身份");
      var code = code(command.code());
      var name = name(command.name());
      if (command.displayOrder() < 0 || command.displayOrder() > 100000)
        throw new IllegalArgumentException("排序值须在 0 到 100000 之间");
      var scope = actors.requireResourceScope("CHANNEL");
      actors.requireResourceScope("CUSTOMER");
      var fingerprint = fingerprint(command.parentId(), code, name, command.displayOrder());
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CHANNEL");
            var verifiedCustomers = actors.requireResourceScopeInTransaction("CUSTOMER");
            requireCatalogWrite(verified);
            requireTenantCustomerWrite(verifiedCustomers);
            var prior =
                sql.fetchOne(
                    "select fingerprint,category_id from admissions.source_category_request "
                        + "where actor_id=? and request_id=?",
                    scope.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new AdmissionSourceConflict("IDEMPOTENCY_MISMATCH");
              var existing =
                  sql.fetchOne(
                      "select id,parent_id,level,code,name,display_order,active,version,false as available_in_school "
                          + "from admissions.source_category where id=?",
                      prior.get("category_id", UUID.class));
              if (existing == null) throw new AdmissionSourceConflict("CATEGORY_NOT_FOUND");
              return view(existing);
            }
            int level = 1;
            if (command.parentId() != null) {
              var parent =
                  sql.fetchOne(
                      "select level,active from admissions.source_category where id=?",
                      command.parentId());
              if (parent == null) throw new IllegalArgumentException("上级来源分类不存在");
              if (!parent.get("active", Boolean.class))
                throw new AdmissionSourceConflict("PARENT_INACTIVE");
              level = parent.get("level", Short.class) + 1;
              if (level > 3) throw new IllegalArgumentException("来源分类最多三级");
            }
            var id = UUID.randomUUID();
            sql.execute(
                "insert into admissions.source_category(id,tenant_id,parent_id,level,code,name,display_order) "
                    + "values (?,?,?,?,?,?,?)",
                id,
                scope.tenantId(),
                command.parentId(),
                level,
                code,
                name,
                command.displayOrder());
            sql.execute(
                "insert into admissions.source_category_request(tenant_id,actor_id,request_id,fingerprint,category_id) "
                    + "values (?,?,?,?,?)",
                scope.tenantId(),
                scope.accountId(),
                command.requestId(),
                fingerprint,
                id);
            audit(
                verified, null, id, "CATEGORY_CREATED", "parent_id,level,code,name,display_order");
            return new AdmissionSourceCategoryView(
                id, command.parentId(), level, code, name, command.displayOrder(), true, false, 0);
          });
    }
  }

  public AdmissionSourceCategoryView update(
      UUID id, AdmissionSourceCommands.AdmissionSourceCategoryUpdate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null
          || command == null
          || command.active() == null
          || command.expectedVersion() == null) throw new IllegalArgumentException("需要来源分类、状态和版本");
      var name = name(command.name());
      if (command.displayOrder() == null
          || command.displayOrder() < 0
          || command.displayOrder() > 100000)
        throw new IllegalArgumentException("排序值须在 0 到 100000 之间");
      var scope = actors.requireResourceScope("CHANNEL");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CHANNEL");
            var verifiedCustomers = actors.requireResourceScopeInTransaction("CUSTOMER");
            requireCatalogWrite(verified);
            requireTenantCustomerWrite(verifiedCustomers);
            var row =
                sql.fetchOne(
                    "select id,parent_id,level,code,name,display_order,active,version "
                        + "from admissions.source_category where id=? for update",
                    id);
            if (row == null) throw new AdmissionSourceConflict("CATEGORY_NOT_FOUND");
            long version = row.get("version", Long.class);
            if (version != command.expectedVersion())
              throw new AdmissionSourceConflict("VERSION_CONFLICT");
            var parentId = row.get("parent_id", UUID.class);
            if (command.active() && parentId != null) {
              var parent =
                  sql.fetchOne(
                      "select active from admissions.source_category where id=?", parentId);
              if (parent == null || !parent.get("active", Boolean.class))
                throw new AdmissionSourceConflict("PARENT_INACTIVE");
            }
            if (!command.active()) {
              boolean activeChild =
                  sql.fetchOne(
                          "select exists(select 1 from admissions.source_category where parent_id=? and active)",
                          id)
                      .get(0, Boolean.class);
              if (activeChild) throw new AdmissionSourceConflict("ACTIVE_CHILDREN");
              boolean selectedInSchool =
                  sql.fetchOne(
                          "select exists(select 1 from admissions.school_source_option where category_id=?)",
                          id)
                      .get(0, Boolean.class);
              if (selectedInSchool) throw new AdmissionSourceConflict("SCHOOL_OPTIONS_EXIST");
            }
            var changed = new ArrayList<String>();
            if (!name.equals(row.get("name", String.class))) changed.add("name");
            if (command.active() != row.get("active", Boolean.class)) changed.add("active");
            if (!command.displayOrder().equals(row.get("display_order", Integer.class)))
              changed.add("display_order");
            if (changed.isEmpty()) return view(row);
            if (sql.execute(
                    "update admissions.source_category set name=?,active=?,display_order=?,version=version+1 "
                        + "where id=? and version=?",
                    name,
                    command.active(),
                    command.displayOrder(),
                    id,
                    version)
                != 1) throw new AdmissionSourceConflict("VERSION_CONFLICT");
            audit(verified, null, id, "CATEGORY_UPDATED", String.join(",", changed));
            return new AdmissionSourceCategoryView(
                id,
                parentId,
                row.get("level", Short.class),
                row.get("code", String.class),
                name,
                command.displayOrder(),
                command.active(),
                false,
                version + 1);
          });
    }
  }

  public long replaceSchoolOptions(AdmissionSourceCommands.AdmissionSourceOptionsReplace command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.schoolId() == null || command.expectedVersion() == null)
        throw new IllegalArgumentException("需要学校和配置版本");
      var selected = command.categoryIds() == null ? List.<UUID>of() : command.categoryIds();
      if (selected.size() > 500 || selected.stream().anyMatch(Objects::isNull))
        throw new IllegalArgumentException("来源可用项最多 500 个且不得为空值");
      var unique = new LinkedHashSet<>(selected);
      if (unique.size() != selected.size()) throw new IllegalArgumentException("来源可用项不能重复");
      var scope = actors.requireResourceScope("CHANNEL");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CHANNEL");
            requireSchoolWrite(verified, command.schoolId());
            if (!schools.require(command.schoolId()).active())
              throw new AccessDeniedException("学校已停用，不能修改来源可用项");
            sql.execute(
                "insert into admissions.school_source_configuration(tenant_id,school_id) values (?,?) "
                    + "on conflict(tenant_id,school_id) do nothing",
                scope.tenantId(),
                command.schoolId());
            var configuration =
                sql.fetchOne(
                    "select version from admissions.school_source_configuration where school_id=? for update",
                    command.schoolId());
            long version = configuration.get("version", Long.class);
            if (version != command.expectedVersion())
              throw new AdmissionSourceConflict("VERSION_CONFLICT");
            if (!unique.isEmpty()) {
              int found =
                  sql.fetchOne(
                          "select count(*) from admissions.source_category where active and id=any(cast(? as uuid[]))",
                          (Object) unique.toArray(UUID[]::new))
                      .get(0, Integer.class);
              if (found != unique.size()) throw new IllegalArgumentException("来源分类不存在或已停用");
            }
            var current =
                new LinkedHashSet<UUID>(
                    sql.fetch(
                            "select category_id from admissions.school_source_option where school_id=?",
                            command.schoolId())
                        .getValues(0, UUID.class));
            if (current.equals(unique)) return version;
            sql.execute(
                "delete from admissions.school_source_option where school_id=?",
                command.schoolId());
            for (UUID categoryId : unique)
              sql.execute(
                  "insert into admissions.school_source_option(tenant_id,school_id,category_id) values (?,?,?)",
                  scope.tenantId(),
                  command.schoolId(),
                  categoryId);
            sql.execute(
                "update admissions.school_source_configuration set version=version+1 where school_id=? and version=?",
                command.schoolId(),
                version);
            audit(
                verified,
                command.schoolId(),
                null,
                "SCHOOL_OPTIONS_REPLACED",
                "category_count=" + unique.size());
            return version + 1;
          });
    }
  }

  public AdmissionSourceCategoryView move(
      UUID id, AdmissionSourceCommands.AdmissionSourceCategoryMove command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null
          || command == null
          || command.expectedVersion() == null
          || command.confirmedAffectedCustomerCount() == null
          || command.confirmedAffectedCustomerCount() < 0)
        throw new IllegalArgumentException("需要来源分类、影响确认数量和版本");
      var scope = actors.requireResourceScope("CHANNEL");
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CHANNEL");
            requireCatalogWrite(verified);
            var row =
                sql.fetchOne(
                    "select id,parent_id,level,code,name,display_order,active,version "
                        + "from admissions.source_category where id=? for update",
                    id);
            if (row == null) throw new AdmissionSourceConflict("CATEGORY_NOT_FOUND");
            long version = row.get("version", Long.class);
            if (version != command.expectedVersion())
              throw new AdmissionSourceConflict("VERSION_CONFLICT");
            var currentParent = row.get("parent_id", UUID.class);
            if (Objects.equals(currentParent, command.targetParentId())) return view(row);
            var impact = assessMove(scope.tenantId(), id, command.targetParentId());
            if (command.confirmedAffectedCustomerCount() != impact.affectedCustomerCount())
              throw new AdmissionSourceConflict("IMPACT_CONFIRMATION_REQUIRED");
            var subtree = categorySubtree(scope.tenantId(), id);
            int changed =
                sql.execute(
                    "with recursive subtree(id,relative_depth) as ("
                        + "select id,0 from admissions.source_category where tenant_id=? and id=? "
                        + "union all select child.id,parent.relative_depth+1 "
                        + "from admissions.source_category child join subtree parent on child.parent_id=parent.id "
                        + "where child.tenant_id=? and parent.relative_depth<3) "
                        + "update admissions.source_category c set parent_id=case when c.id=? then cast(? as uuid) else c.parent_id end,"
                        + "level=cast(? + subtree.relative_depth as smallint),version=c.version+1 "
                        + "from subtree where c.tenant_id=? and c.id=subtree.id",
                    scope.tenantId(),
                    id,
                    scope.tenantId(),
                    id,
                    command.targetParentId(),
                    impact.targetLevel(),
                    scope.tenantId());
            if (changed != subtree.size()) throw new AdmissionSourceConflict("VERSION_CONFLICT");
            audit(
                verified,
                null,
                id,
                "CATEGORY_UPDATED",
                "parent_id,affected_customer_count=" + impact.affectedCustomerCount());
            return new AdmissionSourceCategoryView(
                id,
                command.targetParentId(),
                (short) impact.targetLevel(),
                row.get("code", String.class),
                row.get("name", String.class),
                row.get("display_order", Integer.class),
                row.get("active", Boolean.class),
                false,
                version + 1);
          });
    }
  }

  public CustomerSourceReassignmentResult reassignCustomers(
      UUID sourceCategoryId, AdmissionSourceCommands.CustomerSourceReassignment command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (sourceCategoryId == null
          || command == null
          || command.requestId() == null
          || command.targetCategoryId() == null
          || command.expectedSourceCategoryVersion() == null
          || command.expectedTargetCategoryVersion() == null
          || command.confirmedAffectedCustomerCount() == null
          || command.confirmedAffectedCustomerCount() < 0
          || sourceCategoryId.equals(command.targetCategoryId()))
        throw new IllegalArgumentException("需要请求身份、不同的来源分类、版本和影响确认数量");
      var scope = actors.requireResourceScope("CHANNEL");
      var customerScope = actors.requireResourceScope("CUSTOMER");
      if (!scope.tenantId().equals(customerScope.tenantId()))
        throw new AccessDeniedException("来源和客户机构范围不一致");
      var fingerprint =
          customerSourceReassignmentFingerprint(
              sourceCategoryId,
              command.targetCategoryId(),
              command.expectedSourceCategoryVersion(),
              command.expectedTargetCategoryVersion(),
              command.confirmedAffectedCustomerCount());
      return tx.execute(
          scope.tenantId(),
          () -> {
            schools.lockTenant(scope.tenantId());
            var verified = actors.requireResourceScopeInTransaction("CHANNEL");
            var verifiedCustomers = actors.requireResourceScopeInTransaction("CUSTOMER");
            requireCatalogWrite(verified);
            requireTenantCustomerWrite(verifiedCustomers);
            var prior =
                sql.fetchOne(
                    "select source_category_id,target_category_id,fingerprint,reassigned_customer_count "
                        + "from admissions.customer_source_reassignment_request where actor_id=? and request_id=?",
                    scope.accountId(),
                    command.requestId());
            if (prior != null) {
              if (!sourceCategoryId.equals(prior.get("source_category_id", UUID.class))
                  || !command.targetCategoryId().equals(prior.get("target_category_id", UUID.class))
                  || !fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new AdmissionSourceConflict("IDEMPOTENCY_MISMATCH");
              return new CustomerSourceReassignmentResult(
                  sourceCategoryId,
                  command.targetCategoryId(),
                  prior.get("reassigned_customer_count", Long.class),
                  true);
            }
            var impact =
                assessCustomerReassignment(
                    scope.tenantId(), sourceCategoryId, command.targetCategoryId());
            if (impact.sourceCategoryVersion() != command.expectedSourceCategoryVersion()
                || impact.targetCategoryVersion() != command.expectedTargetCategoryVersion())
              throw new AdmissionSourceConflict("VERSION_CONFLICT");
            if (impact.unavailableSchoolCustomerCount() != 0)
              throw new AdmissionSourceConflict("TARGET_UNAVAILABLE_IN_SCHOOL");
            if (impact.affectedCustomerCount() == 0)
              throw new AdmissionSourceConflict("NO_CUSTOMERS_TO_REASSIGN");
            if (impact.affectedCustomerCount() != command.confirmedAffectedCustomerCount())
              throw new AdmissionSourceConflict("IMPACT_CONFIRMATION_REQUIRED");
            var traceId = RequestTrace.id();
            var detail = sourceCategoryId + ">" + command.targetCategoryId();
            long updated =
                sql.fetchOne(
                        "with affected as ("
                            + "update admissions.customer set source_category_id=?,version=version+1 "
                            + "where tenant_id=? and source_category_id=? returning id,school_id"
                            + "), logged as ("
                            + "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,detail,trace_id) "
                            + "select ?,?,school_id,id,?,'SOURCE_REASSIGNED',?,? from affected"
                            + ") select count(*) from affected",
                        command.targetCategoryId(),
                        scope.tenantId(),
                        sourceCategoryId,
                        scope.tenantId(),
                        scope.accountId(),
                        command.requestId(),
                        detail,
                        traceId)
                    .get(0, Long.class);
            if (updated != impact.affectedCustomerCount())
              throw new AdmissionSourceConflict("VERSION_CONFLICT");
            sql.execute(
                "insert into admissions.customer_source_reassignment_request(tenant_id,actor_id,request_id,source_category_id,target_category_id,fingerprint,reassigned_customer_count) "
                    + "values (?,?,?,?,?,?,?)",
                scope.tenantId(),
                scope.accountId(),
                command.requestId(),
                sourceCategoryId,
                command.targetCategoryId(),
                fingerprint,
                updated);
            return new CustomerSourceReassignmentResult(
                sourceCategoryId, command.targetCategoryId(), updated, false);
          });
    }
  }

  private CategoryMoveImpact assessMove(UUID tenantId, UUID id, UUID targetParentId) {
    var category =
        sql.fetchOne(
            "select id,parent_id,level,name,version from admissions.source_category where tenant_id=? and id=?",
            tenantId,
            id);
    if (category == null) throw new AdmissionSourceConflict("CATEGORY_NOT_FOUND");
    var subtree = categorySubtree(tenantId, id);
    if (subtree.isEmpty()) throw new AdmissionSourceConflict("CATEGORY_NOT_FOUND");
    var subtreeIds = subtree.stream().map(CategoryNode::id).toArray(UUID[]::new);
    int targetLevel = 1;
    if (targetParentId != null) {
      var parent =
          sql.fetchOne(
              "select level,active from admissions.source_category where tenant_id=? and id=?",
              tenantId,
              targetParentId);
      if (parent == null) throw new IllegalArgumentException("目标上级分类不存在");
      if (!parent.get("active", Boolean.class))
        throw new AdmissionSourceConflict("PARENT_INACTIVE");
      if (subtree.stream().anyMatch(node -> node.id().equals(targetParentId)))
        throw new IllegalArgumentException("不能将分类移动到自身或其下级分类");
      targetLevel = parent.get("level", Short.class) + 1;
    }
    int subtreeDepth = subtree.stream().mapToInt(CategoryNode::relativeDepth).max().orElse(0);
    if (targetLevel + subtreeDepth > 3) throw new IllegalArgumentException("移动后来源分类将超过三级");
    var duplicateName =
        sql.fetchOne(
                "select exists(select 1 from admissions.source_category "
                    + "where tenant_id=? and parent_id is not distinct from cast(? as uuid) "
                    + "and lower(name)=lower(?) and id<>?)",
                tenantId,
                targetParentId,
                category.get("name", String.class),
                id)
            .get(0, Boolean.class);
    if (duplicateName) throw new AdmissionSourceConflict("SIBLING_NAME_CONFLICT");
    long customerCount =
        sql.fetchOne(
                "select count(*) from admissions.customer where tenant_id=? "
                    + "and source_category_id=any(cast(? as uuid[]))",
                tenantId,
                (Object) subtreeIds)
            .get(0, Long.class);
    return new CategoryMoveImpact(
        id,
        category.get("parent_id", UUID.class),
        targetParentId,
        category.get("level", Short.class),
        targetLevel,
        subtree.size(),
        customerCount,
        category.get("version", Long.class));
  }

  private ReassignmentAssessment assessCustomerReassignment(
      UUID tenantId, UUID sourceCategoryId, UUID targetCategoryId) {
    var categories =
        sql.fetchOne(
            "select source.version as source_version,target.version as target_version,target.active as target_active "
                + "from admissions.source_category source join admissions.source_category target "
                + "on target.tenant_id=source.tenant_id where source.tenant_id=? and source.id=? and target.id=?",
            tenantId,
            sourceCategoryId,
            targetCategoryId);
    if (categories == null) throw new AdmissionSourceConflict("CATEGORY_NOT_FOUND");
    if (!categories.get("target_active", Boolean.class))
      throw new AdmissionSourceConflict("TARGET_INACTIVE");
    long affected =
        sql.fetchOne(
                "select count(*) from admissions.customer where tenant_id=? and source_category_id=?",
                tenantId,
                sourceCategoryId)
            .get(0, Long.class);
    long unavailable =
        sql.fetchOne(
                "select count(*) from admissions.customer c where c.tenant_id=? and c.source_category_id=? "
                    + "and not exists (select 1 from admissions.school_source_option o "
                    + "where o.tenant_id=c.tenant_id and o.school_id=c.school_id and o.category_id=?)",
                tenantId,
                sourceCategoryId,
                targetCategoryId)
            .get(0, Long.class);
    return new ReassignmentAssessment(
        affected,
        unavailable,
        categories.get("source_version", Long.class),
        categories.get("target_version", Long.class));
  }

  private String customerSourceReassignmentFingerprint(
      UUID sourceCategoryId,
      UUID targetCategoryId,
      Long sourceVersion,
      Long targetVersion,
      Long confirmedAffectedCustomerCount) {
    try {
      var bytes =
          MessageDigest.getInstance("SHA-256")
              .digest(
                  (sourceCategoryId
                          + "|"
                          + targetCategoryId
                          + "|"
                          + sourceVersion
                          + "|"
                          + targetVersion
                          + "|"
                          + confirmedAffectedCustomerCount)
                      .getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(bytes);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 不可用", impossible);
    }
  }

  private record ReassignmentAssessment(
      long affectedCustomerCount,
      long unavailableSchoolCustomerCount,
      long sourceCategoryVersion,
      long targetCategoryVersion) {}

  private List<CategoryNode> categorySubtree(UUID tenantId, UUID id) {
    return sql.fetch(
            "with recursive subtree(id,relative_depth) as ("
                + "select id,0 from admissions.source_category where tenant_id=? and id=? "
                + "union all select child.id,parent.relative_depth+1 "
                + "from admissions.source_category child join subtree parent on child.parent_id=parent.id "
                + "where child.tenant_id=? and parent.relative_depth<3) "
                + "select id,relative_depth from subtree order by relative_depth,id",
            tenantId,
            id,
            tenantId)
        .map(
            row ->
                new CategoryNode(
                    row.get("id", UUID.class), row.get("relative_depth", Integer.class)));
  }

  private record CategoryNode(UUID id, int relativeDepth) {}

  private void requireCatalogWrite(ResourceScope scope) {
    var allSchools =
        new HashSet<UUID>(
            sql.fetch(
                    "select id from organization.unit where tenant_id=? and kind='SCHOOL' "
                        + "and deleted_at is null",
                    scope.tenantId())
                .getValues(0, UUID.class));
    if (allSchools.isEmpty() || !scope.maintainableSchoolIds().containsAll(allSchools))
      throw new AccessDeniedException("维护租户级来源分类需要具备全部学校的渠道维护权限");
  }

  private void requireTenantCustomerWrite(ResourceScope scope) {
    var allSchools =
        new HashSet<UUID>(
            sql.fetch(
                    "select id from organization.unit where tenant_id=? and kind='SCHOOL' "
                        + "and deleted_at is null",
                    scope.tenantId())
                .getValues(0, UUID.class));
    if (allSchools.isEmpty() || !scope.maintainableSchoolIds().containsAll(allSchools))
      throw new AccessDeniedException("批量调整历史客户来源需要具备全部学校的客户维护权限");
    for (var schoolId : allSchools)
      if (!actors.requireChannelEntityScopeInTransaction(schoolId, true).unrestricted())
        throw new AccessDeniedException("批量调整来源分类会影响学校内渠道范围之外的客户");
  }

  private boolean canManageCatalog(ResourceScope scope) {
    var allSchools =
        new HashSet<UUID>(
            sql.fetch(
                    "select id from organization.unit where tenant_id=? and kind='SCHOOL' "
                        + "and deleted_at is null",
                    scope.tenantId())
                .getValues(0, UUID.class));
    return !allSchools.isEmpty() && scope.maintainableSchoolIds().containsAll(allSchools);
  }

  private void requireSchoolWrite(ResourceScope scope, UUID schoolId) {
    if (!scope.maintainableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校来源配置维护权限");
  }

  private String code(String value) {
    var result = value == null ? "" : value.strip();
    if (result.isEmpty()
        || result.length() > 40
        || result.codePoints().anyMatch(Character::isISOControl)
        || result.chars().anyMatch(Character::isWhitespace))
      throw new IllegalArgumentException("来源编码必填、不得超过 40 字且不能包含空白字符");
    return result;
  }

  private String name(String value) {
    var result = value == null ? "" : value.strip();
    if (result.isEmpty()
        || result.length() > 50
        || result.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("来源分类名称必填且不得超过 50 字");
    return result;
  }

  private String fingerprint(UUID parentId, String code, String name, int displayOrder) {
    try {
      var bytes =
          MessageDigest.getInstance("SHA-256")
              .digest(
                  (parentId + "|" + code + "|" + name + "|" + displayOrder)
                      .getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(bytes);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 不可用", impossible);
    }
  }

  private AdmissionSourceCategoryView view(Record row) {
    Boolean available = row.get("available_in_school", Boolean.class);
    return new AdmissionSourceCategoryView(
        row.get("id", UUID.class),
        row.get("parent_id", UUID.class),
        row.get("level", Short.class),
        row.get("code", String.class),
        row.get("name", String.class),
        row.get("display_order", Integer.class),
        row.get("active", Boolean.class),
        Boolean.TRUE.equals(available),
        row.get("version", Long.class));
  }

  private void audit(
      ResourceScope actor, UUID schoolId, UUID categoryId, String action, String fields) {
    sql.execute(
        "insert into audit.admission_source_event(tenant_id,actor_id,school_id,category_id,action,changed_fields,trace_id) "
            + "values (?,?,?,?,?,?,?)",
        actor.tenantId(),
        actor.accountId(),
        schoolId,
        categoryId,
        action,
        fields,
        RequestTrace.id());
  }
}
