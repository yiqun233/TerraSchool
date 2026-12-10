-- 招生客户按负责人关联的员工部门执行角色范围。
ALTER TABLE identity.role_department_scope
  DROP CONSTRAINT role_department_scope_resource_kind_check,
  ADD CONSTRAINT role_department_scope_resource_kind_check
    CHECK (resource_kind IN ('EMPLOYEE','STUDENT','CUSTOMER'));

ALTER TABLE identity.role_department_member
  DROP CONSTRAINT role_department_member_resource_kind_check,
  ADD CONSTRAINT role_department_member_resource_kind_check
    CHECK (resource_kind IN ('EMPLOYEE','STUDENT','CUSTOMER'));
