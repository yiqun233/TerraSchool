package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.Supervision;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import tools.jackson.databind.json.JsonMapper;

/**
 * 员工直属主管关系与下属团队展开。
 *
 * <p>主管链读取统一用 with recursive 从锚点向下展开；写入拒绝自指、跨校、停用主管与成环，成环检测沿新主管向上回溯。读接口不改变数据范围： {@link
 * #teamScopes(Collection, UUID)} 返回的是当前账号自己的下属账号，由调用模块把它与角色下属团队范围配置组合成列表谓词。
 *
 * <p>员工主管部门范围（校区/部门）继续由 {@link EmployeeDepartmentAccess} 把关，避免借主管字段绕过员工目录授权。
 */
@Service
public class SupervisionService implements Supervision {
  private static final String ACTION = "EMPLOYEE_SUPERVISOR_MAINTAIN";
  private static final int CYCLE_CHECK_DEPTH = 100;
  private static final int MAX_REASON = 200;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolWriteGuard schoolGuard;
  private final EmployeeDepartmentAccess departmentAccess;
  private final JsonMapper json = JsonMapper.builder().build();

  public SupervisionService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      EmployeeDepartmentAccess departmentAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.departmentAccess = departmentAccess;
  }

  @Override
  public SupervisorView supervisorOf(UUID employeeId) {
    if (employeeId == null) throw new IllegalArgumentException("需要员工身份");
    var actor = actors.requireResource("EMPLOYEE", false);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var employee = requireEmployee(actor, employeeId, false);
          UUID school = employee.get("school_id", UUID.class);
          return supervisorView(employeeId, school, employee.get("manager_id", UUID.class));
        });
  }

  @Override
  public List<UUID> teamMemberIds(UUID schoolId, UUID accountId, boolean includeIndirect) {
    if (schoolId == null || accountId == null) return List.of();
    var permissions = actors.permissions();
    if (permissions.tenantId() == null) throw new AccessDeniedException("缺少租户上下文");
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var identity = actors.requireIdentityInTransaction();
          if (!identity.accountId().equals(accountId))
            throw new AccessDeniedException("只能查询本人下属团队");
          // 学校范围由调用方（工作台/列表查询）授权后传入；此处只保证查询的是本人下属团队。
          var employeeId = managerEmployeeId(schoolId, accountId);
          if (employeeId == null) return List.of();
          return teamMembers(employeeId, schoolId, includeIndirect).stream()
              .map(TeamMemberView::accountId)
              .toList();
        });
  }

  @Override
  public List<TeamMemberView> teamOf(
      UUID schoolId, UUID managerEmployeeId, boolean includeIndirect) {
    if (schoolId == null || managerEmployeeId == null)
      throw new IllegalArgumentException("需要学校和主管员工");
    var actor = actors.requireResource("EMPLOYEE", false);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("学校不可访问");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var manager = requireEmployee(actor, managerEmployeeId, false);
          if (!schoolId.equals(manager.get("school_id", UUID.class)))
            throw new AccessDeniedException("员工不可访问");
          departmentAccess.requireInTransaction(managerEmployeeId, false);
          return teamMembers(managerEmployeeId, schoolId, includeIndirect);
        });
  }

  @Override
  public List<TeamScope> teamScopes(Collection<UUID> schoolIds, UUID accountId) {
    if (schoolIds == null || schoolIds.isEmpty() || accountId == null) return List.of();
    var permissions = actors.permissions();
    if (permissions.tenantId() == null) throw new AccessDeniedException("缺少租户上下文");
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var identity = actors.requireIdentityInTransaction();
          if (!identity.accountId().equals(accountId))
            throw new AccessDeniedException("只能查询本人下属团队");
          var schools = schoolIds.stream().distinct().sorted().toList();
          if (schools.isEmpty()) return List.of();
          var args = new ArrayList<Object>();
          args.add(permissions.tenantId());
          args.add(accountId);
          args.addAll(schools);
          args.add(permissions.tenantId());
          args.add(MAX_DEPTH);
          var rows =
              sql.fetch(
                  "with recursive team(school_id,id,depth) as ("
                      + " select anchor.school_id,anchor.id,0 from organization.employee anchor"
                      + " where anchor.tenant_id=? and anchor.account_id=? and anchor.school_id in ("
                      + String.join(",", java.util.Collections.nCopies(schools.size(), "?"))
                      + ")"
                      + " union all"
                      + " select child.school_id,child.id,team.depth+1 from organization.employee child"
                      + " join team on child.manager_id=team.id"
                      + " where child.tenant_id=? and child.school_id=team.school_id and team.depth<?)"
                      + " select team.school_id,member.account_id,team.depth from team"
                      + " join organization.employee member on member.id=team.id"
                      + " where team.depth>0 and member.active and member.account_id is not null"
                      + " order by team.school_id,team.depth,member.account_id",
                  args.toArray());
          Map<UUID, TeamAccumulator> bySchool = new LinkedHashMap<>();
          for (var row : rows) {
            var accumulator =
                bySchool.computeIfAbsent(
                    row.get("school_id", UUID.class), ignored -> new TeamAccumulator());
            int depth = row.get("depth", Integer.class);
            if (depth == 1) accumulator.direct.add(row.get("account_id", UUID.class));
            else accumulator.indirect.add(row.get("account_id", UUID.class));
          }
          return bySchool.entrySet().stream()
              .map(
                  entry ->
                      new TeamScope(
                          entry.getKey(),
                          List.copyOf(entry.getValue().direct),
                          List.copyOf(entry.getValue().indirect)))
              .toList();
        });
  }

  @Override
  public SupervisorView setSupervisor(UUID employeeId, SetSupervisor input) {
    validate(employeeId, input);
    // 审计行要 trace_id；HTTP 入口已开，本服务的直接调用（含测试）在这里补开一次。
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var actor = actors.requireAction(ACTION);
      UUID managerEmployeeId = input.managerEmployeeId();
      String fingerprint = fingerprint(input, employeeId);
      return tx.execute(
          actor.tenantId(),
          () -> {
            schoolGuard.lock(actor.tenantId());
            var verified = actors.requireActionInTransaction(ACTION);
            var employee = requireEmployeeForWrite(verified, employeeId);
            UUID school = employee.get("school_id", UUID.class);
            var replayed = replay(actor, input.requestId(), employeeId, fingerprint);
            if (replayed != null) return replayed;
            schoolGuard.requireActive(school);
            long version = employee.get("version", Long.class);
            if (version != input.expectedVersion())
              throw new OrganizationConflict("VERSION_CONFLICT");
            if (Objects.equals(managerEmployeeId, employeeId))
              throw new OrganizationConflict("SUPERVISOR_SELF");
            if (managerEmployeeId != null) {
              var manager = requireEmployeeForWrite(verified, managerEmployeeId);
              if (!school.equals(manager.get("school_id", UUID.class)))
                throw new OrganizationConflict("SUPERVISOR_OTHER_SCHOOL");
              if (!Boolean.TRUE.equals(manager.get("active", Boolean.class)))
                throw new OrganizationConflict("SUPERVISOR_INACTIVE");
              departmentAccess.requireInTransaction(managerEmployeeId, false);
              if (wouldCycle(verified, school, employeeId, managerEmployeeId))
                throw new OrganizationConflict("SUPERVISOR_CYCLE");
            }
            sql.execute(
                "update organization.employee set manager_id=?,version=version+1 where id=? and version=?",
                managerEmployeeId,
                employeeId,
                version);
            sql.execute(
                "insert into organization.employee_supervisor_request(tenant_id,actor_id,request_id,employee_id,fingerprint,result_manager_id,result_version)"
                    + " values (?,?,?,?,?,?,?)",
                actor.tenantId(),
                actor.accountId(),
                input.requestId(),
                employeeId,
                fingerprint,
                managerEmployeeId,
                version + 1);
            sql.execute(
                "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id)"
                    + " values (?,?,?,?,'EMPLOYEE','UPDATE',?::jsonb,?::jsonb,?)",
                actor.tenantId(),
                actor.accountId(),
                school,
                employeeId,
                json.writeValueAsString(
                    Map.of(
                        "managerEmployeeId",
                        employee.get("manager_id", UUID.class) == null
                            ? ""
                            : employee.get("manager_id", UUID.class).toString(),
                        "version",
                        version)),
                json.writeValueAsString(
                    Map.of(
                        "managerEmployeeId",
                        managerEmployeeId == null ? "" : managerEmployeeId.toString(),
                        "version",
                        version + 1)),
                RequestTrace.id());
            return supervisorView(employeeId, school, managerEmployeeId);
          });
    }
  }

  private void validate(UUID employeeId, SetSupervisor input) {
    if (employeeId == null || input == null) throw new IllegalArgumentException("需要员工身份和主管变更");
    if (input.requestId() == null) throw new IllegalArgumentException("需要请求编号");
    if (input.expectedVersion() == null || input.expectedVersion() < 0)
      throw new IllegalArgumentException("需要员工版本");
    if (input.reason() != null && input.reason().length() > MAX_REASON)
      throw new IllegalArgumentException("变更原因过长");
  }

  /** 幂等重放：同号请求指纹一致返回原结果；与其它员工或其它内容同号返回冲突。 */
  private SupervisorView replay(Actor actor, UUID requestId, UUID employeeId, String fingerprint) {
    var existing =
        sql.fetchOne(
            "select employee_id,fingerprint,result_manager_id,result_version"
                + " from organization.employee_supervisor_request"
                + " where tenant_id=? and actor_id=? and request_id=?",
            actor.tenantId(),
            actor.accountId(),
            requestId);
    if (existing == null) return null;
    if (!employeeId.equals(existing.get("employee_id", UUID.class))
        || !fingerprint.equals(existing.get("fingerprint", String.class)))
      throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
    var employee = requireEmployee(actor, employeeId, true);
    return new SupervisorView(
        employeeId,
        employee.get("school_id", UUID.class),
        existing.get("result_manager_id", UUID.class),
        managerName(
            employee.get("school_id", UUID.class), existing.get("result_manager_id", UUID.class)),
        existing.get("result_version", Long.class));
  }

  private Record requireEmployee(Actor actor, UUID employeeId, boolean forUpdate) {
    var row =
        sql.fetchOne(
            "select school_id,manager_id,version,active from organization.employee"
                + " where tenant_id=? and id=?"
                + (forUpdate ? " for update" : ""),
            actor.tenantId(),
            employeeId);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("员工不可访问");
    return row;
  }

  /** 写入路径：员工本身需要维护范围，主管身份另行校验同校与启用。 */
  private Record requireEmployeeForWrite(Actor actor, UUID employeeId) {
    var row = requireEmployee(actor, employeeId, true);
    departmentAccess.requireInTransaction(employeeId, true);
    return row;
  }

  private boolean wouldCycle(Actor actor, UUID school, UUID employeeId, UUID managerEmployeeId) {
    var row =
        sql.fetchOne(
            "with recursive chain(id,manager_id,depth) as ("
                + " select chain_anchor.id,chain_anchor.manager_id,0 from organization.employee chain_anchor"
                + " where chain_anchor.tenant_id=? and chain_anchor.school_id=? and chain_anchor.id=?"
                + " union all"
                + " select parent.id,parent.manager_id,chain.depth+1 from organization.employee parent"
                + " join chain on parent.id=chain.manager_id"
                + " where parent.tenant_id=? and parent.school_id=? and chain.depth<?)"
                + " select count(*)::integer as total,coalesce(max(depth),0)::integer as deepest,"
                + " bool_or(id=?) as hit from chain",
            actor.tenantId(),
            school,
            managerEmployeeId,
            actor.tenantId(),
            school,
            CYCLE_CHECK_DEPTH,
            employeeId);
    if (row.get("deepest", Integer.class) >= CYCLE_CHECK_DEPTH)
      throw new OrganizationConflict("SUPERVISOR_CHAIN_TOO_DEEP");
    return Boolean.TRUE.equals(row.get("hit", Boolean.class));
  }

  private List<TeamMemberView> teamMembers(
      UUID managerEmployeeId, UUID schoolId, boolean includeIndirect) {
    var rows =
        sql.fetch(
            "with recursive team(id,school_id,depth) as ("
                + " select anchor.id,anchor.school_id,0 from organization.employee anchor"
                + " where anchor.tenant_id=? and anchor.school_id=? and anchor.id=?"
                + " union all"
                + " select child.id,child.school_id,team.depth+1 from organization.employee child"
                + " join team on child.manager_id=team.id"
                + " where child.tenant_id=? and child.school_id=team.school_id and team.depth<?)"
                + " select team.id,member.account_id,member.name,team.depth from team"
                + " join organization.employee member on member.id=team.id"
                + " where team.depth>0 and member.active and member.account_id is not null"
                + " and (? or team.depth=1)"
                + " order by team.depth,member.name,team.id",
            actors.permissions().tenantId(),
            schoolId,
            managerEmployeeId,
            actors.permissions().tenantId(),
            MAX_DEPTH,
            includeIndirect);
    return rows.stream()
        .map(
            row ->
                new TeamMemberView(
                    row.get("id", UUID.class),
                    row.get("account_id", UUID.class),
                    row.get("name", String.class),
                    row.get("depth", Integer.class)))
        .toList();
  }

  private UUID managerEmployeeId(UUID schoolId, UUID accountId) {
    var row =
        sql.fetchOne(
            "select id from organization.employee where tenant_id=? and school_id=? and account_id=?"
                + " order by active desc,id limit 1",
            actors.permissions().tenantId(),
            schoolId,
            accountId);
    return row == null ? null : row.get("id", UUID.class);
  }

  private SupervisorView supervisorView(UUID employeeId, UUID school, UUID managerEmployeeId) {
    var row = sql.fetchOne("select version from organization.employee where id=?", employeeId);
    return new SupervisorView(
        employeeId,
        school,
        managerEmployeeId,
        managerName(school, managerEmployeeId),
        row == null ? 0 : row.get("version", Long.class));
  }

  private String managerName(UUID school, UUID managerEmployeeId) {
    if (managerEmployeeId == null) return null;
    var row =
        sql.fetchOne(
            "select name from organization.employee where tenant_id=? and school_id=? and id=?",
            actors.permissions().tenantId(),
            school,
            managerEmployeeId);
    return row == null ? null : row.get("name", String.class);
  }

  private static String fingerprint(SetSupervisor input, UUID employeeId) {
    return sha256(
        String.join(
            "\u001f",
            employeeId.toString(),
            input.expectedVersion().toString(),
            input.managerEmployeeId() == null ? "" : input.managerEmployeeId().toString(),
            input.reason() == null ? "" : input.reason()));
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  private static final class TeamAccumulator {
    private final List<UUID> direct = new ArrayList<>();
    private final List<UUID> indirect = new ArrayList<>();
  }
}
