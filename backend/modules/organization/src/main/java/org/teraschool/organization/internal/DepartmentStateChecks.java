package org.teraschool.organization.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.teraschool.organization.api.DepartmentManagement;
import org.teraschool.organization.api.OrganizationStateCheck;

/**
 * 部门停用检查：只列代码中有证据、能定位的事项，并把未接入来源明确留给后续批次。
 *
 * <p>本批可验证的来源只有两类：仍在用的下级部门和仍挂在部门上的在职员工。旧库的待办、资源分配、教学项目和监督人关系
 * 尚未在新系统建立部门归属，不能拿学校级阻断冒充部门级事实，也不能临时发明接口；因此只在 pendingSources 中说明
 * “待联动”。停用提交的调用方必须已经取得机构写锁并在同一事务内调用；只读预览不持写锁，仅作提示。
 *
 * <p>结果固定最多 200 条明细加一条截断提示，避免单部门大量成员拖垮页面；排序稳定，便于逐项定位。
 */
@Service
public class DepartmentStateChecks {
  private static final int LIMIT = 200;

  private static final List<DepartmentManagement.PendingSource> PENDING_SOURCES =
      List.of(
          new DepartmentManagement.PendingSource(
              "A07_EMPLOYEE_OFFBOARDING", "员工审核/离职交接流程尚未接入本批；停用前仍需人工核对相关员工待办。"),
          new DepartmentManagement.PendingSource(
              "RESOURCE_ALLOCATION", "旧库部门资源分配（Is_Partake_PR_Distribution）尚无新系统归属表；待迁移映射确认。"),
          new DepartmentManagement.PendingSource(
              "TEACHING_PROJECT", "旧库教学项目编码（Teaching_Item_Code）尚未建立新系统对应关系；待迁移映射确认。"),
          new DepartmentManagement.PendingSource(
              "SUPERVISOR_RELATION", "旧库部门监督人关系（H_Department_Supervisor）尚未迁入；待对应业务确认归属。"));

  private final DSLContext sql;

  public DepartmentStateChecks(DSLContext sql) {
    this.sql = sql;
  }

  public DepartmentManagement.DepartmentBlockers blockers(UUID schoolId, UUID departmentId) {
    if (schoolId == null || departmentId == null) throw new IllegalArgumentException("需要学校和部门");
    List<OrganizationStateCheck.Blocker> items = new ArrayList<>();

    // 活跃下级：停用父部门不能把仍可用的下级留在停用父级下。递归检查所有活跃后代，
    // 而不是只看直接子级；历史数据即使已有“停用中间层 + 活跃孙级”的异常，也不能在停用祖先时被掩盖。
    String descendants =
        "with recursive descendants as ("
            + " select id from organization.unit"
            + " where school_id=? and parent_id=? and kind='DEPARTMENT'"
            + " union"
            + " select u.id from organization.unit u"
            + " join descendants d on u.parent_id=d.id"
            + " where u.kind='DEPARTMENT' and u.school_id=?)";
    long childTotal =
        sql.fetchOne(
                descendants
                    + " select count(*) from organization.unit u"
                    + " join descendants d on d.id=u.id where u.active",
                schoolId,
                departmentId,
                schoolId)
            .get(0, Long.class);
    if (childTotal > 0) {
      var children =
          sql.fetch(
              descendants
                  + " select u.id,u.name,u.code from organization.unit u"
                  + " join descendants d on d.id=u.id where u.active"
                  + " order by u.name,u.id limit ?",
              schoolId,
              departmentId,
              schoolId,
              LIMIT + 1);
      for (var row : children.subList(0, Math.min(LIMIT, children.size()))) {
        UUID id = row.get("id", UUID.class);
        String name = row.get("name", String.class);
        String code = row.get("code", String.class);
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_ACTIVE_CHILDREN",
                "DEPARTMENT_HAS_ACTIVE_CHILDREN",
                "停用前需先停用或移走仍在用的下级部门",
                id,
                "部门 " + name + (code == null ? "" : "（" + code + "）"),
                "ACTIVE",
                schoolId,
                null));
      }
      if (childTotal > Math.min(LIMIT, children.size())) {
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_ACTIVE_CHILDREN",
                "DEPARTMENT_ACTIVE_CHILDREN_TRUNCATED",
                "还有 " + (childTotal - Math.min(LIMIT, children.size())) + " 个活跃下级部门未在列表中显示",
                null,
                "请先在下级部门列表逐项处理",
                "ACTIVE",
                schoolId,
                null));
      }
    }

    // 现有成员：只把仍挂在部门上的在职员工算作当前成员；已停用员工保留历史归属，不阻断停用。
    long employeeTotal =
        sql.fetchOne(
                "select count(*) from organization.employee"
                    + " where school_id=? and department_id=? and active",
                schoolId,
                departmentId)
            .get(0, Long.class);
    if (employeeTotal > 0) {
      var employees =
          sql.fetch(
              "select id,name,code from organization.employee"
                  + " where school_id=? and department_id=? and active"
                  + " order by name,id limit ?",
              schoolId,
              departmentId,
              LIMIT + 1);
      for (var row : employees.subList(0, Math.min(LIMIT, employees.size()))) {
        UUID id = row.get("id", UUID.class);
        String name = row.get("name", String.class);
        String code = row.get("code", String.class);
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_ACTIVE_EMPLOYEES",
                "DEPARTMENT_HAS_ACTIVE_EMPLOYEES",
                "停用前需先把在职员工调整到其他部门",
                id,
                "员工 " + name + (code == null ? "" : "（" + code + "）"),
                "ACTIVE",
                schoolId,
                null));
      }
      if (employeeTotal > Math.min(LIMIT, employees.size())) {
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_ACTIVE_EMPLOYEES",
                "DEPARTMENT_ACTIVE_EMPLOYEES_TRUNCATED",
                "还有 " + (employeeTotal - Math.min(LIMIT, employees.size())) + " 名在职员工未在列表中显示",
                null,
                "请先在人员页逐项调整部门",
                "ACTIVE",
                schoolId,
                null));
      }
    }

    items.sort(
        Comparator.comparing(
                OrganizationStateCheck.Blocker::category,
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(
                OrganizationStateCheck.Blocker::reference,
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(
                OrganizationStateCheck.Blocker::resourceId,
                Comparator.nullsLast(Comparator.naturalOrder())));
    return new DepartmentManagement.DepartmentBlockers(items, PENDING_SOURCES);
  }

  /**
   * 删除前的引用检查：下级、员工归属和角色部门范围都算引用。
   *
   * <p>删除是软删，行还在，但业务上视为消失：只要还有未删除的下级、任何员工归属（含已停用员工的历史归属）或角色部门范围
   * 仍指向本部门，就不允许删。已删除下级不再算引用，先删下级再删父级即可按树逐层清理。
   */
  public DepartmentManagement.DepartmentBlockers deletionBlockers(
      UUID schoolId, UUID departmentId) {
    if (schoolId == null || departmentId == null) throw new IllegalArgumentException("需要学校和部门");
    List<OrganizationStateCheck.Blocker> items = new ArrayList<>();

    String descendants =
        "with recursive descendants as ("
            + " select id from organization.unit"
            + " where school_id=? and parent_id=? and kind='DEPARTMENT'"
            + " union"
            + " select u.id from organization.unit u"
            + " join descendants d on u.parent_id=d.id"
            + " where u.kind='DEPARTMENT' and u.school_id=?) ";
    long childTotal =
        sql.fetchOne(
                descendants
                    + " select count(*) from organization.unit u"
                    + " join descendants d on d.id=u.id where u.deleted_at is null",
                schoolId,
                departmentId,
                schoolId)
            .get(0, Long.class);
    if (childTotal > 0) {
      var children =
          sql.fetch(
              descendants
                  + " select u.id,u.name,u.code,u.active from organization.unit u"
                  + " join descendants d on d.id=u.id where u.deleted_at is null"
                  + " order by u.name,u.id limit ?",
              schoolId,
              departmentId,
              schoolId,
              LIMIT + 1);
      for (var row : children.subList(0, Math.min(LIMIT, children.size()))) {
        UUID id = row.get("id", UUID.class);
        String name = row.get("name", String.class);
        String code = row.get("code", String.class);
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_DESCENDANTS",
                "DEPARTMENT_HAS_DESCENDANTS",
                "删除前需先删除或移走下级部门",
                id,
                "部门 " + name + (code == null ? "" : "（" + code + "）"),
                Boolean.TRUE.equals(row.get("active", Boolean.class)) ? "ACTIVE" : "INACTIVE",
                schoolId,
                null));
      }
      if (childTotal > Math.min(LIMIT, children.size())) {
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_DESCENDANTS",
                "DEPARTMENT_DESCENDANTS_TRUNCATED",
                "还有 " + (childTotal - Math.min(LIMIT, children.size())) + " 个下级部门未在列表中显示",
                null,
                "请先逐层清理下级部门",
                "ACTIVE",
                schoolId,
                null));
      }
    }

    // 员工归属：在职员工当然不能随部门消失，已停用员工的历史归属也是引用，不能被静默抹掉。
    long employeeTotal =
        sql.fetchOne(
                "select count(*) from organization.employee where school_id=? and department_id=?",
                schoolId,
                departmentId)
            .get(0, Long.class);
    if (employeeTotal > 0) {
      var employees =
          sql.fetch(
              "select id,name,code,active from organization.employee"
                  + " where school_id=? and department_id=? order by name,id limit ?",
              schoolId,
              departmentId,
              LIMIT + 1);
      for (var row : employees.subList(0, Math.min(LIMIT, employees.size()))) {
        UUID id = row.get("id", UUID.class);
        String name = row.get("name", String.class);
        String code = row.get("code", String.class);
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_MEMBERS",
                "DEPARTMENT_HAS_MEMBERS",
                "删除前需先把员工调整到其他部门",
                id,
                "员工 " + name + (code == null ? "" : "（" + code + "）"),
                Boolean.TRUE.equals(row.get("active", Boolean.class)) ? "ACTIVE" : "INACTIVE",
                schoolId,
                null));
      }
      if (employeeTotal > Math.min(LIMIT, employees.size())) {
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_MEMBERS",
                "DEPARTMENT_MEMBERS_TRUNCATED",
                "还有 " + (employeeTotal - Math.min(LIMIT, employees.size())) + " 名员工未在列表中显示",
                null,
                "请先在人员页逐项调整部门",
                "ACTIVE",
                schoolId,
                null));
      }
    }

    // 角色部门范围：身份侧的授权仍指向本部门时，删除会让授权失去目标，必须先调整角色范围。
    long roleTotal =
        sql.fetchOne(
                "select count(*) from identity.role_department_member"
                    + " where school_id=? and department_id=?",
                schoolId,
                departmentId)
            .get(0, Long.class);
    if (roleTotal > 0) {
      var roles =
          sql.fetch(
              "select m.role_id,r.name role_name,r.code role_code,m.access_level,"
                  + "m.include_subdepartments from identity.role_department_member m"
                  + " left join identity.permission_role r"
                  + " on r.tenant_id=m.tenant_id and r.id=m.role_id"
                  + " where m.school_id=? and m.department_id=?"
                  + " order by r.name,m.role_id limit ?",
              schoolId,
              departmentId,
              LIMIT + 1);
      for (var row : roles.subList(0, Math.min(LIMIT, roles.size()))) {
        UUID roleId = row.get("role_id", UUID.class);
        String roleName = row.get("role_name", String.class);
        String roleCode = row.get("role_code", String.class);
        String accessLevel = row.get("access_level", String.class);
        boolean withChildren =
            Boolean.TRUE.equals(row.get("include_subdepartments", Boolean.class));
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_ROLE_SCOPE",
                "DEPARTMENT_HAS_ROLE_REFERENCES",
                "删除前需先调整仍在引用本部门的角色范围",
                roleId,
                "角色 "
                    + (roleName == null ? "" : roleName + "（" + roleCode + "）")
                    + "，"
                    + ("MAINTAIN".equals(accessLevel) ? "维护" : "查看")
                    + (withChildren ? "，含子部门" : ""),
                accessLevel,
                schoolId,
                null));
      }
      if (roleTotal > Math.min(LIMIT, roles.size())) {
        items.add(
            new OrganizationStateCheck.Blocker(
                "DEPARTMENT_ROLE_SCOPE",
                "DEPARTMENT_ROLE_REFERENCES_TRUNCATED",
                "还有 " + (roleTotal - Math.min(LIMIT, roles.size())) + " 条角色范围未在列表中显示",
                null,
                "请先在角色授权页逐项调整部门范围",
                "ACTIVE",
                schoolId,
                null));
      }
    }

    items.sort(
        Comparator.comparing(
                OrganizationStateCheck.Blocker::category,
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(
                OrganizationStateCheck.Blocker::reference,
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(
                OrganizationStateCheck.Blocker::resourceId,
                Comparator.nullsLast(Comparator.naturalOrder())));
    return new DepartmentManagement.DepartmentBlockers(items, PENDING_SOURCES);
  }
}
