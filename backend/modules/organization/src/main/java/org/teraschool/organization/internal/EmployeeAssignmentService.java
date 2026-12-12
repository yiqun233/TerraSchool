package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuditSubject;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.EmployeeAssignments;
import org.teraschool.organization.api.EmployeeAssignments.*;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.FailureAudit;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/**
 * 员工批量校区/部门归属。
 *
 * <p>实现沿用 V125/V127 的组织批量协议：请求身份按租户+账号+requestId 唯一，指纹绑定学校、显式字段、目标值和所选员工
 * 及其确认版本；成功项与业务写入、审计同事务提交，重放只返回旧成功项并续办失败项。每个员工独立事务并重新取得学校 机构锁、复核
 * EMPLOYEE_MAINTAIN、学校启用、员工版本和目标部门归属/启用，避免把跨校或过期数据写进档案。
 *
 * <p>本服务只写 campus_id/department_id/version，不触碰 active、账号、教师、人事正文或待办。
 */
@Service
public class EmployeeAssignmentService implements EmployeeAssignments {
  private static final int MAX_BATCH = 100;
  private static final String ACTION = "BATCH_ASSIGN";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolWriteGuard schoolGuard;
  private final FailureAudit failures;
  private final EmployeeDepartmentAccess employeeDepartmentAccess;
  private final JsonMapper json = JsonMapper.builder().build();

  public EmployeeAssignmentService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      FailureAudit failures,
      EmployeeDepartmentAccess employeeDepartmentAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.failures = failures;
    this.employeeDepartmentAccess = employeeDepartmentAccess;
  }

  @Override
  public EmployeeAssignmentResult assign(EmployeeAssignmentRequest input) {
    var actor = actors.requireResource("EMPLOYEE", true);
    validate(input);
    if (!actor.schools().contains(input.schoolId())) throw new AccessDeniedException("学校不可维护");
    String fingerprint = fingerprint(input);
    BatchState state = tx.execute(actor.tenantId(), () -> begin(actor, input, fingerprint));
    var items = new ArrayList<EmployeeAssignmentItem>();
    for (int index = 0; index < state.employeeIds().size(); index++) {
      UUID employeeId = state.employeeIds().get(index);
      long expectedVersion = state.expectedVersions().get(index);
      var completed = state.completed().get(employeeId);
      if (completed != null) {
        items.add(completed);
        continue;
      }
      try {
        items.add(
            tx.execute(
                actor.tenantId(),
                () ->
                    assignOne(
                        actor.tenantId(), state, input.requestId(), employeeId, expectedVersion)));
      } catch (AccessDeniedException denied) {
        // 越权目标不把员工 ID 写进失败审计；调用方只得到统一拒绝。
        items.add(failed(employeeId, "ACCESS_DENIED"));
        recordBatchFailure("ACCESS_DENIED", null);
      } catch (OrganizationConflict conflict) {
        // 并发重放时另一执行可能已提交该项；读取历史成功结果，不把重复当成业务失败。
        EmployeeAssignmentItem stored;
        try {
          stored =
              storedItemAfterReauthorization(
                  actor, input.requestId(), employeeId, state.schoolId());
        } catch (AccessDeniedException denied) {
          items.add(failed(employeeId, "ACCESS_DENIED"));
          recordBatchFailure("ACCESS_DENIED", null);
          continue;
        }
        if (stored != null) {
          items.add(stored);
        } else {
          items.add(failed(employeeId, conflict.code()));
          recordBatchFailure(conflict.code(), employeeId);
        }
      } catch (IllegalArgumentException invalid) {
        items.add(failed(employeeId, "INVALID_INPUT"));
        recordBatchFailure("INVALID_INPUT", employeeId);
      }
    }
    int succeeded = (int) items.stream().filter(EmployeeAssignmentItem::ok).count();
    return new EmployeeAssignmentResult(
        state.employeeIds().size(), succeeded, items.size() - succeeded, items);
  }

  @Override
  public Optional<EmployeeAssignmentResult> history(UUID requestId) {
    if (requestId == null) throw new IllegalArgumentException("需要请求身份");
    var actor = actors.requireResource("EMPLOYEE", true);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("EMPLOYEE", true);
          var previous =
              sql.fetchOne(
                  "select school_id,employee_ids from organization.employee_assignment_batch_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  current.tenantId(),
                  current.accountId(),
                  requestId);
          if (previous == null) return Optional.empty();
          UUID schoolId = previous.get("school_id", UUID.class);
          if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
          var ids = uuidList(previous, "employee_ids");
          employeeDepartmentAccess.requireInTransaction(ids, true);
          var completed = completedItems(current, requestId, schoolId);
          var items = new ArrayList<EmployeeAssignmentItem>();
          for (UUID id : ids)
            items.add(
                completed.getOrDefault(
                    id, new EmployeeAssignmentItem(id, false, "NOT_COMPLETED", null, null, null)));
          int succeeded = completed.size();
          return Optional.of(
              new EmployeeAssignmentResult(ids.size(), succeeded, ids.size() - succeeded, items));
        });
  }

  private void validate(EmployeeAssignmentRequest input) {
    if (input == null
        || input.requestId() == null
        || input.schoolId() == null
        || input.employees() == null
        || input.expectedCount() == null
        || input.expectedCount() < 0) throw new IllegalArgumentException("需要请求身份、学校、所选员工和确认人数");
    if (input.employees().isEmpty() || input.employees().size() > MAX_BATCH)
      throw new IllegalArgumentException("请选择 1–100 名员工");
    if (input.expectedCount() != input.employees().size())
      throw new IllegalArgumentException("确认人数与所选员工不一致");
    if (input.campusSelected() == null || input.departmentSelected() == null)
      throw new IllegalArgumentException("请明确选择要修改的字段");
    if (!input.campusSelected() && !input.departmentSelected())
      throw new IllegalArgumentException("请至少勾选要修改的校区或部门");
    // 未勾选的字段不能偷偷带目标值；勾选但目标为空才是“显式清空”。
    if (!input.campusSelected() && input.campusId() != null)
      throw new IllegalArgumentException("未勾选校区时不能提交校区目标");
    if (!input.departmentSelected() && input.departmentId() != null)
      throw new IllegalArgumentException("未勾选部门时不能提交部门目标");
    Set<UUID> seen = new HashSet<>();
    for (var member : input.employees()) {
      if (member == null
          || member.employeeId() == null
          || member.expectedVersion() == null
          || member.expectedVersion() < 0) throw new IllegalArgumentException("每个员工都需要身份和非负版本");
      if (!seen.add(member.employeeId())) throw new IllegalArgumentException("员工重复");
    }
  }

  /**
   * 读取或创建请求身份；新建时在同一机构锁内复检目标学校/启用、目标归属和所选员工是否都属于同校。
   *
   * <p>重放不再重新解析目标或员工范围，只按当前账号复权并返回已成功结果；未成功项在逐项事务里继续复核。
   */
  private BatchState begin(Actor actor, EmployeeAssignmentRequest input, String fingerprint) {
    // 先取得机构锁再复核权限：权限撤销与请求建立线性化，不能凭锁前快照插入请求。
    schoolGuard.lock(actor.tenantId());
    var current = actors.requireResourceInTransaction("EMPLOYEE", true);
    if (!current.schools().contains(input.schoolId())) throw new AccessDeniedException("学校不可维护");
    sql.fetch(
        "select pg_advisory_xact_lock(hashtextextended(?,0))",
        "employee-assignment-batch:"
            + current.tenantId()
            + ":"
            + current.accountId()
            + ":"
            + input.requestId());
    var previous =
        sql.fetchOne(
            "select school_id,campus_selected,campus_id,department_selected,department_id,"
                + "employee_ids,expected_versions,fingerprint"
                + " from organization.employee_assignment_batch_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            current.tenantId(),
            current.accountId(),
            input.requestId());
    if (previous != null) {
      if (!fingerprint.equals(previous.get("fingerprint", String.class)))
        throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
      UUID schoolId = previous.get("school_id", UUID.class);
      if (!input.schoolId().equals(schoolId))
        throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
      if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
      var employeeIds = uuidList(previous, "employee_ids");
      employeeDepartmentAccess.requireInTransaction(employeeIds, true);
      return new BatchState(
          schoolId,
          Boolean.TRUE.equals(previous.get("campus_selected", Boolean.class)),
          previous.get("campus_id", UUID.class),
          Boolean.TRUE.equals(previous.get("department_selected", Boolean.class)),
          previous.get("department_id", UUID.class),
          employeeIds,
          longList(previous, "expected_versions"),
          completedItems(current, input.requestId(), schoolId));
    }
    schoolGuard.requireActive(input.schoolId());
    requireTarget(
        input.schoolId(),
        input.campusSelected(),
        input.campusId(),
        input.departmentSelected(),
        input.departmentId());
    var ids = input.employees().stream().map(EmployeeAssignmentMember::employeeId).toList();
    requireEmployeesInSchool(input.schoolId(), ids);
    var versions =
        input.employees().stream().map(EmployeeAssignmentMember::expectedVersion).toList();
    sql.execute(
        "insert into organization.employee_assignment_batch_request"
            + "(tenant_id,actor_id,request_id,school_id,campus_selected,campus_id,"
            + "department_selected,department_id,employee_ids,expected_versions,fingerprint)"
            + " values (?,?,?,?,?,?,?,?,?::uuid[],?::bigint[],?)",
        current.tenantId(),
        current.accountId(),
        input.requestId(),
        input.schoolId(),
        input.campusSelected(),
        input.campusId(),
        input.departmentSelected(),
        input.departmentId(),
        uuidArray(ids),
        longArray(versions),
        fingerprint);
    return new BatchState(
        input.schoolId(),
        input.campusSelected(),
        input.campusId(),
        input.departmentSelected(),
        input.departmentId(),
        ids,
        versions,
        new LinkedHashMap<>());
  }

  private void requireTarget(
      UUID schoolId,
      boolean campusSelected,
      UUID campusId,
      boolean departmentSelected,
      UUID departmentId) {
    if (campusSelected && campusId != null) {
      if (sql.fetchOne(
              "select id from organization.unit where id=? and school_id=? and kind='CAMPUS'",
              campusId,
              schoolId)
          == null) throw new AccessDeniedException("校区不可访问");
    }
    if (departmentSelected && departmentId != null) {
      if (sql.fetchOne(
              "select id from organization.unit"
                  + " where id=? and school_id=? and kind='DEPARTMENT' and deleted_at is null",
              departmentId,
              schoolId)
          == null) throw new AccessDeniedException("部门不可访问");
      // 启停保护放到逐项写入时按“是否改变原部门”判断：保留历史停用部门归属仍可成功，
      // 新设到停用部门才拒绝，与 A06 的单条员工维护口径一致。
    }
  }

  private void requireEmployeesInSchool(UUID schoolId, List<UUID> ids) {
    String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    var args = new ArrayList<Object>(ids);
    args.add(schoolId);
    var found =
        sql.fetch(
                "select id from organization.employee where id in (" + marks + ") and school_id=?",
                args.toArray())
            .size();
    if (found != ids.size()) throw new AccessDeniedException("员工不可访问");
    employeeDepartmentAccess.requireInTransaction(ids, true);
  }

  /** 已开启租户事务；每项重新取得机构锁、复权、复查学校和员工版本后才写入。 */
  private EmployeeAssignmentItem assignOne(
      UUID tenantId, BatchState state, UUID requestId, UUID employeeId, long expectedVersion) {
    schoolGuard.lock(tenantId);
    var current = actors.requireResourceInTransaction("EMPLOYEE", true);
    if (!current.schools().contains(state.schoolId())) throw new AccessDeniedException("学校不可维护");
    var stored = storedItemInTransaction(current, requestId, employeeId, state.schoolId());
    if (stored != null) return stored;
    schoolGuard.requireActive(state.schoolId());
    var row =
        sql.fetchOne(
            "select id,version,campus_id,department_id from organization.employee"
                + " where id=? and school_id=? for update",
            employeeId,
            state.schoolId());
    if (row == null) throw new AccessDeniedException("员工不可访问");
    long currentVersion = row.get("version", Long.class);
    if (currentVersion != expectedVersion) throw new OrganizationConflict("VERSION_CONFLICT");
    UUID currentCampus = row.get("campus_id", UUID.class);
    UUID currentDepartment = row.get("department_id", UUID.class);
    UUID nextCampus = state.campusSelected() ? state.campusId() : currentCampus;
    UUID nextDepartment = state.departmentSelected() ? state.departmentId() : currentDepartment;
    employeeDepartmentAccess.requireTargetInTransaction(
        current, state.schoolId(), nextCampus, nextDepartment);
    // 目标部门在逐项写入前复检同校与启用；机构锁已与部门启停串行，避免预检后又被停用。
    if (state.departmentSelected() && nextDepartment != null) {
      var department =
          sql.fetchOne(
              "select active from organization.unit"
                  + " where id=? and school_id=? and kind='DEPARTMENT' and deleted_at is null",
              nextDepartment,
              state.schoolId());
      if (department == null) throw new AccessDeniedException("部门不可访问");
      boolean changed = !Objects.equals(currentDepartment, nextDepartment);
      if (changed && !Boolean.TRUE.equals(department.get("active", Boolean.class)))
        throw new OrganizationConflict("DEPARTMENT_INACTIVE");
    }
    if (state.campusSelected()
        && nextCampus != null
        && sql.fetchOne(
                "select id from organization.unit where id=? and school_id=? and kind='CAMPUS'",
                nextCampus,
                state.schoolId())
            == null) throw new AccessDeniedException("校区不可访问");
    int updated =
        sql.execute(
            "update organization.employee set campus_id=?,department_id=?,version=version+1"
                + " where id=? and school_id=? and version=?",
            nextCampus,
            nextDepartment,
            employeeId,
            state.schoolId(),
            expectedVersion);
    if (updated != 1) throw new OrganizationConflict("VERSION_CONFLICT");
    long nextVersion = expectedVersion + 1;
    sql.execute(
        "insert into organization.employee_assignment_batch_item"
            + "(tenant_id,actor_id,request_id,employee_id,school_id,version,campus_id,department_id)"
            + " values (?,?,?,?,?,?,?,?)",
        current.tenantId(),
        current.accountId(),
        requestId,
        employeeId,
        state.schoolId(),
        nextVersion,
        nextCampus,
        nextDepartment);
    audit(
        current,
        state.schoolId(),
        employeeId,
        currentVersion,
        currentCampus,
        currentDepartment,
        nextVersion,
        nextCampus,
        nextDepartment);
    return new EmployeeAssignmentItem(
        employeeId, true, null, nextVersion, nextCampus, nextDepartment);
  }

  private void audit(
      Actor actor,
      UUID schoolId,
      UUID employeeId,
      long previousVersion,
      UUID previousCampus,
      UUID previousDepartment,
      long nextVersion,
      UUID nextCampus,
      UUID nextDepartment) {
    // 只记录组织归属和版本，不把姓名、工号、人事正文或附件信息复制进审计。
    var before = new LinkedHashMap<String, Object>();
    before.put("version", previousVersion);
    before.put("campusId", previousCampus);
    before.put("departmentId", previousDepartment);
    var after = new LinkedHashMap<String, Object>();
    after.put("version", nextVersion);
    after.put("campusId", nextCampus);
    after.put("departmentId", nextDepartment);
    sql.execute(
        "insert into audit.resource_event"
            + "(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id)"
            + " values (?,?,?,?,'EMPLOYEE',?,?::jsonb,?::jsonb,?)",
        actor.tenantId(),
        actor.accountId(),
        schoolId,
        employeeId,
        ACTION,
        json.writeValueAsString(before),
        json.writeValueAsString(after),
        RequestTrace.id());
  }

  private Map<UUID, EmployeeAssignmentItem> completedItems(
      Actor current, UUID requestId, UUID schoolId) {
    var result = new LinkedHashMap<UUID, EmployeeAssignmentItem>();
    sql.fetch(
            "select employee_id,school_id,version,campus_id,department_id"
                + " from organization.employee_assignment_batch_item"
                + " where tenant_id=? and actor_id=? and request_id=? and school_id=?",
            current.tenantId(),
            current.accountId(),
            requestId,
            schoolId)
        .forEach(
            row -> {
              UUID employeeId = row.get("employee_id", UUID.class);
              if (!schoolId.equals(row.get("school_id", UUID.class)))
                throw new AccessDeniedException("员工不可访问");
              result.put(
                  employeeId,
                  new EmployeeAssignmentItem(
                      employeeId,
                      true,
                      null,
                      row.get("version", Long.class),
                      row.get("campus_id", UUID.class),
                      row.get("department_id", UUID.class)));
            });
    if (!result.isEmpty()) employeeDepartmentAccess.requireInTransaction(result.keySet(), true);
    return result;
  }

  private EmployeeAssignmentItem storedItemInTransaction(
      Actor current, UUID requestId, UUID employeeId, UUID schoolId) {
    var row =
        sql.fetchOne(
            "select version,campus_id,department_id,school_id"
                + " from organization.employee_assignment_batch_item"
                + " where tenant_id=? and actor_id=? and request_id=? and employee_id=?",
            current.tenantId(),
            current.accountId(),
            requestId,
            employeeId);
    if (row == null) return null;
    if (!schoolId.equals(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("员工不可访问");
    return new EmployeeAssignmentItem(
        employeeId,
        true,
        null,
        row.get("version", Long.class),
        row.get("campus_id", UUID.class),
        row.get("department_id", UUID.class));
  }

  /** 冲突回退路径：重新开事务、取得机构锁并复权后，再判断另一执行是否已记录成功。 */
  private EmployeeAssignmentItem storedItemAfterReauthorization(
      Actor actor, UUID requestId, UUID employeeId, UUID schoolId) {
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("EMPLOYEE", true);
          if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
          return storedItemInTransaction(current, requestId, employeeId, schoolId);
        });
  }

  private void recordBatchFailure(String code, UUID resource) {
    AuditSubject subject = null;
    try {
      subject = actors.auditSubject().orElse(null);
    } catch (RuntimeException unavailable) {
      /* 身份库故障时只记未知主体，不凭输入补全。 */
    }
    var trace = RequestTrace.id();
    failures.append(
        new FailureAudit.Entry(
            UUID.randomUUID(),
            trace == null ? UUID.randomUUID() : trace,
            subject == null ? null : subject.tenantId(),
            subject == null ? null : subject.accountId(),
            FailureAudit.Action.ORGANIZATION_EMPLOYEE_BATCH_ASSIGN,
            RequestTrace.source() == null ? RequestTrace.Source.APPLICATION : RequestTrace.source(),
            FailureAudit.Result.REJECTED,
            code,
            resource));
  }

  private static EmployeeAssignmentItem failed(UUID employeeId, String code) {
    return new EmployeeAssignmentItem(employeeId, false, code, null, null, null);
  }

  /**
   * 请求参数指纹：绑定学校、显式字段、目标值和按员工 ID 排序后的确认版本。
   *
   * <p>同一请求号换成员、换版本或换目标都会改变指纹并被拒绝；员工提交顺序不同不改变业务含义。
   */
  private static String fingerprint(EmployeeAssignmentRequest input) {
    String canonical =
        "schoolId="
            + input.schoolId()
            + "\ncampusSelected="
            + input.campusSelected()
            + "\ncampusId="
            + Objects.toString(input.campusId(), "")
            + "\ndepartmentSelected="
            + input.departmentSelected()
            + "\ndepartmentId="
            + Objects.toString(input.departmentId(), "")
            + "\nexpectedCount="
            + input.expectedCount()
            + "\nmembers="
            + input.employees().stream()
                .sorted(java.util.Comparator.comparing(EmployeeAssignmentMember::employeeId))
                .map(member -> member.employeeId() + ":" + member.expectedVersion())
                .collect(java.util.stream.Collectors.joining(","));
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("无法计算批量请求指纹", unavailable);
    }
  }

  private static String uuidArray(List<UUID> ids) {
    return ids.stream()
        .map(UUID::toString)
        .collect(java.util.stream.Collectors.joining(",", "{", "}"));
  }

  private static String longArray(List<Long> values) {
    return values.stream()
        .map(String::valueOf)
        .collect(java.util.stream.Collectors.joining(",", "{", "}"));
  }

  private static List<UUID> uuidList(Record row, String column) {
    Object value = row.get(column);
    if (value instanceof UUID[] array) return List.of(array);
    if (value instanceof java.sql.Array array) {
      try {
        Object raw = array.getArray();
        if (raw instanceof UUID[] ids) return List.of(ids);
      } catch (java.sql.SQLException error) {
        throw new IllegalStateException("无法读取批量请求员工", error);
      }
    }
    String text = Objects.toString(value, "").strip();
    if (text.startsWith("{") && text.endsWith("}")) {
      text = text.substring(1, text.length() - 1);
      if (text.isBlank()) return List.of();
      return java.util.Arrays.stream(text.split(",")).map(UUID::fromString).toList();
    }
    throw new IllegalStateException("批量请求员工格式无效");
  }

  private static List<Long> longList(Record row, String column) {
    Object value = row.get(column);
    if (value instanceof Long[] array) return List.of(array);
    if (value instanceof java.sql.Array array) {
      try {
        Object raw = array.getArray();
        if (raw instanceof Long[] versions) return List.of(versions);
      } catch (java.sql.SQLException error) {
        throw new IllegalStateException("无法读取批量请求版本", error);
      }
    }
    String text = Objects.toString(value, "").strip();
    if (text.startsWith("{") && text.endsWith("}")) {
      text = text.substring(1, text.length() - 1);
      if (text.isBlank()) return List.of();
      return java.util.Arrays.stream(text.split(",")).map(Long::valueOf).toList();
    }
    throw new IllegalStateException("批量请求版本格式无效");
  }

  private record BatchState(
      UUID schoolId,
      boolean campusSelected,
      UUID campusId,
      boolean departmentSelected,
      UUID departmentId,
      List<UUID> employeeIds,
      List<Long> expectedVersions,
      Map<UUID, EmployeeAssignmentItem> completed) {}
}
