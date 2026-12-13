package org.teraschool.organization.internal;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.SchoolProvisioning;
import org.teraschool.organization.api.*;
import org.teraschool.platform.api.BusinessAudit;
import org.teraschool.platform.api.RequestTrace;
import tools.jackson.databind.json.JsonMapper;

/** 学校和初始化授权同一个事务；重放仍检查当前全机构权限。 */
@Service
public class SchoolMaintenance implements SchoolManagement {
  private final SchoolProvisioning provisioner;
  private final DSLContext sql;
  private final BusinessAudit audit;
  private final OrganizationStateChecks stateChecks;
  private final JsonMapper json = JsonMapper.builder().build();

  public SchoolMaintenance(
      SchoolProvisioning provisioner,
      DSLContext sql,
      BusinessAudit audit,
      OrganizationStateChecks stateChecks) {
    this.provisioner = provisioner;
    this.sql = sql;
    this.audit = audit;
    this.stateChecks = stateChecks;
  }

  @Override
  public boolean canCreate() {
    return provisioner.canCreateSchool();
  }

  @Override
  public SchoolView getSchool(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要学校身份");
    return provisioner.manage(
        actor -> {
          var row = schoolRow(id, false);
          if (row == null || !actor.schools().contains(id))
            throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
          return view(row);
        });
  }

  @Override
  public SchoolView updateSchool(UUID id, UpdateSchool input) {
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.active() == null
        || input.name() == null
        || input.name().isBlank()
        || input.name().length() > 100
        || input.name().codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("需要有效学校名称、版本和状态");
    String name = input.name().strip();
    String shortName = profile(input.shortName(), 20, "学校简称");
    String fullName = profile(input.fullName(), 200, "学校全称");
    String code = profile(input.code(), 50, "学校编码");
    String legacyCodeB = profile(input.legacyCodeB(), 50, "旧编码");
    String city = profile(input.city(), 100, "城市");
    String cityCode = profile(input.cityCode(), 50, "城市编码");
    String schoolmaster = profile(input.schoolmaster(), 100, "校长");
    // K12 三态要区分“未提交”（null，保留旧值）和显式 UNKNOWN（清回未维护）。
    boolean k12Provided = input.k12() != null;
    Boolean k12 = k12Provided ? k12(input.k12()) : null;
    return provisioner.manage(
        actor -> {
          var row = schoolRow(id, true);
          if (row == null || !actor.schools().contains(id))
            throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
          long version = row.get("version", Long.class);
          if (version != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          // 启停必须走独立动作：否则可以在保存档案时绕过阻断检查。
          if (!Objects.equals(row.get("active", Boolean.class), input.active()))
            throw new OrganizationConflict("USE_SCHOOL_STATUS_ACTION");

          String nextShortName = next(row.get("short_name", String.class), shortName);
          String nextFullName = next(row.get("full_name", String.class), fullName);
          String nextCode = next(row.get("code", String.class), code);
          String nextLegacyCodeB = next(row.get("legacy_code_b", String.class), legacyCodeB);
          String nextSchoolmaster = next(row.get("schoolmaster", String.class), schoolmaster);
          Boolean nextK12 = k12Provided ? k12 : row.get("is_k12", Boolean.class);
          String nextCity = next(row.get("city", String.class), city);
          String nextCityCode = next(row.get("city_code", String.class), cityCode);
          if (nextCityCode != null) {
            var cityRow = cityRow(nextCityCode);
            if (cityRow == null) throw new OrganizationConflict("SCHOOL_CITY_NOT_MAINTAINED");
            String dictionaryName = cityRow.get("name", String.class);
            boolean codeChanged = !nextCityCode.equals(row.get("city_code", String.class));
            // 只换编码、未提交城市名时取新字典名，避免旧城市文本与新编码立刻冲突；未换编码且未提交
            // 城市时仍保留原值（含未匹配字典的旧原值）。
            if (codeChanged && city == null) nextCity = dictionaryName;
            // 旧数据可能只保留原城市文本。未改城市关联时不能因文本与字典名不同而挡住其他字段保存；
            // 只在换城市或显式提交城市名时做一致性校验。
            if (codeChanged || city != null) {
              if (nextCity == null) nextCity = dictionaryName;
              if (!nextCity.equals(dictionaryName))
                throw new IllegalArgumentException("城市名称与城市编码不一致");
            }
            if (!Boolean.TRUE.equals(cityRow.get("active", Boolean.class)) && codeChanged)
              throw new OrganizationConflict("SCHOOL_CITY_INACTIVE");
          }
          try {
            sql.execute(
                "update organization.unit set name=?,short_name=?,full_name=?,code=?,legacy_code_b=?,"
                    + "city=?,city_code=?,schoolmaster=?,is_k12=?,version=version+1,"
                    + "updated_at=CURRENT_TIMESTAMP,updated_by=?"
                    + " where id=? and version=? and kind='SCHOOL'",
                name,
                nextShortName,
                nextFullName,
                nextCode,
                nextLegacyCodeB,
                nextCity,
                nextCityCode,
                nextSchoolmaster,
                nextK12,
                actor.accountId(),
                id,
                version);
          } catch (DuplicateKeyException duplicate) {
            if (Objects.toString(duplicate.getMessage(), "").contains("unit_school_code"))
              throw new OrganizationConflict("SCHOOL_CODE_EXISTS");
            throw duplicate;
          }
          var changed = schoolRow(id, false);
          audit.append(
              actor.tenantId(),
              actor.accountId(),
              "SCHOOL_UPDATED",
              id,
              id,
              row.get("name", String.class),
              name,
              profileJson(row),
              profileJson(changed));
          sql.execute(
              "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,'SCHOOL','UPDATE',?::jsonb,?::jsonb,?)",
              actor.tenantId(),
              actor.accountId(),
              id,
              id,
              profileJson(row),
              profileJson(changed),
              RequestTrace.id());
          return view(changed);
        });
  }

  @Override
  public Blockers blockers(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要学校身份");
    return provisioner.manage(
        actor -> {
          var row = schoolRow(id, false);
          if (row == null || !actor.schools().contains(id))
            throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
          return new Blockers(stateChecks.blockers(id, null));
        });
  }

  @Override
  public SchoolView updateStatus(UUID id, UpdateSchoolStatus input) {
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.active() == null) throw new IllegalArgumentException("需要学校版本和状态");
    return provisioner.manage(
        actor -> {
          var row = schoolRow(id, true);
          if (row == null || !actor.schools().contains(id))
            throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
          long version = row.get("version", Long.class);
          if (version != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          boolean current = Boolean.TRUE.equals(row.get("active", Boolean.class));
          if (current == input.active()) return view(row);
          if (!input.active()) {
            var blockers = stateChecks.blockers(id, null);
            if (!blockers.isEmpty()) throw new OrganizationBlocked("SCHOOL_HAS_BLOCKERS", blockers);
          }
          sql.execute(
              "update organization.unit set active=?,version=version+1,"
                  + "updated_at=CURRENT_TIMESTAMP,updated_by=?"
                  + " where id=? and version=? and kind='SCHOOL'",
              input.active(),
              actor.accountId(),
              id,
              version);
          var changed = schoolRow(id, false);
          String action = input.active() ? "SCHOOL_ACTIVATED" : "SCHOOL_DEACTIVATED";
          audit.append(
              actor.tenantId(),
              actor.accountId(),
              action,
              id,
              id,
              row.get("name", String.class),
              changed.get("name", String.class),
              statusJson(row),
              statusJson(changed));
          sql.execute(
              "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,'SCHOOL',?,?::jsonb,?::jsonb,?)",
              actor.tenantId(),
              actor.accountId(),
              id,
              id,
              input.active() ? "ACTIVATE" : "DEACTIVATE",
              statusJson(row),
              statusJson(changed),
              RequestTrace.id());
          return view(changed);
        });
  }

  @Override
  public DeletionPreview deletionPreview(UUID id) {
    if (id == null) throw new IllegalArgumentException("需要学校身份");
    return provisioner.manage(
        actor -> {
          var row = schoolRow(id, false);
          if (row == null || !actor.schools().contains(id))
            throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
          var blockers = deletionBlockers(id);
          return new DeletionPreview(
              blockers.isEmpty(),
              row.get("version", Long.class),
              row.get("name", String.class),
              blockers);
        });
  }

  @Override
  public SchoolView deleteSchool(UUID id, DeleteSchool input) {
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0) throw new IllegalArgumentException("需要学校版本");
    String reason = input.reason() == null ? "" : input.reason().strip();
    if (reason.isEmpty()
        || reason.length() > 200
        || reason.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("删除原因必填且不得超过200字符");
    return provisioner.manage(
        actor -> {
          var row = schoolRow(id, true, true);
          if (row == null || !actor.schools().contains(id))
            throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
          long version = row.get("version", Long.class);
          if (version != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          // 软删除天然幂等：已删除再删只回当前视图，不重复写审计。
          if (row.get("deleted_at", OffsetDateTime.class) != null) return view(row);
          var blockers = deletionBlockers(id);
          if (!blockers.isEmpty()) throw blocked(id, blockers);
          int updated =
              sql.execute(
                  "update organization.unit set deleted_at=now(),deleted_by=?,delete_reason=?,"
                      + "version=version+1 where id=? and version=? and kind='SCHOOL' and deleted_at is null",
                  actor.accountId(),
                  reason,
                  id,
                  version);
          if (updated == 0) throw new OrganizationConflict("VERSION_CONFLICT");
          var changed = schoolRow(id, false, true);
          // 标记后再复检：复检与更新之间仍可能有并发写入（例如刚导入的学员或收款），有数据即整体回滚。
          var after = deletionBlockers(id);
          if (!after.isEmpty()) throw blocked(id, after);
          audit.append(
              actor.tenantId(),
              actor.accountId(),
              "SCHOOL_DELETED",
              id,
              id,
              row.get("name", String.class),
              changed.get("name", String.class),
              profileJson(row),
              deletionJson(changed));
          sql.execute(
              "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,'SCHOOL','DELETE',?::jsonb,?::jsonb,?)",
              actor.tenantId(),
              actor.accountId(),
              id,
              id,
              profileJson(row),
              deletionJson(changed),
              RequestTrace.id());
          return view(changed);
        });
  }

  @Override
  public SchoolView restoreSchool(UUID id, RestoreSchool input) {
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0) throw new IllegalArgumentException("需要学校版本");
    return provisioner.manage(
        actor -> {
          var row = schoolRow(id, true, true);
          if (row == null || !actor.schools().contains(id))
            throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
          long version = row.get("version", Long.class);
          if (version != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          if (row.get("deleted_at", OffsetDateTime.class) == null) return view(row);
          try {
            int updated =
                sql.execute(
                    "update organization.unit set deleted_at=null,deleted_by=null,delete_reason=null,"
                        + "version=version+1 where id=? and version=? and kind='SCHOOL' and deleted_at is not null",
                    id,
                    version);
            if (updated == 0) throw new OrganizationConflict("VERSION_CONFLICT");
          } catch (DuplicateKeyException duplicate) {
            // 回收站期间可能用同一编码重建了学校；恢复前必须让操作人先处理编码冲突。
            if (Objects.toString(duplicate.getMessage(), "").contains("unit_school_code"))
              throw new OrganizationConflict("SCHOOL_CODE_EXISTS");
            throw duplicate;
          }
          var changed = schoolRow(id, false, true);
          audit.append(
              actor.tenantId(),
              actor.accountId(),
              "SCHOOL_RESTORED",
              id,
              id,
              row.get("name", String.class),
              changed.get("name", String.class),
              deletionJson(row),
              profileJson(changed));
          sql.execute(
              "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,'SCHOOL','RESTORE',?::jsonb,?::jsonb,?)",
              actor.tenantId(),
              actor.accountId(),
              id,
              id,
              deletionJson(row),
              profileJson(changed),
              RequestTrace.id());
          return view(changed);
        });
  }

  @Override
  public List<DeletedSchool> deletedSchools() {
    return provisioner.manage(
        actor -> {
          var ids = actor.schools();
          if (ids.isEmpty()) return List.<DeletedSchool>of();
          return sql.fetch(
                  "select id,name,code,delete_reason,deleted_at,version from organization.unit"
                      + " where kind='SCHOOL' and deleted_at is not null"
                      + " and id=any(cast(? as uuid[])) order by deleted_at desc,id",
                  (Object) ids.toArray(UUID[]::new))
              .map(
                  row ->
                      new DeletedSchool(
                          row.get("id", UUID.class),
                          row.get("name", String.class),
                          row.get("code", String.class),
                          row.get("delete_reason", String.class),
                          row.get("deleted_at", OffsetDateTime.class),
                          row.get("version", Long.class)));
        });
  }

  /** 删除阻断：组织自身、档案、报名、教务与收退款逐类计数，任一非零即不可删。 */
  private List<DeletionBlocker> deletionBlockers(UUID id) {
    var counts =
        sql.fetchOne(
            "select"
                + " (select count(*) from organization.unit where school_id=? and kind='CAMPUS') as campus,"
                + " (select count(*) from organization.employee where school_id=?) as employee,"
                + " (select count(*) from organization.teacher where school_id=?) as teacher,"
                + " (select count(*) from archive.student where school_id=?) as student,"
                + " (select count(*) from enrollment.enrollment where school_id=?) as enrollment,"
                + " (select count(*) from teaching.class where school_id=?) as classroom,"
                + " (select count(*) from teaching.lesson l join teaching.class c on c.id=l.class_id"
                + " where c.school_id=?) as lesson,"
                + " (select count(*) from funds.receipt where school_id=?) as receipt,"
                + " (select count(*) from funds.cash_refund where school_id=?) as refund",
            id,
            id,
            id,
            id,
            id,
            id,
            id,
            id,
            id);
    var blockers = new ArrayList<DeletionBlocker>();
    addBlocker(blockers, "CAMPUS", "SCHOOL_HAS_CAMPUS", "个未删除校区", counts, "campus");
    addBlocker(blockers, "EMPLOYEE", "SCHOOL_HAS_EMPLOYEE", "名员工", counts, "employee");
    addBlocker(blockers, "TEACHER", "SCHOOL_HAS_TEACHER", "名教师", counts, "teacher");
    addBlocker(blockers, "STUDENT", "SCHOOL_HAS_STUDENT", "份学员档案", counts, "student");
    addBlocker(blockers, "ENROLLMENT", "SCHOOL_HAS_ENROLLMENT", "条报名", counts, "enrollment");
    addBlocker(blockers, "CLASS", "SCHOOL_HAS_CLASS", "个班级", counts, "classroom");
    addBlocker(blockers, "LESSON", "SCHOOL_HAS_LESSON", "个课次", counts, "lesson");
    addBlocker(blockers, "RECEIPT", "SCHOOL_HAS_RECEIPT", "笔收款", counts, "receipt");
    addBlocker(blockers, "REFUND", "SCHOOL_HAS_REFUND", "笔退款", counts, "refund");
    return List.copyOf(blockers);
  }

  private static void addBlocker(
      List<DeletionBlocker> blockers,
      String category,
      String code,
      String unit,
      Record counts,
      String column) {
    long count = counts.get(column, Long.class);
    if (count > 0)
      blockers.add(new DeletionBlocker(category, code, "存在 " + count + " " + unit, count));
  }

  /** 把计数明细转换成与停用阻断同形的 409 响应条目。 */
  private static OrganizationBlocked blocked(UUID schoolId, List<DeletionBlocker> blockers) {
    return new OrganizationBlocked(
        "SCHOOL_HAS_BLOCKERS",
        blockers.stream()
            .map(
                item ->
                    new OrganizationStateCheck.Blocker(
                        item.category(),
                        item.code(),
                        item.summary(),
                        null,
                        null,
                        null,
                        schoolId,
                        null))
            .toList());
  }

  /** 删除/恢复审计明细：原因、删除时间，以及“删除时阻断检查结果为空”的结论摘要。 */
  private String deletionJson(Record row) {
    var map = new LinkedHashMap<String, Object>();
    map.put("name", row.get("name", String.class));
    map.put("code", row.get("code", String.class));
    map.put("deleteReason", row.get("delete_reason", String.class));
    var deletedAt = row.get("deleted_at", OffsetDateTime.class);
    map.put("deletedAt", deletedAt == null ? null : deletedAt.toString());
    map.put("blockers", "NONE");
    map.put("version", row.get("version", Long.class));
    return json.writeValueAsString(map);
  }

  @Override
  public OrganizationUnit createSchool(CreateSchool input) {
    if (input == null
        || input.requestId() == null
        || input.name() == null
        || input.name().isBlank()
        || input.name().length() > 100
        || input.name().codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("需要请求身份和有效学校名称");
    String name = input.name().strip();
    String submittedCode = profile(input.code(), 50, "学校编码");
    // 空白等同于未填写：编码可后补，未填写时不占租户内唯一编码。
    String code = submittedCode == null || submittedCode.isEmpty() ? null : submittedCode;
    var result =
        provisioner.provision(
            actor -> {
              var previous =
                  sql.fetchOne(
                      "select school_id,name,code from organization.school_creation_request where tenant_id=? and actor_id=? and request_id=?",
                      actor.tenantId(),
                      actor.accountId(),
                      input.requestId());
              if (previous != null) {
                // 重放必须与原请求完全一致，避免同一 requestId 被换成另一所学校或另一个编码。
                if (!name.equals(previous.get("name", String.class))
                    || !Objects.equals(code, previous.get("code", String.class)))
                  throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
                return new SchoolProvisioning.Result(
                    previous.get("school_id", UUID.class), name, 0, false);
              }
              UUID id = sql.fetchOne("select uuidv7()", new Object[] {}).get(0, UUID.class);
              try {
                sql.execute(
                    "insert into organization.unit"
                        + "(id,tenant_id,school_id,kind,name,code,updated_at,updated_by)"
                        + " values (?,?,?,'SCHOOL',?,?,CURRENT_TIMESTAMP,?)",
                    id,
                    actor.tenantId(),
                    id,
                    name,
                    code,
                    actor.accountId());
              } catch (DuplicateKeyException duplicate) {
                if (Objects.toString(duplicate.getMessage(), "").contains("unit_school_code"))
                  throw new OrganizationConflict("SCHOOL_CODE_EXISTS");
                throw duplicate;
              }
              sql.execute(
                  "insert into organization.school_creation_request(tenant_id,actor_id,request_id,school_id,name,code) values (?,?,?,?,?,?)",
                  actor.tenantId(),
                  actor.accountId(),
                  input.requestId(),
                  id,
                  name,
                  code);
              audit.append(
                  actor.tenantId(), actor.accountId(), "SCHOOL_CREATED", id, id, null, name);
              return new SchoolProvisioning.Result(id, name, 0, true);
            });
    return new OrganizationUnit(
        result.id(), result.id(), "SCHOOL", result.name(), result.version());
  }

  private Record schoolRow(UUID id, boolean forUpdate) {
    return schoolRow(id, forUpdate, false);
  }

  /**
   * 按主键读取学校行。
   *
   * <p>默认排除已删除学校：档案、启停和阻断预览都只面向仍存在的学校；只有删除/恢复本身需要读到 已删除行来判断幂等。
   */
  private Record schoolRow(UUID id, boolean forUpdate, boolean includeDeleted) {
    return sql.fetchOne(
        "select u.id,u.name,u.active,u.version,u.code,u.short_name,u.full_name,u.city,u.city_code,"
            + "u.schoolmaster,u.is_k12,u.legacy_code_b,u.deleted_at,u.deleted_by,u.delete_reason,"
            + "u.updated_by,au.login as updated_by_login,"
            + "to_char(u.updated_at at time zone 'Asia/Shanghai','YYYY-MM-DD HH24:MI') as updated_at_local,"
            + "c.name as city_name,c.large_zone_code,c.large_zone_name,c.active as city_active"
            + " from organization.unit u"
            + " left join organization.geo_city c"
            + " on c.tenant_id=u.tenant_id and c.code=u.city_code"
            + " left join identity.account au"
            + " on au.tenant_id=u.tenant_id and au.id=u.updated_by"
            + " where u.id=? and u.kind='SCHOOL'"
            + (includeDeleted ? "" : " and u.deleted_at is null")
            + (forUpdate ? " for update of u" : ""),
        id);
  }

  private Record cityRow(String code) {
    return sql.fetchOne(
        "select code,name,large_zone_code,large_zone_name,active from organization.geo_city where code=?",
        code);
  }

  private static SchoolView view(Record row) {
    String cityCode = row.get("city_code", String.class);
    String cityName = row.get("city_name", String.class);
    boolean cityMaintained = cityCode != null && cityName != null;
    String rawCity = row.get("city", String.class);
    return new SchoolView(
        row.get("id", UUID.class),
        row.get("name", String.class),
        Boolean.TRUE.equals(row.get("active", Boolean.class)),
        row.get("version", Long.class),
        row.get("code", String.class),
        row.get("short_name", String.class),
        row.get("full_name", String.class),
        rawCity == null ? cityName : rawCity,
        cityCode,
        cityMaintained,
        cityName,
        cityMaintained ? row.get("large_zone_code", String.class) : null,
        cityMaintained ? row.get("large_zone_name", String.class) : null,
        cityMaintained && Boolean.TRUE.equals(row.get("city_active", Boolean.class)),
        row.get("schoolmaster", String.class),
        row.get("is_k12", Boolean.class),
        row.get("legacy_code_b", String.class),
        // 账号登录名作为历史快照；账号被删除时只保留主键，名称显示为未记录。
        row.get("updated_by_login", String.class),
        row.get("updated_at_local", String.class));
  }

  private static String profile(String incoming, int limit, String label) {
    if (incoming == null) return null;
    String value = incoming.strip();
    if (value.length() > limit || value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "不得超过" + limit + "字符且不能包含控制字符");
    return value.isEmpty() ? "" : value;
  }

  private static String next(String current, String incoming) {
    if (incoming == null) return current;
    return incoming.isEmpty() ? null : incoming;
  }

  private static Boolean k12(String value) {
    if (value == null) return null;
    return switch (value.strip().toUpperCase(java.util.Locale.ROOT)) {
      case "TRUE" -> Boolean.TRUE;
      case "FALSE" -> Boolean.FALSE;
      case "UNKNOWN", "" -> null;
      default -> throw new IllegalArgumentException("K12 标识只能为 TRUE/FALSE/UNKNOWN");
    };
  }

  private String profileJson(Record row) {
    var map = new LinkedHashMap<String, Object>();
    map.put("name", row.get("name", String.class));
    map.put("code", row.get("code", String.class));
    map.put("shortName", row.get("short_name", String.class));
    map.put("fullName", row.get("full_name", String.class));
    map.put("legacyCodeB", row.get("legacy_code_b", String.class));
    map.put("city", row.get("city", String.class));
    map.put("cityCode", row.get("city_code", String.class));
    map.put("schoolmaster", row.get("schoolmaster", String.class));
    map.put("k12", row.get("is_k12", Boolean.class));
    map.put("active", row.get("active", Boolean.class));
    map.put("version", row.get("version", Long.class));
    return json.writeValueAsString(map);
  }

  private String statusJson(Record row) {
    return json.writeValueAsString(
        Map.of(
            "active", row.get("active", Boolean.class),
            "version", row.get("version", Long.class)));
  }
}
