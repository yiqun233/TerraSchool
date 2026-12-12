package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuditSubject;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.*;
import org.teraschool.platform.api.BusinessAudit;
import org.teraschool.platform.api.FailureAudit;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 部门层级、负责人和启停的真实 PostgreSQL 用例实现。
 *
 * <p>部门仍是 organization.unit 的 DEPARTMENT 节点，不重建组织系统。所有写入先取学校级组织锁， 再在同一事务内复权、
 * 复查学校状态、版本、父级和负责人；读写都受租户 RLS 与学校范围约束。父级自指由请求校验和数据库 CHECK 双重拒绝，
 * 循环在机构锁内用递归查询拒绝；历史数据中的异常树不自动修复。部门停用只改自身状态，不级联下级、成员或历史关系。
 */
@Service
public class DepartmentMaintenance implements DepartmentManagement {
  private static final int MAX_BATCH = 500;
  private static final int MAX_REMARK = 500;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * 沿 parent_id 向上的祖先链；path 去重让历史环也能终止。
   *
   * <p>递归只追加尚未出现在路径中的父节点，因此遇到回指时停止；调用方再检查“父节点是否已在路径中”， 以识别上级链自身成环。参数为起点部门 ID。
   */
  private static final String ANCESTOR_PATH_CTE =
      "with recursive ancestors as ("
          + " select id,parent_id,array[id] as path from organization.unit"
          + " where id=? and kind='DEPARTMENT'"
          + " union all"
          + " select u.id,u.parent_id,a.path||u.id from organization.unit u"
          + " join ancestors a on u.id=a.parent_id"
          + " where u.kind='DEPARTMENT' and not (u.id = any(a.path))) ";

  /** 查询部门时统一带出父级与负责人姓名；员工按租户身份关联，访问学校仍由共享关系控制。 */
  static final String DEPARTMENT_SELECT =
      "select d.id,d.school_id,d.name,d.code,d.remark,d.active,d.version,d.parent_id,"
          + "p.name as parent_name,p.code as parent_code,"
          + "d.leader_employee_id,e.name as leader_employee_name,d.leader_name,"
          + "d.legacy_code,d.legacy_school_code,d.legacy_parent_code,d.legacy_memo,"
          + "d.legacy_leader_code,d.legacy_leader_name,d.legacy_active,"
          + "d.legacy_teaching_item_code,"
          + "d.legacy_pr_distribution"
          + " from organization.unit d"
          + " left join organization.unit p"
          + " on p.tenant_id=d.tenant_id and p.id=d.parent_id and p.kind='DEPARTMENT'"
          + " left join organization.employee e"
          + " on e.tenant_id=d.tenant_id and e.id=d.leader_employee_id";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final BusinessAudit audit;
  private final FailureAudit failures;
  private final SchoolWriteGuard schoolGuard;
  private final DepartmentStateChecks stateChecks;

  public DepartmentMaintenance(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      BusinessAudit audit,
      FailureAudit failures,
      SchoolWriteGuard schoolGuard,
      DepartmentStateChecks stateChecks) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.audit = audit;
    this.failures = failures;
    this.schoolGuard = schoolGuard;
    this.stateChecks = stateChecks;
  }

  @Override
  public DepartmentView create(CreateDepartment input) {
    var actor = actors.requireOrganizationMaintainer();
    if (input == null || input.requestId() == null || input.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份和学校");
    String name = validName(input.name());
    String code = optionalText(input.code(), 50, "部门编码");
    String remark = optionalText(input.remark(), MAX_REMARK, "备注");
    String leaderName = optionalText(input.leaderName(), 100, "负责人姓名");
    UUID schoolId = input.schoolId();
    UUID parentId = input.parentId();
    requireSchool(actor, schoolId);
    String canonical = createCanonical(input, name, code, remark, leaderName);
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          requireSchool(current, schoolId);
          schoolGuard.requireActive(schoolId);
          // 同一主体同一请求号串行；跨进程重试也只产生一次部门事实。
          sql.fetch(
              "select pg_advisory_xact_lock(hashtextextended(?,0))",
              "department-create:"
                  + current.tenantId()
                  + ":"
                  + current.accountId()
                  + ":"
                  + input.requestId());
          var previous =
              sql.fetchOne(
                  "select input_json,created_json from organization.department_creation_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  current.tenantId(),
                  current.accountId(),
                  input.requestId());
          if (previous != null) {
            if (!JSON.readTree(canonical)
                .equals(JSON.readTree(previous.get("input_json").toString())))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            // 返回首次创建的视图；后来改名/调整上级不会改写这次请求的历史结果。
            return JSON.readValue(previous.get("created_json").toString(), DepartmentView.class);
          }
          if (parentId != null) {
            requireParent(current, schoolId, parentId, true);
            // 历史活跃环里的父级仍可能通过“父级可用”检查；新建不能继续给它增加后代。
            requireAcyclicParentChain(parentId);
          }
          String resolvedLeaderName = leaderName;
          if (input.leaderEmployeeId() != null) {
            var employee = leaderRow(input.leaderEmployeeId(), schoolId, current.tenantId(), true);
            resolvedLeaderName = employee.get("name", String.class);
          }
          UUID id;
          try {
            id =
                sql.fetchOne(
                        "insert into organization.unit"
                            + "(tenant_id,school_id,kind,name,code,remark,parent_id,parent_kind,"
                            + "leader_employee_id,leader_name)"
                            + " values (?,?,'DEPARTMENT',?,?,?,?,?,?,?) returning id",
                        current.tenantId(),
                        schoolId,
                        name,
                        code,
                        remark,
                        parentId,
                        parentId == null ? null : "DEPARTMENT",
                        input.leaderEmployeeId(),
                        resolvedLeaderName)
                    .get(0, UUID.class);
          } catch (DuplicateKeyException duplicate) {
            if (Objects.toString(duplicate.getMessage(), "").contains("unit_department_code"))
              throw new OrganizationConflict("DEPARTMENT_CODE_EXISTS");
            throw duplicate;
          }
          DepartmentView view = viewById(id);
          sql.execute(
              "insert into organization.department_creation_request"
                  + "(tenant_id,actor_id,request_id,input_json,created_json)"
                  + " values (?,?,?,?::jsonb,?::jsonb)",
              current.tenantId(),
              current.accountId(),
              input.requestId(),
              canonical,
              JSON.writeValueAsString(view));
          // 名称列只放部门名称；完整资料快照进 detail_after，避免 JSON 超过 varchar(100) 回滚业务事务。
          audit(
              current,
              "ORGANIZATION_DEPARTMENT_CREATE",
              id,
              schoolId,
              null,
              view.name(),
              null,
              profileJson(view));
          return view;
        });
  }

  @Override
  public DepartmentView update(UUID id, UpdateDepartment input) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0) throw new IllegalArgumentException("需要部门身份和有效版本");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          var row = departmentRowForUpdate(id, current);
          requireNotDeleted(row);
          UUID schoolId = row.get("school_id", UUID.class);
          requireSchool(current, schoolId);
          schoolGuard.requireActive(schoolId);
          long version = row.get("version", Long.class);
          if (version != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          String name =
              input.name() == null ? row.get("name", String.class) : validName(input.name());
          String code = optionalText(input.code(), row.get("code", String.class), 50, "部门编码");
          String remark =
              optionalText(input.remark(), row.get("remark", String.class), MAX_REMARK, "备注");
          String leaderName =
              optionalText(input.leaderName(), row.get("leader_name", String.class), 100, "负责人姓名");
          UUID leaderEmployee = row.get("leader_employee_id", UUID.class);
          if (Boolean.TRUE.equals(input.clearLeaderEmployee()) && input.leaderEmployeeId() != null)
            throw new IllegalArgumentException("解除负责人关联时不能再指定员工");
          if (Boolean.TRUE.equals(input.clearLeaderEmployee())) leaderEmployee = null;
          if (input.leaderEmployeeId() != null) {
            var employee = leaderRow(input.leaderEmployeeId(), schoolId, current.tenantId(), false);
            boolean changedAssociation =
                !input.leaderEmployeeId().equals(row.get("leader_employee_id", UUID.class));
            if (!Boolean.TRUE.equals(employee.get("active", Boolean.class)) && changedAssociation)
              throw new OrganizationConflict("DEPARTMENT_LEADER_INACTIVE");
            leaderEmployee = input.leaderEmployeeId();
            if (changedAssociation) {
              // 只有新建立或换负责人关联才用员工当前姓名更新快照；员工以后停用或改名，原姓名仍保留。
              leaderName = employee.get("name", String.class);
            } else {
              // 重复保存同一关联时保留已存快照，不因员工改名或表单重送而覆盖；当前姓名仍由视图读取。
              leaderName = row.get("leader_name", String.class);
            }
          }
          try {
            var changed =
                sql.fetchOne(
                    "update organization.unit set name=?,code=?,remark=?,leader_employee_id=?,"
                        + "leader_name=?,version=version+1"
                        + " where id=? and version=? and kind='DEPARTMENT' returning id",
                    name,
                    code,
                    remark,
                    leaderEmployee,
                    leaderName,
                    id,
                    version);
            if (changed == null) throw new OrganizationConflict("VERSION_CONFLICT");
          } catch (DuplicateKeyException duplicate) {
            if (Objects.toString(duplicate.getMessage(), "").contains("unit_department_code"))
              throw new OrganizationConflict("DEPARTMENT_CODE_EXISTS");
            throw duplicate;
          }
          DepartmentView after = viewById(id);
          audit(
              current,
              "ORGANIZATION_DEPARTMENT_UPDATE",
              id,
              schoolId,
              row.get("name", String.class),
              after.name(),
              profileJson(row),
              profileJson(after));
          return after;
        });
  }

  @Override
  public DepartmentView move(UUID id, MoveDepartment input) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0) throw new IllegalArgumentException("需要部门身份和有效版本");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          return moveLocked(current, id, input.expectedVersion(), input.parentId(), null, null);
        });
  }

  /**
   * 单项与批量共用的移动校验。
   *
   * <p>{@code requiredSchoolId} 非空时（批量入口）先按请求学校+部门 ID 取锁行，同租户他校、他租户、 不存在或非部门 ID
   * 统一按不可访问拒绝；为空时（单项入口）沿用当前账号可维护学校范围。
   */
  private DepartmentView moveLocked(
      Actor current,
      UUID id,
      long expectedVersion,
      UUID parentId,
      UUID requiredSchoolId,
      UUID requestId) {
    var row =
        requiredSchoolId == null
            ? departmentRowForUpdate(id, current)
            : departmentRowForUpdateInSchool(id, current, requiredSchoolId);
    requireNotDeleted(row);
    UUID schoolId = row.get("school_id", UUID.class);
    requireSchool(current, schoolId);
    schoolGuard.requireActive(schoolId);
    long version = row.get("version", Long.class);
    if (version != expectedVersion) throw new OrganizationConflict("VERSION_CONFLICT");
    UUID beforeParent = row.get("parent_id", UUID.class);
    if (Objects.equals(beforeParent, parentId)) {
      // 目标上级未变：幂等成功，不递增版本，也不覆盖其他字段的并发修改。
      return viewById(id);
    }
    if (parentId != null) {
      requireParent(current, schoolId, parentId, true);
      requireAcyclicParentChain(parentId);
      requireMoveTargetOutsideOwnSubtree(id, parentId);
    }
    var changed =
        sql.fetchOne(
            "update organization.unit set parent_id=?,parent_kind=?,version=version+1"
                + " where id=? and version=? and kind='DEPARTMENT' returning id",
            parentId,
            parentId == null ? null : "DEPARTMENT",
            id,
            version);
    if (changed == null) throw new OrganizationConflict("VERSION_CONFLICT");
    DepartmentView after = viewById(id);
    auditWithRequest(
        current,
        "ORGANIZATION_DEPARTMENT_PARENT",
        id,
        schoolId,
        row.get("name", String.class),
        row.get("name", String.class),
        parentJson(beforeParent),
        parentJson(parentId),
        requestId);
    return after;
  }

  @Override
  public DepartmentView changeStatus(UUID id, UpdateDepartmentStatus input) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.active() == null) throw new IllegalArgumentException("需要部门身份、版本和目标状态");
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          return changeStatusLocked(current, id, input, null, null);
        });
  }

  /**
   * 调用方已取得机构写锁并在同一事务内复权；本方法只做目标部门复查、阻断检查和状态写入。
   *
   * <p>批量入口传入请求学校后，锁行查询必须先按 school_id 过滤，避免可维护多校的主体把其他学校的部门 混进本批；其他租户、不存在和非部门 ID 也统一得到
   * ACCESS_DENIED，不泄露版本、状态或阻断。
   */
  private DepartmentView changeStatusLocked(
      Actor current, UUID id, UpdateDepartmentStatus input, UUID requiredSchoolId, UUID requestId) {
    var row =
        requiredSchoolId == null
            ? departmentRowForUpdate(id, current)
            : departmentRowForUpdateInSchool(id, current, requiredSchoolId);
    requireNotDeleted(row);
    UUID schoolId = row.get("school_id", UUID.class);
    requireSchool(current, schoolId);
    schoolGuard.requireActive(schoolId);
    long version = row.get("version", Long.class);
    if (version != input.expectedVersion()) throw new OrganizationConflict("VERSION_CONFLICT");
    boolean active = Boolean.TRUE.equals(row.get("active", Boolean.class));
    if (active == input.active()) return viewById(id);
    if (!input.active()) {
      var blockers = stateChecks.blockers(schoolId, id);
      if (!blockers.items().isEmpty())
        throw new OrganizationBlocked("DEPARTMENT_HAS_BLOCKERS", blockers.items());
    } else if (row.get("parent_id", UUID.class) != null) {
      // 恢复沿用原上级；但父级已停用时不能把节点恢复成“可用父级下的活跃子级”，避免破坏树的可操作前提。
      UUID parentId = row.get("parent_id", UUID.class);
      requireParent(current, schoolId, parentId, true);
      // 历史异常树可能已有活跃环；恢复不改变父边，但也不能把环里的节点重新标成可用。
      requireAcyclicParentChain(parentId);
    }
    var changed =
        sql.fetchOne(
            "update organization.unit set active=?,version=version+1"
                + " where id=? and version=? and kind='DEPARTMENT' returning id",
            input.active(),
            id,
            version);
    if (changed == null) throw new OrganizationConflict("VERSION_CONFLICT");
    DepartmentView after = viewById(id);
    auditWithRequest(
        current,
        "ORGANIZATION_DEPARTMENT_STATUS",
        id,
        schoolId,
        row.get("name", String.class),
        row.get("name", String.class),
        statusJson(row),
        JSON.writeValueAsString(Map.of("active", input.active(), "version", version + 1)),
        requestId);
    return after;
  }

  @Override
  public DepartmentBlockers deletionBlockers(UUID id) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null) throw new IllegalArgumentException("需要部门身份");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireOrganizationMaintainerInTransaction();
          var row = departmentRow(id, current);
          return stateChecks.deletionBlockers(row.get("school_id", UUID.class), id);
        });
  }

  @Override
  public DepartmentView delete(UUID id, DeleteDepartment input) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null || input == null || input.expectedVersion() == null) {
      throw new IllegalArgumentException("需要部门身份、版本和删除原因");
    }
    var reason = deleteReason(input.reason());
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          return deleteLocked(current, id, input, reason);
        });
  }

  /**
   * 调用方已取得机构写锁；本方法复查版本与引用后只写删除标记。
   *
   * <p>已删除的部门按幂等处理：同版本重放返回当前视图，不重复报冲突，也不改写删除原因。
   */
  private DepartmentView deleteLocked(
      Actor current, UUID id, DeleteDepartment input, String reason) {
    var row = departmentRowForUpdate(id, current);
    UUID schoolId = row.get("school_id", UUID.class);
    requireSchool(current, schoolId);
    schoolGuard.requireActive(schoolId);
    long version = row.get("version", Long.class);
    if (version != input.expectedVersion()) throw new OrganizationConflict("VERSION_CONFLICT");
    if (row.get("deleted_at") != null) return viewById(id);
    var blockers = stateChecks.deletionBlockers(schoolId, id);
    if (!blockers.items().isEmpty())
      throw new OrganizationBlocked("DEPARTMENT_HAS_REFERENCES", blockers.items());
    var changed =
        sql.fetchOne(
            "update organization.unit set deleted_at=CURRENT_TIMESTAMP,deleted_by=?,"
                + "delete_reason=?,version=version+1"
                + " where id=? and version=? and kind='DEPARTMENT' and deleted_at is null"
                + " returning id",
            current.accountId(),
            reason,
            id,
            version);
    if (changed == null) throw new OrganizationConflict("VERSION_CONFLICT");
    DepartmentView after = viewById(id);
    audit(
        current,
        "ORGANIZATION_DEPARTMENT_DELETE",
        id,
        schoolId,
        row.get("name", String.class),
        row.get("name", String.class),
        profileJson(row),
        deletionJson(reason, version + 1));
    return after;
  }

  @Override
  public DepartmentBlockers departmentBlockers(UUID id) {
    var actor = actors.requireOrganizationMaintainer();
    if (id == null) throw new IllegalArgumentException("需要部门身份");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireOrganizationMaintainerInTransaction();
          var row = departmentRow(id, current);
          return stateChecks.blockers(row.get("school_id", UUID.class), id);
        });
  }

  @Override
  public DepartmentBatchResult batchParent(BatchDepartmentParent input) {
    var actor = actors.requireOrganizationMaintainer();
    if (input == null) throw new IllegalArgumentException("需要批量部门请求");
    validateBatch(input.requestId(), input.schoolId(), input.members());
    UUID schoolId = input.schoolId();
    UUID parentId = input.parentId();
    requireSchool(actor, schoolId);
    var state =
        beginBatch(
            actor,
            input.requestId(),
            "PARENT",
            schoolId,
            parentId,
            null,
            input.members(),
            batchFingerprint("PARENT", schoolId, parentId, null, input.members()));
    var items = new ArrayList<DepartmentItem>();
    for (int index = 0; index < state.departmentIds().size(); index++) {
      UUID departmentId = state.departmentIds().get(index);
      long expectedVersion = state.expectedVersions().get(index);
      var completed = state.completed().get(departmentId);
      if (completed != null) {
        items.add(completed);
        continue;
      }
      try {
        items.add(
            tx.execute(
                actor.tenantId(),
                () ->
                    batchParentOne(
                        actor.tenantId(),
                        state.schoolId(),
                        state.parentId(),
                        input.requestId(),
                        departmentId,
                        expectedVersion)));
      } catch (AccessDeniedException denied) {
        // 越权目标不把 ID、版本或状态写入失败审计；调用方只得到统一拒绝。
        items.add(failed(departmentId, "ACCESS_DENIED", List.of(), null));
        recordBatchFailure(
            FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_PARENT, "ACCESS_DENIED", null);
      } catch (OrganizationBlocked blocked) {
        items.add(failed(departmentId, blocked.code(), blocked.blockers(), null));
        recordBatchFailure(
            FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_PARENT, blocked.code(), departmentId);
      } catch (OrganizationConflict conflict) {
        DepartmentItem stored;
        try {
          stored =
              storedItemAfterReauthorization(
                  actor, input.requestId(), departmentId, state.schoolId());
        } catch (AccessDeniedException denied) {
          items.add(failed(departmentId, "ACCESS_DENIED", List.of(), null));
          recordBatchFailure(
              FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_PARENT, "ACCESS_DENIED", null);
          continue;
        }
        if (stored != null) {
          items.add(stored);
        } else {
          items.add(failed(departmentId, conflict.code(), List.of(), null));
          recordBatchFailure(
              FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_PARENT,
              conflict.code(),
              departmentId);
        }
      } catch (IllegalArgumentException invalid) {
        items.add(failed(departmentId, "INVALID_INPUT", List.of(), null));
        recordBatchFailure(
            FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_PARENT,
            "INVALID_INPUT",
            departmentId);
      }
    }
    int succeeded = (int) items.stream().filter(DepartmentItem::ok).count();
    return new DepartmentBatchResult(
        state.departmentIds().size(),
        succeeded,
        items.size() - succeeded,
        state.parentId(),
        null,
        items);
  }

  /**
   * 已开启租户事务；每项重新取得机构锁并复查权限、请求学校、版本、父级和循环。
   *
   * <p>进入业务写入前先读同一请求的成功记录：并发的迟到重试即使读到“尚未完成”的初始快照，也会在机构锁内 看到另一执行已提交的结果，不再重复移动或写第二条成功记录。
   */
  private DepartmentItem batchParentOne(
      UUID tenantId,
      UUID schoolId,
      UUID parentId,
      UUID requestId,
      UUID departmentId,
      long expectedVersion) {
    schoolGuard.lock(tenantId);
    var current = actors.requireOrganizationMaintainerInTransaction();
    requireSchool(current, schoolId);
    var stored = storedItemInTransaction(current, requestId, departmentId, schoolId);
    if (stored != null) return stored;
    schoolGuard.requireActive(schoolId);
    var view = moveLocked(current, departmentId, expectedVersion, parentId, schoolId, requestId);
    sql.execute(
        "insert into organization.department_batch_item"
            + "(tenant_id,actor_id,request_id,department_id,school_id,version,parent_id,active)"
            + " values (?,?,?,?,?,?,?,?)",
        current.tenantId(),
        current.accountId(),
        requestId,
        departmentId,
        schoolId,
        view.version(),
        view.parentId(),
        view.active());
    return new DepartmentItem(
        departmentId, true, null, view.version(), view.parentId(), view.active(), List.of());
  }

  @Override
  public DepartmentBatchResult batchStatus(BatchDepartmentStatus input) {
    var actor = actors.requireOrganizationMaintainer();
    if (input == null) throw new IllegalArgumentException("需要批量部门请求");
    validateBatch(input.requestId(), input.schoolId(), input.members());
    if (input.targetActive() == null) throw new IllegalArgumentException("需要目标状态");
    UUID schoolId = input.schoolId();
    boolean target = input.targetActive();
    requireSchool(actor, schoolId);
    var state =
        beginBatch(
            actor,
            input.requestId(),
            "STATUS",
            schoolId,
            null,
            target,
            input.members(),
            batchFingerprint("STATUS", schoolId, null, target, input.members()));
    var items = new ArrayList<DepartmentItem>();
    for (int index = 0; index < state.departmentIds().size(); index++) {
      UUID departmentId = state.departmentIds().get(index);
      long expectedVersion = state.expectedVersions().get(index);
      var completed = state.completed().get(departmentId);
      if (completed != null) {
        items.add(completed);
        continue;
      }
      try {
        items.add(
            tx.execute(
                actor.tenantId(),
                () ->
                    batchStatusOne(
                        actor.tenantId(),
                        state.schoolId(),
                        state.targetActive(),
                        input.requestId(),
                        departmentId,
                        expectedVersion)));
      } catch (AccessDeniedException denied) {
        items.add(failed(departmentId, "ACCESS_DENIED", List.of(), null));
        recordBatchFailure(
            FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_STATUS, "ACCESS_DENIED", null);
      } catch (OrganizationBlocked blocked) {
        // 停用被阻断时当前状态仍是可用；恢复失败时当前状态未知，不猜。
        items.add(
            failed(
                departmentId,
                blocked.code(),
                blocked.blockers(),
                state.targetActive() ? null : Boolean.TRUE));
        recordBatchFailure(
            FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_STATUS, blocked.code(), departmentId);
      } catch (OrganizationConflict conflict) {
        DepartmentItem stored;
        try {
          stored =
              storedItemAfterReauthorization(
                  actor, input.requestId(), departmentId, state.schoolId());
        } catch (AccessDeniedException denied) {
          items.add(failed(departmentId, "ACCESS_DENIED", List.of(), null));
          recordBatchFailure(
              FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_STATUS, "ACCESS_DENIED", null);
          continue;
        }
        if (stored != null) {
          items.add(stored);
        } else {
          items.add(failed(departmentId, conflict.code(), List.of(), null));
          recordBatchFailure(
              FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_STATUS,
              conflict.code(),
              departmentId);
        }
      } catch (IllegalArgumentException invalid) {
        items.add(failed(departmentId, "INVALID_INPUT", List.of(), null));
        recordBatchFailure(
            FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_STATUS,
            "INVALID_INPUT",
            departmentId);
      }
    }
    int succeeded = (int) items.stream().filter(DepartmentItem::ok).count();
    return new DepartmentBatchResult(
        state.departmentIds().size(),
        succeeded,
        items.size() - succeeded,
        null,
        state.targetActive(),
        items);
  }

  /** 已开启租户事务；每项重新取得机构锁并复查权限、请求学校、版本、阻断和父级状态。 */
  private DepartmentItem batchStatusOne(
      UUID tenantId,
      UUID schoolId,
      boolean targetActive,
      UUID requestId,
      UUID departmentId,
      long expectedVersion) {
    schoolGuard.lock(tenantId);
    var current = actors.requireOrganizationMaintainerInTransaction();
    requireSchool(current, schoolId);
    var stored = storedItemInTransaction(current, requestId, departmentId, schoolId);
    if (stored != null) return stored;
    schoolGuard.requireActive(schoolId);
    var view =
        changeStatusLocked(
            current,
            departmentId,
            new UpdateDepartmentStatus(expectedVersion, targetActive),
            schoolId,
            requestId);
    sql.execute(
        "insert into organization.department_batch_item"
            + "(tenant_id,actor_id,request_id,department_id,school_id,version,parent_id,active)"
            + " values (?,?,?,?,?,?,?,?)",
        current.tenantId(),
        current.accountId(),
        requestId,
        departmentId,
        schoolId,
        view.version(),
        view.parentId(),
        view.active());
    return new DepartmentItem(
        departmentId, true, null, view.version(), view.parentId(), view.active(), List.of());
  }

  private void validateBatch(UUID requestId, UUID schoolId, List<DepartmentMember> members) {
    if (requestId == null || schoolId == null) throw new IllegalArgumentException("需要请求身份和学校");
    if (members == null || members.isEmpty() || members.size() > MAX_BATCH)
      throw new IllegalArgumentException("请选择 1–500 个部门");
    Set<UUID> seen = new HashSet<>();
    for (var member : members) {
      if (member == null
          || member.departmentId() == null
          || member.expectedVersion() == null
          || member.expectedVersion() < 0) throw new IllegalArgumentException("每个部门都需要身份和非负版本");
      if (!seen.add(member.departmentId())) throw new IllegalArgumentException("部门重复");
    }
  }

  /**
   * 读取或创建批量请求身份。
   *
   * <p>同一账号同一 requestId 串行；指纹绑定动作、请求学校、目标上级/状态以及所选部门与各自确认版本。
   * 换参数重放直接拒绝。重放时从持久记录恢复原部门顺序、原目标版本和已成功项，并按当前账号重新授权、 复核部门仍属于同一学校且仍是 DEPARTMENT。
   */
  private BatchState beginBatch(
      Actor actor,
      UUID requestId,
      String action,
      UUID schoolId,
      UUID parentId,
      Boolean targetActive,
      List<DepartmentMember> members,
      String fingerprint) {
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireOrganizationMaintainerInTransaction();
          requireSchool(current, schoolId);
          var key =
              "department-batch:"
                  + current.tenantId()
                  + ":"
                  + current.accountId()
                  + ":"
                  + requestId;
          sql.fetch("select pg_advisory_xact_lock(hashtextextended(?,0))", key);
          var previous =
              sql.fetchOne(
                  "select action,school_id,parent_id,target_active,department_ids,"
                      + "expected_versions,fingerprint from organization.department_batch_request"
                      + " where tenant_id=? and actor_id=? and request_id=?",
                  current.tenantId(),
                  current.accountId(),
                  requestId);
          if (previous != null) {
            if (!fingerprint.equals(previous.get("fingerprint", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            UUID storedSchool = previous.get("school_id", UUID.class);
            if (!schoolId.equals(storedSchool)
                || !action.equals(previous.get("action", String.class)))
              throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
            // 读取历史结果仍复权：撤权后不能凭旧请求号继续读或续办。成功项逐条核对是否仍属于同一学校；
            // 未成功项交给逐项锁行查询，继续按请求学校拒绝他校/不存在/非部门 ID，不因混入他校 ID 让整批 500。
            requireSchool(current, storedSchool);
            var ids = uuidList(previous, "department_ids");
            return new BatchState(
                storedSchool,
                previous.get("parent_id", UUID.class),
                previous.get("target_active", Boolean.class),
                ids,
                longList(previous, "expected_versions"),
                completedItems(current, requestId, storedSchool));
          }
          schoolGuard.requireActive(schoolId);
          var ids = members.stream().map(DepartmentMember::departmentId).toList();
          var versions = members.stream().map(DepartmentMember::expectedVersion).toList();
          sql.execute(
              "insert into organization.department_batch_request"
                  + "(tenant_id,actor_id,request_id,action,school_id,parent_id,target_active,"
                  + "department_ids,expected_versions,fingerprint)"
                  + " values (?,?,?,?,?,?,?,?::uuid[],?::bigint[],?)",
              current.tenantId(),
              current.accountId(),
              requestId,
              action,
              schoolId,
              parentId,
              targetActive,
              uuidArray(ids),
              longArray(versions),
              fingerprint);
          return new BatchState(
              schoolId, parentId, targetActive, ids, versions, new LinkedHashMap<>());
        });
  }

  /** 已成功项的原始版本、父级和状态；读取时再次确认条目属于请求学校。 */
  private Map<UUID, DepartmentItem> completedItems(Actor current, UUID requestId, UUID schoolId) {
    var result = new LinkedHashMap<UUID, DepartmentItem>();
    sql.fetch(
            "select i.department_id,i.version,i.parent_id,i.active,"
                + "i.school_id as item_school_id,d.school_id as unit_school_id,d.kind as unit_kind"
                + " from organization.department_batch_item i"
                + " join organization.unit d on d.tenant_id=i.tenant_id and d.id=i.department_id"
                + " where i.tenant_id=? and i.actor_id=? and i.request_id=? and i.school_id=?",
            current.tenantId(),
            current.accountId(),
            requestId,
            schoolId)
        .forEach(
            row -> {
              UUID departmentId = row.get("department_id", UUID.class);
              requireStoredSchool(row, schoolId);
              result.put(
                  departmentId,
                  new DepartmentItem(
                      departmentId,
                      true,
                      null,
                      row.get("version", Long.class),
                      row.get("parent_id", UUID.class),
                      row.get("active", Boolean.class),
                      List.of()));
            });
    return result;
  }

  /** 机构锁内读取同一请求的历史成功项；没有记录时返回 null。 */
  private DepartmentItem storedItemInTransaction(
      Actor current, UUID requestId, UUID departmentId, UUID schoolId) {
    var row =
        sql.fetchOne(
            "select i.version,i.parent_id,i.active,i.school_id as item_school_id,"
                + "d.school_id as unit_school_id,d.kind as unit_kind"
                + " from organization.department_batch_item i"
                + " join organization.unit d on d.tenant_id=i.tenant_id and d.id=i.department_id"
                + " where i.tenant_id=? and i.actor_id=? and i.request_id=? and i.department_id=?",
            current.tenantId(),
            current.accountId(),
            requestId,
            departmentId);
    if (row == null) return null;
    requireStoredSchool(row, schoolId);
    return new DepartmentItem(
        departmentId,
        true,
        null,
        row.get("version", Long.class),
        row.get("parent_id", UUID.class),
        row.get("active", Boolean.class),
        List.of());
  }

  /** 冲突回退路径：重新开事务、取得机构锁并复权后，再判断另一执行是否已记录成功。 */
  private DepartmentItem storedItemAfterReauthorization(
      Actor actor, UUID requestId, UUID departmentId, UUID schoolId) {
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireOrganizationMaintainerInTransaction();
          requireSchool(current, schoolId);
          return storedItemInTransaction(current, requestId, departmentId, schoolId);
        });
  }

  private void requireStoredSchool(Record row, UUID schoolId) {
    if (!schoolId.equals(row.get("item_school_id", UUID.class))
        || !schoolId.equals(row.get("unit_school_id", UUID.class))
        || !"DEPARTMENT".equals(row.get("unit_kind", String.class)))
      throw new AccessDeniedException("部门不可访问");
  }

  private void recordBatchFailure(FailureAudit.Action action, String code, UUID resource) {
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
            action,
            RequestTrace.source() == null ? RequestTrace.Source.APPLICATION : RequestTrace.source(),
            FailureAudit.Result.REJECTED,
            code,
            resource));
  }

  private static String batchFingerprint(
      String action,
      UUID schoolId,
      UUID parentId,
      Boolean targetActive,
      List<DepartmentMember> members) {
    String canonical =
        "action="
            + action
            + "\nschoolId="
            + schoolId
            + "\nparentId="
            + (parentId == null ? "" : parentId)
            + "\ntargetActive="
            + (targetActive == null ? "" : targetActive)
            + "\nmembers="
            + members.stream()
                .sorted(java.util.Comparator.comparing(DepartmentMember::departmentId))
                .map(member -> member.departmentId() + ":" + member.expectedVersion())
                .collect(java.util.stream.Collectors.joining(","));
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("无法计算批量请求指纹", unavailable);
    }
  }

  private record BatchState(
      UUID schoolId,
      UUID parentId,
      Boolean targetActive,
      List<UUID> departmentIds,
      List<Long> expectedVersions,
      Map<UUID, DepartmentItem> completed) {}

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
        throw new IllegalStateException("无法读取批量请求部门", error);
      }
    }
    String text = Objects.toString(value, "").strip();
    if (text.startsWith("{") && text.endsWith("}")) {
      text = text.substring(1, text.length() - 1);
      if (text.isBlank()) return List.of();
      return java.util.Arrays.stream(text.split(",")).map(UUID::fromString).toList();
    }
    throw new IllegalStateException("批量请求部门格式无效");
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

  private static DepartmentItem failed(
      UUID id, String code, List<OrganizationStateCheck.Blocker> blockers, Boolean active) {
    return new DepartmentItem(id, false, code, null, null, active, blockers);
  }

  /**
   * 父级校验：只接受同校部门。
   *
   * <p>跨租户由 RLS 隔离、跨学校由 school_id 条件拒绝；这两种情况统一按“不可访问”处理，不泄露是否存在。
   * 同校但类型不是部门时返回稳定业务码，便于页面提示；新挂接要求父级可用。
   */
  private Record requireParent(Actor actor, UUID schoolId, UUID parentId, boolean requireActive) {
    var row =
        sql.fetchOne(
            "select id,school_id,kind,active,name,code,deleted_at from organization.unit"
                + " where id=? and school_id=? for update",
            parentId,
            schoolId);
    if (row == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("父部门不可访问");
    if (!"DEPARTMENT".equals(row.get("kind", String.class)))
      throw new OrganizationConflict("PARENT_NOT_DEPARTMENT");
    if (row.get("deleted_at") != null) throw new OrganizationConflict("PARENT_DELETED");
    if (requireActive) {
      if (!Boolean.TRUE.equals(row.get("active", Boolean.class)))
        throw new OrganizationConflict("PARENT_INACTIVE");
      // 父级自身可用还不够：历史异常树可能已有“可用中间层 + 停用祖先”。新挂接/恢复不能继续制造
      // 这种断裂，沿祖先链复查；UNION 去重保证历史环也能终止。
      var inactiveAncestor =
          sql.fetchOne(
              "with recursive ancestors as ("
                  + " select id,parent_id,active from organization.unit"
                  + " where id=? and kind='DEPARTMENT'"
                  + " union"
                  + " select u.id,u.parent_id,u.active from organization.unit u"
                  + " join ancestors a on u.id=a.parent_id"
                  + " where u.kind='DEPARTMENT')"
                  + " select 1 from ancestors where not active limit 1",
              parentId);
      if (inactiveAncestor != null) throw new OrganizationConflict("PARENT_INACTIVE");
    }
    return row;
  }

  /**
   * 上级链本身不得成环；新建和有父级的恢复复用这一层检查。
   *
   * <p>仅检查“父级链是否包含待操作节点”会漏掉另一类异常：父级链自身已经成环。新节点挂进去或把节点恢复为 可用，都会扩大已有异常。历史异常数据不在这里修复，只拒绝新的扩大行为。
   */
  private void requireAcyclicParentChain(UUID parentId) {
    if (parentId == null) return;
    var cycle =
        sql.fetchOne(
            ANCESTOR_PATH_CTE
                + "select 1 from ancestors a"
                + " join organization.unit u on u.id=a.parent_id and u.kind='DEPARTMENT'"
                + " where u.id = any(a.path) limit 1",
            parentId);
    if (cycle != null) throw new OrganizationConflict("PARENT_CYCLE");
  }

  /**
   * 移动动作额外要求：目标父级不能是自身或自身的后代。
   *
   * <p>迁出到学校直属或环外的合法上级仍允许，作为解除历史异常的纠错路径；这里只拒绝把节点挂回自己的子树。
   */
  private void requireMoveTargetOutsideOwnSubtree(UUID departmentId, UUID parentId) {
    if (parentId == null) return;
    if (parentId.equals(departmentId)) throw new OrganizationConflict("PARENT_SELF");
    var inParentChain =
        sql.fetchOne(
            ANCESTOR_PATH_CTE + "select 1 from ancestors where id=? limit 1",
            parentId,
            departmentId);
    if (inParentChain != null) throw new OrganizationConflict("PARENT_CYCLE");
  }

  private Record departmentRow(UUID id, Actor actor) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,code,remark,active,version,parent_id,leader_employee_id,"
                + "leader_name,legacy_code,legacy_school_code,legacy_parent_code,legacy_leader_code,"
                + "legacy_active,legacy_teaching_item_code,legacy_pr_distribution"
                + " from organization.unit where id=? and kind='DEPARTMENT'",
            id);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("部门不可访问");
    return row;
  }

  private Record departmentRowForUpdate(UUID id, Actor actor) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,code,remark,active,version,parent_id,leader_employee_id,"
                + "leader_name,legacy_code,legacy_school_code,legacy_parent_code,legacy_leader_code,"
                + "legacy_active,legacy_teaching_item_code,legacy_pr_distribution,deleted_at"
                + " from organization.unit where id=? and kind='DEPARTMENT' for update",
            id);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("部门不可访问");
    return row;
  }

  /**
   * 批量入口的锁行查询：必须同时匹配请求学校和部门 ID。
   *
   * <p>只按操作人可访问学校过滤会把“可维护多校”主体的他校部门混进本批；这里把学校作为查询条件， 同租户他校、他租户、不存在和非部门 ID 都只得到统一的
   * ACCESS_DENIED，不带版本、状态或阻断。
   */
  private Record departmentRowForUpdateInSchool(UUID id, Actor actor, UUID schoolId) {
    var row =
        sql.fetchOne(
            "select id,school_id,name,code,remark,active,version,parent_id,leader_employee_id,"
                + "leader_name,legacy_code,legacy_school_code,legacy_parent_code,legacy_leader_code,"
                + "legacy_active,legacy_teaching_item_code,legacy_pr_distribution,deleted_at"
                + " from organization.unit"
                + " where id=? and school_id=? and kind='DEPARTMENT' for update",
            id,
            schoolId);
    if (row == null || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("部门不可访问");
    return row;
  }

  private Record leaderRow(UUID id, UUID schoolId, UUID tenantId, boolean requireActive) {
    var row =
        sql.fetchOne(
            "select e.id,e.name,e.active,e.school_id from organization.employee e"
                + " where e.id=? and e.tenant_id=? for key share",
            id,
            tenantId);
    boolean local = row != null && schoolId.equals(row.get("school_id", UUID.class));
    boolean shared =
        row != null
            && sql.fetchExists(
                sql.selectOne()
                    .from("organization.employee_school_share")
                    .where(
                        "tenant_id=? and employee_id=? and target_school_id=?",
                        tenantId,
                        id,
                        schoolId));
    if (row == null || (!local && !shared))
      throw new OrganizationConflict("DEPARTMENT_LEADER_NOT_SHARED_TO_SCHOOL");
    if (requireActive && !Boolean.TRUE.equals(row.get("active", Boolean.class)))
      throw new OrganizationConflict("DEPARTMENT_LEADER_INACTIVE");
    return row;
  }

  private DepartmentView viewById(UUID id) {
    var row = sql.fetchOne(DEPARTMENT_SELECT + " where d.id=? and d.kind='DEPARTMENT'", id);
    if (row == null) throw new AccessDeniedException("部门不可访问");
    return view(row);
  }

  static DepartmentView view(Record row) {
    return new DepartmentView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("code", String.class),
        row.get("remark", String.class),
        Boolean.TRUE.equals(row.get("active", Boolean.class)),
        row.get("version", Long.class),
        row.get("parent_id", UUID.class),
        row.get("parent_name", String.class),
        row.get("parent_code", String.class),
        row.get("leader_employee_id", UUID.class),
        row.get("leader_employee_name", String.class),
        row.get("leader_name", String.class),
        row.get("legacy_code", String.class),
        row.get("legacy_school_code", String.class),
        row.get("legacy_parent_code", String.class),
        row.get("legacy_memo", String.class),
        row.get("legacy_leader_code", String.class),
        row.get("legacy_leader_name", String.class),
        row.get("legacy_active", Boolean.class),
        row.get("legacy_teaching_item_code", String.class),
        row.get("legacy_pr_distribution", Boolean.class));
  }

  /** 已软删的部门不再接受改名、换上级或启停，只有删除本身保持幂等返回。 */
  private static void requireNotDeleted(Record row) {
    if (row.get("deleted_at") != null) throw new OrganizationConflict("DEPARTMENT_DELETED");
  }

  private static String validName(String name) {
    if (name == null
        || name.isBlank()
        || name.length() > 100
        || name.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("部门名称须为1–100字符且不含控制字符");
    return name.strip();
  }

  private static String optionalText(String incoming, int limit, String label) {
    if (incoming == null) return null;
    return optionalText(incoming, null, limit, label);
  }

  private static String optionalText(String incoming, String current, int limit, String label) {
    if (incoming == null) return current;
    String value = incoming.strip();
    if (value.length() > limit || value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "不得超过" + limit + "字符且不能包含控制字符");
    return value.isEmpty() ? null : value;
  }

  private static String createCanonical(
      CreateDepartment input, String name, String code, String remark, String leaderName) {
    var map = new LinkedHashMap<String, Object>();
    map.put("schoolId", input.schoolId().toString());
    map.put("parentId", input.parentId() == null ? "" : input.parentId().toString());
    map.put("name", name);
    map.put("code", Objects.toString(code, ""));
    map.put("remark", Objects.toString(remark, ""));
    map.put(
        "leaderEmployeeId",
        input.leaderEmployeeId() == null ? "" : input.leaderEmployeeId().toString());
    map.put("leaderName", Objects.toString(leaderName, ""));
    return JSON.writeValueAsString(map);
  }

  private static String profileJson(Record row) {
    return profileJson(
        row.get("name", String.class),
        row.get("code", String.class),
        row.get("remark", String.class),
        row.get("leader_employee_id", UUID.class),
        row.get("leader_name", String.class),
        row.get("parent_id", UUID.class),
        row.get("active", Boolean.class),
        row.get("version", Long.class));
  }

  private static String profileJson(DepartmentView view) {
    return profileJson(
        view.name(),
        view.code(),
        view.remark(),
        view.leaderEmployeeId(),
        view.leaderName(),
        view.parentId(),
        view.active(),
        view.version());
  }

  /**
   * 部门资料快照只保留当前业务字段，不复制视图里的旧库迁移列。
   *
   * <p>创建、修改的前后快照都写入 detail_before/detail_after text；名称列另走 old_name/new_name， 两者的长度边界互不牵连。
   */
  private static String profileJson(
      String name,
      String code,
      String remark,
      UUID leaderEmployeeId,
      String leaderName,
      UUID parentId,
      Boolean active,
      Long version) {
    var map = new LinkedHashMap<String, Object>();
    map.put("name", name);
    map.put("code", code);
    map.put("remark", remark);
    map.put("leaderEmployeeId", leaderEmployeeId);
    map.put("leaderName", leaderName);
    map.put("parentId", parentId);
    map.put("active", active);
    map.put("version", version);
    return JSON.writeValueAsString(map);
  }

  private static String parentJson(UUID parentId) {
    return JSON.writeValueAsString(Map.of("parentId", parentId == null ? "" : parentId.toString()));
  }

  private static String statusJson(Record row) {
    return JSON.writeValueAsString(
        Map.of(
            "active", row.get("active", Boolean.class),
            "version", row.get("version", Long.class)));
  }

  /** 删除原因必填、限长并拒绝控制字符；保存去掉首尾空白后的原文。 */
  private static String deleteReason(String value) {
    var trimmed = value == null ? "" : value.strip();
    if (trimmed.isEmpty()
        || trimmed.length() > 200
        || trimmed.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("删除原因必填且不得超过200字符");
    }
    return trimmed;
  }

  private static String deletionJson(String reason, long version) {
    return JSON.writeValueAsString(Map.of("deleted", true, "reason", reason, "version", version));
  }

  /** 批量动作把持久 requestId 合并进 after JSON，保留原有业务快照且不占用名称列。 */
  private static String withRequestId(String detailAfter, UUID requestId) {
    var detail = (ObjectNode) JSON.readTree(detailAfter);
    detail.put("requestId", requestId.toString());
    return JSON.writeValueAsString(detail);
  }

  /** 名称列只传部门名称；批量动作的 requestId 归属 detail_after 的实际业务快照。 */
  private void auditWithRequest(
      Actor actor,
      String action,
      UUID resource,
      UUID school,
      String beforeName,
      String afterName,
      String detailBefore,
      String detailAfter,
      UUID requestId) {
    audit(
        actor,
        action,
        resource,
        school,
        beforeName,
        afterName,
        detailBefore,
        requestId == null ? detailAfter : withRequestId(detailAfter, requestId));
  }

  private void requireSchool(Actor actor, UUID school) {
    if (!actor.schools().contains(school)) throw new AccessDeniedException("无学校维护权限");
  }

  private void audit(
      Actor actor,
      String action,
      UUID resource,
      UUID school,
      String beforeName,
      String afterName,
      String detailBefore,
      String detailAfter) {
    audit.append(
        actor.tenantId(),
        actor.accountId(),
        action,
        resource,
        school,
        beforeName,
        afterName,
        detailBefore,
        detailAfter);
  }
}
