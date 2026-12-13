package org.teraschool.organization.internal;

import static org.teraschool.organization.internal.generated.tables.Unit.UNIT;

import java.util.*;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.*;
import org.teraschool.platform.api.TenantTransactions;

/** 先核对当前权限和学校范围再计数/分页；校区与部门均直属学校。 */
@Service
public class OrganizationService implements OrganizationQueries {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final EmployeeAccountLinkService employeeLinks;
  private final EmployeeDepartmentAccess employeeDepartmentAccess;

  public OrganizationService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      EmployeeAccountLinkService employeeLinks,
      EmployeeDepartmentAccess employeeDepartmentAccess) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.employeeLinks = employeeLinks;
    this.employeeDepartmentAccess = employeeDepartmentAccess;
  }

  public OrganizationPage list(int page, int size) {
    var actor = actors.requireOrganizationReader();
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    if (actor.schools().isEmpty()) return new OrganizationPage(java.util.List.of(), page, size, 0);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var table = UNIT;
          var school = UNIT.SCHOOL_ID;
          // 已删除学校不再出现在任何组织列表；其校区/部门行本身 deleted_at 恒为空。
          var condition = school.in(actor.schools()).and(UNIT.DELETED_AT.isNull());
          long total = sql.fetchCount(table, condition);
          var rows =
              sql.selectFrom(table)
                  .where(condition)
                  .orderBy(UNIT.ID)
                  .limit(size)
                  .offset(page * size)
                  .fetch(OrganizationMaintenance::view);
          return new OrganizationPage(rows, page, size, total);
        });
  }

  @Override
  public OrganizationOverview overview() {
    var actor = actors.requireOrganizationReader();
    var directoryScope = directorySchools(actor);
    if (directoryScope.isEmpty()) return new OrganizationOverview(List.of());
    var employeeSchools = readableSchoolsOrNull("EMPLOYEE");
    var teacherSchools = readableSchoolsOrNull("TEACHER");
    var roomSchools = readableSchoolsOrNull("ROOM");
    var organizationSchools = Set.copyOf(directoryScope);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var units =
              sql.selectFrom(UNIT)
                  .where(UNIT.SCHOOL_ID.in(directoryScope).and(UNIT.DELETED_AT.isNull()))
                  .orderBy(UNIT.KIND, UNIT.NAME, UNIT.ID)
                  .fetch(OrganizationMaintenance::view);
          var groupsBySchool = campusGroupsBySchool(directoryScope);
          var employees =
              employeeSchools == null
                  ? null
                  : countEmployeesBySchool(employeeSchools, organizationSchools);
          var teachers = countBySchool("organization.teacher", teacherSchools, organizationSchools);
          var rooms = countBySchool("organization.room", roomSchools, organizationSchools);
          var children = new HashMap<UUID, List<OrganizationUnit>>();
          for (var unit : units) {
            if ("SCHOOL".equals(unit.kind())) continue;
            children.computeIfAbsent(unit.schoolId(), key -> new ArrayList<>()).add(unit);
          }
          var schools =
              units.stream()
                  .filter(unit -> "SCHOOL".equals(unit.kind()))
                  .map(
                      unit ->
                          new SchoolOverview(
                              unit.id(),
                              unit.name(),
                              unit.active(),
                              unit.version(),
                              childList(children, unit.id(), "CAMPUS"),
                              childList(children, unit.id(), "DEPARTMENT"),
                              count(employees, unit.id()),
                              count(teachers, unit.id()),
                              count(rooms, unit.id()),
                              unit.code(),
                              unit.shortName(),
                              groupsBySchool.getOrDefault(unit.id(), List.of())))
                  .toList();
          return new OrganizationOverview(schools);
        });
  }

  /**
   * 组织总览中的校区分组：一次读取学校范围内全部分组和成员，避免逐校/逐组查询。
   *
   * <p>停用分组也返回（带 active=false），这样历史成员仍能按组筛选和恢复；区分的“大区”来自城市字典， 与这里无关。
   */
  private Map<UUID, List<CampusGroups.CampusGroupView>> campusGroupsBySchool(Set<UUID> schoolIds) {
    if (schoolIds.isEmpty()) return Map.of();
    String marks = String.join(",", Collections.nCopies(schoolIds.size(), "?"));
    var groups =
        sql.fetch(
            "select id,school_id,name,active,version from organization.campus_group"
                + " where school_id in ("
                + marks
                + ") order by active desc,name,id",
            schoolIds.toArray());
    var memberships =
        sql.fetch(
            "select id,group_id from organization.unit"
                + " where kind='CAMPUS' and group_id is not null and school_id in ("
                + marks
                + ") order by name,id",
            schoolIds.toArray());
    var membersByGroup = new HashMap<UUID, List<UUID>>();
    for (var row : memberships)
      membersByGroup
          .computeIfAbsent(row.get("group_id", UUID.class), key -> new ArrayList<>())
          .add(row.get("id", UUID.class));
    var result = new HashMap<UUID, List<CampusGroups.CampusGroupView>>();
    for (var row : groups) {
      var schoolId = row.get("school_id", UUID.class);
      var groupId = row.get("id", UUID.class);
      result
          .computeIfAbsent(schoolId, key -> new ArrayList<>())
          .add(
              new CampusGroups.CampusGroupView(
                  groupId,
                  schoolId,
                  row.get("name", String.class),
                  row.get("active", Boolean.class),
                  row.get("version", Long.class),
                  membersByGroup.getOrDefault(groupId, List.of())));
    }
    return result;
  }

  @Override
  public OrganizationDirectory directory(
      String search, UUID schoolId, String kind, Boolean active, int page, int size) {
    var actor = actors.requireOrganizationReader();
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    var keyword = search == null ? "" : search.strip();
    if (keyword.length() > 100) throw new IllegalArgumentException("检索条件过长");
    String kindFilter = kind == null ? null : kind.strip().toUpperCase(Locale.ROOT);
    if (kindFilter != null && !Set.of("SCHOOL", "CAMPUS", "DEPARTMENT").contains(kindFilter))
      throw new IllegalArgumentException("组织类型无效");
    var visibleSchools = directorySchools(actor);
    // 显式传入的学校筛选也必须先落在可读范围内；不能借筛选探测其他学校是否存在。
    if (schoolId != null && !visibleSchools.contains(schoolId))
      throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
    if (visibleSchools.isEmpty()) return new OrganizationDirectory(List.of(), page, size, 0);
    return tx.execute(
        actor.tenantId(),
        () -> {
          var child = UNIT.as("child");
          var school = UNIT.as("school");
          var condition =
              school
                  .ID
                  .eq(child.SCHOOL_ID)
                  .and(school.KIND.eq("SCHOOL"))
                  .and(school.DELETED_AT.isNull())
                  .and(child.SCHOOL_ID.in(visibleSchools));
          if (schoolId != null) condition = condition.and(child.SCHOOL_ID.eq(schoolId));
          // 同名学校/校区靠编码区分；编码与名称都可检索，避免只能凭名称猜身份。
          if (!keyword.isEmpty())
            condition =
                condition.and(
                    child
                        .NAME
                        .containsIgnoreCase(keyword)
                        .or(child.CODE.containsIgnoreCase(keyword)));
          if (kindFilter != null) condition = condition.and(child.KIND.eq(kindFilter));
          if (active != null) condition = condition.and(child.ACTIVE.eq(active));
          long total =
              sql.selectCount()
                  .from(child)
                  .join(school)
                  .on(school.ID.eq(child.SCHOOL_ID))
                  .where(condition)
                  .fetchOne(0, Long.class);
          var items =
              sql.select(
                      child.ID,
                      child.SCHOOL_ID,
                      school.NAME,
                      child.KIND,
                      child.NAME,
                      child.ACTIVE,
                      child.VERSION,
                      child.CODE)
                  .from(child)
                  .join(school)
                  .on(school.ID.eq(child.SCHOOL_ID))
                  .where(condition)
                  // 先按所属学校，再按类型/名称，保证分页稳定。
                  .orderBy(school.NAME, child.KIND, child.NAME, child.ID)
                  .limit(size)
                  .offset(page * size)
                  .fetch(
                      row ->
                          new DirectoryHit(
                              row.get(child.ID),
                              row.get(child.SCHOOL_ID),
                              row.get(school.NAME),
                              row.get(child.KIND),
                              row.get(child.NAME),
                              row.get(child.ACTIVE),
                              row.get(child.VERSION),
                              row.get(child.CODE)));
          return new OrganizationDirectory(items, page, size, total);
        });
  }

  @Override
  public DepartmentPage departments(
      java.util.UUID schoolId,
      String search,
      java.util.UUID parentId,
      boolean rootOnly,
      Boolean active,
      int page,
      int size) {
    var actor = actors.requireOrganizationReader();
    if (schoolId == null) throw new IllegalArgumentException("需要学校身份");
    if (page < 0 || page > 100000 || size < 1 || size > 200)
      throw new IllegalArgumentException("分页超出范围");
    var keyword = search == null ? "" : search.strip();
    if (keyword.length() > 100) throw new IllegalArgumentException("检索条件过长");
    if (rootOnly && parentId != null) throw new IllegalArgumentException("上级部门与仅看根节点不能同时指定");
    if (!actor.schools().contains(schoolId))
      throw new org.springframework.security.access.AccessDeniedException("学校不可访问");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var where =
              new StringBuilder(
                  " where d.kind='DEPARTMENT' and d.deleted_at is null and d.school_id=?");
          var args = new java.util.ArrayList<Object>();
          args.add(schoolId);
          if (!keyword.isEmpty()) {
            // 与页面同一口径：名称或编码的字面子串，均不区分大小写；转义 % _ ! 防止用户输入变成通配符。
            where.append(" and (d.name ilike ? escape '!' or d.code ilike ? escape '!')");
            String pattern = likeContains(keyword);
            args.add(pattern);
            args.add(pattern);
          }
          if (parentId != null) {
            where.append(" and d.parent_id=?");
            args.add(parentId);
          }
          if (rootOnly) where.append(" and d.parent_id is null");
          if (active != null) {
            where.append(" and d.active=?");
            args.add(active);
          }
          long total =
              sql.fetchOne("select count(*) from organization.unit d" + where, args.toArray())
                  .get(0, Long.class);
          var pageArgs = new java.util.ArrayList<Object>(args);
          pageArgs.add(size);
          pageArgs.add(page * size);
          var items =
              sql.fetch(
                      DepartmentMaintenance.DEPARTMENT_SELECT
                          + where
                          + " order by d.name,d.id limit ? offset ?",
                      pageArgs.toArray())
                  .map(DepartmentMaintenance::view);
          return new DepartmentPage(items, page, size, total);
        });
  }

  private static String likeContains(String search) {
    return "%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  /**
   * 组织目录当前可见的学校范围。
   *
   * <p>本批只有学校边界；A11-03 的校区/部门细粒度数据范围在第四批接入时在这里求交， 并让总览、检索和资源计数共用同一条件，避免各入口各自拼授权。
   */
  private static Set<UUID> directorySchools(org.teraschool.identity.api.Actor actor) {
    return actor.schools();
  }

  /**
   * 该类资源可读的学校范围；没有读取权限时返回 null。
   *
   * <p>组织目录只持有组织读权限是常态（前台、教务常如此），此时资源计数按未知处理，不能让整页 403。
   */
  private Set<UUID> readableSchoolsOrNull(String kind) {
    try {
      return actors.requireResourceScope(kind).readableSchoolIds();
    } catch (org.springframework.security.access.AccessDeniedException denied) {
      return null;
    }
  }

  /** 按学校统计在用资源；当前账号对该资源没有查看范围时返回 null，表示未知而不是零。 */
  private Map<UUID, Long> countBySchool(
      String target, Set<UUID> visible, Set<UUID> organizationSchools) {
    if (visible == null) return null;
    var scope = new LinkedHashSet<>(visible);
    scope.retainAll(organizationSchools);
    if (scope.isEmpty()) return null;
    var placeholders = String.join(",", Collections.nCopies(scope.size(), "?"));
    var counts = new HashMap<UUID, Long>();
    sql.fetch(
            "select school_id, count(*) as total from "
                + target
                + " where school_id in ("
                + placeholders
                + ") and active group by school_id",
            scope.toArray())
        .forEach(row -> counts.put(row.get("school_id", UUID.class), row.get("total", Long.class)));
    return counts;
  }

  private Map<UUID, Long> countEmployeesBySchool(Set<UUID> visible, Set<UUID> organizationSchools) {
    var scope = new LinkedHashSet<>(visible);
    scope.retainAll(organizationSchools);
    if (scope.isEmpty()) return null;
    var actor = actors.requireResourceInTransaction("EMPLOYEE", false);
    var filter =
        employeeDepartmentAccess.filter(
            actor, "READ", "e.department_id", "e.campus_id", "e.school_id");
    var args = new ArrayList<Object>(scope);
    args.addAll(filter.args());
    var counts = new HashMap<UUID, Long>();
    sql.fetch(
            "select e.school_id,count(*) as total from organization.employee e where e.school_id in ("
                + String.join(",", Collections.nCopies(scope.size(), "?"))
                + ") and e.active"
                + filter.sql()
                + " group by e.school_id",
            args.toArray())
        .forEach(row -> counts.put(row.get("school_id", UUID.class), row.get("total", Long.class)));
    return counts;
  }

  private long count(Map<UUID, Long> counts, UUID school) {
    if (counts == null) return -1;
    return counts.getOrDefault(school, 0L);
  }

  private List<OrganizationUnit> childList(
      Map<UUID, List<OrganizationUnit>> children, UUID school, String kind) {
    return children.getOrDefault(school, List.of()).stream()
        .filter(unit -> kind.equals(unit.kind()))
        .toList();
  }

  @Override
  public String employeeDisplayName(java.util.UUID accountId) {
    if (accountId == null) return null;
    var permissions = actors.permissions();
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var row =
              sql.fetchOne(
                  "select name from organization.employee"
                      + " where tenant_id=? and account_id=? and active"
                      + " order by name,id limit 1",
                  permissions.tenantId(),
                  accountId);
          return row == null ? null : row.get("name", String.class);
        });
  }

  @Override
  public java.util.UUID employeeId(java.util.UUID schoolId, java.util.UUID accountId) {
    if (schoolId == null || accountId == null) return null;
    var permissions = actors.permissions();
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var row =
              sql.fetchOne(
                  "select id from organization.employee"
                      + " where tenant_id=? and school_id=? and account_id=? and active"
                      + " order by id limit 1",
                  permissions.tenantId(),
                  schoolId,
                  accountId);
          return row == null ? null : row.get("id", UUID.class);
        });
  }

  @Override
  public java.util.List<OrganizationUnit> departmentUnits(java.util.UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校身份");
    var permissions = actors.permissions();
    return tx.execute(
        permissions.tenantId(),
        () ->
            sql.selectFrom(UNIT)
                .where(
                    UNIT.SCHOOL_ID
                        .eq(schoolId)
                        .and(UNIT.KIND.eq("DEPARTMENT"))
                        .and(UNIT.DELETED_AT.isNull()))
                .orderBy(UNIT.NAME, UNIT.ID)
                .fetch(
                    r ->
                        new OrganizationUnit(
                            r.getId(),
                            r.getSchoolId(),
                            r.getKind(),
                            r.getName(),
                            r.getVersion(),
                            r.getActive())));
  }

  @Override
  public java.util.UUID employeeDepartmentId(java.util.UUID schoolId, java.util.UUID accountId) {
    if (schoolId == null || accountId == null) return null;
    var permissions = actors.permissions();
    return tx.execute(
        permissions.tenantId(),
        () -> {
          var row =
              sql.fetchOne(
                  "select department_id from organization.employee"
                      + " where tenant_id=? and school_id=? and account_id=? and active"
                      + " order by id limit 1",
                  permissions.tenantId(),
                  schoolId,
                  accountId);
          return row == null ? null : row.get("department_id", UUID.class);
        });
  }

  @Override
  public java.util.List<OrganizationUnit> schoolOptions(String search) {
    var actor = actors.requireOrganizationMaintainer();
    if (search == null || search.length() > 100) throw new IllegalArgumentException("学校检索条件过长");
    return tx.execute(
        actor.tenantId(),
        () ->
            sql.selectFrom(UNIT)
                .where(
                    UNIT.ID
                        .in(actor.schools())
                        .and(UNIT.KIND.eq("SCHOOL"))
                        .and(UNIT.DELETED_AT.isNull())
                        .and(UNIT.ACTIVE.eq(true))
                        .and(UNIT.NAME.containsIgnoreCase(search.strip())))
                .orderBy(UNIT.NAME, UNIT.ID)
                .limit(20)
                .fetch(
                    r ->
                        new OrganizationUnit(
                            r.getId(), r.getSchoolId(), r.getKind(), r.getName(), r.getVersion())));
  }

  @Override
  public java.util.List<OrganizationQueries.EmployeeAssignmentOption> customerAssignmentOptions(
      java.util.UUID schoolId) {
    return employeeLinks.customerAssignmentOptions(schoolId);
  }

  @Override
  public boolean isActiveCustomerAssignee(java.util.UUID schoolId, java.util.UUID accountId) {
    return employeeLinks.isActiveCustomerAssignee(schoolId, accountId);
  }

  @Override
  public boolean isActiveCustomerOwner(java.util.UUID schoolId, java.util.UUID accountId) {
    return employeeLinks.isActiveCustomerOwner(schoolId, accountId);
  }

  @Override
  public java.util.List<OrganizationQueries.EmployeeAssignmentOption> studentAssignmentOptions(
      java.util.UUID schoolId) {
    return employeeLinks.studentAssignmentOptions(schoolId);
  }

  @Override
  public boolean isActiveStudentAssignee(java.util.UUID schoolId, java.util.UUID accountId) {
    return employeeLinks.isActiveStudentAssignee(schoolId, accountId);
  }

  @Override
  public boolean isActiveSchoolEmployee(java.util.UUID schoolId, java.util.UUID accountId) {
    return employeeLinks.isActiveSchoolEmployee(schoolId, accountId);
  }

  @Override
  public boolean isActiveCustomerConversionOwner(java.util.UUID schoolId) {
    return employeeLinks.isActiveCustomerConversionOwner(schoolId);
  }

  @Override
  public java.util.List<CampusDistance> campusDistances(java.util.UUID campusId) {
    var actor = actors.requireOrganizationReader();
    if (campusId == null) throw new IllegalArgumentException("需要校区");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var campus =
              sql.fetchOne(
                  "select school_id from organization.unit where id=? and kind='CAMPUS'", campusId);
          if (campus == null) throw new IllegalArgumentException("校区不存在");
          var schoolId = campus.get("school_id", java.util.UUID.class);
          if (!actor.schools().contains(schoolId))
            throw new org.springframework.security.access.AccessDeniedException("不在可读范围");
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
                          row.get("campus_id", java.util.UUID.class),
                          row.get("campus_name", String.class),
                          row.get("minutes", Integer.class)));
        });
  }

  @Override
  public CampusDistanceMatrix campusDistanceMatrix(java.util.UUID schoolId) {
    var actor = actors.requireOrganizationReader();
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!actor.schools().contains(schoolId))
      throw new org.springframework.security.access.AccessDeniedException("不在可读范围");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var partnerSchools =
              sql.fetch(
                      "select s.target_school_id as school_id from organization.teacher_school_share s"
                          + " join organization.teacher t on t.tenant_id=s.tenant_id and t.id=s.teacher_id"
                          + " where t.school_id=? and s.target_school_id=any(cast(? as uuid[]))"
                          + " union select t.school_id from organization.teacher_school_share s"
                          + " join organization.teacher t on t.tenant_id=s.tenant_id and t.id=s.teacher_id"
                          + " where s.target_school_id=? and t.school_id=any(cast(? as uuid[]))",
                      schoolId,
                      (Object) actor.schools().toArray(java.util.UUID[]::new),
                      schoolId,
                      (Object) actor.schools().toArray(java.util.UUID[]::new))
                  .map(row -> row.get("school_id", java.util.UUID.class));
          var visibleSchools = new java.util.LinkedHashSet<java.util.UUID>();
          visibleSchools.add(schoolId);
          visibleSchools.addAll(partnerSchools);
          var campuses =
              sql.fetch(
                      "select c.id,c.school_id,s.name as school_name,c.name,c.short_name"
                          + " from organization.unit c join organization.unit s"
                          + " on s.tenant_id=c.tenant_id and s.id=c.school_id and s.kind='SCHOOL'"
                          + " and s.deleted_at is null"
                          + " where c.school_id in ("
                          + marks(visibleSchools.size())
                          + ") and c.kind='CAMPUS' and c.active order by s.name,c.name",
                      visibleSchools.toArray())
                  .map(
                      row ->
                          new CampusDistanceMatrix.Campus(
                              row.get("id", java.util.UUID.class),
                              row.get("school_id", java.util.UUID.class),
                              row.get("school_name", String.class),
                              row.get("name", String.class),
                              row.get("short_name", String.class)));
          var ids = campuses.stream().map(CampusDistanceMatrix.Campus::id).toList();
          var entries =
              ids.isEmpty()
                  ? java.util.List.<CampusDistanceMatrix.Entry>of()
                  : sql.fetch(
                          "select from_campus_id,to_campus_id,minutes from"
                              + " organization.campus_distance where from_campus_id in ("
                              + marks(ids.size())
                              + ") and to_campus_id in ("
                              + marks(ids.size())
                              + ") order by from_campus_id,to_campus_id",
                          java.util.stream.Stream.concat(ids.stream(), ids.stream()).toArray())
                      .map(
                          row ->
                              new CampusDistanceMatrix.Entry(
                                  row.get("from_campus_id", java.util.UUID.class),
                                  row.get("to_campus_id", java.util.UUID.class),
                                  row.get("minutes", Integer.class)));
          return new CampusDistanceMatrix(schoolId, campuses, entries);
        });
  }

  /** n 个占位符，用于把集合展开成 IN 列表（jOOQ 不认 List 作为单值绑定）。 */
  private static String marks(int n) {
    return java.util.Collections.nCopies(n, "?").stream()
        .collect(java.util.stream.Collectors.joining(","));
  }
}
