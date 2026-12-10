-- 学员记录可以按其负责员工所属部门限制；旧员工部门范围的结构不变。
ALTER TABLE identity.role_department_scope
  DROP CONSTRAINT role_department_scope_resource_kind_check,
  ADD CONSTRAINT role_department_scope_resource_kind_check
    CHECK (resource_kind IN ('EMPLOYEE','STUDENT'));

ALTER TABLE identity.role_department_member
  DROP CONSTRAINT role_department_member_resource_kind_check,
  ADD CONSTRAINT role_department_member_resource_kind_check
    CHECK (resource_kind IN ('EMPLOYEE','STUDENT'));
