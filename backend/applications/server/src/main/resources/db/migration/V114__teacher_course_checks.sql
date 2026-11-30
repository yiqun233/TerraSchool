-- 保留未维护资质学校的存量排课入口；首次维护可授课程后启用保存校验。
ALTER TABLE organization.unit ADD COLUMN teacher_course_check boolean NOT NULL DEFAULT false;
ALTER TABLE organization.unit ADD CHECK (kind='SCHOOL' OR NOT teacher_course_check);
GRANT UPDATE(teacher_course_check) ON organization.unit TO ts_app;
ALTER TABLE organization.unit NO FORCE ROW LEVEL SECURITY;
ALTER TABLE organization.teacher NO FORCE ROW LEVEL SECURITY;
ALTER TABLE organization.teacher_curriculum NO FORCE ROW LEVEL SECURITY;
UPDATE organization.unit s SET teacher_course_check=true
WHERE s.kind='SCHOOL' AND EXISTS (
  SELECT 1 FROM organization.teacher t JOIN organization.teacher_curriculum tc ON tc.teacher_id=t.id
  WHERE t.school_id=s.id AND t.tenant_id=s.tenant_id
);
ALTER TABLE organization.unit FORCE ROW LEVEL SECURITY;
ALTER TABLE organization.teacher FORCE ROW LEVEL SECURITY;
ALTER TABLE organization.teacher_curriculum FORCE ROW LEVEL SECURITY;
