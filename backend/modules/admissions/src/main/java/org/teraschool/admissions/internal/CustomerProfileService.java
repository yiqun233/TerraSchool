package org.teraschool.admissions.internal;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.CustomerConflict;
import org.teraschool.admissions.api.CustomerProfileView;
import org.teraschool.admissions.api.CustomerProfiles;
import org.teraschool.admissions.api.DictionaryOption;
import org.teraschool.admissions.api.UpdateCustomerProfile;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/** 客户类型与签约/在读状态；类型与未签约原因取自学校级业务字典。 */
@Service
class CustomerProfileService implements CustomerProfiles {
  private static final String ROW_SELECT =
      "select customer.id,customer.school_id,customer.version,customer.customer_type_code,"
          + "(select d.label from organization.dictionary_item d"
          + " where d.tenant_id=customer.tenant_id and d.dictionary_code='CUSTOMER_TYPE'"
          + " and d.item_code=customer.customer_type_code"
          + " and (d.school_id=customer.school_id or d.school_id is null)"
          + " order by d.school_id nulls last limit 1) as customer_type_label,"
          + "customer.student_status,customer.no_sign_reason_code,"
          + "(select d.label from organization.dictionary_item d"
          + " where d.tenant_id=customer.tenant_id and d.dictionary_code='CUSTOMER_NO_SIGN_REASON'"
          + " and d.item_code=customer.no_sign_reason_code"
          + " and (d.school_id=customer.school_id or d.school_id is null)"
          + " order by d.school_id nulls last limit 1) as no_sign_reason_label,"
          + "customer.student_status_changed_at,customer.student_status_changed_by,"
          + "(select a.login from identity.account a"
          + " where a.id=customer.student_status_changed_by) as changed_by_name "
          + "from admissions.customer customer where customer.id=? and customer.merged_into_id is null";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  CustomerProfileService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public CustomerProfileView profile(UUID customerId, UUID schoolId) {
    if (customerId == null || schoolId == null) throw new IllegalArgumentException("缺少客户或学校");
    var scope = actors.requireResourceScope("CUSTOMER");
    return tx.execute(
        scope.tenantId(),
        () -> {
          schools.lockTenant(scope.tenantId());
          var verified = actors.requireResourceScopeInTransaction("CUSTOMER");
          var row = sql.fetchOne(ROW_SELECT, customerId);
          if (row == null) throw new AccessDeniedException("客户不存在或无权访问");
          var customerSchoolId = row.get("school_id", UUID.class);
          if (!schoolId.equals(customerSchoolId)
              || !verified.readableSchoolIds().contains(customerSchoolId))
            throw new AccessDeniedException("客户不存在或无权访问");
          return view(row, scope.tenantId(), customerSchoolId);
        });
  }

  @Override
  public CustomerProfileView updateProfile(UUID customerId, UpdateCustomerProfile command) {
    if (customerId == null || command == null) throw new IllegalArgumentException("缺少客户或修改内容");
    var actor = actors.requireAction("CUSTOMER_MAINTAIN");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schools.lockTenant(actor.tenantId());
          var verified = actors.requireActionInTransaction("CUSTOMER_MAINTAIN");
          var row = sql.fetchOne(ROW_SELECT + " for update", customerId);
          if (row == null) throw new AccessDeniedException("客户不存在或无权访问");
          var schoolId = row.get("school_id", UUID.class);
          if (!verified.schools().contains(schoolId)) throw new AccessDeniedException("客户不存在或无权访问");
          schools.require(schoolId).active();
          var version = row.get("version", Long.class);
          if (version == null) throw new IllegalStateException("客户版本缺失");
          if (version != command.expectedVersion()) throw new CustomerConflict("VERSION_CONFLICT");
          var currentStatus = row.get("student_status", Integer.class);
          if (currentStatus == null) currentStatus = 0;
          var status = command.studentStatus() == null ? currentStatus : command.studentStatus();
          if (status < 0 || status > 5) throw new IllegalArgumentException("签约状态无效");
          var typeCode = trimToNull(command.customerTypeCode());
          var types = options(actor.tenantId(), schoolId, "CUSTOMER_TYPE");
          if (typeCode != null
              && types.stream().noneMatch(option -> option.code().equals(typeCode)))
            throw new CustomerConflict("CUSTOMER_TYPE_INVALID");
          var reasons = options(actor.tenantId(), schoolId, "CUSTOMER_NO_SIGN_REASON");
          String reasonCode = null;
          if (status == 0) {
            reasonCode = trimToNull(command.noSignReasonCode());
            if (reasonCode == null) throw new CustomerConflict("NO_SIGN_REASON_REQUIRED");
            var required = reasonCode;
            if (reasons.stream().noneMatch(option -> option.code().equals(required)))
              throw new CustomerConflict("NO_SIGN_REASON_INVALID");
          }
          var changed =
              sql.execute(
                  "update admissions.customer customer set customer_type_code=?,student_status=?,"
                      + "no_sign_reason_code=?,"
                      + "student_status_changed_at=case when customer.student_status<>? then CURRENT_TIMESTAMP else customer.student_status_changed_at end,"
                      + "student_status_changed_by=case when customer.student_status<>? then ? else customer.student_status_changed_by end,"
                      + "version=version+1 where customer.id=? and customer.version=?",
                  typeCode,
                  status,
                  reasonCode,
                  status,
                  status,
                  verified.accountId(),
                  customerId,
                  version);
          if (changed != 1) throw new CustomerConflict("VERSION_CONFLICT");
          var change =
              AuditChangeJson.create()
                  .field(
                      "customer_type_code", row.get("customer_type_code", String.class), typeCode)
                  .field("student_status", currentStatus, status)
                  .field(
                      "no_sign_reason_code",
                      row.get("no_sign_reason_code", String.class),
                      reasonCode)
                  .json();
          sql.execute(
              "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,action,detail,change_detail,trace_id)"
                  + " values (?,?,?,?,'PROFILE_UPDATED',?,cast(? as jsonb),?)",
              actor.tenantId(),
              verified.accountId(),
              schoolId,
              customerId,
              trimDetail(command.reason()),
              change,
              RequestTrace.id());
          var fresh = sql.fetchOne(ROW_SELECT, customerId);
          return view(fresh, schoolId, types, reasons);
        });
  }

  private CustomerProfileView view(Record row, UUID tenantId, UUID schoolId) {
    return view(
        row,
        schoolId,
        options(tenantId, schoolId, "CUSTOMER_TYPE"),
        options(tenantId, schoolId, "CUSTOMER_NO_SIGN_REASON"));
  }

  private CustomerProfileView view(
      Record row, UUID schoolId, List<DictionaryOption> types, List<DictionaryOption> reasons) {
    var status = row.get("student_status", Integer.class);
    if (status == null) status = 0;
    var changedAt = row.get("student_status_changed_at", OffsetDateTime.class);
    return new CustomerProfileView(
        row.get("id", UUID.class),
        row.get("version", Long.class),
        row.get("customer_type_code", String.class),
        row.get("customer_type_label", String.class),
        status,
        CustomerStudentStatuses.label(status),
        row.get("no_sign_reason_code", String.class),
        row.get("no_sign_reason_label", String.class),
        changedAt == null ? null : changedAt.toInstant(),
        row.get("student_status_changed_by", UUID.class),
        row.get("changed_by_name", String.class),
        types,
        reasons,
        CustomerStudentStatuses.options());
  }

  /** 学校级字典行覆盖同编码租户默认行，顺序沿用字典排序。 */
  private List<DictionaryOption> options(UUID tenantId, UUID schoolId, String dictionaryCode) {
    var rows =
        sql.fetch(
            "select d.school_id,d.item_code,d.label from organization.dictionary_item d"
                + " where d.tenant_id=? and d.dictionary_code=? and d.active"
                + " and (d.school_id=? or d.school_id is null)"
                + " order by d.sort_order,d.item_code,d.school_id nulls last",
            tenantId,
            dictionaryCode,
            schoolId);
    var merged = new LinkedHashMap<String, DictionaryOption>();
    for (var row : rows) {
      var option =
          new DictionaryOption(row.get("item_code", String.class), row.get("label", String.class));
      if (row.get("school_id", UUID.class) != null) merged.put(option.code(), option);
      else merged.putIfAbsent(option.code(), option);
    }
    return new ArrayList<>(merged.values());
  }

  private static String trimToNull(String value) {
    if (value == null) return null;
    var trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  private static String trimDetail(String value) {
    var trimmed = trimToNull(value);
    if (trimmed == null) return null;
    return trimmed.length() <= 300 ? trimmed : trimmed.substring(0, 300);
  }
}
