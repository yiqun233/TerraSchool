package org.teraschool.organization.internal;

import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.BusinessAttachmentOwnerAccess;

/** 人事附件归属检查同时复核员工资源范围；文件层不读取或返回人事正文。 */
@Component
class PersonnelBusinessAttachmentOwnerAccess implements BusinessAttachmentOwnerAccess {
  private final CurrentActor actors;
  private final DSLContext sql;
  private final EmployeeDepartmentAccess employeeDepartmentAccess;

  PersonnelBusinessAttachmentOwnerAccess(
      CurrentActor actors, DSLContext sql, EmployeeDepartmentAccess employeeDepartmentAccess) {
    this.actors = actors;
    this.sql = sql;
    this.employeeDepartmentAccess = employeeDepartmentAccess;
  }

  @Override
  public boolean supports(Kind kind) {
    return kind == Kind.PERSONNEL;
  }

  @Override
  public Owner resolve(Kind kind, UUID ownerId) {
    return resolve(kind, ownerId, false);
  }

  @Override
  public Owner resolve(Kind kind, UUID ownerId, boolean write) {
    if (ownerId == null || !supports(kind)) return null;
    var actor = actors.requireResourceInTransaction("EMPLOYEE", write);
    var row = sql.fetchOne("select school_id from organization.employee where id=?", ownerId);
    if (row == null) return null;
    UUID school = row.get("school_id", UUID.class);
    employeeDepartmentAccess.requireInTransaction(ownerId, write);
    return actor.schools().contains(school) ? new Owner(school) : null;
  }
}
