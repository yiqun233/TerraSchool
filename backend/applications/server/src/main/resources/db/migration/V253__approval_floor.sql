-- 仅由受控迁移装载已复核的上级约束。应用角色只能读取，不允许下级改写。
CREATE TABLE approval.control_floor (
 id uuid PRIMARY KEY DEFAULT uuidv7(), tenant_id uuid NOT NULL, school_id uuid, campus_id uuid,
 action varchar(64) NOT NULL, required_from numeric(14,2) NOT NULL CHECK(required_from>=0),
 min_stages integer NOT NULL CHECK(min_stages BETWEEN 1 AND 20),
 basis varchar(200) NOT NULL CHECK(length(trim(basis))>0),
 author uuid NOT NULL,reviewer uuid NOT NULL CHECK(reviewer<>author),
 CHECK(campus_id IS NULL OR school_id IS NOT NULL),
 FOREIGN KEY(tenant_id,author) REFERENCES identity.account(tenant_id,id),
 FOREIGN KEY(tenant_id,reviewer) REFERENCES identity.account(tenant_id,id)
);
CREATE INDEX approval_floor_lookup ON approval.control_floor(tenant_id,action,school_id,campus_id);
ALTER TABLE approval.control_floor ENABLE ROW LEVEL SECURITY;
ALTER TABLE approval.control_floor FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON approval.control_floor USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT ON approval.control_floor TO ts_app;
