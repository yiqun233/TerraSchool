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

  public OrganizationService(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      EmployeeAccountLinkService employeeLinks) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.employeeLinks = employeeLinks;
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
          var condition = school.in(actor.schools());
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
    if (actor.schools().isEmpty()) return new OrganizationOverview(List.of());
    var employeeSchools = readableSchoolsOrNull("EMPLOYEE");
    var teacherSchools = readableSchoolsOrNull("TEACHER");
    var roomSchools = readableSchoolsOrNull("ROOM");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var units =
              sql.selectFrom(UNIT)
                  .where(UNIT.SCHOOL_ID.in(actor.schools()))
                  .orderBy(UNIT.KIND, UNIT.NAME, UNIT.ID)
                  .fetch(OrganizationMaintenance::view);
          var employees = countBySchool("organization.employee", employeeSchools, actor.schools());
          var teachers = countBySchool("organization.teacher", teacherSchools, actor.schools());
          var rooms = countBySchool("organization.room", roomSchools, actor.schools());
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
                              count(rooms, unit.id())))
                  .toList();
          return new OrganizationOverview(schools);
        });
  }

  @Override
  public List<AreaGroups.AreaGroup> areaGroups(UUID schoolId, boolean includeInactive) {
    var actor = actors.requireOrganizationReader();
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    if (!actor.schools().contains(schoolId)) return List.of();
    return tx.execute(
        actor.tenantId(),
        () ->
            sql.fetch(
                    "select id, school_id, name, active, version from organization.area_group"
                        + " where school_id = ? and (? or active) order by name, id",
                    schoolId,
                    includeInactive)
                .stream()
                .map(OrganizationMaintenance::viewAreaGroup)
                .toList());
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
        .forEach(
            row ->
                counts.put(
                    row.get("school_id", UUID.class), row.get("total", Long.class)));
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
  public java.util.List<OrganizationQueries.EmployeeAssignmentOption> studentAssignmentOptions(
      java.util.UUID schoolId) {
    return employeeLinks.studentAssignmentOptions(schoolId);
  }

  @Override
  public boolean isActiveStudentAssignee(java.util.UUID schoolId, java.util.UUID accountId) {
    return employeeLinks.isActiveStudentAssignee(schoolId, accountId);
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
          var campuses =
              sql.fetch(
                      "select id,name,short_name from organization.unit"
                          + " where school_id=? and kind='CAMPUS' and active order by name",
                      schoolId)
                  .map(
                      row ->
                          new CampusDistanceMatrix.Campus(
                              row.get("id", java.util.UUID.class),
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
                          java.util.stream.Stream.concat(ids.stream(), ids.stream())
                              .toArray())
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
