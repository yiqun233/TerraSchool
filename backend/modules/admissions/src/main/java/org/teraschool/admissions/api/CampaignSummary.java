package org.teraschool.admissions.api;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * 单个市场的活动效果汇总。
 *
 * <p>登记客户数取归属本活动的未合并客户；有效咨询数取这些客户在统计口径下产生过有效咨询的数量； 转学员数取这些客户建立转学员关系的数量；单客成本 = 实际成本 /
 * 登记客户数（四位小数，没有登记时为空）。
 */
public record CampaignSummary(
    UUID campaignId,
    String name,
    String status,
    long registeredCustomers,
    long effectiveConsultCustomers,
    long convertedCustomers,
    BigDecimal conversionRate,
    BigDecimal budgetAmount,
    BigDecimal actualAmount,
    BigDecimal costPerCustomer) {}
