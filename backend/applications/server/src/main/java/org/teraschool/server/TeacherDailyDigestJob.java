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
import org.teraschool.teaching.api.TeachingDigestOperations;

/** 每校按配置的推送时间，把当日课表推送给当日有课教师与班主任（F18-01）；当日已推送过的学校自动跳过。 */
@Component
class TeacherDailyDigestJob {
  private static final Logger log = LoggerFactory.getLogger(TeacherDailyDigestJob.class);
  private final ZoneId businessZone;
  private final JdbcTemplate identity;
  private final TeachingDigestOperations digest;

  /** 全局开关，便于演练或压测环境关闭定时推送；推送时间本身按学校配置。 */
  private final boolean enabled;

  TeacherDailyDigestJob(
      @Qualifier("identityDataSource") DataSource identityDataSource,
      TeachingDigestOperations digest,
      Environment environment) {
    identity = new JdbcTemplate(identityDataSource);
    businessZone =
        ZoneId.of(environment.getProperty("teraschool.teaching.business-zone", "Asia/Shanghai"));
    this.digest = digest;
    enabled =
        environment.getProperty("teraschool.teaching.daily-digest.enabled", Boolean.class, true);
  }

  void scheduledSweep() {
    if (!enabled) return;
    String day = LocalDate.now(businessZone).toString();
    List<UUID> tenants =
        identity.query(
            "select id from identity.tenant where active order by id",
            (rs, row) -> rs.getObject(1, UUID.class));
    for (UUID tenantId : tenants) {
      try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
        digest.dispatchDue(tenantId, day);
      } catch (RuntimeException failure) {
        log.error("Teacher daily digest failed tenant={} day={}", tenantId, day, failure);
      }
    }
  }

  boolean isEnabled() {
    return enabled;
  }
}
