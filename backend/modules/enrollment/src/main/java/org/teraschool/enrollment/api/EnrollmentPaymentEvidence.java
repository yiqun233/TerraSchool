package org.teraschool.enrollment.api;

import java.math.BigDecimal;
import java.util.UUID;

/** 资金域提供报名实付口径。使用调用方已建立的租户业务事务。 */
public interface EnrollmentPaymentEvidence {
  BigDecimal allocated(UUID enrollmentId);

  /** 针对该报名的可用定金，只用于占位，尚未转为该报名的正式实付。 */
  BigDecimal unallocatedDeposit(UUID enrollmentId);
}
