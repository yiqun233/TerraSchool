package org.teraschool.admissions.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.teraschool.approval.api.ApprovalConflict;
import org.teraschool.approval.api.TrialApprovalLink;
import org.teraschool.platform.api.RequestTrace;

/**
 * 试听申请对审批模块的单向回调实现：只读写 admissions.trial_request 与审计表，不依赖审批服务本身。
 *
 * <p>审批终审、撤回、失效在同一租户事务内调用，状态回写与审计同时生效。
 */
@Component
class TrialApprovalAdapter implements TrialApprovalLink {
  private final DSLContext sql;

  TrialApprovalAdapter(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public Target require(UUID tenantId, UUID trialRequestId) {
    if (tenantId == null || trialRequestId == null) {
      throw new IllegalArgumentException("需要租户与试听申请标识");
    }
    var row =
        sql.fetchOne(
            "select id,school_id,status from admissions.trial_request"
                + " where id=? and tenant_id=?",
            trialRequestId,
            tenantId);
    if (row == null) throw new AccessDeniedException("试听申请不存在或不可访问");
    return new Target(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("status", String.class));
  }

  @Override
  public void decided(
      UUID tenantId,
      UUID trialRequestId,
      UUID approvalId,
      String status,
      UUID actorId,
      UUID schoolId) {
    if (!"APPROVED".equals(status) && !"REJECTED".equals(status)) {
      throw new IllegalArgumentException("试听审批决定只能是 APPROVED 或 REJECTED");
    }
    var row = state(tenantId, trialRequestId);
    if (status.equals(row.get("status", String.class))) return;
    if (!"PENDING".equals(row.get("status", String.class))) {
      throw new ApprovalConflict("TRIAL_REQUEST_NOT_PENDING");
    }
    var changed =
        sql.execute(
            "update admissions.trial_request set status=?,version=version+1,"
                + "updated_at=CURRENT_TIMESTAMP where id=? and tenant_id=? and approval_id=?"
                + " and status='PENDING'",
            status,
            trialRequestId,
            tenantId,
            approvalId);
    if (changed != 1) throw new ApprovalConflict("TRIAL_REQUEST_NOT_PENDING");
    audit(
        tenantId,
        actorId,
        schoolId,
        trialRequestId,
        "APPROVED".equals(status) ? "TRIAL_REQUEST_APPROVED" : "TRIAL_REQUEST_REJECTED",
        "status");
  }

  @Override
  public void closed(
      UUID tenantId,
      UUID trialRequestId,
      UUID approvalId,
      UUID actorId,
      UUID schoolId,
      String auditAction) {
    if (!"TRIAL_REQUEST_CANCELED".equals(auditAction)
        && !"TRIAL_REQUEST_EXPIRED".equals(auditAction)) {
      throw new IllegalArgumentException("试听申请关闭审计动作无效");
    }
    var row = state(tenantId, trialRequestId);
    if ("CANCELED".equals(row.get("status", String.class))) return;
    if (!"PENDING".equals(row.get("status", String.class))) {
      throw new ApprovalConflict("TRIAL_REQUEST_NOT_PENDING");
    }
    var changed =
        sql.execute(
            "update admissions.trial_request set status='CANCELED',version=version+1,"
                + "updated_at=CURRENT_TIMESTAMP where id=? and tenant_id=? and approval_id=?"
                + " and status='PENDING'",
            trialRequestId,
            tenantId,
            approvalId);
    if (changed != 1) throw new ApprovalConflict("TRIAL_REQUEST_NOT_PENDING");
    audit(tenantId, actorId, schoolId, trialRequestId, auditAction, "status");
  }

  private org.jooq.Record state(UUID tenantId, UUID trialRequestId) {
    if (tenantId == null || trialRequestId == null) {
      throw new IllegalArgumentException("需要租户与试听申请标识");
    }
    var row =
        sql.fetchOne(
            "select status,approval_id from admissions.trial_request where id=? and tenant_id=?",
            trialRequestId,
            tenantId);
    if (row == null) throw new AccessDeniedException("试听申请不存在或不可访问");
    return row;
  }

  private void audit(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID trialRequestId,
      String action,
      String changedFields) {
    sql.execute(
        "insert into audit.trial_event"
            + "(tenant_id,actor_id,school_id,trial_request_id,action,changed_fields,trace_id)"
            + " values (?,?,?,?,?,?,?)",
        tenantId,
        actorId,
        schoolId,
        trialRequestId,
        action,
        changedFields,
        RequestTrace.id());
  }
}
