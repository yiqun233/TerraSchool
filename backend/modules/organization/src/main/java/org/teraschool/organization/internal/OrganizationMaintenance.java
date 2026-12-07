package org.teraschool.organization.internal;

import static org.teraschool.organization.internal.generated.tables.Unit.UNIT;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.*;
import org.teraschool.organization.internal.generated.tables.records.UnitRecord;
import org.teraschool.platform.api.TenantTransactions;

/** 完整用例拥有事务和审计边界，HTTP 或第二入口均不能跳过授权。 */
@Service
public class OrganizationMaintenance {
  private static final Pattern COORDINATE = Pattern.compile("[+-]?\\d{1,3}(?:\\.\\d{1,8})?");

  /** 通勤分钟上限：一天（1440）。旧系统的“超过一天”存 2000，这里不再保留特例。 */
  private static final int MAX_TRAVEL_MINUTES = 1440;
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final org.teraschool.platform.api.BusinessAudit audit;
  private final SchoolWriteGuard schoolGuard;

  public OrganizationMaintenance(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      org.teraschool.platform.api.BusinessAudit audit,
      SchoolWriteGuard schoolGuard) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.audit = audit;
    this.schoolGuard = schoolGuard;
  }

  public OrganizationUnit createChild(CreateOrganizationUnit command) {
    var actor = actors.requireOrganizationMaintainer();
    if (command == null
        || command.requestId() == null
        || command.schoolId() == null
        || !Set.of("CAMPUS", "DEPARTMENT").contains(Objects.toString(command.kind(), "")))
      throw new IllegalArgumentException("需要请求身份、学校和有效类型");
    var name = validName(command.name());
    requireSchool(actor, command.schoolId());
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          requireSchool(actors.requireOrganizationMaintainerInTransaction(), command.schoolId());
          schoolGuard.requireActive(command.schoolId());
          // 数据库事务锁串行化同主体同请求；跨进程重试也只产生一次事实。
          var key = actor.tenantId() + ":" + actor.accountId() + ":" + command.requestId();
          sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", key);
          var previous =
              sql.fetchOne(
                  "select * from organization.creation_request where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!command.schoolId().equals(previous.get("school_id", UUID.class))
                || !command.kind().equals(previous.get("kind", String.class))
                || !name.equals(previous.get("name", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            // 返回最初创建的结果，后续改名不会改写该次操作的历史结果。
            return new OrganizationUnit(
                previous.get("unit_id", UUID.class), command.schoolId(), command.kind(), name, 0);
          }
          var parent =
              sql.selectFrom(UNIT)
                  .where(UNIT.ID.eq(command.schoolId()).and(UNIT.KIND.eq("SCHOOL")))
                  .forUpdate()
                  .fetchOne();
          if (parent == null) throw new AccessDeniedException("学校不可访问");
          var row =
              sql.insertInto(UNIT)
                  .set(UNIT.TENANT_ID, actor.tenantId())
                  .set(UNIT.SCHOOL_ID, command.schoolId())
                  .set(UNIT.KIND, command.kind())
                  .set(UNIT.NAME, name)
                  .returning()
                  .fetchOne();
          sql.execute(
              "insert into organization.creation_request(tenant_id,actor_id,request_id,school_id,unit_id,kind,name) values (?,?,?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              command.schoolId(),
              row.getId(),
              command.kind(),
              name);
          audit(actor, "ORGANIZATION_CHILD_CREATED", row.getId(), command.schoolId(), null, name);
          return view(row);
        });
  }

  public OrganizationUnit rename(UUID id, RenameOrganizationUnit command) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null
        || command == null
        || command.expectedVersion() == null
        || command.expectedVersion() < 0) throw new IllegalArgumentException("需要有效版本");
    var name = validName(command.name());
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          var current =
              sql.selectFrom(UNIT)
                  .where(UNIT.ID.eq(id).and(UNIT.SCHOOL_ID.in(actor.schools())))
                  .forUpdate()
                  .fetchOne();
          if (current == null) throw new AccessDeniedException("组织不可访问");
          requireSchool(verified, current.getSchoolId());
          schoolGuard.requireActive(current.getSchoolId());
          if (!Set.of("CAMPUS", "DEPARTMENT").contains(current.getKind()))
            throw new OrganizationConflict("UNIT_KIND_NOT_EDITABLE");
          if (!current.getVersion().equals(command.expectedVersion()))
            throw new OrganizationConflict("VERSION_CONFLICT");
          boolean campusProfileSupplied =
              command.shortName() != null
                  || command.address() != null
                  || command.postalCode() != null
                  || command.busRoutes() != null
                  || command.managerName() != null
                  || command.longitude() != null
                  || command.latitude() != null
                  || command.schoolLicenseNumber() != null
                  || command.code() != null
                  || command.taxpayerName() != null
                  || command.approvalAuthority() != null
                  || command.registrationAuthority() != null
                  || command.phone() != null
                  || command.fax() != null
                  || command.schoolLicenseValidFrom() != null
                  || command.schoolLicenseValidTo() != null
                  || command.icpRecordNumber() != null
                  || command.unifiedSocialCreditCode() != null
                  || command.businessLicenseValidFrom() != null
                  || command.businessLicenseValidTo() != null
                  || command.businessHours() != null
                  || command.district() != null
                  || command.contractTemplateType() != null
                  || command.areaGroupId() != null;
          if (campusProfileSupplied && !"CAMPUS".equals(current.getKind()))
            throw new OrganizationConflict("CAMPUS_PROFILE_NOT_EDITABLE");
          String shortName = profileValue(command.shortName(), current.getShortName(), 20, "简称");
          String address = profileValue(command.address(), current.getAddress(), 200, "地址");
          String postalCode = profileValue(command.postalCode(), current.getPostalCode(), 50, "邮编");
          String busRoutes = profileValue(command.busRoutes(), current.getBusRoutes(), 300, "公交线路");
          String managerName =
              profileValue(command.managerName(), current.getManagerName(), 100, "负责人");
          String license =
              profileValue(
                  command.schoolLicenseNumber(), current.getSchoolLicenseNumber(), 50, "办学许可证编号");
          var longitude = coordinate(command.longitude(), current.getLongitude(), 180, "经度");
          var latitude = coordinate(command.latitude(), current.getLatitude(), 90, "纬度");
          if ((longitude == null) != (latitude == null))
            throw new IllegalArgumentException("请同时填写或清空经度和纬度");
          String code = campusCode(command.code(), current.getCode());
          String taxpayer =
              profileValue(command.taxpayerName(), current.getTaxpayerName(), 50, "纳税人主体");
          String approval =
              profileValue(
                  command.approvalAuthority(), current.getApprovalAuthority(), 50, "审批机关");
          String registration =
              profileValue(
                  command.registrationAuthority(),
                  current.getRegistrationAuthority(),
                  50,
                  "登记注册机关");
          String phone = profileValue(command.phone(), current.getPhone(), 50, "电话");
          String fax = profileValue(command.fax(), current.getFax(), 50, "传真");
          var licenseFrom =
              dateValue(
                  command.schoolLicenseValidFrom(),
                  current.getSchoolLicenseValidFrom(),
                  "办学许可证有效期开始");
          var licenseTo =
              dateValue(
                  command.schoolLicenseValidTo(),
                  current.getSchoolLicenseValidTo(),
                  "办学许可证有效期结束");
          requirePeriod(licenseFrom, licenseTo, "办学许可证有效期");
          String icp = profileValue(command.icpRecordNumber(), current.getIcpRecordNumber(), 50, "ICP 备案号");
          String credit =
              profileValue(
                  command.unifiedSocialCreditCode(),
                  current.getUnifiedSocialCreditCode(),
                  50,
                  "统一社会信用代码");
          var businessFrom =
              dateValue(
                  command.businessLicenseValidFrom(),
                  current.getBusinessLicenseValidFrom(),
                  "营业执照有效期开始");
          var businessTo =
              dateValue(
                  command.businessLicenseValidTo(),
                  current.getBusinessLicenseValidTo(),
                  "营业执照有效期结束");
          requirePeriod(businessFrom, businessTo, "营业执照有效期");
          String businessHours =
              profileValue(command.businessHours(), current.getBusinessHours(), 100, "营业时间");
          String district = profileValue(command.district(), current.getDistrict(), 50, "区/县");
          String contractTemplate =
              contractTemplateType(command.contractTemplateType(), current.getContractTemplateType());
          UUID areaGroup =
              areaGroup(command.areaGroupId(), current.getAreaGroupId(), current.getSchoolId());
          UnitRecord changed;
          try {
            changed =
                sql.update(UNIT)
                    .set(UNIT.NAME, name)
                    .set(UNIT.SHORT_NAME, shortName)
                    .set(UNIT.ADDRESS, address)
                    .set(UNIT.POSTAL_CODE, postalCode)
                    .set(UNIT.BUS_ROUTES, busRoutes)
                    .set(UNIT.MANAGER_NAME, managerName)
                    .set(UNIT.LONGITUDE, longitude)
                    .set(UNIT.LATITUDE, latitude)
                    .set(UNIT.SCHOOL_LICENSE_NUMBER, license)
                    .set(UNIT.CODE, code)
                    .set(UNIT.TAXPAYER_NAME, taxpayer)
                    .set(UNIT.APPROVAL_AUTHORITY, approval)
                    .set(UNIT.REGISTRATION_AUTHORITY, registration)
                    .set(UNIT.PHONE, phone)
                    .set(UNIT.FAX, fax)
                    .set(UNIT.SCHOOL_LICENSE_VALID_FROM, licenseFrom)
                    .set(UNIT.SCHOOL_LICENSE_VALID_TO, licenseTo)
                    .set(UNIT.ICP_RECORD_NUMBER, icp)
                    .set(UNIT.UNIFIED_SOCIAL_CREDIT_CODE, credit)
                    .set(UNIT.BUSINESS_LICENSE_VALID_FROM, businessFrom)
                    .set(UNIT.BUSINESS_LICENSE_VALID_TO, businessTo)
                    .set(UNIT.BUSINESS_HOURS, businessHours)
                    .set(UNIT.DISTRICT, district)
                    .set(UNIT.CONTRACT_TEMPLATE_TYPE, contractTemplate)
                    .set(UNIT.AREA_GROUP_ID, areaGroup)
                    .set(UNIT.VERSION, UNIT.VERSION.plus(1L))
                    .where(UNIT.ID.eq(id).and(UNIT.VERSION.eq(command.expectedVersion())))
                    .returning()
                    .fetchOne();
          } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            String message = Objects.toString(duplicate.getMessage(), "");
            if (message.contains("unit_campus_code"))
              throw new OrganizationConflict("CAMPUS_CODE_DUPLICATED");
            throw duplicate;
          }
          if (changed == null) throw new OrganizationConflict("VERSION_CONFLICT");
          if (campusProfileSupplied) {
            audit.append(
                actor.tenantId(),
                actor.accountId(),
                "ORGANIZATION_CAMPUS_PROFILE_UPDATED",
                id,
                current.getSchoolId(),
                current.getName(),
                name,
                campusProfileJson(current),
                campusProfileJson(changed));
          } else {
            audit(
                actor,
                "ORGANIZATION_UNIT_RENAMED",
                id,
                current.getSchoolId(),
                current.getName(),
                name);
          }
          return view(changed);
        });
  }

  /** 新增校区大区分组；同校重名由数据库唯一键拦下并转成稳定错误码。 */
  public AreaGroups.AreaGroup createAreaGroup(AreaGroups.CreateAreaGroup command) {
    var actor = actors.requireOrganizationMaintainer();
    if (command == null || command.requestId() == null || command.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份与学校");
    var name = areaGroupName(command.name());
    requireSchool(actor, command.schoolId());
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          requireSchool(actors.requireOrganizationMaintainerInTransaction(), command.schoolId());
          schoolGuard.requireActive(command.schoolId());
          // 同一主体同一请求只落一次；重放返回最初建出的分组。
          var key = actor.tenantId() + ":" + actor.accountId() + ":" + command.requestId();
          sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", key);
          var previous =
              sql.fetchOne(
                  "select * from organization.area_group_creation_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  actor.tenantId(),
                  actor.accountId(),
                  command.requestId());
          if (previous != null) {
            if (!command.schoolId().equals(previous.get("school_id", UUID.class))
                || !name.equals(previous.get("name", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            var existing =
                sql.fetchOne(
                    "select id, school_id, name, active, version from organization.area_group"
                        + " where id=?",
                    previous.get("area_group_id", UUID.class));
            if (existing == null) throw new OrganizationConflict("AREA_GROUP_CREATE_FAILED");
            return viewAreaGroup(existing);
          }
          org.jooq.Record row;
          try {
            row =
                sql.fetchOne(
                    "insert into organization.area_group(tenant_id,school_id,name) values (?,?,?)"
                        + " returning id, school_id, name, active, version",
                    actor.tenantId(),
                    command.schoolId(),
                    name);
          } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            if (Objects.toString(duplicate.getMessage(), "").contains("area_group_tenant_school_name"))
              throw new OrganizationConflict("AREA_GROUP_DUPLICATED");
            throw duplicate;
          }
          if (row == null) throw new OrganizationConflict("AREA_GROUP_CREATE_FAILED");
          sql.execute(
              "insert into organization.area_group_creation_request"
                  + "(tenant_id,actor_id,request_id,school_id,area_group_id,name)"
                  + " values (?,?,?,?,?,?)",
              actor.tenantId(),
              actor.accountId(),
              command.requestId(),
              command.schoolId(),
              row.get("id", UUID.class),
              name);
          audit(
              actor,
              "ORGANIZATION_AREA_GROUP_CREATED",
              row.get("id", UUID.class),
              command.schoolId(),
              null,
              name);
          return viewAreaGroup(row);
        });
  }

  /** 改名或启用/停用校区大区分组；停用不影响已有校区引用。 */
  public AreaGroups.AreaGroup renameAreaGroup(UUID id, AreaGroups.RenameAreaGroup command) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null || command == null) throw new IllegalArgumentException("需要分组与版本");
    var name = areaGroupName(command.name());
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var verified = actors.requireOrganizationMaintainerInTransaction();
          var current = sql.fetchOne("select * from organization.area_group where id = ?", id);
          if (current == null) throw new AccessDeniedException("分组不可访问");
          var schoolId = current.get("school_id", UUID.class);
          requireSchool(verified, schoolId);
          schoolGuard.requireActive(schoolId);
          if (!current.get("version", Long.class).equals(command.expectedVersion()))
            throw new OrganizationConflict("VERSION_CONFLICT");
          org.jooq.Record changed;
          try {
            changed =
                sql.fetchOne(
                    "update organization.area_group set name=?, active=?, version=version+1"
                        + " where id=? and version=?"
                        + " returning id, school_id, name, active, version",
                    name,
                    command.active(),
                    id,
                    command.expectedVersion());
          } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            if (Objects.toString(duplicate.getMessage(), "").contains("area_group_tenant_school_name"))
              throw new OrganizationConflict("AREA_GROUP_DUPLICATED");
            throw duplicate;
          }
          if (changed == null) throw new OrganizationConflict("VERSION_CONFLICT");
          audit.append(
              actor.tenantId(),
              actor.accountId(),
              "ORGANIZATION_AREA_GROUP_UPDATED",
              id,
              schoolId,
              current.get("name", String.class),
              name);
          return viewAreaGroup(changed);
        });
  }

  private static String areaGroupName(String raw) {
    if (raw == null || raw.isBlank()) throw new IllegalArgumentException("分组名称不能为空");
    String value = raw.strip();
    if (value.length() > 20) throw new IllegalArgumentException("分组名称最多 20 个字");
    return value;
  }

  static AreaGroups.AreaGroup viewAreaGroup(org.jooq.Record row) {
    return new AreaGroups.AreaGroup(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        Boolean.TRUE.equals(row.get("active", Boolean.class)),
        row.get("version", Long.class));
  }
  /** 校区编号：可空，非空时只允许数字字母，长度不超过 20 位（旧系统同规则）。 */
  private static String campusCode(String incoming, String current) {
    String value = profileValue(incoming, current, 20, "编号");
    if (value != null && !value.matches("[A-Za-z0-9]{1,20}"))
      throw new IllegalArgumentException("编号由数字和字母组成，长度不能超过20位");
    return value;
  }

  /** 日期字段：null 表示不改，空串表示清空。 */
  private static java.time.LocalDate dateValue(
      String incoming, java.time.LocalDate current, String label) {
    if (incoming == null) return current;
    String value = incoming.strip();
    if (value.isEmpty()) return null;
    try {
      return java.time.LocalDate.parse(value);
    } catch (java.time.format.DateTimeParseException invalid) {
      throw new IllegalArgumentException(label + "须为 yyyy-MM-dd 形式");
    }
  }

  private static void requirePeriod(
      java.time.LocalDate from, java.time.LocalDate to, String label) {
    if (from != null && to != null && from.isAfter(to))
      throw new IllegalArgumentException(label + "的开始日期不能晚于结束日期");
  }

  /** 合同模板类型：旧系统内置 9 个代码，不由客户维护。 */
  private static final Set<String> CONTRACT_TEMPLATES =
      Set.of("1", "2", "3", "4", "5", "6", "7", "8", "9");

  private static String contractTemplateType(String incoming, String current) {
    String value = profileValue(incoming, current, 20, "合同模板类型");
    if (value != null && !CONTRACT_TEMPLATES.contains(value))
      throw new IllegalArgumentException("合同模板类型不在可选范围内");
    return value;
  }

  /** 校区大区分组：null 表示不改，空串表示清空；非空时必须是本校的有效分组。 */
  private UUID areaGroup(String incoming, UUID current, UUID schoolId) {
    if (incoming == null) return current;
    String value = incoming.strip();
    if (value.isEmpty()) return null;
    UUID id;
    try {
      id = UUID.fromString(value);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("校区大区分组无效");
    }
    boolean usable =
        sql.fetchOne(
                "select 1 from organization.area_group where id = ? and school_id = ? and active"
                    + " and tenant_id = current_setting('app.tenant_id')::uuid",
                id,
                schoolId)
            != null;
    if (!usable) throw new IllegalArgumentException("校区大区分组不属于该学校或已停用");
    return id;
  }
  private String validName(String name) {
    if (name == null
        || name.isBlank()
        || name.length() > 100
        || name.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("名称须为1–100字符且不含控制字符");
    return name.strip();
  }

  private static String profileValue(String incoming, String current, int limit, String label) {
    if (incoming == null) return current;
    String value = incoming.strip();
    if (value.length() > limit || value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "不得超过" + limit + "字符且不能包含控制字符");
    return value.isEmpty() ? null : value;
  }

  private static BigDecimal coordinate(
      String incoming, BigDecimal current, int limit, String label) {
    if (incoming == null) return current;
    String value = incoming.strip();
    if (value.isEmpty()) return null;
    if (!COORDINATE.matcher(value).matches())
      throw new IllegalArgumentException(label + "最多支持8位小数");
    var result = new BigDecimal(value);
    if (result.abs().compareTo(BigDecimal.valueOf(limit)) > 0)
      throw new IllegalArgumentException(label + "须在 -" + limit + " 到 " + limit + " 之间");
    return result;
  }

  private static String campusProfileJson(UnitRecord row) {
    var fields = new java.util.LinkedHashMap<String, String>();
    fields.put("shortName", row.getShortName());
    fields.put("address", row.getAddress());
    fields.put("postalCode", row.getPostalCode());
    fields.put("busRoutes", row.getBusRoutes());
    fields.put("managerName", row.getManagerName());
    fields.put("longitude", decimalText(row.getLongitude()));
    fields.put("latitude", decimalText(row.getLatitude()));
    fields.put("schoolLicenseNumber", row.getSchoolLicenseNumber());
    fields.put("code", row.getCode());
    fields.put("taxpayerName", row.getTaxpayerName());
    fields.put("approvalAuthority", row.getApprovalAuthority());
    fields.put("registrationAuthority", row.getRegistrationAuthority());
    fields.put("phone", row.getPhone());
    fields.put("fax", row.getFax());
    fields.put("schoolLicenseValidFrom", dateText(row.getSchoolLicenseValidFrom()));
    fields.put("schoolLicenseValidTo", dateText(row.getSchoolLicenseValidTo()));
    fields.put("icpRecordNumber", row.getIcpRecordNumber());
    fields.put("unifiedSocialCreditCode", row.getUnifiedSocialCreditCode());
    fields.put("businessLicenseValidFrom", dateText(row.getBusinessLicenseValidFrom()));
    fields.put("businessLicenseValidTo", dateText(row.getBusinessLicenseValidTo()));
    fields.put("businessHours", row.getBusinessHours());
    fields.put("district", row.getDistrict());
    fields.put("contractTemplateType", row.getContractTemplateType());
    fields.put(
        "areaGroupId", row.getAreaGroupId() == null ? null : row.getAreaGroupId().toString());
    StringBuilder json = new StringBuilder("{");
    fields.forEach(
        (key, value) -> {
          if (json.length() > 1) json.append(',');
          json.append(OrganizationMaintenance.json(key)).append(':').append(OrganizationMaintenance.json(value));
        });
    return json.append('}').toString();
  }

  private static String json(String value) {
    if (value == null) return "null";
    var result = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\\' || c == '"') result.append('\\').append(c);
      else if (c == '\n') result.append("\\n");
      else if (c == '\r') result.append("\\r");
      else if (c == '\t') result.append("\\t");
      else result.append(c);
    }
    return result.append('"').toString();
  }

  private void requireSchool(Actor actor, UUID school) {
    if (!actor.schools().contains(school)) throw new AccessDeniedException("无学校维护权限");
  }

  private void audit(
      Actor actor, String action, UUID resource, UUID school, String before, String after) {
    audit.append(actor.tenantId(), actor.accountId(), action, resource, school, before, after);
  }

  /** 覆盖式保存某校区到同校其他校区的通勤分钟数；行按 least/greatest 归一，双向对称。 */
  public List<CampusDistance> saveCampusDistances(UUID campusId, SaveCampusDistances command) {
    var actor = actors.requireOrganizationMaintainer();
    if (campusId == null || command == null || command.requestId() == null)
      throw new IllegalArgumentException("需要校区与请求身份");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          var campus =
              sql.fetchOne(
                  "select id,school_id from organization.unit where id=? and kind='CAMPUS'",
                  campusId);
          if (campus == null) throw new IllegalArgumentException("校区不存在");
          var schoolId = campus.get("school_id", UUID.class);
          requireSchool(current, schoolId);
          schoolGuard.requireActive(schoolId);
          var seen = new HashSet<UUID>();
          for (var item : command.items()) {
            if (item == null || item.campusId() == null || item.campusId().equals(campusId))
              throw new IllegalArgumentException("目标校区无效");
            if (!seen.add(item.campusId())) throw new IllegalArgumentException("目标校区重复");
            if (sql.fetchOne(
                    "select id from organization.unit"
                        + " where id=? and school_id=? and kind='CAMPUS'",
                    item.campusId(),
                    schoolId)
                == null) throw new IllegalArgumentException("目标校区不属于该学校");
            var minutes = item.minutes();
            if (minutes == null) throw new IllegalArgumentException("需要分钟数");
            if (minutes < 0 || minutes > MAX_TRAVEL_MINUTES)
              throw new IllegalArgumentException("通勤分钟数须在 0–1440（一天）");
          }
          sql.execute(
              "delete from organization.campus_distance where from_campus_id=? or to_campus_id=?",
              campusId,
              campusId);
          for (var item : command.items()) {
            if (item.minutes() == 0) continue;
            sql.execute(
                "insert into organization.campus_distance"
                    + "(tenant_id,from_campus_id,to_campus_id,minutes)"
                    + " values (?,least(?,?),greatest(?,?),?)",
                actor.tenantId(),
                campusId,
                item.campusId(),
                campusId,
                item.campusId(),
                item.minutes());
          }
          audit(
              actor,
              "CAMPUS_DISTANCE_UPDATE",
              campusId,
              schoolId,
              null,
              "items=" + command.items().size());
          return distanceRows(campusId, schoolId);
        });
  }

  /**
   * 单独保存一对校区的通勤分钟数：矩阵页逐格保存走这里。
   *
   * <p>库里一行表示一对（from 取小、to 取大），所以改一格双向生效；分钟 0 删除该行。
   */
  public CampusDistance saveCampusDistance(SaveCampusDistance command) {
    var actor = actors.requireOrganizationMaintainer();
    if (command == null
        || command.requestId() == null
        || command.fromCampusId() == null
        || command.toCampusId() == null)
      throw new IllegalArgumentException("需要请求身份与一对校区");
    if (command.fromCampusId().equals(command.toCampusId()))
      throw new IllegalArgumentException("同一校区无需配置通勤时间");
    var minutes = command.minutes() == null ? 0 : command.minutes();
    if (minutes < 0 || minutes > MAX_TRAVEL_MINUTES)
      throw new IllegalArgumentException("通勤分钟数须在 0–1440（一天）");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireOrganizationMaintainerInTransaction();
          var fromSchool = requireCampusOf(current, command.fromCampusId());
          var toSchool = requireCampusOf(current, command.toCampusId());
          if (!fromSchool.equals(toSchool))
            throw new IllegalArgumentException("两所校区不属于同一学校");
          schoolGuard.requireActive(fromSchool);
          var a = command.fromCampusId().compareTo(command.toCampusId()) < 0
              ? command.fromCampusId()
              : command.toCampusId();
          var b = a.equals(command.fromCampusId())
              ? command.toCampusId()
              : command.fromCampusId();
          sql.execute(
              "delete from organization.campus_distance where from_campus_id=? and to_campus_id=?",
              a,
              b);
          if (minutes > 0)
            sql.execute(
                "insert into organization.campus_distance"
                    + "(tenant_id,from_campus_id,to_campus_id,minutes) values (?,?,?,?)",
                actor.tenantId(),
                a,
                b,
                minutes);
          audit(
              actor,
              "CAMPUS_DISTANCE_UPDATE",
              command.fromCampusId(),
              fromSchool,
              null,
              "to=" + command.toCampusId() + " minutes=" + minutes);
          var name =
              sql.fetchOne(
                      "select name from organization.unit where id=?",
                      command.toCampusId())
                  .get("name", String.class);
          return new CampusDistance(command.toCampusId(), name, minutes);
        });
  }

  /** 校区所属学校；不可读或不存在时按调用方语义报错。 */
  private UUID requireCampusOf(Actor current, UUID campusId) {
    var row =
        sql.fetchOne(
            "select school_id from organization.unit where id=? and kind='CAMPUS'", campusId);
    if (row == null) throw new IllegalArgumentException("校区不存在");
    var schoolId = row.get("school_id", UUID.class);
    if (!current.schools().contains(schoolId))
      throw new AccessDeniedException("不在可写范围");
    return schoolId;
  }

  List<CampusDistance> distanceRows(UUID campusId, UUID schoolId) {
    return sql.fetch(
            "select u.id as campus_id,u.name as campus_name,"
                + " coalesce((select d.minutes from organization.campus_distance d"
                + " where (d.from_campus_id=? and d.to_campus_id=u.id)"
                + " or (d.from_campus_id=u.id and d.to_campus_id=?)),0) as minutes"
                + " from organization.unit u"
                + " where u.school_id=? and u.kind='CAMPUS' and u.id<>? order by u.name",
            campusId,
            campusId,
            schoolId,
            campusId)
        .map(
            row ->
                new CampusDistance(
                    row.get("campus_id", UUID.class),
                    row.get("campus_name", String.class),
                    row.get("minutes", Integer.class)));
  }

  static OrganizationUnit view(UnitRecord row) {
    return new OrganizationUnit(
        row.getId(),
        row.getSchoolId(),
        row.getKind(),
        row.getName(),
        row.getVersion(),
        row.getActive(),
        row.getShortName(),
        row.getAddress(),
        row.getPostalCode(),
        row.getBusRoutes(),
        row.getManagerName(),
        decimalText(row.getLongitude()),
        decimalText(row.getLatitude()),
        row.getSchoolLicenseNumber(),
        row.getCode(),
        row.getTaxpayerName(),
        row.getApprovalAuthority(),
        row.getRegistrationAuthority(),
        row.getPhone(),
        row.getFax(),
        dateText(row.getSchoolLicenseValidFrom()),
        dateText(row.getSchoolLicenseValidTo()),
        row.getIcpRecordNumber(),
        row.getUnifiedSocialCreditCode(),
        dateText(row.getBusinessLicenseValidFrom()),
        dateText(row.getBusinessLicenseValidTo()),
        row.getBusinessHours(),
        row.getDistrict(),
        row.getContractTemplateType(),
        row.getAreaGroupId());
  }

  private static String dateText(java.time.LocalDate value) {
    return value == null ? null : value.toString();
  }

  private static String decimalText(BigDecimal value) {
    return value == null ? null : value.toPlainString();
  }
}
