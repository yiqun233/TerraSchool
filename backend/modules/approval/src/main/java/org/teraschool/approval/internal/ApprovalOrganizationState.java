package org.teraschool.approval.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.organization.api.OrganizationStateCheck;

/**
 * 尚未完结的退款类审批是停用阻断。
 *
 * <p>审批事实归本模块。除 PENDING 外，APPROVED 且 used_at 为空也属于未结事项：审批已批准但资金动作尚未执行/
 * 消耗，停用后再去执行会被学校状态拒绝；已消耗、拒绝、撤回或过期的审批不再阻断。校区归属字段归报名模块，本类 只做停用预览所需的窄只读 join：按 approval.school_id、状态和
 * enrollment.campus_id 过滤，并用 limit/count 保持结果有界。两表均强制 RLS，调用方已在机构事务/写锁内，禁止跨域写表；报名表若调整 campus_id
 * 或租户/学校 归属，本查询必须同步回归。
 *
 * <p>阻断摘要只给分类、数量和稳定定位，不返回金额、人事或学员敏感信息；金额仍走原审批业务入口和授权。
 */
@Component
public class ApprovalOrganizationState implements OrganizationStateCheck {
  private static final int LIMIT = 200;
  private static final String OPEN =
      "(a.status='PENDING' or (a.status='APPROVED' and a.used_at is null))";
  private final DSLContext sql;

  public ApprovalOrganizationState(DSLContext sql) {
    this.sql = sql;
  }

  @Override
  public String source() {
    return "approval.request";
  }

  @Override
  public List<Blocker> blockers(Scope scope) {
    if (scope == null || scope.schoolId() == null) throw new IllegalArgumentException("需要学校");
    var rows =
        sql.fetch(
            "select a.id,a.action,a.status,a.enrollment_id,e.campus_id"
                + " from approval.request a"
                + " left join enrollment.enrollment e"
                + " on e.tenant_id=a.tenant_id and e.id=a.enrollment_id"
                + " where a.school_id=? and "
                + OPEN
                + " and a.action in ('REFUND_HOURS','CASH_REFUND','SERVICE_FEE_REFUND')"
                + " and (?::uuid is null or e.campus_id=?)"
                + " order by a.created_at,a.id limit ?",
            scope.schoolId(),
            scope.campusId(),
            scope.campusId(),
            LIMIT + 1);
    long total =
        sql.fetchOne(
                "select count(*) from approval.request a"
                    + " left join enrollment.enrollment e"
                    + " on e.tenant_id=a.tenant_id and e.id=a.enrollment_id"
                    + " where a.school_id=? and "
                    + OPEN
                    + " and a.action in ('REFUND_HOURS','CASH_REFUND','SERVICE_FEE_REFUND')"
                    + " and (?::uuid is null or e.campus_id=?)",
                scope.schoolId(),
                scope.campusId(),
                scope.campusId())
            .get(0, Long.class);
    var result = new ArrayList<Blocker>();
    for (var row : rows.subList(0, Math.min(LIMIT, rows.size()))) {
      String status = row.get("status", String.class);
      boolean pending = "PENDING".equals(status);
      result.add(
          new Blocker(
              "REFUND_APPROVAL_PENDING",
              pending ? "REFUND_APPROVAL_PENDING" : "REFUND_APPROVAL_APPROVED",
              pending ? "退款审批尚未决定" : "退款审批已批准但尚未执行",
              row.get("id", UUID.class),
              "退款审批 "
                  + row.get("action", String.class)
                  + " · 报名 "
                  + row.get("enrollment_id", UUID.class),
              status,
              scope.schoolId(),
              row.get("campus_id", UUID.class)));
    }
    if (total > result.size())
      result.add(
          new Blocker(
              "REFUND_APPROVAL_PENDING",
              "REFUND_APPROVAL_TRUNCATED",
              "还有 " + (total - result.size()) + " 条未结退款审批未在列表中显示",
              null,
              "请先在审批入口处理",
              "OPEN",
              scope.schoolId(),
              scope.campusId()));
    return List.copyOf(result);
  }
}
