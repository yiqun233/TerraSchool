-- 复用角色校区范围，为教室目录和维护增加校区级数据范围。
ALTER TABLE identity.role_campus_scope
  DROP CONSTRAINT role_campus_scope_resource_kind_check,
  ADD CONSTRAINT role_campus_scope_resource_kind_check
    CHECK (resource_kind IN ('STUDENT','EMPLOYEE','ROOM'));

ALTER TABLE identity.role_campus_member
  DROP CONSTRAINT role_campus_member_resource_kind_check,
  ADD CONSTRAINT role_campus_member_resource_kind_check
    CHECK (resource_kind IN ('STUDENT','EMPLOYEE','ROOM'));
