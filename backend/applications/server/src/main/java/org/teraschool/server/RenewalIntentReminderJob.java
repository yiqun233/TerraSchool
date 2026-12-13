package org.teraschool.server;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.servicerecords.api.RenewalReminderOperations;

/** 续费意愿到期前提醒负责人（I08-01）：逐租户派发未来 7 天内到期且未提醒的记录。 */
@Component
class RenewalIntentReminderJob {
  private static final Logger log = LoggerFactory.getLogger(RenewalIntentReminderJob.class);
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
  private final JdbcTemplate identity;
  private final RenewalReminderOperations reminders;
  private final boolean enabled;

  RenewalIntentReminderJob(
      @Qualifier("identityDataSource") DataSource identityDataSource,
      RenewalReminderOperations reminders,
      Environment environment) {
    identity = new JdbcTemplate(identityDataSource);
    this.reminders = reminders;
    enabled =
        environment.getProperty(
            "teraschool.servicerecords.renewal-reminder.enabled", Boolean.class, true);
  }

  void scheduledSweep() {
    if (!enabled) return;
    LocalDate today = LocalDate.now(BUSINESS_ZONE);
    List<UUID> tenants =
        identity.query(
            "select id from identity.tenant where active order by id",
            (rs, row) -> rs.getObject(1, UUID.class));
    for (UUID tenantId : tenants) {
      try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
        reminders.dispatchDue(tenantId, today);
      } catch (RuntimeException failure) {
        log.error("Renewal intent reminder failed tenant={} day={}", tenantId, today, failure);
      }
    }
  }

  boolean isEnabled() {
    return enabled;
  }
}
