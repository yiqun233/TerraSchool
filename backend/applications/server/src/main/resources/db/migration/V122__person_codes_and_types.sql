-- 人员主档与教师身份的编码、类型：旧库 H_Employee.Code/Job_Number/Type 与 H_Teacher.Code/Type 原值搬迁。
ALTER TABLE organization.employee ADD COLUMN code varchar(50)
 CHECK (code IS NULL OR (length(trim(code))>0 AND length(code)<=50));
ALTER TABLE organization.employee ADD COLUMN job_number varchar(50)
 CHECK (job_number IS NULL OR (length(trim(job_number))>0 AND length(job_number)<=50));
ALTER TABLE organization.employee ADD COLUMN employee_type varchar(20) NOT NULL DEFAULT 'OFFICIAL'
 CHECK (employee_type IN ('OFFICIAL','TRIAL','TEMP'));
ALTER TABLE organization.teacher ADD COLUMN code varchar(50)
 CHECK (code IS NULL OR (length(trim(code))>0 AND length(code)<=50));
ALTER TABLE organization.teacher ADD COLUMN teacher_type varchar(20) NOT NULL DEFAULT 'FULL_TIME'
 CHECK (teacher_type IN ('FULL_TIME','SPECIAL_TIME','PART_TIME','INTERNSHIP','NO_FULL_TIME'));
CREATE UNIQUE INDEX employee_tenant_code ON organization.employee(tenant_id,code) WHERE code IS NOT NULL;
CREATE UNIQUE INDEX teacher_school_code ON organization.teacher(tenant_id,school_id,code) WHERE code IS NOT NULL;
GRANT UPDATE(code,job_number,employee_type) ON organization.employee TO ts_app;
GRANT UPDATE(code,teacher_type) ON organization.teacher TO ts_app;
