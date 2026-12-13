package org.teraschool.server;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.FixedDelay;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Persistent scheduling uses only the dedicated scheduler role; business work re-enters the app
 * role.
 */
@Configuration
class DurableSchedulerConfiguration {
  @Bean(initMethod = "start", destroyMethod = "stop")
  Scheduler durableScheduler(
      @Qualifier("schedulerDataSource") DataSource source,
      CustomerAutoRecycleJob autoRecycle,
      CustomerShareExpiryJob shareExpiry,
      StudentExportTaskService exports,
      TeacherDailyDigestJob dailyDigest,
      LessonReminderJob lessonReminders,
      RenewalIntentReminderJob renewalReminders,
      Environment environment) {
    var delay =
        Duration.ofMillis(
            environment.getProperty(
                "teraschool.admissions.auto-recycle.interval-ms", Long.class, 60_000L));
    if (delay.compareTo(Duration.ofSeconds(1)) < 0 || delay.compareTo(Duration.ofHours(1)) > 0)
      throw new IllegalArgumentException("自动回收任务间隔须在 1 秒到 1 小时之间");
    RecurringTask<Void> recycleTask =
        Tasks.recurring("customer-auto-recycle-v1", FixedDelay.of(delay))
            .execute((instance, context) -> autoRecycle.scheduledSweep());
    var expiryDelay =
        Duration.ofMillis(
            environment.getProperty(
                "teraschool.admissions.share-expiry.interval-ms", Long.class, 3_600_000L));
    if (expiryDelay.compareTo(Duration.ofMinutes(1)) < 0
        || expiryDelay.compareTo(Duration.ofHours(24)) > 0)
      throw new IllegalArgumentException("共享到期任务间隔须在 1 分钟到 24 小时之间");
    RecurringTask<Void> expiryTask =
        Tasks.recurring("customer-share-expiry-v1", FixedDelay.of(expiryDelay))
            .execute((instance, context) -> shareExpiry.scheduledSweep());
    var digestDelay =
        Duration.ofMillis(
            environment.getProperty(
                "teraschool.teaching.daily-digest.interval-ms", Long.class, 300_000L));
    if (digestDelay.compareTo(Duration.ofMinutes(1)) < 0
        || digestDelay.compareTo(Duration.ofHours(24)) > 0)
      throw new IllegalArgumentException("日课表推送任务间隔须在 1 分钟到 24 小时之间");
    RecurringTask<Void> digestTask =
        Tasks.recurring("teacher-daily-digest-v1", FixedDelay.of(digestDelay))
            .execute((instance, context) -> dailyDigest.scheduledSweep());
    var reminderDelay =
        Duration.ofMillis(
            environment.getProperty(
                "teraschool.teaching.lesson-reminder.interval-ms", Long.class, 60_000L));
    if (reminderDelay.compareTo(Duration.ofSeconds(30)) < 0
        || reminderDelay.compareTo(Duration.ofHours(1)) > 0)
      throw new IllegalArgumentException("上课提醒任务间隔须在 30 秒到 1 小时之间");
    RecurringTask<Void> reminderTask =
        Tasks.recurring("lesson-reminder-v1", FixedDelay.of(reminderDelay))
            .execute((instance, context) -> lessonReminders.scheduledSweep());
    var renewalDelay =
        Duration.ofMillis(
            environment.getProperty(
                "teraschool.servicerecords.renewal-reminder.interval-ms", Long.class, 3_600_000L));
    if (renewalDelay.compareTo(Duration.ofMinutes(1)) < 0
        || renewalDelay.compareTo(Duration.ofHours(24)) > 0)
      throw new IllegalArgumentException("续费提醒任务间隔须在 1 分钟到 24 小时之间");
    RecurringTask<Void> renewalTask =
        Tasks.recurring("renewal-intent-reminder-v1", FixedDelay.of(renewalDelay))
            .execute((instance, context) -> renewalReminders.scheduledSweep());
    RecurringTask<Void> exportTask =
        Tasks.recurring("student-export-dispatch-v1", FixedDelay.of(Duration.ofSeconds(15)))
            .execute((instance, context) -> exports.dispatchPending());
    var builder =
        (autoRecycle.isEnabled() ? Scheduler.create(source) : Scheduler.create(source, recycleTask))
            .tableName("infra.scheduled_tasks")
            .threads(2)
            .pollingInterval(Duration.ofSeconds(2))
            .heartbeatInterval(Duration.ofSeconds(15))
            .missedHeartbeatsLimit(4)
            .enableImmediateExecution();
    if (autoRecycle.isEnabled()) builder.startTasks(recycleTask);
    builder.startTasks(expiryTask, exportTask, digestTask, reminderTask, renewalTask);
    return builder.build();
  }
}
