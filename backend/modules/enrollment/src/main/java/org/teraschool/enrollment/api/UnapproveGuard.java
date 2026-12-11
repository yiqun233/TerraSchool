package org.teraschool.enrollment.api;

import java.util.UUID;

/**
 * 反审核前置事实校验：资金与教务各自持有事实，报名域只负责回到待审核。
 *
 * <p>实现方在同一个租户事务内检查直接阻塞条件，命中时抛 {@link EnrollmentConflict}。
 */
public interface UnapproveGuard {
  void requireUnapprovable(UUID enrollmentId, UUID schoolId);
}
