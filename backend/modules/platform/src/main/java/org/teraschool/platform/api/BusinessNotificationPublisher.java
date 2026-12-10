package org.teraschool.platform.api;

import java.util.UUID;

/** 同一事务内写入可重试、按收件人隔离的站内消息，系统来源走显式入口。 */
public interface BusinessNotificationPublisher {
  void publish(BusinessNotice notice);

  /** 发布没有自然人发起者的受控系统通知；实现方须在审计中保留系统来源。 */
  void publishSystem(BusinessNotice notice);

  void closeTodo(UUID tenantId, String todoKey);
}
