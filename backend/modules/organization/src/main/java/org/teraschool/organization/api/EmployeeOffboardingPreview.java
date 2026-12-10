package org.teraschool.organization.api;

import java.util.List;
import java.util.UUID;

/**
 * 员工停用前的阻断预览。
 *
 * <p>预览只用于提示，不能作为提交凭证；真正停用会在机构写锁内重新检查。{@code version} 是生成预览时的员工版本， 页面据此识别过期摘要；{@code currentActive}
 * 为当前是否在职，只有当前启用且没有阻断时 {@code deactivatable} 才为 true。
 */
public record EmployeeOffboardingPreview(
    UUID employeeId,
    UUID schoolId,
    long version,
    boolean currentActive,
    boolean deactivatable,
    List<EmployeeOffboardingBlocker> blockers) {}
