package org.teraschool.server;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/** 每日扫描到期的客户共享与待审批申请：共享授权到期即撤销，超过有效期未审批的申请自动置为已过期。 到期日按业务时区（Asia/Shanghai）的自然日计算，到期当天仍然有效。 */
@Component
class CustomerShareExpiryJob {
  private static final Logger log = LoggerFactory.getLogger(CustomerShareExpiryJob.class);
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
  private final JdbcTemplate identity;
  private final DSLContext sql;
  private final TenantTransactions tx;

  /** 全局开关，便于演练环境关闭自动过期；到期口径本身固定，不按学校配置。 */
  private final boolean enabled;

  CustomerShareExpiryJob(
      @Qualifier("identityDataSource") DataSource identityDataSource,
      DSLContext sql,
      TenantTransactions tx,
      Environment environment) {
    identity = new JdbcTemplate(identityDataSource);
    this.sql = sql;
    this.tx = tx;
    enabled =
        environment.getProperty(
            "teraschool.admissions.share-expiry.scheduler-enabled", Boolean.class, true);
  }

  void scheduledSweep() {
    if (!enabled) return;
    List<UUID> tenants =
        identity.query(
            "select id from identity.tenant where active order by id",
            (rs, row) -> rs.getObject(1, UUID.class));
    for (UUID tenantId : tenants) {
      try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
        int count = expireTenant(tenantId);
        if (count > 0)
          log.info("Customer share expiry completed tenant={} count={}", tenantId, count);
      } catch (RuntimeException failure) {
        log.error("Customer share expiry failed tenant={}", tenantId, failure);
      }
    }
  }

  boolean isEnabled() {
    return enabled;
  }

  int expireTenant(UUID tenantId) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      return tx.execute(tenantId, () -> expireInTenant(tenantId));
    }
  }

  private int expireInTenant(UUID tenantId) {
    var today = LocalDate.now(BUSINESS_ZONE);
    int expired = 0;
    var grants =
        sql.fetch(
            "update admissions.customer_share set revoked_at=CURRENT_TIMESTAMP,revoked_by=null,"
                + "version=version+1 where tenant_id=? and revoked_at is null and expires_at is not null"
                + " and expires_at<? returning id,customer_id,school_id,request_id,expires_at",
            tenantId,
            today);
    for (var grant : grants) {
      sql.execute(
          "insert into audit.customer_event(tenant_id,actor_id,actor_type,school_id,customer_id,request_id,action,detail,trace_id) "
              + "values (?,null,'SYSTEM',?,?,?,'SHARE_EXPIRED',?,?)",
          tenantId,
          grant.get("school_id", UUID.class),
          grant.get("customer_id", UUID.class),
          grant.get("request_id", UUID.class),
          "到期日=" + grant.get("expires_at", LocalDate.class),
          RequestTrace.id());
      expired++;
    }
    expired += expirePending(tenantId, "customer_transfer_request", "TRANSFER_EXPIRED", today);
    expired += expirePending(tenantId, "customer_share_request", "SHARE_EXPIRED", today);
    return expired;
  }

  private int expirePending(UUID tenantId, String table, String action, LocalDate today) {
    var requests =
        sql.fetch(
            "update admissions."
                + table
                + " set status='EXPIRED',decided_at=CURRENT_TIMESTAMP,version=version+1"
                + " where tenant_id=? and status='PENDING' and requested_until is not null and requested_until<?"
                + " returning id,customer_id,school_id,applicant_id,requested_until",
            tenantId,
            today);
    for (var request : requests) {
      // 与审批页懒过期保持同一写法：审计归到申请人，详情记录有效期，便于业务核对。
      sql.execute(
          "insert into audit.customer_event(tenant_id,actor_id,school_id,customer_id,request_id,action,detail,trace_id) "
              + "values (?,?,?,?,?,?,?,?)",
          tenantId,
          request.get("applicant_id", UUID.class),
          request.get("school_id", UUID.class),
          request.get("customer_id", UUID.class),
          request.get("id", UUID.class),
          action,
          "有效期至=" + request.get("requested_until", LocalDate.class),
          RequestTrace.id());
    }
    return requests.size();
  }
}
