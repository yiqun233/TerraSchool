package org.teraschool.organization.internal;

import java.util.LinkedHashMap;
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
                    + "city=?,city_code=?,schoolmaster=?,is_k12=?,version=version+1"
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
              "update organization.unit set active=?,version=version+1 where id=? and version=? and kind='SCHOOL'",
              input.active(),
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
  public OrganizationUnit createSchool(CreateSchool input) {
    if (input == null
        || input.requestId() == null
        || input.name() == null
        || input.name().isBlank()
        || input.name().length() > 100
        || input.name().codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("需要请求身份和有效学校名称");
    String name = input.name().strip();
    var result =
        provisioner.provision(
            actor -> {
              var previous =
                  sql.fetchOne(
                      "select school_id,name from organization.school_creation_request where tenant_id=? and actor_id=? and request_id=?",
                      actor.tenantId(),
                      actor.accountId(),
                      input.requestId());
              if (previous != null) {
                if (!name.equals(previous.get("name", String.class)))
                  throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
                return new SchoolProvisioning.Result(
                    previous.get("school_id", UUID.class), name, 0, false);
              }
              UUID id = sql.fetchOne("select uuidv7()", new Object[] {}).get(0, UUID.class);
              sql.execute(
                  "insert into organization.unit(id,tenant_id,school_id,kind,name) values (?,?,?,'SCHOOL',?)",
                  id,
                  actor.tenantId(),
                  id,
                  name);
              sql.execute(
                  "insert into organization.school_creation_request(tenant_id,actor_id,request_id,school_id,name) values (?,?,?,?,?)",
                  actor.tenantId(),
                  actor.accountId(),
                  input.requestId(),
                  id,
                  name);
              audit.append(
                  actor.tenantId(), actor.accountId(), "SCHOOL_CREATED", id, id, null, name);
              return new SchoolProvisioning.Result(id, name, 0, true);
            });
    return new OrganizationUnit(
        result.id(), result.id(), "SCHOOL", result.name(), result.version());
  }

  private Record schoolRow(UUID id, boolean forUpdate) {
    return sql.fetchOne(
        "select u.id,u.name,u.active,u.version,u.code,u.short_name,u.full_name,u.city,u.city_code,"
            + "u.schoolmaster,u.is_k12,u.legacy_code_b,"
            + "c.name as city_name,c.large_zone_code,c.large_zone_name,c.active as city_active"
            + " from organization.unit u"
            + " left join organization.geo_city c"
            + " on c.tenant_id=u.tenant_id and c.code=u.city_code"
            + " where u.id=? and u.kind='SCHOOL'"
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
        row.get("legacy_code_b", String.class));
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
