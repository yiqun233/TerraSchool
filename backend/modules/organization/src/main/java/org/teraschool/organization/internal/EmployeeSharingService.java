package org.teraschool.organization.internal;

import static org.teraschool.organization.api.EmployeeSharing.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.EmployeeShareReferenceCheck;
import org.teraschool.organization.api.EmployeeSharing;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/** 跨校共享只开放业务关联身份；员工归属、人事资料和账号权限仍分别由原模块管理。 */
@Service
public class EmployeeSharingService implements EmployeeSharing {
  private static final int MAX_EMPLOYEES = 100;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolWriteGuard schoolGuard;
  private final List<EmployeeShareReferenceCheck> referenceChecks;
  private final EmployeeDepartmentAccess employeeDepartmentAccess;

  public EmployeeSharingService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      List<EmployeeShareReferenceCheck> referenceChecks,
      EmployeeDepartmentAccess employeeDepartmentAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.referenceChecks = List.copyOf(referenceChecks);
    this.employeeDepartmentAccess = employeeDepartmentAccess;
  }

  @Override
  public List<EmployeeShareTarget> targetSchools(UUID sourceSchoolId) {
    if (sourceSchoolId == null) throw new IllegalArgumentException("需要员工归属学校");
    var actor = actors.requireResource("EMPLOYEE", true);
    requireSchoolAccess(actor, sourceSchoolId);
    return tx.execute(
        actor.tenantId(),
        () -> {
          if (!actors
              .requireResourceInTransaction("EMPLOYEE", true)
              .schools()
              .contains(sourceSchoolId)) throw new AccessDeniedException("员工学校不可维护");
          return sql.fetch(
                  "select id,name,active from organization.unit where tenant_id=? and kind='SCHOOL' "
                      + "and deleted_at is null"
                      + " and id in ("
                      + markers(
                          actor.schools().stream()
                              .filter(id -> !id.equals(sourceSchoolId))
                              .toList())
                      + ") order by name,id",
                  concat(
                      actor.tenantId(),
                      actor.schools().stream().filter(id -> !id.equals(sourceSchoolId)).toList()))
              .map(
                  row ->
                      new EmployeeShareTarget(
                          row.get("id", UUID.class),
                          row.get("name", String.class),
                          Boolean.TRUE.equals(row.get("active", Boolean.class))));
        });
  }

  @Override
  public EmployeeShares shares(UUID employeeId) {
    if (employeeId == null) throw new IllegalArgumentException("需要员工");
    var actor = actors.requireResource("EMPLOYEE", true);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("EMPLOYEE", true);
          var employee = employee(employeeId, false);
          if (employee == null) throw new AccessDeniedException("员工不可访问");
          employeeDepartmentAccess.requireInTransaction(employeeId, true);
          UUID sourceSchool = employee.get("school_id", UUID.class);
          requireSchoolAccess(current, sourceSchool);
          var rows =
              sql.fetch(
                  "select s.target_school_id,u.name,s.created_at from organization.employee_school_share s"
                      + " join organization.unit u on u.tenant_id=s.tenant_id and u.id=s.target_school_id"
                      + " where s.tenant_id=? and s.employee_id=? and s.owner_school_id=?"
                      + " and s.target_school_id in ("
                      + markers(current.schools())
                      + ") order by u.name,s.target_school_id",
                  concat(current.tenantId(), employeeId, sourceSchool, current.schools()));
          return new EmployeeShares(
              employeeId,
              sourceSchool,
              rows.map(
                  row ->
                      new EmployeeSharedSchool(
                          row.get("target_school_id", UUID.class),
                          row.get("name", String.class),
                          row.get("created_at", OffsetDateTime.class))));
        });
  }

  @Override
  public EmployeeSharePreview preview(EmployeeSharePreviewRequest input) {
    if (input == null || input.targetSchoolId() == null)
      throw new IllegalArgumentException("需要目标学校");
    List<EmployeeShareMember> members = validateEmployeeShareMembers(input.employees());
    var actor = actors.requireResource("EMPLOYEE", true);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("EMPLOYEE", true);
          requireSchoolAccess(current, input.targetSchoolId());
          var rows = employeeRows(members, false);
          UUID sourceSchool = requireSingleSource(rows, members);
          requireSchoolAccess(current, sourceSchool);
          requireDifferentShareSchools(sourceSchool, input.targetSchoolId());
          requireEmployeeShareTarget(input.targetSchoolId(), current.tenantId(), false);
          var items = new ArrayList<EmployeeSharePreviewItem>();
          for (EmployeeShareMember member : members) {
            var row = rows.get(member.employeeId());
            verifyVersion(member, row);
            UUID accountId = row.get("account_id", UUID.class);
            boolean shared = isShared(member.employeeId(), input.targetSchoolId());
            var blockers =
                shared
                    ? blockers(member.employeeId(), accountId, input.targetSchoolId())
                    : List.<EmployeeShareBlocker>of();
            items.add(
                new EmployeeSharePreviewItem(
                    member.employeeId(),
                    row.get("name", String.class),
                    row.get("version", Long.class),
                    shared,
                    blockers));
          }
          return new EmployeeSharePreview(sourceSchool, input.targetSchoolId(), items);
        });
  }

  @Override
  public EmployeeShareBatchResult batch(EmployeeShareBatchRequest input) {
    if (input == null
        || input.requestId() == null
        || input.targetSchoolId() == null
        || input.operation() == null
        || input.expectedCount() == null) throw new IllegalArgumentException("需要共享操作、学校、请求身份和确认人数");
    List<EmployeeShareMember> members = validateEmployeeShareMembers(input.employees());
    if (input.expectedCount() != members.size()) throw new IllegalArgumentException("确认人数已变化");
    var actor = actors.requireResource("EMPLOYEE", true);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("EMPLOYEE", true);
          var beforeLockRows = employeeRows(members, false);
          UUID sourceSchool = requireSingleSource(beforeLockRows, members);
          requireSchoolAccess(current, sourceSchool);
          requireSchoolAccess(current, input.targetSchoolId());
          requireDifferentShareSchools(sourceSchool, input.targetSchoolId());
          String fingerprint = fingerprint(sourceSchool, input, members);
          sql.fetch(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              "employee-share:"
                  + current.tenantId()
                  + ":"
                  + current.accountId()
                  + ":"
                  + input.requestId());
          var previous =
              sql.fetchOne(
                  "select fingerprint,result_json from organization.employee_share_batch_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  current.tenantId(),
                  current.accountId(),
                  input.requestId());
          if (previous != null) {
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            return JSON.readValue(
                previous.get("result_json").toString(), EmployeeShareBatchResult.class);
          }

          schoolGuard.lock(current.tenantId());
          current = actors.requireResourceInTransaction("EMPLOYEE", true);
          requireSchoolAccess(current, sourceSchool);
          requireSchoolAccess(current, input.targetSchoolId());
          if (input.operation() == EmployeeShareOperation.SHARE) {
            schoolGuard.requireActive(sourceSchool);
            requireEmployeeShareTarget(input.targetSchoolId(), current.tenantId(), true);
          } else {
            requireEmployeeShareTarget(input.targetSchoolId(), current.tenantId(), false);
          }

          var rows = employeeRows(members, true);
          if (!sourceSchool.equals(requireSingleSource(rows, members)))
            throw new AccessDeniedException("员工学校不可维护");
          for (EmployeeShareMember member : members) {
            var row = rows.get(member.employeeId());
            verifyVersion(member, row);
            if (input.operation() == EmployeeShareOperation.SHARE
                && !Boolean.TRUE.equals(row.get("active", Boolean.class)))
              throw new OrganizationConflict("EMPLOYEE_INACTIVE");
          }

          if (input.operation() == EmployeeShareOperation.REVOKE) {
            for (EmployeeShareMember member : members) {
              var row = rows.get(member.employeeId());
              if (isShared(member.employeeId(), input.targetSchoolId())) {
                var blockers =
                    blockers(
                        member.employeeId(),
                        row.get("account_id", UUID.class),
                        input.targetSchoolId());
                if (!blockers.isEmpty())
                  throw new OrganizationConflict("EMPLOYEE_SHARE_HAS_BLOCKERS");
              }
            }
          }

          for (EmployeeShareMember member : members) {
            if (input.operation() == EmployeeShareOperation.SHARE) {
              int changed =
                  sql.execute(
                      "insert into organization.employee_school_share"
                          + "(tenant_id,owner_school_id,employee_id,target_school_id,created_by)"
                          + " values (?,?,?,?,?) on conflict (tenant_id,employee_id,target_school_id) do nothing",
                      current.tenantId(),
                      sourceSchool,
                      member.employeeId(),
                      input.targetSchoolId(),
                      current.accountId());
              if (changed == 1)
                audit(current, sourceSchool, member.employeeId(), input.targetSchoolId(), false);
            } else {
              int changed =
                  sql.execute(
                      "delete from organization.employee_school_share"
                          + " where tenant_id=? and owner_school_id=? and employee_id=? and target_school_id=?",
                      current.tenantId(),
                      sourceSchool,
                      member.employeeId(),
                      input.targetSchoolId());
              if (changed == 1)
                audit(current, sourceSchool, member.employeeId(), input.targetSchoolId(), true);
            }
          }
          var result =
              new EmployeeShareBatchResult(
                  sourceSchool,
                  input.targetSchoolId(),
                  input.operation(),
                  members.size(),
                  members.stream().map(EmployeeShareMember::employeeId).toList());
          sql.execute(
              "insert into organization.employee_share_batch_request"
                  + "(tenant_id,actor_id,request_id,source_school_id,target_school_id,operation,employee_ids,expected_versions,fingerprint,result_json)"
                  + " values (?,?,?,?,?,?,?,?,?,?::jsonb)",
              current.tenantId(),
              current.accountId(),
              input.requestId(),
              sourceSchool,
              input.targetSchoolId(),
              input.operation().name(),
              members.stream().map(EmployeeShareMember::employeeId).toArray(UUID[]::new),
              members.stream()
                  .map(EmployeeShareMember::expectedVersion)
                  .mapToLong(Long::longValue)
                  .toArray(),
              fingerprint,
              JSON.writeValueAsString(result));
          return result;
        });
  }

  private List<EmployeeShareBlocker> blockers(
      UUID employeeId, UUID accountId, UUID targetSchoolId) {
    var result = new ArrayList<EmployeeShareBlocker>();
    for (var check : referenceChecks) {
      long count = check.count(employeeId, accountId, targetSchoolId);
      if (count > 0)
        result.add(
            new EmployeeShareBlocker(
                check.module(),
                "EMPLOYEE_SHARE_HANDOVER_REQUIRED",
                "目标校仍有该员工负责的业务记录，需先在此模块完成交接",
                count));
    }
    long campusCount =
        sql.fetchOne(
                "select count(*) from organization.unit where tenant_id=? and school_id=?"
                    + " and kind='CAMPUS' and manager_employee_id=?",
                tenantId(),
                targetSchoolId,
                employeeId)
            .get(0, Long.class);
    long departmentCount =
        sql.fetchOne(
                "select count(*) from organization.unit where tenant_id=? and school_id=?"
                    + " and kind='DEPARTMENT' and leader_employee_id=?",
                tenantId(),
                targetSchoolId,
                employeeId)
            .get(0, Long.class);
    if (campusCount + departmentCount > 0)
      result.add(
          new EmployeeShareBlocker(
              "ORGANIZATION",
              "EMPLOYEE_SHARE_HANDOVER_REQUIRED",
              "目标校仍有校区或部门负责人关联，需先调整组织负责人",
              campusCount + departmentCount));
    return List.copyOf(result);
  }

  private UUID tenantId() {
    return actors.requireResourceInTransaction("EMPLOYEE", true).tenantId();
  }

  private void audit(
      Actor actor, UUID sourceSchool, UUID employee, UUID targetSchool, boolean beforeShared) {
    sql.execute(
        "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id)"
            + " values (?,?,?,?,'EMPLOYEE',?,?::jsonb,?::jsonb,?)",
        actor.tenantId(),
        actor.accountId(),
        sourceSchool,
        employee,
        beforeShared ? "UNSHARED" : "SHARED",
        JSON.writeValueAsString(Map.of("targetSchoolId", targetSchool, "shared", beforeShared)),
        JSON.writeValueAsString(Map.of("targetSchoolId", targetSchool, "shared", !beforeShared)),
        RequestTrace.id());
  }

  private Map<UUID, Record> employeeRows(List<EmployeeShareMember> members, boolean lock) {
    var ids = members.stream().map(EmployeeShareMember::employeeId).sorted().toList();
    String query =
        "select id,tenant_id,school_id,account_id,name,active,version from organization.employee"
            + " where id in ("
            + markers(ids)
            + ") order by id"
            + (lock ? " for update" : "");
    var rows = sql.fetch(query, ids.toArray());
    if (rows.size() != ids.size()) throw new AccessDeniedException("员工不可访问");
    var result = new HashMap<UUID, Record>();
    rows.forEach(row -> result.put(row.get("id", UUID.class), row));
    employeeDepartmentAccess.requireInTransaction(ids, true);
    return result;
  }

  private Record employee(UUID id, boolean lock) {
    return sql.fetchOne(
        "select id,tenant_id,school_id,account_id,name,active,version from organization.employee"
            + " where id=?"
            + (lock ? " for update" : ""),
        id);
  }

  private UUID requireSingleSource(Map<UUID, Record> rows, List<EmployeeShareMember> members) {
    UUID sourceSchool = null;
    for (EmployeeShareMember member : members) {
      var row = rows.get(member.employeeId());
      if (row == null) throw new AccessDeniedException("员工不可访问");
      UUID school = row.get("school_id", UUID.class);
      if (sourceSchool == null) sourceSchool = school;
      else if (!sourceSchool.equals(school)) throw new IllegalArgumentException("一次只能配置同一归属学校的员工");
    }
    return sourceSchool;
  }

  private void verifyVersion(EmployeeShareMember member, Record row) {
    if (member.expectedVersion() == null || member.expectedVersion() < 0)
      throw new IllegalArgumentException("需要员工资料版本");
    if (!member.expectedVersion().equals(row.get("version", Long.class)))
      throw new OrganizationConflict("VERSION_CONFLICT");
  }

  private boolean isShared(UUID employeeId, UUID targetSchoolId) {
    return sql.fetchExists(
        sql.selectOne()
            .from("organization.employee_school_share")
            .where("employee_id=? and target_school_id=?", employeeId, targetSchoolId));
  }

  private void requireEmployeeShareTarget(UUID id, UUID tenantId, boolean requireActive) {
    var row =
        sql.fetchOne(
            "select id,active from organization.unit where tenant_id=? and id=? and kind='SCHOOL' "
                + "and deleted_at is null",
            tenantId,
            id);
    if (row == null) throw new AccessDeniedException("目标学校不可访问");
    if (requireActive && !Boolean.TRUE.equals(row.get("active", Boolean.class)))
      throw new OrganizationConflict("SCHOOL_INACTIVE");
  }

  private static void requireDifferentShareSchools(UUID sourceSchoolId, UUID targetSchoolId) {
    if (sourceSchoolId.equals(targetSchoolId)) throw new IllegalArgumentException("目标学校需不同于员工归属学校");
  }

  private static List<EmployeeShareMember> validateEmployeeShareMembers(
      List<EmployeeShareMember> input) {
    if (input == null || input.isEmpty() || input.size() > MAX_EMPLOYEES)
      throw new IllegalArgumentException("一次须选择1至100名员工");
    var seen = new HashSet<UUID>();
    for (var member : input) {
      if (member == null || member.employeeId() == null || member.expectedVersion() == null)
        throw new IllegalArgumentException("员工与版本不能为空");
      if (member.expectedVersion() < 0) throw new IllegalArgumentException("员工资料版本无效");
      if (!seen.add(member.employeeId())) throw new IllegalArgumentException("员工重复");
    }
    return List.copyOf(input);
  }

  private static String fingerprint(
      UUID sourceSchool, EmployeeShareBatchRequest request, List<EmployeeShareMember> members) {
    String canonical =
        sourceSchool
            + "|"
            + request.targetSchoolId()
            + "|"
            + request.operation()
            + "|"
            + members.stream()
                .sorted(Comparator.comparing(EmployeeShareMember::employeeId))
                .map(member -> member.employeeId() + ":" + member.expectedVersion())
                .reduce((a, b) -> a + "," + b)
                .orElse("");
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static void requireSchoolAccess(Actor actor, UUID schoolId) {
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("员工学校不可维护");
  }

  private static String markers(Collection<?> values) {
    if (values.isEmpty()) return "NULL";
    return String.join(",", Collections.nCopies(values.size(), "?"));
  }

  private static Object[] concat(Object... leading) {
    var values = new ArrayList<Object>();
    Collections.addAll(values, leading);
    Object last = values.remove(values.size() - 1);
    if (last instanceof Collection<?> collection) values.addAll(collection);
    return values.toArray();
  }
}
