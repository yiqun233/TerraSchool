package org.teraschool.teaching.internal;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.CsvExport;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.teaching.api.ExternalWritebackQueries;

/**
 * 课次外部回写日志：写入点在课次业务事务内，查询给审计页面使用。
 *
 * <p>DEC-038 明确不实现外部系统对接，因此每次课次操作只记一条“未配置”事实，不发起任何外部请求；日志写入放在保存点里， 失败只记服务端日志，绝不能连累课次主流程一起回滚。
 */
@Service
public class ExternalWritebacks implements ExternalWritebackQueries {
  private static final Logger log = LoggerFactory.getLogger(ExternalWritebacks.class);
  private static final String STATUS_NOT_CONFIGURED = "NOT_CONFIGURED";
  private static final String TARGET_SYSTEM = "GENERIC";
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter CSV_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final int DEFAULT_PAGE_SIZE = 20;
  private static final int MAX_RANGE_DAYS = 367;

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final TransactionTemplate savepoint;

  public ExternalWritebacks(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      PlatformTransactionManager manager) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.savepoint = new TransactionTemplate(manager);
    this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
  }

  /**
   * 课次操作成功后记录“外部同步未配置”。
   *
   * <p>调用方已处于租户事务中且已完成授权复核；本方法只做追加写入，不改变任何课次状态。
   */
  public void recordNotConfigured(UUID tenantId, UUID actorId, UUID lessonId, String operation) {
    if (tenantId == null || lessonId == null || operation == null) return;
    if (!OPERATIONS.contains(operation)) {
      log.warn("EXTERNAL_WRITEBACK_SKIPPED lesson={} 未知课次操作 {}", lessonId, operation);
      return;
    }
    try {
      savepoint.executeWithoutResult(
          status -> {
            var row =
                sql.fetchOne(
                    "select l.class_id,c.school_id from teaching.lesson l"
                        + " join teaching.class c on c.id=l.class_id where l.id=? and l.tenant_id=?",
                    lessonId,
                    tenantId);
            if (row == null) return;
            sql.execute(
                "insert into teaching.external_writeback_log(tenant_id,school_id,class_id,lesson_id,"
                    + "target_system,operation,status,request_summary,response_summary,actor_id)"
                    + " values (?,?,?,?,?,?,?,?,?,?)",
                tenantId,
                row.get("school_id", UUID.class),
                row.get("class_id", UUID.class),
                lessonId,
                TARGET_SYSTEM,
                operation,
                STATUS_NOT_CONFIGURED,
                "课次操作 " + operation + " 需要外部课表同步，但外部同步开关未配置",
                "未发起外部请求，也未写入任何外部系统（DEC-038）",
                actorId);
          });
    } catch (RuntimeException failure) {
      // 回写日志只是旁路事实，不能影响发布/调课/考勤等主流程。
      log.warn(
          "EXTERNAL_WRITEBACK_LOG_FAILED lesson={} operation={} reason={}",
          lessonId,
          operation,
          failure.toString());
    }
  }

  @Override
  public ExternalWritebackPage list(ExternalWritebackFilter filter) {
    var actor = actors.requireAction("AUDIT_READ");
    var query = normalizeFilter(filter);
    requireSchool(actor.schools(), query.schoolId());
    return tx.execute(
        actor.tenantId(),
        () -> {
          var where = new ArrayList<String>();
          var args = new ArrayList<Object>();
          where.add("w.tenant_id=?");
          args.add(actor.tenantId());
          if (!actor.schools().isEmpty()) {
            where.add(
                "w.school_id in ("
                    + String.join(",", Collections.nCopies(actor.schools().size(), "?"))
                    + ")");
            args.addAll(actor.schools());
          }
          apply(query, where, args);
          String condition = String.join(" and ", where);
          long total = count(condition, args);
          var itemArgs = new ArrayList<>(args);
          itemArgs.add(query.size());
          itemArgs.add((long) query.page() * query.size());
          var items =
              sql.fetch(
                      "select w.id,w.lesson_id,w.class_id,c.name as class_name,w.school_id,"
                          + "u.name as school_name,w.target_system,w.operation,w.status,"
                          + "w.request_summary,w.response_summary,w.actor_id,a.login as actor_login,"
                          + "w.occurred_at from teaching.external_writeback_log w"
                          + " left join teaching.class c on c.id=w.class_id"
                          + " left join organization.unit u on u.id=w.school_id"
                          + " left join identity.account a on a.id=w.actor_id"
                          + " where "
                          + condition
                          + " order by w.occurred_at desc,w.id desc limit ? offset ?",
                      itemArgs.toArray())
                  .map(
                      row ->
                          new ExternalWritebackRow(
                              row.get("id", UUID.class),
                              row.get("lesson_id", UUID.class),
                              row.get("class_id", UUID.class),
                              row.get("class_name", String.class),
                              row.get("school_id", UUID.class),
                              row.get("school_name", String.class),
                              row.get("target_system", String.class),
                              row.get("operation", String.class),
                              row.get("status", String.class),
                              row.get("request_summary", String.class),
                              row.get("response_summary", String.class),
                              row.get("actor_id", UUID.class),
                              row.get("actor_login", String.class),
                              row.get("occurred_at", OffsetDateTime.class)));
          return new ExternalWritebackPage(items, total, query.page(), query.size());
        });
  }

  @Override
  public String exportCsv(ExternalWritebackFilter filter) {
    var actor = actors.requireAction("AUDIT_READ");
    var query =
        normalizeFilter(
            new ExternalWritebackFilter(
                filter == null ? null : filter.lessonId(),
                filter == null ? null : filter.classId(),
                filter == null ? null : filter.schoolId(),
                filter == null ? null : filter.status(),
                filter == null ? null : filter.from(),
                filter == null ? null : filter.to(),
                0,
                0));
    requireSchool(actor.schools(), query.schoolId());
    return tx.execute(
        actor.tenantId(),
        () -> {
          var where = new ArrayList<String>();
          var args = new ArrayList<Object>();
          where.add("w.tenant_id=?");
          args.add(actor.tenantId());
          if (!actor.schools().isEmpty()) {
            where.add(
                "w.school_id in ("
                    + String.join(",", Collections.nCopies(actor.schools().size(), "?"))
                    + ")");
            args.addAll(actor.schools());
          }
          apply(query, where, args);
          args.add(CsvExport.MAX_ROWS + 1);
          var rows =
              sql.fetch(
                  "select w.lesson_id,c.name as class_name,u.name as school_name,w.target_system,"
                      + "w.operation,w.status,w.request_summary,w.response_summary,a.login as actor_login,"
                      + "w.occurred_at from teaching.external_writeback_log w"
                      + " left join teaching.class c on c.id=w.class_id"
                      + " left join organization.unit u on u.id=w.school_id"
                      + " left join identity.account a on a.id=w.actor_id"
                      + " where "
                      + String.join(" and ", where)
                      + " order by w.occurred_at desc,w.id desc limit ?",
                  args.toArray());
          CsvExport.requireComplete(rows.size());
          var csv = new StringBuilder("\ufeff");
          csv.append("课次编号,班级,学校,目标系统,操作,状态,请求摘要,响应摘要,操作人,发生时间\r\n");
          for (var row : rows) {
            var occurredAt = row.get("occurred_at", OffsetDateTime.class);
            csv.append(CsvExport.cell(Objects.toString(row.get("lesson_id", UUID.class), "")))
                .append(',')
                .append(CsvExport.cell(row.get("class_name", String.class)))
                .append(',')
                .append(CsvExport.cell(row.get("school_name", String.class)))
                .append(',')
                .append(CsvExport.cell(row.get("target_system", String.class)))
                .append(',')
                .append(operationLabel(row.get("operation", String.class)))
                .append(',')
                .append(statusLabel(row.get("status", String.class)))
                .append(',')
                .append(CsvExport.cell(row.get("request_summary", String.class)))
                .append(',')
                .append(CsvExport.cell(row.get("response_summary", String.class)))
                .append(',')
                .append(CsvExport.cell(row.get("actor_login", String.class)))
                .append(',')
                .append(
                    occurredAt == null ? "" : CSV_TIME.format(occurredAt.atZoneSameInstant(ZONE)))
                .append("\r\n");
          }
          return csv.toString();
        });
  }

  private long count(String condition, List<Object> args) {
    return sql.fetchOne(
            "select count(*) as total from teaching.external_writeback_log w where " + condition,
            args.toArray())
        .get("total", Long.class);
  }

  private void requireSchool(Set<UUID> schools, UUID schoolId) {
    if (schoolId != null && !schools.isEmpty() && !schools.contains(schoolId))
      throw new AccessDeniedException("无该学校的外部回写日志查看权限");
  }

  private ExternalWritebackFilter normalizeFilter(ExternalWritebackFilter filter) {
    var value =
        filter == null
            ? new ExternalWritebackFilter(null, null, null, null, null, null, 0, 0)
            : filter;
    String status = null;
    if (value.status() != null && !value.status().isBlank()) {
      status = value.status().strip().toUpperCase(java.util.Locale.ROOT);
      if (!STATUSES.contains(status)) throw new IllegalArgumentException("回写状态无效");
    }
    if (value.from() != null && value.to() != null) {
      if (value.to().isBefore(value.from())) throw new IllegalArgumentException("结束日期不能早于起始日期");
      if (ChronoUnit.DAYS.between(value.from(), value.to()) > MAX_RANGE_DAYS)
        throw new IllegalArgumentException("外部回写日志日期范围不能超过" + (MAX_RANGE_DAYS + 1) + "天");
    }
    int page = Math.max(value.page(), 0);
    int size = value.size() <= 0 ? DEFAULT_PAGE_SIZE : Math.min(value.size(), MAX_PAGE_SIZE);
    return new ExternalWritebackFilter(
        value.lessonId(),
        value.classId(),
        value.schoolId(),
        status,
        value.from(),
        value.to(),
        page,
        size);
  }

  private void apply(ExternalWritebackFilter filter, List<String> where, List<Object> args) {
    if (filter.lessonId() != null) {
      where.add("w.lesson_id=?");
      args.add(filter.lessonId());
    }
    if (filter.classId() != null) {
      where.add("w.class_id=?");
      args.add(filter.classId());
    }
    if (filter.schoolId() != null) {
      where.add("w.school_id=?");
      args.add(filter.schoolId());
    }
    if (filter.status() != null) {
      where.add("w.status=?");
      args.add(filter.status());
    }
    if (filter.from() != null) {
      where.add("(w.occurred_at at time zone 'Asia/Shanghai')::date >= ?");
      args.add(filter.from());
    }
    if (filter.to() != null) {
      where.add("(w.occurred_at at time zone 'Asia/Shanghai')::date <= ?");
      args.add(filter.to());
    }
  }

  private String operationLabel(String operation) {
    if (operation == null) return "";
    return switch (operation) {
      case "PUBLISH" -> "发布";
      case "RESCHEDULE" -> "调课";
      case "ROOM_CHANGE" -> "换教室";
      case "CANCEL" -> "取消";
      case "ATTENDANCE" -> "考勤确认";
      default -> operation;
    };
  }

  private String statusLabel(String status) {
    if (status == null) return "";
    return switch (status) {
      case "NOT_CONFIGURED" -> "未配置";
      case "SKIPPED" -> "已跳过";
      case "SUCCESS" -> "成功";
      case "FAILED" -> "失败";
      default -> status;
    };
  }
}
