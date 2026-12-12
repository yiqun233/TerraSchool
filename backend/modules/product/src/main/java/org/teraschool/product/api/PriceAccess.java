package org.teraschool.product.api;

import java.util.UUID;

/**
 * 他域读取价格版本的最小契约。
 *
 * <p>调用方自行完成授权；本契约只用租户 RLS 限制可见范围，并返回报名需要冻结的快照字段。
 *
 * <p>带校区读取时，若该校区在本版本有差异价快照，则用差异价覆盖课程、课时与金额；没有则回基准价。
 */
public interface PriceAccess {
  PriceSnapshot require(UUID priceVersionId);

  PriceSnapshot require(UUID priceVersionId, UUID campusId);
}
