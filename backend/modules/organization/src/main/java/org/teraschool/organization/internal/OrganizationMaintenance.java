package org.teraschool.organization.internal;

import static org.teraschool.organization.internal.generated.tables.Unit.UNIT;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
public class OrganizationMaintenance implements OrganizationCommands, CampusLifecycle {
  private static final Pattern COORDINATE = Pattern.compile("[+-]?\\d{1,3}(?:\\.\\d{1,8})?");

  /** 校区展示色：旧库 H_Area.Color 是自由文本，这里统一要求 #RRGGBB，避免展示层各写一套解析。 */
  private static final Pattern DISPLAY_COLOR = Pattern.compile("#[0-9A-Fa-f]{6}");

  /** 通勤分钟上限：一天（1440）。旧系统的“超过一天”存 2000，这里不再保留特例。 */
  private static final int MAX_TRAVEL_MINUTES = 1440;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final org.teraschool.platform.api.BusinessAudit audit;
  private final SchoolWriteGuard schoolGuard;
  private final OrganizationStateChecks stateChecks;

  public OrganizationMaintenance(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      org.teraschool.platform.api.BusinessAudit audit,
      SchoolWriteGuard schoolGuard,
      OrganizationStateChecks stateChecks) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.audit = audit;
    this.schoolGuard = schoolGuard;
    this.stateChecks = stateChecks;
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
                  "select * from organization.creation_request where tenant_id=? and actor_id=? and"
                      + " request_id=?",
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
                  .where(
                      UNIT.ID
                          .eq(command.schoolId())
                          .and(UNIT.KIND.eq("SCHOOL"))
                          .and(UNIT.DELETED_AT.isNull()))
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
              "insert into"
                  + " organization.creation_request(tenant_id,actor_id,request_id,school_id,unit_id,kind,name)"
                  + " values (?,?,?,?,?,?,?)",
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
                  || command.contactPhone() != null
                  || command.managerEmployeeId() != null
                  || command.displayColor() != null
                  || command.isVirtual() != null
                  || Boolean.TRUE.equals(command.clearManagerEmployee());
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
          String nextCode = campusCode(command.code(), current.getCode());
          String nextPhone =
              profileValue(command.contactPhone(), current.getContactPhone(), 50, "联系电话");
          var longitude = coordinate(command.longitude(), current.getLongitude(), 180, "经度");
          var latitude = coordinate(command.latitude(), current.getLatitude(), 90, "纬度");
          if ((longitude == null) != (latitude == null))
            throw new IllegalArgumentException("请同时填写或清空经度和纬度");
          String taxpayer =
              profileValue(command.taxpayerName(), current.getTaxpayerName(), 50, "纳税人主体");
          String approval =
              profileValue(command.approvalAuthority(), current.getApprovalAuthority(), 50, "审批机关");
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
                  command.schoolLicenseValidTo(), current.getSchoolLicenseValidTo(), "办学许可证有效期结束");
          requirePeriod(licenseFrom, licenseTo, "办学许可证有效期");
          String icp =
              profileValue(command.icpRecordNumber(), current.getIcpRecordNumber(), 50, "ICP 备案号");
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
              contractTemplateType(
                  command.contractTemplateType(), current.getContractTemplateType());
          String displayColor = displayColor(command.displayColor(), current.getDisplayColor());
          // 虚拟标记只在校区上有意义，非校区传入任何值都会在 campusProfileSupplied 处被拒。
          boolean isVirtual =
              command.isVirtual() == null ? current.getIsVirtual() : command.isVirtual();
          UUID managerEmployee = current.getManagerEmployeeId();
          if (Boolean.TRUE.equals(command.clearManagerEmployee())) managerEmployee = null;
          if (command.managerEmployeeId() != null) {
            var employee =
                managerEmployee(
                    command.managerEmployeeId(), current.getSchoolId(), actor.tenantId());
            if (Boolean.FALSE.equals(employee.get("active", Boolean.class))
                && !command.managerEmployeeId().equals(current.getManagerEmployeeId()))
              throw new OrganizationConflict("CAMPUS_MANAGER_INACTIVE");
            managerEmployee = command.managerEmployeeId();
            // 关联员工时用员工当前姓名做快照；员工以后停用或改名，原姓名仍保留在这条快照里。
            managerName = employee.get("name", String.class);
          }
          try {
            var changed =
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
                    .set(UNIT.CODE, nextCode)
                    .set(UNIT.CONTACT_PHONE, nextPhone)
                    .set(UNIT.MANAGER_EMPLOYEE_ID, managerEmployee)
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
                    .set(UNIT.DISPLAY_COLOR, displayColor)
                    .set(UNIT.IS_VIRTUAL, isVirtual)
                    .set(UNIT.VERSION, UNIT.VERSION.plus(1L))
                    .where(UNIT.ID.eq(id).and(UNIT.VERSION.eq(command.expectedVersion())))
                    .returning()
                    .fetchOne();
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
            return viewWithManager(changed);
          } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            if (Objects.toString(duplicate.getMessage(), "").contains("unit_campus_code"))
              throw new OrganizationConflict("CAMPUS_CODE_EXISTS");
            throw duplicate;
          }
        });
  }

  /** 校区编号：可空，非空时只允许数字字母，长度不超过 20 位（旧系统同规则）。 */
  private static String campusCode(String incoming, String current) {
    String value = profileValue(incoming, current, 20, "编号");
    if (value != null && !value.matches("[A-Za-z0-9]{1,20}"))
      throw new IllegalArgumentException("编号由数字和字母组成，长度不能超过20位");
    return value;
  }

  /** 校区展示色：空串清空，非空必须是 #RRGGBB，避免库里出现无法渲染的颜色值。 */
  private static String displayColor(String incoming, String current) {
    String value = profileValue(incoming, current, 20, "展示色");
    if (value != null && !DISPLAY_COLOR.matcher(value).matches())
      throw new IllegalArgumentException("展示色须为 #RRGGBB 形式");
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

  @Override
  public CampusBlockers campusBlockers(UUID id) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null) throw new IllegalArgumentException("需要校区身份");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireOrganizationMaintainerInTransaction();
          var campus = campusRow(id, current);
          return new CampusBlockers(stateChecks.blockers(campus.get("school_id", UUID.class), id));
        });
  }

  @Override
  public OrganizationUnit updateCampusStatus(UUID id, UpdateCampusStatus input) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.active() == null) throw new IllegalArgumentException("需要校区版本和状态");
    return tx.execute(
        actor.tenantId(), () -> updateCampusStatusInTransaction(actor.tenantId(), id, input));
  }

  /** 已开启租户事务并取得机构锁的单校区切换；批量逐项复用它，成功结果和状态在同一事务提交。 */
  private OrganizationUnit updateCampusStatusInTransaction(
      UUID tenantId, UUID id, UpdateCampusStatus input) {
    schoolGuard.lock(tenantId);
    var current = actors.requireOrganizationMaintainerInTransaction();
    return updateCampusStatusLocked(current, id, input);
  }

  /** 调用方已取得机构写锁并在同一事务内复权；本方法只做目标校区复查和状态写入。 */
  private OrganizationUnit updateCampusStatusLocked(
      Actor current, UUID id, UpdateCampusStatus input) {
    var row = campusRowForUpdate(id, current);
    var schoolId = row.get("school_id", UUID.class);
    requireSchool(current, schoolId);
    schoolGuard.requireActive(schoolId);
    long version = row.get("version", Long.class);
    if (version != input.expectedVersion()) throw new OrganizationConflict("VERSION_CONFLICT");
    boolean active = Boolean.TRUE.equals(row.getActive());
    if (active == input.active()) return viewWithManager(row);
    if (!input.active()) {
      var blockers = stateChecks.blockers(schoolId, id);
      if (!blockers.isEmpty()) throw new OrganizationBlocked("CAMPUS_HAS_BLOCKERS", blockers);
    }
    sql.execute(
        "update organization.unit set active=?,version=version+1 where id=? and version=? and"
            + " kind='CAMPUS'",
        input.active(),
        id,
        version);
    var changed = campusRowForUpdate(id, current);
    audit.append(
        current.tenantId(),
        current.accountId(),
        input.active() ? "CAMPUS_ACTIVATED" : "CAMPUS_DEACTIVATED",
        id,
        schoolId,
        row.get("name", String.class),
        changed.get("name", String.class),
        statusJson(row),
        statusJson(changed));
    sql.execute(
        "insert into"
            + " audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id)"
            + " values (?,?,?,?,'CAMPUS',?,?::jsonb,?::jsonb,?)",
        current.tenantId(),
        current.accountId(),
        schoolId,
        id,
        input.active() ? "ACTIVATE" : "DEACTIVATE",
        statusJson(row),
        statusJson(changed),
        org.teraschool.platform.api.RequestTrace.id());
    return viewWithManager(changed);
  }

  @Override
  public BatchResult batchStatus(BatchRequest input) {
    var actor = actors.requireOrganizationMaintainer();
    if (input == null
        || input.requestId() == null
        || input.targetActive() == null
        || input.expectedCount() == null
        || input.expectedCount() < 0) throw new IllegalArgumentException("需要请求身份、目标状态和确认数量");
    String mode = Objects.toString(input.mode(), "").strip().toUpperCase(java.util.Locale.ROOT);
    validateBatchScope(input, mode);
    var groupFilter = batchGroupFilter(input, mode);
    String fingerprint = batchFingerprint(input, mode, groupFilter);
    var state =
        tx.execute(
            actor.tenantId(),
            () -> {
              var verified = actors.requireOrganizationMaintainerInTransaction();
              // 同一租户+账号+请求号串行；跨进程重试也只解析一次范围。
              var key =
                  "campus-batch:"
                      + verified.tenantId()
                      + ":"
                      + verified.accountId()
                      + ":"
                      + input.requestId();
              sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", key);
              var previous =
                  sql.fetchOne(
                      "select fingerprint,scope_ids,scope_label from"
                          + " organization.campus_batch_request where tenant_id=? and actor_id=?"
                          + " and request_id=?",
                      verified.tenantId(),
                      verified.accountId(),
                      input.requestId());
              if (previous != null) {
                if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                  throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
                var ids = uuidList(previous, "scope_ids");
                // 读取历史结果同样复权：当前仍须可维护原范围内的全部学校。
                requireBatchScope(verified, ids);
                return new BatchState(
                    ids,
                    previous.get("scope_label", String.class),
                    completedItems(verified.tenantId(), verified.accountId(), input.requestId()));
              }
              var scope = resolveBatchScope(verified, input, mode, groupFilter);
              if (scope.ids().size() != input.expectedCount())
                throw new OrganizationConflict("SCOPE_CHANGED");
              sql.execute(
                  "insert into organization.campus_batch_request"
                      + "(tenant_id,actor_id,request_id,fingerprint,mode,target_active,scope_ids,scope_label)"
                      + " values (?,?,?,?,?,?,?::uuid[],?)",
                  verified.tenantId(),
                  verified.accountId(),
                  input.requestId(),
                  fingerprint,
                  mode,
                  input.targetActive(),
                  uuidArray(scope.ids()),
                  scope.label());
              return new BatchState(scope.ids(), scope.label(), Map.of());
            });
    var items = new java.util.ArrayList<CampusItem>();
    for (var id : state.ids()) {
      var completed = state.completed().get(id);
      if (completed != null) {
        items.add(completed);
        continue;
      }
      try {
        var version =
            tx.execute(
                actor.tenantId(),
                () -> {
                  var row =
                      sql.fetchOne(
                          "select version from organization.unit where id=? and kind='CAMPUS'", id);
                  if (row == null) throw new AccessDeniedException("校区不可访问");
                  return row.get("version", Long.class);
                });
        // 成功状态、逐项结果和成功记录同事务提交；中途失败时该项整体回滚，后续重试只续办未成功项。
        // 机构锁内必须重新读成功记录：另一执行可能在本请求读取初始快照后才提交该项，不能因内存快照陈旧
        // 而在别人恢复校区后再次停用，破坏“已成功结果不再写”的幂等不变量。
        var result =
            tx.execute(
                actor.tenantId(),
                () -> {
                  schoolGuard.lock(actor.tenantId());
                  var current = actors.requireOrganizationMaintainerInTransaction();
                  var stored = storedItemInTransaction(current, input.requestId(), id);
                  if (stored != null) return stored;
                  var updated =
                      updateCampusStatusLocked(
                          current, id, new UpdateCampusStatus(version, input.targetActive()));
                  sql.execute(
                      "insert into organization.campus_batch_item"
                          + "(tenant_id,actor_id,request_id,campus_id,version,active)"
                          + " values (?,?,?,?,?,?) on conflict do nothing",
                      current.tenantId(),
                      current.accountId(),
                      input.requestId(),
                      id,
                      updated.version(),
                      updated.active());
                  return new CampusItem(
                      id, true, null, updated.version(), updated.active(), List.of());
                });
        items.add(result);
      } catch (OrganizationBlocked blocked) {
        items.add(
            new CampusItem(
                id, false, blocked.code(), null, !input.targetActive(), blocked.blockers()));
      } catch (OrganizationConflict conflict) {
        // 并发重放时另一请求可能已提交该项；返回已记录的成功结果，不把重复当成业务失败。
        // 读历史结果同样要重新取得机构锁并复权，撤权后不能凭旧请求号读取。
        CampusItem stored;
        try {
          stored = storedItemAfterReauthorization(actor, input.requestId(), id);
        } catch (AccessDeniedException denied) {
          items.add(
              new CampusItem(id, false, "ACCESS_DENIED", null, !input.targetActive(), List.of()));
          continue;
        }
        if (stored != null) items.add(stored);
        else
          items.add(
              new CampusItem(id, false, conflict.code(), null, !input.targetActive(), List.of()));
      } catch (AccessDeniedException denied) {
        items.add(
            new CampusItem(id, false, "ACCESS_DENIED", null, !input.targetActive(), List.of()));
      } catch (IllegalArgumentException invalid) {
        items.add(
            new CampusItem(id, false, "INVALID_INPUT", null, !input.targetActive(), List.of()));
      }
    }
    int succeeded = (int) items.stream().filter(CampusItem::ok).count();
    return new BatchResult(
        state.ids().size(), succeeded, items.size() - succeeded, state.label(), items);
  }

  private void validateBatchScope(BatchRequest input, String mode) {
    // SELECTED 的 campusIds 是操作范围；FILTERED 也允许携带确认框里显示的行，作为服务端复核成员集合的
    // 预期值。无论哪种模式都先拒绝空元素，避免后续排序/数组绑定把直接请求变成 500。
    if (input.campusIds() != null) {
      if (input.campusIds().size() > 500) throw new IllegalArgumentException("校区范围超过 500 个");
      if (input.campusIds().stream().anyMatch(Objects::isNull))
        throw new IllegalArgumentException("校区不能为空");
      if (new HashSet<>(input.campusIds()).size() != input.campusIds().size())
        throw new IllegalArgumentException("校区重复");
    }
    if ("SELECTED".equals(mode)) {
      if (input.campusIds() == null || input.campusIds().isEmpty())
        throw new IllegalArgumentException("请选择 1–500 个校区");
      return;
    }
    if (!"FILTERED".equals(mode)) throw new IllegalArgumentException("批量范围只能为所选或当前筛选");
    // 仅比较数量无法发现“同数量换成员”；当前筛选批量必须带上确认框显示的成员，服务端据此复核集合。
    if (input.campusIds() == null) throw new IllegalArgumentException("当前筛选批量需要确认范围成员");
    if (input.search() != null && input.search().strip().length() > 100)
      throw new IllegalArgumentException("检索条件过长");
  }

  /**
   * 解析 FILTERED 的可选分组条件。
   *
   * <p>只在当前筛选模式下允许分组条件；未指定分组时返回 null，后续指纹保持 V125 的旧摘要，已持久化的旧请求重放 不会因新增字段被误判为换参。campusGroupId 与
   * ungrouped 同时出现视为无效，不能猜一个范围。
   */
  private static GroupFilter batchGroupFilter(BatchRequest input, String mode) {
    boolean hasGroup = input.campusGroupId() != null;
    boolean ungrouped = Boolean.TRUE.equals(input.ungrouped());
    if (!"FILTERED".equals(mode)) {
      if (hasGroup || ungrouped) throw new IllegalArgumentException("按所选批量不能同时指定分组筛选");
      return null;
    }
    if (hasGroup && ungrouped) throw new IllegalArgumentException("分组与未分组筛选不能同时指定");
    if (hasGroup) return new GroupFilter(input.campusGroupId(), false);
    if (ungrouped) return new GroupFilter(null, true);
    return null;
  }

  private BatchScope resolveBatchScope(
      Actor verified, BatchRequest input, String mode, GroupFilter groupFilter) {
    if ("SELECTED".equals(mode)) {
      var unique = new HashSet<>(input.campusIds());
      var marks = String.join(",", java.util.Collections.nCopies(unique.size(), "?"));
      var args = new java.util.ArrayList<Object>(unique);
      args.addAll(verified.schools());
      var ids =
          sql.fetch(
                  "select id from organization.unit where kind='CAMPUS' and id in ("
                      + marks
                      + ") and school_id in ("
                      + String.join(
                          ",", java.util.Collections.nCopies(verified.schools().size(), "?"))
                      + ") order by name,id",
                  args.toArray())
              .map(row -> row.get("id", UUID.class));
      if (ids.size() != unique.size()) throw new AccessDeniedException("校区不可访问");
      return new BatchScope(ids, "所选 " + ids.size() + " 个校区");
    }
    if (input.schoolId() == null || !verified.schools().contains(input.schoolId()))
      throw new AccessDeniedException("学校不可访问");
    if (groupFilter != null && groupFilter.id() != null) {
      // 分组必须属于本次筛选的学校；不能拿他校分组探测或借筛选跨校操作。
      var group =
          sql.fetchOne(
              "select id from organization.campus_group where id=? and school_id=?",
              groupFilter.id(),
              input.schoolId());
      if (group == null) throw new AccessDeniedException("分组不可访问");
    }
    String search = input.search() == null ? "" : input.search().strip();
    var args = new java.util.ArrayList<Object>();
    args.add(input.schoolId());
    StringBuilder where = new StringBuilder(" where kind='CAMPUS' and school_id=?");
    if (groupFilter != null) {
      if (groupFilter.id() != null) {
        where.append(" and group_id=?");
        args.add(groupFilter.id());
      } else {
        where.append(" and group_id is null");
      }
    }
    if (!search.isEmpty()) {
      // 与页面同一口径：名称或编码的字面子串，均不区分大小写；转义 % _ ! 防止用户输入变成通配符。
      where.append(" and (name ilike ? escape '!' or code ilike ? escape '!')");
      String pattern = likeContains(search);
      args.add(pattern);
      args.add(pattern);
    }
    if (input.currentActive() != null) {
      where.append(" and active=?");
      args.add(input.currentActive());
    }
    args.add(501);
    var ids =
        sql.fetch(
                "select id from organization.unit" + where + " order by name,id limit ?",
                args.toArray())
            .map(row -> row.get("id", UUID.class));
    if (ids.size() > 500) throw new OrganizationConflict("BATCH_TOO_LARGE");
    // 数量只能发现“范围大小变了”；同数量换成员时仍必须拒绝，不能用数量相等掩盖操作错校区。
    var expected = new HashSet<>(input.campusIds());
    if (expected.size() != ids.size() || !expected.containsAll(ids))
      throw new OrganizationConflict("SCOPE_CHANGED");
    return new BatchScope(ids, "当前筛选 " + ids.size() + " 个校区");
  }

  private static String likeContains(String search) {
    return "%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  private void requireBatchScope(Actor verified, List<UUID> ids) {
    if (ids.isEmpty()) return;
    String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    var rows =
        sql.fetch(
            "select id,school_id from organization.unit where kind='CAMPUS' and id in ("
                + marks
                + ")",
            ids.toArray());
    if (rows.size() != ids.size()) throw new AccessDeniedException("校区不可访问");
    for (var row : rows)
      if (!verified.schools().contains(row.get("school_id", UUID.class)))
        throw new AccessDeniedException("校区不可访问");
  }

  private Map<UUID, CampusItem> completedItems(UUID tenantId, UUID actorId, UUID requestId) {
    var result = new LinkedHashMap<UUID, CampusItem>();
    sql.fetch(
            "select campus_id,version,active from organization.campus_batch_item"
                + " where tenant_id=? and actor_id=? and request_id=?",
            tenantId,
            actorId,
            requestId)
        .forEach(
            row -> {
              UUID campusId = row.get("campus_id", UUID.class);
              result.put(
                  campusId,
                  new CampusItem(
                      campusId,
                      true,
                      null,
                      row.get("version", Long.class),
                      row.get("active", Boolean.class),
                      List.of()));
            });
    return result;
  }

  /**
   * 在已持有机构锁的事务中读取同一请求的历史成功项。
   *
   * <p>只有当前账号仍可维护该校区所属学校时才返回；历史结果不能绕过撤权。调用方负责先取得机构写锁并复权。
   */
  private CampusItem storedItemInTransaction(Actor current, UUID requestId, UUID campusId) {
    var row =
        sql.fetchOne(
            "select version,active from organization.campus_batch_item"
                + " where tenant_id=? and actor_id=? and request_id=? and campus_id=?",
            current.tenantId(),
            current.accountId(),
            requestId,
            campusId);
    if (row == null) return null;
    // 复核当前校区归属学校；校区不可见时按拒绝处理，不返回历史记录。
    campusRow(campusId, current);
    return new CampusItem(
        campusId,
        true,
        null,
        row.get("version", Long.class),
        row.get("active", Boolean.class),
        List.of());
  }

  /** 冲突回退路径：重新开事务、取得机构锁并复权后，再判断另一执行是否已记录成功。 */
  private CampusItem storedItemAfterReauthorization(Actor actor, UUID requestId, UUID campusId) {
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          return storedItemInTransaction(current, requestId, campusId);
        });
  }

  /**
   * 批量请求参数指纹。
   *
   * <p>V125 已持久化的无分组请求必须保持原摘要，因此分组条件只在有效指定时追加规范化后缀，不改变旧字段顺序和格式。
   */
  private static String batchFingerprint(BatchRequest input, String mode, GroupFilter groupFilter) {
    var ids =
        input.campusIds() == null ? List.<UUID>of() : input.campusIds().stream().sorted().toList();
    String canonical =
        "mode="
            + mode
            + "\ncampusIds="
            + ids
            + "\nschoolId="
            + input.schoolId()
            + "\nsearch="
            + (input.search() == null ? "" : input.search().strip())
            + "\ncurrentActive="
            + input.currentActive()
            + "\ntargetActive="
            + input.targetActive()
            + "\nexpectedCount="
            + input.expectedCount()
            + (groupFilter == null
                ? ""
                : "\ncampusGroupId="
                    + (groupFilter.id() == null ? "" : groupFilter.id())
                    + "\nungrouped="
                    + groupFilter.ungrouped());
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  private static String uuidArray(List<UUID> ids) {
    return ids.stream()
        .map(UUID::toString)
        .collect(java.util.stream.Collectors.joining(",", "{", "}"));
  }

  private static List<UUID> uuidList(org.jooq.Record row, String column) {
    Object value = row.get(column);
    if (value instanceof UUID[] array) return List.of(array);
    if (value instanceof java.sql.Array array) {
      try {
        Object raw = array.getArray();
        if (raw instanceof UUID[] ids) return List.of(ids);
      } catch (java.sql.SQLException error) {
        throw new IllegalStateException("无法读取批量请求范围", error);
      }
    }
    // 兼容驱动以 PostgreSQL 数组字面量返回的情况；UUID 内不含逗号或花括号。
    String text = Objects.toString(value, "").strip();
    if (text.startsWith("{") && text.endsWith("}")) {
      text = text.substring(1, text.length() - 1);
      if (text.isBlank()) return List.of();
      return java.util.Arrays.stream(text.split(",")).map(UUID::fromString).toList();
    }
    throw new IllegalStateException("批量请求范围格式无效");
  }

  private record BatchState(List<UUID> ids, String label, Map<UUID, CampusItem> completed) {}

  private record BatchScope(List<UUID> ids, String label) {}

  /** 已规范化的分组筛选：id 为空且 ungrouped=true 表示未分组。 */
  private record GroupFilter(UUID id, boolean ungrouped) {}

  private UnitRecord campusRow(UUID id, Actor actor) {
    var row = sql.selectFrom(UNIT).where(UNIT.ID.eq(id).and(UNIT.KIND.eq("CAMPUS"))).fetchOne();
    if (row == null || !actor.schools().contains(row.getSchoolId()))
      throw new AccessDeniedException("校区不可访问");
    return row;
  }

  private UnitRecord campusRowForUpdate(UUID id, Actor actor) {
    var row =
        sql.selectFrom(UNIT)
            .where(UNIT.ID.eq(id).and(UNIT.KIND.eq("CAMPUS")))
            .forUpdate()
            .fetchOne();
    if (row == null || !actor.schools().contains(row.getSchoolId()))
      throw new AccessDeniedException("校区不可访问");
    return row;
  }

  private org.jooq.Record managerEmployee(UUID id, UUID schoolId, UUID tenantId) {
    // 员工归属不变；目标校只有在存在明确共享关系时才能选择该员工。
    var row =
        sql.fetchOne(
            "select e.id,e.name,e.active,e.school_id from organization.employee e"
                + " where e.id=? and e.tenant_id=? for key share",
            id,
            tenantId);
    if (row == null || !schoolId.equals(row.get("school_id", UUID.class))) {
      if (row == null
          || !sql.fetchExists(
              sql.selectOne()
                  .from("organization.employee_school_share")
                  .where(
                      "tenant_id=? and employee_id=? and target_school_id=?",
                      tenantId,
                      id,
                      schoolId))) throw new OrganizationConflict("CAMPUS_MANAGER_NOT_IN_SCHOOL");
    }
    return row;
  }

  private static String statusJson(org.jooq.Record row) {
    return tools.jackson.databind.json.JsonMapper.builder()
        .build()
        .writeValueAsString(
            java.util.Map.of(
                "active", row.get("active", Boolean.class),
                "version", row.get("version", Long.class)));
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
    var fields = new java.util.LinkedHashMap<String, Object>();
    fields.put("shortName", row.getShortName());
    fields.put("address", row.getAddress());
    fields.put("postalCode", row.getPostalCode());
    fields.put("busRoutes", row.getBusRoutes());
    fields.put("managerName", row.getManagerName());
    fields.put(
        "managerEmployeeId",
        row.getManagerEmployeeId() == null ? null : row.getManagerEmployeeId().toString());
    fields.put("longitude", decimalText(row.getLongitude()));
    fields.put("latitude", decimalText(row.getLatitude()));
    fields.put("schoolLicenseNumber", row.getSchoolLicenseNumber());
    fields.put("code", row.getCode());
    fields.put("taxpayerName", row.getTaxpayerName());
    fields.put("approvalAuthority", row.getApprovalAuthority());
    fields.put("registrationAuthority", row.getRegistrationAuthority());
    fields.put("phone", row.getPhone());
    fields.put("fax", row.getFax());
    fields.put(
        "schoolLicenseValidFrom",
        row.getSchoolLicenseValidFrom() == null
            ? null
            : row.getSchoolLicenseValidFrom().toString());
    fields.put(
        "schoolLicenseValidTo",
        row.getSchoolLicenseValidTo() == null ? null : row.getSchoolLicenseValidTo().toString());
    fields.put("icpRecordNumber", row.getIcpRecordNumber());
    fields.put("unifiedSocialCreditCode", row.getUnifiedSocialCreditCode());
    fields.put(
        "businessLicenseValidFrom",
        row.getBusinessLicenseValidFrom() == null
            ? null
            : row.getBusinessLicenseValidFrom().toString());
    fields.put(
        "businessLicenseValidTo",
        row.getBusinessLicenseValidTo() == null
            ? null
            : row.getBusinessLicenseValidTo().toString());
    fields.put("businessHours", row.getBusinessHours());
    fields.put("district", row.getDistrict());
    fields.put("contractTemplateType", row.getContractTemplateType());
    fields.put("contactPhone", row.getContactPhone());
    fields.put("displayColor", row.getDisplayColor());
    fields.put("isVirtual", row.getIsVirtual());
    StringBuilder json = new StringBuilder("{");
    fields.forEach(
        (key, value) -> {
          if (json.length() > 1) json.append(',');
          json.append(OrganizationMaintenance.json(key))
              .append(':')
              .append(
                  value instanceof Boolean flag
                      ? flag.toString()
                      : OrganizationMaintenance.json((String) value));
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
        || command.toCampusId() == null) throw new IllegalArgumentException("需要请求身份与一对校区");
    if (command.fromCampusId().equals(command.toCampusId()))
      throw new IllegalArgumentException("同一校区无需配置通勤时间");
    var minutes = command.minutes() == null ? 0 : command.minutes();
    if (minutes < 0 || minutes > MAX_TRAVEL_MINUTES)
      throw new IllegalArgumentException("通勤分钟数须在 0–1440（一天）");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          var fromSchool = requireCampusOf(current, command.fromCampusId());
          var toSchool = requireCampusOf(current, command.toCampusId());
          schoolGuard.requireActive(fromSchool);
          schoolGuard.requireActive(toSchool);
          var a =
              command.fromCampusId().compareTo(command.toCampusId()) < 0
                  ? command.fromCampusId()
                  : command.toCampusId();
          var b = a.equals(command.fromCampusId()) ? command.toCampusId() : command.fromCampusId();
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
              sql.fetchOne("select name from organization.unit where id=?", command.toCampusId())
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
    if (!current.schools().contains(schoolId)) throw new AccessDeniedException("不在可写范围");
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
        row.getContactPhone(),
        row.getManagerEmployeeId(),
        null,
        row.getParentId(),
        row.getDisplayColor(),
        row.getIsVirtual());
  }

  private static String dateText(java.time.LocalDate value) {
    return value == null ? null : value.toString();
  }

  /** 单个校区返回时补当前关联员工姓名；员工停用后仍返回姓名，快照 manager_name 不丢。 */
  private OrganizationUnit viewWithManager(UnitRecord row) {
    String managerName = null;
    if (row.getManagerEmployeeId() != null) {
      var employee =
          sql.fetchOne(
              "select name from organization.employee where id=? and school_id=?",
              row.getManagerEmployeeId(),
              row.getSchoolId());
      managerName = employee == null ? null : employee.get("name", String.class);
    }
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
        row.getContactPhone(),
        row.getManagerEmployeeId(),
        managerName,
        row.getParentId(),
        row.getDisplayColor(),
        row.getIsVirtual());
  }

  private static String decimalText(BigDecimal value) {
    return value == null ? null : value.toPlainString();
  }
}
