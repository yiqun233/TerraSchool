package org.teraschool.archive.api;

import java.util.UUID;

/** 他域写学员服务记录时复用的学员审计事件入口；调用方须已在写事务内。 */
public interface StudentAudit {
  void record(String action, UUID resourceId, UUID schoolId, String fields);

  /** 系统任务按登记人补记审计；调用方须已在写事务内并明确租户与操作账号。 */
  void recordAs(
      UUID tenantId, UUID actorId, String action, UUID resourceId, UUID schoolId, String fields);
}
