package org.teraschool.organization.api;

import java.util.UUID;

/**
 * 部门视图。
 *
 * <p>部门是 {@code organization.unit} 中 {@code kind=DEPARTMENT} 的节点。{@code parentId} 为空表示学校直属部门；
 * 校区与部门平行，不会成为部门父级。{@code leaderName} 是负责人原姓名快照，{@code leaderEmployeeName} 是当前关联员工
 * 姓名：员工改名或停用后，快照仍保留，历史展示不依赖当前员工是否在职。
 *
 * <p>{@code legacy*} 字段只承接旧 SQL Server H_Department 的可映射字段，供迁移对照和历史展示；本批不通过页面修改， 也不把旧值冒充新的当前事实。旧库
 * Code 与当前部门编码分开保存，避免新编码调整后丢失迁移映射。
 */
public record DepartmentView(
    UUID id,
    UUID schoolId,
    String name,
    String code,
    String remark,
    boolean active,
    long version,
    UUID parentId,
    String parentName,
    String parentCode,
    UUID leaderEmployeeId,
    String leaderEmployeeName,
    String leaderName,
    String legacyCode,
    String legacySchoolCode,
    String legacyParentCode,
    String legacyMemo,
    String legacyLeaderCode,
    String legacyLeaderName,
    Boolean legacyActive,
    String legacyTeachingItemCode,
    Boolean legacyPrDistribution) {}
