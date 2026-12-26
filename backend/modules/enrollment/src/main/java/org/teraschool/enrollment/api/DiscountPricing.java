package org.teraschool.enrollment.api;

import java.math.BigDecimal;
import java.util.UUID;

/** 试算、审批和入账使用相同的成交底线及累计分摊口径。 */
public interface DiscountPricing {
  record Quote(BigDecimal serviceShare, String snapshot, boolean exception) {}

  Quote priceDiscount(UUID school, UUID id, String action, String scope, BigDecimal amount);
}
