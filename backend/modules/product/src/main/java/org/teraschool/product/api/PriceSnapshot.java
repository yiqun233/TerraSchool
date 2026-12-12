package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/**
 * 报名冻结用的价格快照；金额与课时为十进制字符串。
 *
 * <p>{@code campusPriceApplied} 为真表示本单取的是报名校区差异价快照，{@code campusId}/{@code campusName} 记录命中的校区。
 */
public record PriceSnapshot(
    UUID priceVersionId,
    UUID productId,
    UUID schoolId,
    UUID curriculumId,
    String curriculumName,
    String productName,
    String price,
    String hours,
    String serviceFee,
    int settlementMode,
    Integer studyDays,
    String status,
    String effectiveFrom,
    String effectiveTo,
    boolean oneOnOne,
    List<PriceCourse> courses,
    List<PriceServiceFee> serviceFeeItems,
    boolean campusPriceApplied,
    UUID campusId,
    String campusName) {}
