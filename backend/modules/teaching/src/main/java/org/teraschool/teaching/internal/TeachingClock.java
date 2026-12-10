package org.teraschool.teaching.internal;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 教务业务时钟。
 *
 * <p>“未来课次”的当天结束边界、影响预览和登记执行必须共用同一业务时区，不能读取 PostgreSQL 会话时区，也不能 依赖机器默认时区。默认沿本地参考与客户回收的
 * Asia/Shanghai，可用 {@code teraschool.teaching.business-zone} 替换。
 */
@Component
public class TeachingClock {
  private final ZoneId zone;

  public TeachingClock(
      @Value("${teraschool.teaching.business-zone:Asia/Shanghai}") String businessZone) {
    this.zone = ZoneId.of(businessZone);
  }

  public ZoneId zone() {
    return zone;
  }

  public LocalDateTime now() {
    return LocalDateTime.now(zone);
  }

  public LocalDate today() {
    return now().toLocalDate();
  }

  public LocalTime time() {
    return now().toLocalTime();
  }
}
