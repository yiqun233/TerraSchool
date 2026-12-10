ALTER TABLE organization.employee
  ADD COLUMN hire_date date,
  ADD COLUMN termination_date date,
  ADD CONSTRAINT employee_termination_not_before_hire
    CHECK (hire_date IS NULL OR termination_date IS NULL OR termination_date >= hire_date);

-- 旧版人事档案已保存过入离职日期；升级时回填到员工状态的权威列，避免新旧字段分叉。
UPDATE organization.employee e
SET hire_date = NULLIF(p.profile ->> 'entryDate', '')::date,
    termination_date = NULLIF(p.profile ->> 'leaveDate', '')::date
FROM organization.personnel_profile p
WHERE p.employee_id = e.id
  AND (NULLIF(p.profile ->> 'entryDate', '') IS NOT NULL
       OR NULLIF(p.profile ->> 'leaveDate', '') IS NOT NULL);

GRANT UPDATE(hire_date,termination_date) ON organization.employee TO ts_app;
