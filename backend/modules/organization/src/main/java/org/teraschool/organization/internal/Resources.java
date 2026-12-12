package org.teraschool.organization.internal;

import java.time.LocalDate;
import java.util.*;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.*;
import org.teraschool.organization.api.*;
import org.teraschool.organization.api.ResourceManagement.*;
import org.teraschool.platform.api.*;
import tools.jackson.databind.json.JsonMapper;

/** 稳定类型白名单驱动三种资源；规则和关联在应用服务与数据库双重检查。 */
@Service
public class Resources implements ResourceManagement {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final JsonMapper json = JsonMapper.builder().build();
  private final SchoolWriteGuard schoolGuard;
  private final RoomCapacityImpactSupport capacityImpacts;
  private final RoomLifecycleImpactSupport lifecycleImpacts;
  private final TeacherLifecycleImpactSupport teacherLifecycleImpacts;
  private final List<RoomAdjustmentNotice> adjustmentNotices;
  private final EmployeeOffboardingChecks offboarding;
  private final EmployeeDepartmentAccess employeeDepartmentAccess;
  private final CampusResourceAccess campusResourceAccess;

  /** 人事档案含敏感字段，单独关闭 jOOQ 的绑定值执行日志。 */
  private DSLContext privateSql() {
    var settings = (org.jooq.conf.Settings) sql.settings().clone();
    return org.jooq.impl.DSL.using(sql.configuration().derive(settings.withExecuteLogging(false)));
  }

  private void synchronizeEmploymentDates(
      UUID employeeId, LocalDate hireDate, LocalDate terminationDate) {
    privateSql()
        .execute(
            "update organization.personnel_profile set profile=profile || jsonb_build_object('entryDate',?::text,'leaveDate',?::text) where employee_id=?",
            hireDate == null ? null : hireDate.toString(),
            terminationDate == null ? null : terminationDate.toString(),
            employeeId);
  }

  public Resources(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      RoomCapacityImpactSupport capacityImpacts,
      RoomLifecycleImpactSupport lifecycleImpacts,
      TeacherLifecycleImpactSupport teacherLifecycleImpacts,
      List<RoomAdjustmentNotice> adjustmentNotices,
      EmployeeOffboardingChecks offboarding,
      EmployeeDepartmentAccess employeeDepartmentAccess,
      CampusResourceAccess campusResourceAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.capacityImpacts = capacityImpacts;
    this.lifecycleImpacts = lifecycleImpacts;
    this.teacherLifecycleImpacts = teacherLifecycleImpacts;
    this.adjustmentNotices = adjustmentNotices;
    this.offboarding = offboarding;
    this.employeeDepartmentAccess = employeeDepartmentAccess;
    this.campusResourceAccess = campusResourceAccess;
  }

  private String table(Kind kind) {
    if (kind == null) throw new IllegalArgumentException("需要资源类型");
    return switch (kind) {
      case EMPLOYEE -> "organization.employee";
      case TEACHER -> "organization.teacher";
      case ROOM -> "organization.room";
    };
  }

  String columns(Kind kind) {
    return switch (kind) {
          case EMPLOYEE ->
              "id,school_id,account_id,name,campus_id,"
                  + "(select u.name from organization.unit u where u.id=r.campus_id) as campus_name,"
                  + "department_id,"
                  + "null::uuid employee_id,null::integer capacity,active,version,code,job_number,"
                  + "employee_type as person_type,"
                  + "(select a.login from identity.account a where a.id=r.account_id) as account_login,"
                  + "(select t.id from organization.teacher t where t.employee_id=r.id and t.tenant_id=r.tenant_id) as teacher_id,"
                  + "null::varchar employee_name,"
                  + "null::varchar legacy_code,null::integer legacy_normal_capacity,"
                  + "null::integer legacy_max_capacity,null::varchar legacy_campus_code,"
                  + "null::varchar legacy_capacity_mode,null::date effective_from,null::date effective_to,"
                  + "hire_date,termination_date";
          case TEACHER ->
              "id,school_id,name,null::uuid campus_id,null::varchar campus_name,"
                  + "null::uuid department_id,employee_id,null::integer capacity,active,version,code,"
                  + "null::varchar job_number,teacher_type as person_type,"
                  + "null::varchar account_login,null::uuid teacher_id,"
                  + "(select e.name from organization.employee e where e.id=r.employee_id) as employee_name,"
                  + "null::varchar legacy_code,null::integer legacy_normal_capacity,"
                  + "null::integer legacy_max_capacity,null::varchar legacy_campus_code,"
                  + "null::varchar legacy_capacity_mode,null::date effective_from,null::date effective_to,"
                  + "null::date hire_date,null::date termination_date";
          case ROOM ->
              "id,school_id,name,campus_id,"
                  + "(select u.name from organization.unit u where u.id=r.campus_id) as campus_name,"
                  + "null::uuid department_id,null::uuid employee_id,capacity,active,version,code,"
                  + "null::varchar job_number,null::varchar person_type,null::varchar account_login,"
                  + "null::uuid teacher_id,null::varchar employee_name,"
                  + "legacy_code,legacy_normal_capacity,legacy_max_capacity,legacy_campus_code,"
                  + "legacy_capacity_mode,effective_from,effective_to,null::date hire_date,null::date termination_date";
        }
        + ",(select u.name from organization.unit u where u.id=r.school_id) as school_name";
  }

  ResourceView view(Kind kind, org.jooq.Record row) {
    UUID campusId = row.get("campus_id", UUID.class);
    Integer capacity = row.get("capacity", Integer.class);
    java.time.LocalDate effectiveFrom = row.get("effective_from", java.time.LocalDate.class);
    java.time.LocalDate effectiveTo = row.get("effective_to", java.time.LocalDate.class);
    return new ResourceView(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("school_name", String.class),
        kind,
        row.get("name", String.class),
        campusId,
        row.get("campus_name", String.class),
        row.get("department_id", UUID.class),
        row.get("employee_id", UUID.class),
        capacity,
        capacityStatus(kind, capacity),
        campusStatus(kind, campusId),
        row.get("active", Boolean.class),
        row.get("version", Long.class),
        row.get("code", String.class),
        row.get("job_number", String.class),
        row.get("person_type", String.class),
        row.get("account_login", String.class),
        row.get("teacher_id", UUID.class),
        row.get("employee_name", String.class),
        row.get("legacy_code", String.class),
        row.get("legacy_normal_capacity", Integer.class),
        row.get("legacy_max_capacity", Integer.class),
        row.get("legacy_campus_code", String.class),
        row.get("legacy_capacity_mode", String.class),
        effectiveFrom,
        effectiveTo,
        effectiveStatus(kind, effectiveFrom, effectiveTo),
        row.get("hire_date", LocalDate.class),
        row.get("termination_date", LocalDate.class));
  }

  /**
   * 教室有效期只描述持久事实，不用当前日期推导“已过期/未开始”，避免读取时依赖本地时钟。
   *
   * <p>数据库约束保证两列要么都空、要么都有且开始不晚于结束；这里仍对不完整数据返回 INCOMPLETE，让异常存量可被定位而不是被静默当成长期。
   */
  private static String effectiveStatus(
      Kind kind, java.time.LocalDate effectiveFrom, java.time.LocalDate effectiveTo) {
    if (kind != Kind.ROOM) return null;
    if (effectiveFrom == null && effectiveTo == null) return "PERMANENT";
    if (effectiveFrom != null && effectiveTo != null) return "PERIOD";
    return "INCOMPLETE";
  }

  private static String capacityStatus(Kind kind, Integer capacity) {
    if (kind != Kind.ROOM) return null;
    if (capacity == null) return "UNMAINTAINED";
    return capacity == 0 ? "LEGACY_ZERO" : "MAINTAINED";
  }

  private static String campusStatus(Kind kind, UUID campusId) {
    if (kind != Kind.ROOM) return null;
    return campusId == null ? "MISSING" : "ASSIGNED";
  }

  private ResourceView fetchView(Kind kind, UUID id) {
    var row =
        sql.fetchOne("select " + columns(kind) + " from " + table(kind) + " r where r.id=?", id);
    if (row == null) throw new IllegalStateException("资源写入后不可读取");
    return view(kind, row);
  }

  /** 批量启停复用单员工状态转换、A07-02 阻断和审计逻辑，只保留当前资料字段。 */
  ResourceView updateEmployeeStatus(
      UUID employeeId, Long expectedVersion, boolean targetActive, LocalDate effectiveDate) {
    if (employeeId == null
        || expectedVersion == null
        || expectedVersion < 0
        || effectiveDate == null) throw new IllegalArgumentException("需要员工、版本和任职日期");
    var actor = actors.requireResource(Kind.EMPLOYEE.name(), true);
    if (actor.schools().isEmpty()) throw new AccessDeniedException("无员工维护范围");
    return tx.execute(
        actor.tenantId(),
        () -> {
          lockAndRecheck(actor, Kind.EMPLOYEE);
          var before = fetchView(Kind.EMPLOYEE, employeeId);
          if (!actor.schools().contains(before.schoolId()))
            throw new AccessDeniedException("员工不可访问");
          var input =
              new UpdateResource(
                  expectedVersion,
                  before.name(),
                  before.campusId(),
                  before.departmentId(),
                  before.employeeId(),
                  before.capacity(),
                  targetActive,
                  before.code(),
                  before.jobNumber(),
                  before.type(),
                  null,
                  null,
                  targetActive ? effectiveDate : null,
                  targetActive ? null : effectiveDate);
          return update(Kind.EMPLOYEE, employeeId, input);
        });
  }

  private String markers(Set<UUID> ids) {
    return String.join(",", Collections.nCopies(ids.size(), "?"));
  }

  private record EmployeeDepartmentFilter(String sql, List<Object> args) {
    String predicate() {
      return sql.startsWith(" and ") ? sql.substring(5) : sql;
    }
  }

  /** 员工角色范围与动作、学校绑定；未配置维度保留原学校范围。 */
  private EmployeeDepartmentFilter employeeDepartmentFilter(
      Actor actor,
      String accessLevel,
      String departmentExpression,
      String campusExpression,
      String schoolExpression) {
    var filter =
        employeeDepartmentAccess.filter(
            actor, accessLevel, departmentExpression, campusExpression, schoolExpression);
    return new EmployeeDepartmentFilter(filter.sql(), filter.args());
  }

  private void requireEmployeeScope(Actor actor, UUID schoolId, UUID campusId, UUID departmentId) {
    employeeDepartmentAccess.requireTargetInTransaction(actor, schoolId, campusId, departmentId);
  }

  /**
   * 资源读取能力。
   *
   * <p>员工目录以 EMPLOYEE_READ 为入口：只取一次 ResourceScope 快照，同时得到读取和维护范围。仅有 EMPLOYEE_READ
   * 的账号返回可读学校及空的可维护学校集合，不会因缺少 EMPLOYEE_MAINTAIN 被拒绝；完全没有 读取权限仍在快照内拒绝。其他资源保持原有读取/维护校验，不改变教师和教室的权限语义。
   */
  public ResourceCapabilities capabilities(Kind kind) {
    table(kind);
    if (kind == Kind.EMPLOYEE) {
      var scope = actors.requireResourceScope(kind.name());
      return new ResourceCapabilities(
          scope.readableSchoolIds(),
          activeSchools(scope.tenantId(), scope.maintainableSchoolIds()));
    }
    var read = actors.requireResource(kind.name(), false);
    var write = actors.requireResource(kind.name(), true);
    if (write.schools().isEmpty()) return new ResourceCapabilities(read.schools(), Set.of());
    return new ResourceCapabilities(
        read.schools(), activeSchools(write.tenantId(), write.schools()));
  }

  /** 能力响应只返回仍启用的可维护学校；没有维护范围时不打开事务。 */
  private Set<UUID> activeSchools(UUID tenantId, Set<UUID> schools) {
    if (schools.isEmpty()) return Set.of();
    return tx.execute(
        tenantId,
        () ->
            new HashSet<>(
                sql.fetch(
                        "select id from organization.unit where kind='SCHOOL' and active "
                            + "and deleted_at is null and id in ("
                            + markers(schools)
                            + ")",
                        schools.toArray())
                    .map(r -> r.get("id", UUID.class))));
  }

  public ResourcePage list(Kind kind, UUID school, int page, int size) {
    String target = table(kind);
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    var actor = actors.requireResource(kind.name(), false);
    var schools = actor.schools();
    if (school != null) {
      if (!schools.contains(school)) throw new AccessDeniedException("学校不可访问");
      schools = Set.of(school);
    }
    if (schools.isEmpty()) return new ResourcePage(List.of(), page, size, 0);
    var scoped = schools;
    return tx.execute(
        actor.tenantId(),
        () -> {
          var args = new ArrayList<Object>(scoped);
          String where = " where r.school_id in (" + markers(scoped) + ")";
          if (kind == Kind.ROOM) {
            var campusScope =
                campusResourceAccess.filter(actor, "ROOM", "READ", "r.campus_id", "r.school_id");
            where += campusScope.sql();
            args.addAll(campusScope.args());
          }
          long total =
              sql.fetchOne("select count(*) from " + target + " r" + where, args.toArray())
                  .get(0, Long.class);
          args.add(size);
          args.add(page * size);
          var rows =
              sql.fetch(
                      "select "
                          + columns(kind)
                          + " from "
                          + target
                          + " r"
                          + where
                          + " order by r.name,r.id limit ? offset ?",
                      args.toArray())
                  .map(r -> view(kind, r));
          return new ResourcePage(rows, page, size, total);
        });
  }

  /**
   * 员工目录：授权范围先于筛选、计数和分页。
   *
   * <p>学校范围来自当前账号的 EMPLOYEE_READ，不允许通过校区/部门参数探测不可读学校； 跨校部门即使同租户也统一拒绝。名称/编码/工号搜索使用参数化 ILIKE，并转义 LIKE
   * 特殊字符。
   */
  public ResourcePage listEmployees(EmployeeFilter filter, int page, int size) {
    if (filter == null || page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    String search = filter.search() == null ? "" : filter.search().strip();
    if (search.length() > 100 || search.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("检索条件无效");
    if (filter.type() != null && !EMPLOYEE_TYPES.contains(filter.type()))
      throw new IllegalArgumentException("员工类型不在可选范围");
    var actor = actors.requireResource(Kind.EMPLOYEE.name(), false);
    var schools = actor.schools();
    if (filter.schoolId() != null) {
      if (!schools.contains(filter.schoolId())) throw new AccessDeniedException("学校不可访问");
      schools = Set.of(filter.schoolId());
    }
    if (schools.isEmpty()) return new ResourcePage(List.of(), page, size, 0);
    var scoped = schools;
    return tx.execute(
        actor.tenantId(),
        () -> {
          UUID campus = filter.campusId();
          if (campus != null) {
            var row =
                sql.fetchOne(
                    "select school_id from organization.unit where id=? and kind='CAMPUS'", campus);
            if (row == null || !scoped.contains(row.get("school_id", UUID.class)))
              throw new AccessDeniedException("校区不可访问");
          }
          UUID department = filter.departmentId();
          if (department != null) {
            var row =
                sql.fetchOne(
                    "select school_id from organization.unit"
                        + " where id=? and kind='DEPARTMENT' and deleted_at is null",
                    department);
            if (row == null || !scoped.contains(row.get("school_id", UUID.class)))
              throw new AccessDeniedException("部门不可访问");
            employeeDepartmentAccess.requireDepartmentInTransaction(
                actor, row.get("school_id", UUID.class), department, "READ");
          }
          var args = new ArrayList<Object>(scoped);
          StringBuilder where =
              new StringBuilder(" where r.school_id in (").append(markers(scoped)).append(")");
          var dataScope =
              employeeDepartmentFilter(
                  actor, "READ", "r.department_id", "r.campus_id", "r.school_id");
          where.append(dataScope.sql());
          args.addAll(dataScope.args());
          if (!search.isEmpty()) {
            String pattern = likeContains(search);
            where.append(
                " and (r.name ilike ? escape '!' or r.code ilike ? escape '!'"
                    + " or r.job_number ilike ? escape '!')");
            args.add(pattern);
            args.add(pattern);
            args.add(pattern);
          }
          if (campus != null) {
            where.append(" and r.campus_id=?");
            args.add(campus);
          }
          if (department != null) {
            where.append(" and r.department_id=?");
            args.add(department);
          }
          if (filter.type() != null) {
            where.append(" and r.employee_type=?");
            args.add(filter.type());
          }
          if (filter.active() != null) {
            where.append(" and r.active=?");
            args.add(filter.active());
          }
          if (filter.accountLinked() != null)
            where.append(
                filter.accountLinked()
                    ? " and r.account_id is not null"
                    : " and r.account_id is null");
          long total =
              sql.fetchOne("select count(*) from organization.employee r" + where, args.toArray())
                  .get(0, Long.class);
          var pageArgs = new ArrayList<Object>(args);
          pageArgs.add(size);
          pageArgs.add(page * size);
          var rows =
              sql.fetch(
                      "select "
                          + columns(Kind.EMPLOYEE)
                          + " from organization.employee r"
                          + where
                          + " order by r.name,r.id limit ? offset ?",
                      pageArgs.toArray())
                  .map(row -> view(Kind.EMPLOYEE, row));
          return new ResourcePage(rows, page, size, total);
        });
  }

  /** 教师目录：学校授权先于搜索、计数与分页，防止借筛选探测其他学校。 */
  public ResourcePage listTeachers(TeacherFilter filter, int page, int size) {
    if (filter == null || page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    String search = filter.search() == null ? "" : filter.search().strip();
    if (search.length() > 100 || search.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("检索条件无效");
    if (filter.type() != null && !TEACHER_TYPES.contains(filter.type()))
      throw new IllegalArgumentException("教师类型不在可选范围");
    var actor = actors.requireResource(Kind.TEACHER.name(), false);
    var schools = actor.schools();
    if (filter.schoolId() != null) {
      if (!schools.contains(filter.schoolId())) throw new AccessDeniedException("学校不可访问");
      schools = Set.of(filter.schoolId());
    }
    if (schools.isEmpty()) return new ResourcePage(List.of(), page, size, 0);
    var scoped = schools;
    return tx.execute(
        actor.tenantId(),
        () -> {
          var args = new ArrayList<Object>(scoped);
          StringBuilder where =
              new StringBuilder(" where r.school_id in (").append(markers(scoped)).append(")");
          if (!search.isEmpty()) {
            String pattern = likeContains(search);
            where.append(" and (r.name ilike ? escape '!' or r.code ilike ? escape '!')");
            args.add(pattern);
            args.add(pattern);
          }
          if (filter.type() != null) {
            where.append(" and r.teacher_type=?");
            args.add(filter.type());
          }
          if (filter.active() != null) {
            where.append(" and r.active=?");
            args.add(filter.active());
          }
          long total =
              sql.fetchOne("select count(*) from organization.teacher r" + where, args.toArray())
                  .get(0, Long.class);
          var pageArgs = new ArrayList<Object>(args);
          pageArgs.add(size);
          pageArgs.add(page * size);
          var rows =
              sql.fetch(
                      "select "
                          + columns(Kind.TEACHER)
                          + " from organization.teacher r"
                          + where
                          + " order by r.name,r.id limit ? offset ?",
                      pageArgs.toArray())
                  .map(row -> view(Kind.TEACHER, row));
          return new ResourcePage(rows, page, size, total);
        });
  }

  private static String likeContains(String value) {
    return "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  public List<ResourceOption> options(Kind kind, String type, UUID school, String search) {
    table(kind);
    if (search == null
        || search.length() > 100
        || !Set.of("SCHOOL", "CAMPUS", "DEPARTMENT", "EMPLOYEE")
            .contains(Objects.toString(type, ""))) throw new IllegalArgumentException("无效选项条件");
    // 员工目录的筛选选项只要求 EMPLOYEE_READ；人事维护权限不能成为读取学校/校区/部门选项的前置条件。
    // 教师、教室的选项仍维持原有维护权限要求，避免改变其他资源行为。
    // 学校选项仅服务于列表筛选，使用读取范围即可；校区、部门和员工维护选项仍要求维护权限。
    boolean requiresMaintain = kind != Kind.EMPLOYEE && !type.equals("SCHOOL");
    var actor = actors.requireResource(kind.name(), requiresMaintain);
    if (actor.schools().isEmpty()) return List.of();
    if (!type.equals("SCHOOL") && (school == null || !actor.schools().contains(school)))
      throw new AccessDeniedException("学校不可访问");
    if (type.equals("EMPLOYEE")
        && !actors.requireResource("EMPLOYEE", false).schools().contains(school))
      throw new AccessDeniedException("员工不可读取");
    return tx.execute(
        actor.tenantId(),
        () -> {
          String name =
              "%" + search.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
          if (type.equals("SCHOOL")) {
            var args = new ArrayList<Object>(actor.schools());
            args.add(name);
            return sql.fetch(
                    "select id,name from organization.unit where kind='SCHOOL' and id in ("
                        + markers(actor.schools())
                        + ") and active and name ilike ? escape '!' order by name,id limit 20",
                    args.toArray())
                .map(r -> new ResourceOption(r.get("id", UUID.class), r.get("name", String.class)));
          }
          if (type.equals("EMPLOYEE")) {
            var employeeActor = actors.requireResourceInTransaction("EMPLOYEE", false);
            var dataScope =
                employeeDepartmentFilter(
                    employeeActor, "READ", "e.department_id", "e.campus_id", "e.school_id");
            var args =
                new ArrayList<Object>(List.of(actor.tenantId(), name, school, school, school));
            args.addAll(dataScope.args());
            return sql.fetch(
                    "select e.id,e.name from organization.employee e"
                        + " where e.tenant_id=? and e.active and e.name ilike ? escape '!'"
                        + " and (e.school_id=? or exists (select 1 from organization.employee_school_share s"
                        + " where s.tenant_id=e.tenant_id and s.employee_id=e.id and s.target_school_id=?))"
                        + " and (e.school_id<>? or "
                        + dataScope.predicate()
                        + ")"
                        + " order by e.name,e.id limit 20",
                    args.toArray())
                .map(r -> new ResourceOption(r.get("id", UUID.class), r.get("name", String.class)));
          }
          if (type.equals("DEPARTMENT") && kind == Kind.EMPLOYEE) {
            var dataScope =
                employeeDepartmentAccess.departmentFilter(actor, "READ", "u.id", "u.school_id");
            var args = new ArrayList<Object>();
            args.add(school);
            args.add(name);
            args.addAll(dataScope.args());
            return sql.fetch(
                    "select u.id,u.name from organization.unit u"
                        + " where u.school_id=? and u.kind='DEPARTMENT' and u.deleted_at is null"
                        + " and u.name ilike ? escape '!'"
                        + dataScope.sql()
                        + " order by u.name,u.id limit 20",
                    args.toArray())
                .map(r -> new ResourceOption(r.get("id", UUID.class), r.get("name", String.class)));
          }
          return sql.fetch(
                  "select id,name from organization.unit where school_id=? and kind=?"
                      + " and deleted_at is null and name ilike ? escape '!' order by name,id limit 20",
                  school,
                  type,
                  name)
              .map(r -> new ResourceOption(r.get("id", UUID.class), r.get("name", String.class)));
        });
  }

  private static final Set<String> EMPLOYEE_TYPES = Set.of("OFFICIAL", "TRIAL", "TEMP");

  private static final Set<String> TEACHER_TYPES =
      Set.of("FULL_TIME", "SPECIAL_TIME", "PART_TIME", "INTERNSHIP", "NO_FULL_TIME");

  private static String text(String value, String label) {
    if (value == null || value.isBlank()) return null;
    String stripped = value.strip();
    if (stripped.length() > 50 || stripped.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(label + "须为1到50字符且不含控制字符");
    return stripped;
  }

  private static String code(Kind kind, String value) {
    return text(value, "编码");
  }

  private static String jobNumber(Kind kind, String value) {
    if (kind != Kind.EMPLOYEE && value != null && !value.isBlank())
      throw new IllegalArgumentException("资源字段不适用于此类型");
    return text(value, "工号");
  }

  private static String type(Kind kind, String value) {
    if (kind == Kind.ROOM) {
      if (value != null && !value.isBlank()) throw new IllegalArgumentException("资源字段不适用于此类型");
      return null;
    }
    String fallback = kind == Kind.EMPLOYEE ? "OFFICIAL" : "FULL_TIME";
    if (value == null || value.isBlank()) return fallback;
    if (!(kind == Kind.EMPLOYEE ? EMPLOYEE_TYPES : TEACHER_TYPES).contains(value))
      throw new IllegalArgumentException("类型不在可选范围");
    return value;
  }

  private String validate(
      Kind kind,
      String name,
      UUID campus,
      UUID department,
      UUID employee,
      Integer capacity,
      String code,
      String jobNumber,
      String type) {
    if (name == null
        || name.isBlank()
        || name.length() > 100
        || name.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("名称须为1到100字符且不含控制字符");
    if (kind == Kind.EMPLOYEE && (employee != null || capacity != null)
        || kind == Kind.TEACHER && (campus != null || department != null || capacity != null)
        || kind == Kind.ROOM && (department != null || employee != null))
      throw new IllegalArgumentException("资源字段不适用于此类型");
    if (capacity != null && (capacity < 0 || capacity > 100000))
      throw new IllegalArgumentException("容量须为0到100000");
    return name.strip();
  }

  /**
   * 校/部门/员工关联检查。
   *
   * <p>部门启停与员工归属在同一个机构锁内串行：新设或改设部门归属、把已停用员工恢复在职时，目标部门必须可用；
   * 保留原停用部门的历史归属仍允许读取和保存，也允许迁出。这样既不会把新的在职成员挂到停用部门，也不会因历史 异常数据而阻断必要的档案维护。
   */
  private void references(
      UUID school,
      UUID campus,
      UUID department,
      UUID employee,
      UUID previousDepartment,
      boolean previousActive,
      boolean nextActive) {
    if (campus != null
        && sql.fetchOne(
                "select id from organization.unit where id=? and school_id=? and kind='CAMPUS'",
                campus,
                school)
            == null) throw new AccessDeniedException("校区不可使用");
    if (department != null) {
      var row =
          sql.fetchOne(
              "select id,active from organization.unit"
                  + " where id=? and school_id=? and kind='DEPARTMENT' and deleted_at is null",
              department,
              school);
      if (row == null) throw new AccessDeniedException("部门不可使用");
      boolean changedDepartment =
          previousDepartment == null || !previousDepartment.equals(department);
      boolean reactivating = !previousActive && nextActive;
      if (!Boolean.TRUE.equals(row.get("active", Boolean.class))
          && (changedDepartment || reactivating))
        throw new OrganizationConflict("DEPARTMENT_INACTIVE");
    }
    if (employee != null) {
      var employeeActor = actors.requireResourceInTransaction("EMPLOYEE", false);
      if (!employeeActor.schools().contains(school)
          || sql.fetchOne(
                  "select id from organization.employee where id=? and school_id=?",
                  employee,
                  school)
              == null) throw new AccessDeniedException("员工不可关联");
      employeeDepartmentAccess.requireInTransaction(employee, false);
    }
  }

  /**
   * 教室校区归属：新增实体教室必须有校区；历史无校区记录可继续保存原状，但在补归属或改归属时目标校区必须属于本校 且处于启用状态。保留原停用校区只用于历史核对，不借此把新教室挂到停用校区。
   */
  private void roomCampus(UUID school, UUID campus, UUID previousCampus) {
    if (campus == null) return;
    var row =
        sql.fetchOne(
            "select active from organization.unit where id=? and school_id=? and kind='CAMPUS'",
            campus,
            school);
    if (row == null) throw new AccessDeniedException("校区不可使用");
    boolean changed = previousCampus == null || !previousCampus.equals(campus);
    if (changed && !Boolean.TRUE.equals(row.get("active", Boolean.class)))
      throw new OrganizationConflict("CAMPUS_INACTIVE");
  }

  void audit(Actor actor, String action, ResourceView before, ResourceView after) {
    sql.execute(
        "insert into audit.resource_event(tenant_id,actor_id,school_id,resource_id,kind,action,before_json,after_json,trace_id) values (?,?,?,?,?,?,?::jsonb,?::jsonb,?)",
        actor.tenantId(),
        actor.accountId(),
        after.schoolId(),
        after.id(),
        after.kind().name(),
        action,
        before == null ? null : json.writeValueAsString(before),
        json.writeValueAsString(after),
        RequestTrace.id());
  }

  private void lockAndRecheck(Actor actor, Kind kind) {
    if (!"read committed".equals(sql.fetchOne("show transaction_isolation").get(0, String.class)))
      throw new IllegalStateException("资源维护要求READ COMMITTED事务");
    sql.fetch(
        "select pg_advisory_xact_lock(hashtextextended(?,0))", "authorization:" + actor.tenantId());
    var current = actors.requireResourceInTransaction(kind.name(), true);
    if (!current.accountId().equals(actor.accountId())
        || !current.tenantId().equals(actor.tenantId())
        || !current.schools().containsAll(actor.schools()))
      throw new AccessDeniedException("资源维护权限已变化");
  }

  public ResourceView create(Kind kind, CreateResource input) {
    table(kind);
    if (input == null || input.requestId() == null || input.schoolId() == null)
      throw new IllegalArgumentException("需要请求身份与学校");
    var actor = actors.requireResource(kind.name(), true);
    if (!actor.schools().contains(input.schoolId())) throw new AccessDeniedException("无学校维护权限");
    String name =
        validate(
            kind,
            input.name(),
            input.campusId(),
            input.departmentId(),
            input.employeeId(),
            input.capacity(),
            input.code(),
            input.jobNumber(),
            input.type());
    if (kind == Kind.ROOM) {
      if (input.campusId() == null) throw new IllegalArgumentException("实体教室必须归属校区");
      if (input.capacity() != null && input.capacity() <= 0)
        throw new IllegalArgumentException("容量须为正整数");
    }
    String code = code(kind, input.code());
    String jobNumber = jobNumber(kind, input.jobNumber());
    String type = type(kind, input.type());
    if (kind == Kind.EMPLOYEE && input.hireDate() == null)
      throw new IllegalArgumentException("新增员工需要入职日期");
    if (kind != Kind.EMPLOYEE && input.hireDate() != null)
      throw new IllegalArgumentException("任职日期只适用于员工");
    try {
      return tx.execute(
          actor.tenantId(),
          () -> {
            lockAndRecheck(actor, kind);
            schoolGuard.requireActive(input.schoolId());
            if (kind == Kind.EMPLOYEE)
              requireEmployeeScope(actor, input.schoolId(), input.campusId(), input.departmentId());
            if (kind == Kind.ROOM)
              campusResourceAccess.requireTargetInTransaction(
                  "ROOM", input.schoolId(), input.campusId());
            sql.fetch(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                actor.tenantId() + ":" + actor.accountId() + ":resource:" + input.requestId());
            String canonical =
                json.writeValueAsString(
                    Map.ofEntries(
                        Map.entry("kind", kind),
                        Map.entry("school", input.schoolId()),
                        Map.entry("name", name),
                        Map.entry("campus", Objects.toString(input.campusId(), "")),
                        Map.entry("department", Objects.toString(input.departmentId(), "")),
                        Map.entry("employee", Objects.toString(input.employeeId(), "")),
                        Map.entry(
                            "capacity",
                            input.capacity() == null ? "" : input.capacity().toString()),
                        Map.entry("code", Objects.toString(code, "")),
                        Map.entry("jobNumber", Objects.toString(jobNumber, "")),
                        Map.entry("type", Objects.toString(type, "")),
                        Map.entry("hireDate", Objects.toString(input.hireDate(), ""))));
            var previous =
                sql.fetchOne(
                    "select input_json,created_json from organization.resource_creation_request where tenant_id=? and actor_id=? and request_id=?",
                    actor.tenantId(),
                    actor.accountId(),
                    input.requestId());
            if (previous != null) {
              if (!json.readTree(canonical)
                  .equals(json.readTree(previous.get("input_json").toString())))
                throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
              var created =
                  json.readValue(previous.get("created_json").toString(), ResourceView.class);
              if (kind == Kind.EMPLOYEE)
                requireEmployeeScope(
                    actor, created.schoolId(), created.campusId(), created.departmentId());
              if (kind == Kind.ROOM)
                campusResourceAccess.requireTargetInTransaction(
                    "ROOM", created.schoolId(), created.campusId());
              return created;
            }
            var schoolRow =
                sql.fetchOne(
                    "select name from organization.unit where id=? and kind='SCHOOL'",
                    input.schoolId());
            if (schoolRow == null) throw new AccessDeniedException("学校不可使用");
            references(
                input.schoolId(),
                input.campusId(),
                input.departmentId(),
                input.employeeId(),
                null,
                false,
                true);
            if (kind == Kind.ROOM) roomCampus(input.schoolId(), input.campusId(), null);
            UUID id =
                switch (kind) {
                  case EMPLOYEE ->
                      sql.fetchOne(
                              "insert into organization.employee(tenant_id,school_id,name,campus_id,department_id,code,job_number,employee_type,hire_date) values (?,?,?,?,?,?,?,?,?) returning id",
                              actor.tenantId(),
                              input.schoolId(),
                              name,
                              input.campusId(),
                              input.departmentId(),
                              code,
                              jobNumber,
                              type,
                              input.hireDate())
                          .get(0, UUID.class);
                  case TEACHER ->
                      sql.fetchOne(
                              "insert into organization.teacher(tenant_id,school_id,name,employee_id,code,teacher_type) values (?,?,?,?,?,?) returning id",
                              actor.tenantId(),
                              input.schoolId(),
                              name,
                              input.employeeId(),
                              code,
                              type)
                          .get(0, UUID.class);
                  case ROOM ->
                      sql.fetchOne(
                              "insert into organization.room(tenant_id,school_id,name,campus_id,capacity,code) values (?,?,?,?,?,?) returning id",
                              actor.tenantId(),
                              input.schoolId(),
                              name,
                              input.campusId(),
                              input.capacity(),
                              code)
                          .get(0, UUID.class);
                };
            var result = fetchView(kind, id);
            sql.execute(
                "insert into organization.resource_creation_request(tenant_id,actor_id,request_id,school_id,kind,resource_id,input_json,created_json) values (?,?,?,?,?,?,?::jsonb,?::jsonb)",
                actor.tenantId(),
                actor.accountId(),
                input.requestId(),
                input.schoolId(),
                kind.name(),
                id,
                canonical,
                json.writeValueAsString(result));
            audit(actor, "CREATE", null, result);
            return result;
          });
    } catch (org.springframework.dao.DuplicateKeyException duplicate) {
      String message = Objects.toString(duplicate.getMessage(), "");
      if (message.contains("employee_tenant_code")
          || message.contains("teacher_school_code")
          || message.contains("room_school_code"))
        throw new OrganizationConflict("CODE_DUPLICATED");
      if (kind == Kind.TEACHER && message.contains("employee_id"))
        throw new OrganizationConflict("EMPLOYEE_ALREADY_TEACHER");
      throw duplicate;
    }
  }

  /**
   * 员工离职停用预览。
   *
   * <p>预览要求 EMPLOYEE_MAINTAIN，且员工必须落在当前账号的学校维护范围内；权限、学校和员工事实都在租户事务内重新读取，
   * 不能靠列表缓存或前端传入学校。预览不持机构写锁，也不作为最终判断；提交停用时会在写锁内重新聚合。
   */
  public EmployeeOffboardingPreview previewOffboarding(UUID employeeId) {
    if (employeeId == null) throw new IllegalArgumentException("需要员工");
    var actor = actors.requireResource(Kind.EMPLOYEE.name(), true);
    if (actor.schools().isEmpty()) throw new AccessDeniedException("无员工维护范围");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction(Kind.EMPLOYEE.name(), true);
          if (current.schools().isEmpty()) throw new AccessDeniedException("无员工维护范围");
          var args = new ArrayList<Object>();
          args.add(employeeId);
          args.addAll(current.schools());
          var readScope =
              employeeDepartmentFilter(
                  current, "READ", "e.department_id", "e.campus_id", "e.school_id");
          var maintainScope =
              employeeDepartmentFilter(
                  current, "MAINTAIN", "e.department_id", "e.campus_id", "e.school_id");
          args.addAll(readScope.args());
          args.addAll(maintainScope.args());
          var row =
              sql.fetchOne(
                  "select e.id,e.school_id,e.department_id,e.account_id,e.active,e.version from organization.employee e"
                      + " where e.id=? and e.school_id in ("
                      + markers(current.schools())
                      + ")"
                      + readScope.sql()
                      + maintainScope.sql(),
                  args.toArray());
          if (row == null) throw new AccessDeniedException("员工不可访问");
          boolean active = Boolean.TRUE.equals(row.get("active", Boolean.class));
          // 已停用员工不存在“从启用改为停用”的转换，不展示也不计算离职阻断，避免恢复/编辑被误读为受门禁。
          var blockers =
              active
                  ? offboarding.blockers(
                      employeeId,
                      row.get("school_id", UUID.class),
                      row.get("account_id", UUID.class))
                  : List.<EmployeeOffboardingBlocker>of();
          return new EmployeeOffboardingPreview(
              employeeId,
              row.get("school_id", UUID.class),
              row.get("version", Long.class),
              active,
              active && blockers.isEmpty(),
              blockers);
        });
  }

  @Override
  public TeacherLifecyclePreview previewTeacherLifecycle(
      UUID teacherId, TeacherLifecyclePreviewRequest input) {
    if (teacherId == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || !Boolean.FALSE.equals(input.targetActive()))
      throw new IllegalArgumentException("需要教师身份、有效版本和停用目标");
    var actor = actors.requireResource("TEACHER", true);
    if (actor.schools().isEmpty()) throw new AccessDeniedException("无教师维护范围");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var current = actors.requireResourceInTransaction("TEACHER", true);
          var args = new ArrayList<Object>();
          args.add(teacherId);
          args.addAll(current.schools());
          var row =
              sql.fetchOne(
                  "select school_id,active,version from organization.teacher where id=? and school_id in ("
                      + markers(current.schools())
                      + ")",
                  args.toArray());
          if (row == null) throw new AccessDeniedException("教师不可维护");
          UUID schoolId = row.get("school_id", UUID.class);
          boolean currentActive = Boolean.TRUE.equals(row.get("active", Boolean.class));
          long version = row.get("version", Long.class);
          if (version != input.expectedVersion())
            throw new OrganizationConflict("VERSION_CONFLICT");
          var impact =
              teacherLifecycleImpacts.compute(
                  schoolId, teacherId, version, currentActive, input.targetActive());
          boolean detailsVisible = canReadTeaching(schoolId);
          var lessons = impact.lessons();
          return new TeacherLifecyclePreview(
              teacherId,
              schoolId,
              version,
              currentActive,
              input.targetActive(),
              lessons.total() > 0,
              detailsVisible ? lessons.total() : null,
              detailsVisible,
              detailsVisible && lessons.total() > lessons.items().size(),
              detailsVisible ? lessons.items() : List.of());
        });
  }

  private boolean canReadTeaching(UUID schoolId) {
    try {
      return actors.requireResourceInTransaction("TEACHING", false).schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  public ResourceView update(Kind kind, UUID id, UpdateResource input) {
    String target = table(kind);
    if (id == null
        || input == null
        || input.expectedVersion() == null
        || input.expectedVersion() < 0
        || input.active() == null) throw new IllegalArgumentException("需要资源版本和状态");
    var actor = actors.requireResource(kind.name(), true);
    if (actor.schools().isEmpty()) throw new AccessDeniedException("无资源维护范围");
    String name =
        validate(
            kind,
            input.name(),
            input.campusId(),
            input.departmentId(),
            input.employeeId(),
            input.capacity(),
            input.code(),
            input.jobNumber(),
            input.type());
    String code = code(kind, input.code());
    String jobNumber = jobNumber(kind, input.jobNumber());
    String type = type(kind, input.type());
    if (kind != Kind.EMPLOYEE && (input.hireDate() != null || input.terminationDate() != null))
      throw new IllegalArgumentException("任职日期只适用于员工");
    try {
      return tx.execute(
          actor.tenantId(),
          () -> {
            lockAndRecheck(actor, kind);
            var args = new ArrayList<Object>();
            args.add(id);
            args.addAll(actor.schools());
            var employeeScopes = new StringBuilder();
            if (kind == Kind.EMPLOYEE) {
              var readScope =
                  employeeDepartmentFilter(
                      actor, "READ", "r.department_id", "r.campus_id", "r.school_id");
              var maintainScope =
                  employeeDepartmentFilter(
                      actor, "MAINTAIN", "r.department_id", "r.campus_id", "r.school_id");
              employeeScopes.append(readScope.sql()).append(maintainScope.sql());
              args.addAll(readScope.args());
              args.addAll(maintainScope.args());
            } else if (kind == Kind.ROOM) {
              var readScope =
                  campusResourceAccess.filter(actor, "ROOM", "READ", "r.campus_id", "r.school_id");
              var maintainScope =
                  campusResourceAccess.filter(
                      actor, "ROOM", "MAINTAIN", "r.campus_id", "r.school_id");
              employeeScopes.append(readScope.sql()).append(maintainScope.sql());
              args.addAll(readScope.args());
              args.addAll(maintainScope.args());
            }
            var row =
                sql.fetchOne(
                    "select "
                        + columns(kind)
                        + " from "
                        + target
                        + " r where r.id=? and r.school_id in ("
                        + markers(actor.schools())
                        + ")"
                        + employeeScopes
                        + " for update",
                    args.toArray());
            if (row == null) throw new AccessDeniedException("资源不可访问");
            var before = view(kind, row);
            schoolGuard.requireActive(before.schoolId());
            if (before.version() != input.expectedVersion())
              throw new OrganizationConflict("VERSION_CONFLICT");
            LocalDate nextHireDate = before.hireDate();
            LocalDate nextTerminationDate = before.terminationDate();
            if (kind == Kind.EMPLOYEE) {
              boolean terminating = before.active() && !input.active();
              boolean rehiring = !before.active() && input.active();
              if (terminating) {
                if (input.terminationDate() == null || input.hireDate() != null)
                  throw new IllegalArgumentException("员工停用需要离职日期");
                if (before.hireDate() != null
                    && input.terminationDate().isBefore(before.hireDate()))
                  throw new IllegalArgumentException("离职日期不能早于入职日期");
                nextTerminationDate = input.terminationDate();
              } else if (rehiring) {
                if (input.hireDate() == null || input.terminationDate() != null)
                  throw new IllegalArgumentException("员工重新入职需要新的入职日期");
                if (before.terminationDate() != null
                    && !input.hireDate().isAfter(before.terminationDate()))
                  throw new IllegalArgumentException("重新入职日期须晚于上次离职日期");
                nextHireDate = input.hireDate();
                nextTerminationDate = null;
              } else if (input.hireDate() != null || input.terminationDate() != null) {
                throw new IllegalArgumentException("任职日期只能随员工状态变更提交");
              }
            }
            // 只有员工从启用改为停用的这次状态转换需要门禁；已停用员工编辑、恢复员工和其他资源都不受影响。
            if (kind == Kind.EMPLOYEE
                && Boolean.TRUE.equals(before.active())
                && Boolean.FALSE.equals(input.active())) {
              var blockers =
                  offboarding.blockers(
                      before.id(), before.schoolId(), row.get("account_id", UUID.class));
              if (!blockers.isEmpty()) throw new EmployeeOffboardingBlocked(blockers);
            }
            RoomLifecycleImpactSupport.Impact lifecycleImpact = null;
            TeacherLifecycleImpactSupport.Impact teacherLifecycleImpact = null;
            if (kind == Kind.TEACHER && !Objects.equals(before.active(), input.active())) {
              teacherLifecycleImpact =
                  teacherLifecycleImpacts.compute(
                      before.schoolId(),
                      before.id(),
                      before.version(),
                      Boolean.TRUE.equals(before.active()),
                      input.active());
              if (Boolean.TRUE.equals(before.active())
                  && Boolean.FALSE.equals(input.active())
                  && teacherLifecycleImpact.lessons().total() > 0)
                throw new OrganizationConflict("TEACHER_HAS_FUTURE_LESSONS");
            }
            if (kind == Kind.ROOM) {
              if (before.campusId() != null && input.campusId() == null)
                throw new OrganizationConflict("CAMPUS_REQUIRED");
              if (input.capacity() != null
                  && input.capacity() <= 0
                  && !Objects.equals(input.capacity(), before.capacity()))
                throw new IllegalArgumentException("容量须为正整数");
              roomCampus(before.schoolId(), input.campusId(), before.campusId());
              if (RoomCapacityImpactSupport.requiresImpact(before.capacity(), input.capacity())) {
                var impact =
                    capacityImpacts.compute(
                        before.schoolId(),
                        before.id(),
                        before.version(),
                        before.capacity(),
                        input.capacity());
                capacityImpacts.requireToken(input.capacityImpactToken(), impact);
              }
              if (!Objects.equals(before.active(), input.active())) {
                // 通用 PATCH 不能再直接改 active 绕过生命周期影响预览；没有受影响课次时仍允许正常停用/启用。
                lifecycleImpact =
                    lifecycleImpacts.compute(
                        before.schoolId(),
                        before.id(),
                        before.version(),
                        Boolean.TRUE.equals(before.active()),
                        before.effectiveFrom(),
                        before.effectiveTo(),
                        input.active(),
                        before.effectiveFrom(),
                        before.effectiveTo());
                lifecycleImpacts.requireToken(input.lifecycleImpactToken(), lifecycleImpact);
              }
            }
            references(
                before.schoolId(),
                input.campusId(),
                input.departmentId(),
                input.employeeId(),
                before.departmentId(),
                before.active(),
                input.active());
            if (kind == Kind.EMPLOYEE) {
              requireEmployeeScope(
                  actor, before.schoolId(), input.campusId(), input.departmentId());
            }
            if (kind == Kind.ROOM)
              campusResourceAccess.requireTargetInTransaction(
                  "ROOM", before.schoolId(), input.campusId());
            int updated =
                switch (kind) {
                  case EMPLOYEE ->
                      sql.execute(
                          "update organization.employee set name=?,campus_id=?,department_id=?,code=?,job_number=?,employee_type=?,active=?,hire_date=?,termination_date=?,version=version+1 where id=? and version=?",
                          name,
                          input.campusId(),
                          input.departmentId(),
                          code,
                          jobNumber,
                          type,
                          input.active(),
                          nextHireDate,
                          nextTerminationDate,
                          id,
                          input.expectedVersion());
                  case TEACHER ->
                      sql.execute(
                          "update organization.teacher set name=?,employee_id=?,code=?,teacher_type=?,active=?,version=version+1 where id=? and version=?",
                          name,
                          input.employeeId(),
                          code,
                          type,
                          input.active(),
                          id,
                          input.expectedVersion());
                  case ROOM ->
                      sql.execute(
                          "update organization.room set name=?,campus_id=?,capacity=?,code=?,active=?,version=version+1 where id=? and version=?",
                          name,
                          input.campusId(),
                          input.capacity(),
                          code,
                          input.active(),
                          id,
                          input.expectedVersion());
                };
            if (updated != 1) throw new OrganizationConflict("VERSION_CONFLICT");
            if (kind == Kind.EMPLOYEE
                && (!Objects.equals(before.hireDate(), nextHireDate)
                    || !Objects.equals(before.terminationDate(), nextTerminationDate)))
              synchronizeEmploymentDates(id, nextHireDate, nextTerminationDate);
            var after = fetchView(kind, id);
            audit(actor, "UPDATE", before, after);
            if (kind == Kind.ROOM) {
              if (input.capacity() != null
                  && RoomCapacityImpactSupport.requiresImpact(before.capacity(), input.capacity()))
                for (var notice : adjustmentNotices)
                  notice.roomCapacityChanged(
                      actor.tenantId(),
                      actor.accountId(),
                      after.schoolId(),
                      after.id(),
                      input.capacity());
              if (lifecycleImpact != null
                  && lifecycleImpact.total() > 0
                  && !Boolean.TRUE.equals(after.active()))
                for (var notice : adjustmentNotices)
                  notice.roomLifecycleChanged(
                      actor.tenantId(),
                      actor.accountId(),
                      after.schoolId(),
                      after.id(),
                      false,
                      after.effectiveFrom(),
                      after.effectiveTo(),
                      RoomAdjustmentNotice.ROOM_INACTIVE);
            }
            return after;
          });
    } catch (org.springframework.dao.DuplicateKeyException duplicate) {
      String message = Objects.toString(duplicate.getMessage(), "");
      if (message.contains("employee_tenant_code")
          || message.contains("teacher_school_code")
          || message.contains("room_school_code"))
        throw new OrganizationConflict("CODE_DUPLICATED");
      if (kind == Kind.TEACHER && message.contains("employee_id"))
        throw new OrganizationConflict("EMPLOYEE_ALREADY_TEACHER");
      throw duplicate;
    }
  }
}
