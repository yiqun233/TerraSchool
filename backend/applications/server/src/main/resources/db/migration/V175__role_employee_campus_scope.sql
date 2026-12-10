-- 复用角色校区范围表，为员工开放同校区级范围；既有学员范围不变。
ALTER TABLE identity.role_campus_scope
  DROP CONSTRAINT role_campus_scope_resource_kind_check,
  ADD CONSTRAINT role_campus_scope_resource_kind_check
    CHECK (resource_kind IN ('STUDENT','EMPLOYEE'));

ALTER TABLE identity.role_campus_member
  DROP CONSTRAINT role_campus_member_resource_kind_check,
  ADD CONSTRAINT role_campus_member_resource_kind_check
    CHECK (resource_kind IN ('STUDENT','EMPLOYEE'));
