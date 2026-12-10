package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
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
import org.teraschool.organization.api.EmployeeOffboardingBlocked;
import org.teraschool.organization.api.EmployeeOffboardingBlocker;
import org.teraschool.organization.api.EmployeeOffboardingPreview;
import org.teraschool.organization.api.EmployeeStatusBatches;
import org.teraschool.organization.api.EmployeeStatusBatches.*;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.platform.api.FailureAudit;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/** 员工批量启停；成功项持久化并原子续办，离职门禁复用单员工命令。 */
@Service
public class EmployeeStatusBatchService implements EmployeeStatusBatches {
  private static final int MAX_BATCH = 100;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolWriteGuard schoolGuard;
  private final FailureAudit failures;
  private final Resources resources;
  private final EmployeeDepartmentAccess employeeDepartmentAccess;

  public EmployeeStatusBatchService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      FailureAudit failures,
      Resources resources,
      EmployeeDepartmentAccess employeeDepartmentAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.failures = failures;
    this.resources = resources;
    this.employeeDepartmentAccess = employeeDepartmentAccess;
  }

  @Override
  public EmployeeStatusBatchPreview preview(EmployeeStatusBatchPreviewRequest input) {
    if (input == null) throw new IllegalArgumentException("需要批量状态预览条件");
    validate(
        input.schoolId(),
        input.employees(),
        input.targetActive(),
        input.effectiveDate(),
        input.expectedCount());
    var actor = actors.requireResource("EMPLOYEE", true);
    if (actor.schools().isEmpty() || !actor.schools().contains(input.schoolId()))
      throw new AccessDeniedException("学校不可维护");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("EMPLOYEE", true);
          if (!current.schools().contains(input.schoolId()))
            throw new AccessDeniedException("学校不可维护");
          var rows = employees(input.schoolId(), input.employees());
          var items = new ArrayList<EmployeeStatusBatchPreviewItem>();
          for (var member : input.employees()) {
            var row = rows.get(member.employeeId());
            if (row == null) throw new AccessDeniedException("员工不可访问");
            long version = row.get("version", Long.class);
            boolean active = Boolean.TRUE.equals(row.get("active", Boolean.class));
            LocalDate hireDate = row.get("hire_date", LocalDate.class);
            LocalDate terminationDate = row.get("termination_date", LocalDate.class);
            String code =
                transitionError(
                    member.expectedVersion(),
                    version,
                    active,
                    input.targetActive(),
                    hireDate,
                    terminationDate,
                    input.effectiveDate());
            List<EmployeeOffboardingBlocker> blockers = List.of();
            if (code == null && !input.targetActive()) {
              EmployeeOffboardingPreview offboarding =
                  resources.previewOffboarding(member.employeeId());
              if (offboarding.version() != member.expectedVersion()) code = "VERSION_CONFLICT";
              else if (!offboarding.blockers().isEmpty()) {
                blockers = offboarding.blockers();
                code = EmployeeOffboardingBlocked.CODE;
              }
            }
            items.add(
                new EmployeeStatusBatchPreviewItem(
                    member.employeeId(),
                    member.expectedVersion(),
                    version,
                    active,
                    code == null,
                    code,
                    blockers));
          }
          int eligible =
              (int) items.stream().filter(EmployeeStatusBatchPreviewItem::eligible).count();
          return new EmployeeStatusBatchPreview(
              items.size(), eligible, items.size() - eligible, items);
        });
  }

  @Override
  public EmployeeStatusBatchResult apply(EmployeeStatusBatchRequest input) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return applyWithTrace(input);
    }
  }

  private EmployeeStatusBatchResult applyWithTrace(EmployeeStatusBatchRequest input) {
    if (input == null || input.requestId() == null) throw new IllegalArgumentException("需要批量请求身份");
    validate(
        input.schoolId(),
        input.employees(),
        input.targetActive(),
        input.effectiveDate(),
        input.expectedCount());
    var actor = actors.requireResource("EMPLOYEE", true);
    if (actor.schools().isEmpty() || !actor.schools().contains(input.schoolId()))
      throw new AccessDeniedException("学校不可维护");
    String fingerprint = fingerprint(input);
    BatchState state = tx.execute(actor.tenantId(), () -> begin(actor, input, fingerprint));
    var items = new ArrayList<EmployeeStatusBatchItem>();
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
                    applyOne(
                        actor.tenantId(), state, input.requestId(), employeeId, expectedVersion)));
      } catch (EmployeeOffboardingBlocked blocked) {
        items.add(failed(employeeId, EmployeeOffboardingBlocked.CODE, blocked.blockers()));
        recordBatchFailure(EmployeeOffboardingBlocked.CODE, employeeId);
      } catch (AccessDeniedException denied) {
        items.add(failed(employeeId, "ACCESS_DENIED", List.of()));
        recordBatchFailure("ACCESS_DENIED", null);
      } catch (OrganizationConflict conflict) {
        EmployeeStatusBatchItem stored;
        try {
          stored =
              storedItemAfterReauthorization(
                  actor, input.requestId(), employeeId, state.schoolId());
        } catch (AccessDeniedException denied) {
          items.add(failed(employeeId, "ACCESS_DENIED", List.of()));
          recordBatchFailure("ACCESS_DENIED", null);
          continue;
        }
        if (stored != null) items.add(stored);
        else {
          items.add(failed(employeeId, conflict.code(), List.of()));
          recordBatchFailure(conflict.code(), employeeId);
        }
      } catch (IllegalArgumentException invalid) {
        items.add(failed(employeeId, "INVALID_INPUT", List.of()));
        recordBatchFailure("INVALID_INPUT", employeeId);
      }
    }
    int succeeded = (int) items.stream().filter(EmployeeStatusBatchItem::ok).count();
    return new EmployeeStatusBatchResult(items.size(), succeeded, items.size() - succeeded, items);
  }

  @Override
  public Optional<EmployeeStatusBatchResult> history(UUID requestId) {
    if (requestId == null) throw new IllegalArgumentException("需要请求身份");
    var actor = actors.requireResource("EMPLOYEE", true);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("EMPLOYEE", true);
          var previous =
              sql.fetchOne(
                  "select school_id,employee_ids from organization.employee_status_batch_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  current.tenantId(),
                  current.accountId(),
                  requestId);
          if (previous == null) return Optional.empty();
          UUID schoolId = previous.get("school_id", UUID.class);
          if (!current.schools().contains(schoolId)) throw new AccessDeniedException("学校不可维护");
          var employeeIds = uuidList(previous, "employee_ids");
          employeeDepartmentAccess.requireInTransaction(employeeIds, true);
          var completed = completedItems(current, requestId, schoolId);
          var items = new ArrayList<EmployeeStatusBatchItem>();
          for (UUID id : employeeIds)
            items.add(completed.getOrDefault(id, failed(id, "NOT_COMPLETED", List.of())));
          int succeeded = completed.size();
          return Optional.of(
              new EmployeeStatusBatchResult(
                  items.size(), succeeded, items.size() - succeeded, items));
        });
  }

  private void validate(
      UUID schoolId,
      List<EmployeeStatusMember> employees,
      Boolean targetActive,
      LocalDate effectiveDate,
      Long expectedCount) {
    if (schoolId == null
        || employees == null
        || targetActive == null
        || effectiveDate == null
        || expectedCount == null) throw new IllegalArgumentException("需要学校、员工、目标状态、生效日期和确认人数");
    if (employees.isEmpty() || employees.size() > MAX_BATCH)
      throw new IllegalArgumentException("请选择 1–100 名员工");
    if (expectedCount != employees.size()) throw new IllegalArgumentException("确认人数与所选员工不一致");
    Set<UUID> seen = new HashSet<>();
    for (var member : employees)
      if (member == null
          || member.employeeId() == null
          || member.expectedVersion() == null
          || member.expectedVersion() < 0
          || !seen.add(member.employeeId())) throw new IllegalArgumentException("员工身份、版本无效或员工重复");
  }

  private String transitionError(
      long expectedVersion,
      long version,
      boolean currentActive,
      boolean targetActive,
      LocalDate hireDate,
      LocalDate terminationDate,
      LocalDate effectiveDate) {
    if (version != expectedVersion) return "VERSION_CONFLICT";
    if (currentActive == targetActive) return "ALREADY_IN_TARGET_STATUS";
    if (!targetActive && hireDate != null && effectiveDate.isBefore(hireDate))
      return "EMPLOYMENT_DATE_INVALID";
    if (targetActive && terminationDate != null && !effectiveDate.isAfter(terminationDate))
      return "EMPLOYMENT_DATE_INVALID";
    return null;
  }

  private Map<UUID, Record> employees(UUID schoolId, List<EmployeeStatusMember> members) {
    var ids = members.stream().map(EmployeeStatusMember::employeeId).toList();
    String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    var args = new ArrayList<Object>(ids);
    args.add(schoolId);
    var result = new LinkedHashMap<UUID, Record>();
    sql.fetch(
            "select id,version,active,hire_date,termination_date from organization.employee"
                + " where id in ("
                + marks
                + ") and school_id=?",
            args.toArray())
        .forEach(row -> result.put(row.get("id", UUID.class), row));
    employeeDepartmentAccess.requireInTransaction(
        members.stream().map(EmployeeStatusMember::employeeId).toList(), true);
    return result;
  }

  private BatchState begin(Actor actor, EmployeeStatusBatchRequest input, String fingerprint) {
    schoolGuard.lock(actor.tenantId());
    var current = actors.requireResourceInTransaction("EMPLOYEE", true);
    if (!current.schools().contains(input.schoolId())) throw new AccessDeniedException("学校不可维护");
    sql.fetch(
        "select pg_advisory_xact_lock(hashtextextended(?,0))",
        "employee-status-batch:"
            + current.tenantId()
            + ":"
            + current.accountId()
            + ":"
            + input.requestId());
    var previous =
        sql.fetchOne(
            "select school_id,target_active,effective_date,employee_ids,expected_versions,fingerprint"
                + " from organization.employee_status_batch_request where tenant_id=? and actor_id=? and request_id=?",
            current.tenantId(),
            current.accountId(),
            input.requestId());
    if (previous != null) {
      if (!fingerprint.equals(previous.get("fingerprint", String.class)))
        throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
      UUID schoolId = previous.get("school_id", UUID.class);
      if (!input.schoolId().equals(schoolId) || !current.schools().contains(schoolId))
        throw new AccessDeniedException("学校不可维护");
      var employeeIds = uuidList(previous, "employee_ids");
      employeeDepartmentAccess.requireInTransaction(employeeIds, true);
      return new BatchState(
          schoolId,
          Boolean.TRUE.equals(previous.get("target_active", Boolean.class)),
          previous.get("effective_date", LocalDate.class),
          employeeIds,
          longList(previous, "expected_versions"),
          completedItems(current, input.requestId(), schoolId));
    }
    schoolGuard.requireActive(input.schoolId());
    var rows = employees(input.schoolId(), input.employees());
    if (rows.size() != input.employees().size()) throw new AccessDeniedException("员工不可访问");
    var ids = input.employees().stream().map(EmployeeStatusMember::employeeId).toList();
    var versions = input.employees().stream().map(EmployeeStatusMember::expectedVersion).toList();
    sql.execute(
        "insert into organization.employee_status_batch_request"
            + "(tenant_id,actor_id,request_id,school_id,target_active,effective_date,employee_ids,expected_versions,fingerprint)"
            + " values (?,?,?,?,?,?,?::uuid[],?::bigint[],?)",
        current.tenantId(),
        current.accountId(),
        input.requestId(),
        input.schoolId(),
        input.targetActive(),
        input.effectiveDate(),
        uuidArray(ids),
        longArray(versions),
        fingerprint);
    return new BatchState(
        input.schoolId(),
        input.targetActive(),
        input.effectiveDate(),
        ids,
        versions,
        new LinkedHashMap<>());
  }

  private EmployeeStatusBatchItem applyOne(
      UUID tenantId, BatchState state, UUID requestId, UUID employeeId, long expectedVersion) {
    schoolGuard.lock(tenantId);
    var current = actors.requireResourceInTransaction("EMPLOYEE", true);
    if (!current.schools().contains(state.schoolId())) throw new AccessDeniedException("学校不可维护");
    var stored = storedItemInTransaction(current, requestId, employeeId, state.schoolId());
    if (stored != null) return stored;
    schoolGuard.requireActive(state.schoolId());
    var updated =
        resources.updateEmployeeStatus(
            employeeId, expectedVersion, state.targetActive(), state.effectiveDate());
    sql.execute(
        "insert into organization.employee_status_batch_item"
            + "(tenant_id,actor_id,request_id,employee_id,school_id,active,version,hire_date,termination_date)"
            + " values (?,?,?,?,?,?,?,?,?)",
        current.tenantId(),
        current.accountId(),
        requestId,
        employeeId,
        state.schoolId(),
        updated.active(),
        updated.version(),
        updated.hireDate(),
        updated.terminationDate());
    return new EmployeeStatusBatchItem(
        employeeId,
        true,
        null,
        updated.version(),
        updated.active(),
        updated.hireDate(),
        updated.terminationDate(),
        List.of());
  }

  private Map<UUID, EmployeeStatusBatchItem> completedItems(
      Actor actor, UUID requestId, UUID schoolId) {
    var result = new LinkedHashMap<UUID, EmployeeStatusBatchItem>();
    sql.fetch(
            "select employee_id,school_id,active,version,hire_date,termination_date"
                + " from organization.employee_status_batch_item where tenant_id=? and actor_id=?"
                + " and request_id=? and school_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId,
            schoolId)
        .forEach(
            row -> {
              UUID id = row.get("employee_id", UUID.class);
              if (!schoolId.equals(row.get("school_id", UUID.class)))
                throw new AccessDeniedException("员工不可访问");
              result.put(
                  id,
                  new EmployeeStatusBatchItem(
                      id,
                      true,
                      null,
                      row.get("version", Long.class),
                      row.get("active", Boolean.class),
                      row.get("hire_date", LocalDate.class),
                      row.get("termination_date", LocalDate.class),
                      List.of()));
            });
    if (!result.isEmpty()) employeeDepartmentAccess.requireInTransaction(result.keySet(), true);
    return result;
  }

  private EmployeeStatusBatchItem storedItemInTransaction(
      Actor actor, UUID requestId, UUID employeeId, UUID schoolId) {
    var row =
        sql.fetchOne(
            "select school_id,active,version,hire_date,termination_date"
                + " from organization.employee_status_batch_item where tenant_id=? and actor_id=?"
                + " and request_id=? and employee_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId,
            employeeId);
    if (row == null) return null;
    if (!schoolId.equals(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("员工不可访问");
    return new EmployeeStatusBatchItem(
        employeeId,
        true,
        null,
        row.get("version", Long.class),
        row.get("active", Boolean.class),
        row.get("hire_date", LocalDate.class),
        row.get("termination_date", LocalDate.class),
        List.of());
  }

  private EmployeeStatusBatchItem storedItemAfterReauthorization(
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
            FailureAudit.Action.ORGANIZATION_EMPLOYEE_BATCH_STATUS,
            RequestTrace.source() == null ? RequestTrace.Source.APPLICATION : RequestTrace.source(),
            FailureAudit.Result.REJECTED,
            code,
            resource));
  }

  private static EmployeeStatusBatchItem failed(
      UUID employeeId, String code, List<EmployeeOffboardingBlocker> blockers) {
    return new EmployeeStatusBatchItem(employeeId, false, code, null, null, null, null, blockers);
  }

  private static String fingerprint(EmployeeStatusBatchRequest input) {
    String canonical =
        "schoolId="
            + input.schoolId()
            + "\ntargetActive="
            + input.targetActive()
            + "\neffectiveDate="
            + input.effectiveDate()
            + "\nexpectedCount="
            + input.expectedCount()
            + "\nmembers="
            + input.employees().stream()
                .sorted(Comparator.comparing(EmployeeStatusMember::employeeId))
                .map(member -> member.employeeId() + ":" + member.expectedVersion())
                .collect(java.util.stream.Collectors.joining(","));
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("无法计算批量请求指纹", unavailable);
    }
  }

  private static String uuidArray(List<UUID> values) {
    return values.stream()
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
      boolean targetActive,
      LocalDate effectiveDate,
      List<UUID> employeeIds,
      List<Long> expectedVersions,
      Map<UUID, EmployeeStatusBatchItem> completed) {}
}
