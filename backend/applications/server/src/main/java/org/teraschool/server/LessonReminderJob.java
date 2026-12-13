package org.teraschool.server;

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
import org.teraschool.teaching.api.LessonReminderOperations;

/** 逐人上课提醒的定时扫描（EX10-01）：每分钟按各校配置的提前量补发未生成的提醒，重复扫描不重复发。 */
@Component
class LessonReminderJob {
  private static final Logger log = LoggerFactory.getLogger(LessonReminderJob.class);
  private final JdbcTemplate identity;
  private final LessonReminderOperations reminders;
  private final boolean enabled;

  LessonReminderJob(
      @Qualifier("identityDataSource") DataSource identityDataSource,
      LessonReminderOperations reminders,
      Environment environment) {
    identity = new JdbcTemplate(identityDataSource);
    this.reminders = reminders;
    enabled =
        environment.getProperty("teraschool.teaching.lesson-reminder.enabled", Boolean.class, true);
  }

  void scheduledSweep() {
    if (!enabled) return;
    List<UUID> tenants =
        identity.query(
            "select id from identity.tenant where active order by id",
            (rs, row) -> rs.getObject(1, UUID.class));
    for (UUID tenantId : tenants) {
      try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
        var sent = reminders.dispatchDue(tenantId);
        if (sent > 0) log.info("Lesson reminders dispatched tenant={} count={}", tenantId, sent);
      } catch (RuntimeException failure) {
        log.error("Lesson reminder sweep failed tenant={}", tenantId, failure);
      }
    }
  }

  boolean isEnabled() {
    return enabled;
  }
}
