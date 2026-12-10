package org.teraschool.organization.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.Geography;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.BusinessAudit;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 租户城市/大区最小字典。
 *
 * <p>写入只允许租户管理员，且与学校档案写入共用机构锁；列表供组织读权限使用。停用城市保留给历史学校展示， 新关联由学校档案写入拒绝。这里不提供批量导入、层级省市区或通用配置能力。
 */
@Service
public class GeographyService implements Geography {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolWriteGuard schoolGuard;
  private final BusinessAudit audit;

  public GeographyService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      BusinessAudit audit) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.audit = audit;
  }

  @Override
  public java.util.List<CityView> cities(boolean includeInactive) {
    var actor = actors.requireOrganizationReader();
    return tx.execute(
        actor.tenantId(),
        () ->
            sql.fetch(
                    "select id,code,name,province_code,province_name,large_zone_code,large_zone_name,active,version"
                        + " from organization.geo_city"
                        + (includeInactive ? "" : " where active")
                        + " order by name,code")
                .map(GeographyService::view));
  }

  @Override
  public CityView city(String code) {
    if (code == null || code.isBlank()) return null;
    var actor = actors.requireOrganizationReader();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var row =
              sql.fetchOne(
                  "select id,code,name,province_code,province_name,large_zone_code,large_zone_name,active,version"
                      + " from organization.geo_city where code=?",
                  code.strip());
          return row == null ? null : view(row);
        });
  }

  @Override
  public CityView updateCity(UpdateCity input) {
    if (input == null
        || input.code() == null
        || input.code().isBlank()
        || input.name() == null
        || input.name().isBlank()) throw new IllegalArgumentException("需要城市编码和名称");
    String code = text(input.code(), 50, "城市编码");
    String name = text(input.name(), 100, "城市名称");
    String provinceCode = optional(input.provinceCode(), 50, "省份编码");
    String provinceName = optional(input.provinceName(), 100, "省份名称");
    String zoneCode = optional(input.largeZoneCode(), 50, "大区编码");
    String zoneName = optional(input.largeZoneName(), 100, "大区名称");
    var permissions = actors.permissions();
    if (!permissions.tenantAdmin() || !permissions.canMaintainOrganizations())
      throw new org.springframework.security.access.AccessDeniedException("需要租户管理员维护城市字典");
    return tx.execute(
        permissions.tenantId(),
        () -> {
          schoolGuard.lock(permissions.tenantId());
          // 等待机构锁期间账号可能被停用、会话撤销或最高管理员权限被收回；取得锁后重新读取当前身份再写。
          var verified = actors.requireOrganizationMaintainerInTransaction();
          var current = actors.permissions();
          if (!current.tenantAdmin()
              || !current.canMaintainOrganizations()
              || !current.accountId().equals(verified.accountId())
              || !current.tenantId().equals(verified.tenantId()))
            throw new org.springframework.security.access.AccessDeniedException("需要租户管理员维护城市字典");
          UUID tenantId = current.tenantId();
          UUID accountId = current.accountId();
          var before =
              sql.fetchOne(
                  "select id,code,name,province_code,province_name,large_zone_code,large_zone_name,active,version"
                      + " from organization.geo_city where code=? for update",
                  code);
          if (input.expectedVersion() == null) {
            if (before != null) throw new OrganizationConflict("CITY_EXISTS");
            try {
              sql.execute(
                  "insert into organization.geo_city(tenant_id,code,name,province_code,province_name,large_zone_code,large_zone_name,active) values (?,?,?,?,?,?,?,?)",
                  tenantId,
                  code,
                  name,
                  provinceCode,
                  provinceName,
                  zoneCode,
                  zoneName,
                  input.active() == null || input.active());
            } catch (DuplicateKeyException duplicate) {
              throw new OrganizationConflict("CITY_EXISTS");
            }
          } else {
            if (before == null) throw new OrganizationConflict("CITY_NOT_FOUND");
            if (before.get("version", Long.class) != input.expectedVersion())
              throw new OrganizationConflict("VERSION_CONFLICT");
            boolean active =
                input.active() == null
                    ? Boolean.TRUE.equals(before.get("active", Boolean.class))
                    : input.active();
            sql.execute(
                "update organization.geo_city set name=?,province_code=?,province_name=?,"
                    + "large_zone_code=?,large_zone_name=?,active=?,version=version+1 where code=? and version=?",
                name,
                provinceCode,
                provinceName,
                zoneCode,
                zoneName,
                active,
                code,
                input.expectedVersion());
          }
          var after =
              sql.fetchOne(
                  "select id,code,name,province_code,province_name,large_zone_code,large_zone_name,active,version"
                      + " from organization.geo_city where code=?",
                  code);
          audit.append(
              tenantId,
              accountId,
              "GEO_CITY_UPDATED",
              after.get("id", java.util.UUID.class),
              after.get("id", java.util.UUID.class),
              before == null ? null : before.get("name", String.class),
              after.get("name", String.class),
              before == null ? null : json(before),
              json(after));
          return view(after);
        });
  }

  private static CityView view(org.jooq.Record row) {
    return new CityView(
        row.get("code", String.class),
        row.get("name", String.class),
        row.get("province_code", String.class),
        row.get("province_name", String.class),
        row.get("large_zone_code", String.class),
        row.get("large_zone_name", String.class),
        Boolean.TRUE.equals(row.get("active", Boolean.class)),
        row.get("version", Long.class));
  }

  private static String text(String value, int limit, String label) {
    String result = value.strip();
    if (result.isEmpty()
        || result.length() > limit
        || result.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "须为1到" + limit + "字符且不含控制字符");
    return result;
  }

  private static String optional(String value, int limit, String label) {
    if (value == null) return null;
    String result = value.strip();
    if (result.isEmpty()) return null;
    if (result.length() > limit || result.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "不得超过" + limit + "字符");
    return result;
  }

  private String json(org.jooq.Record row) {
    return tools.jackson.databind.json.JsonMapper.builder()
        .build()
        .writeValueAsString(
            java.util.Map.of(
                "code", row.get("code", String.class),
                "name", row.get("name", String.class),
                "largeZoneCode",
                    java.util.Objects.toString(row.get("large_zone_code", String.class), ""),
                "largeZoneName",
                    java.util.Objects.toString(row.get("large_zone_name", String.class), ""),
                "active", row.get("active", Boolean.class)));
  }
}
