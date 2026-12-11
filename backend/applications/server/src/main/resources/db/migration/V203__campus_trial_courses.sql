-- 组织收尾 A04-04：配置校区可预约的试听课程范围。
-- 旧系统在校区管理页签中限定该校区开放预约的试听课程；保存是集合替换，不保留已移除的关联。

CREATE TABLE admissions.campus_trial_course (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  school_id uuid NOT NULL,
  campus_id uuid NOT NULL,
  trial_course_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_by uuid NOT NULL,
  UNIQUE (tenant_id,campus_id,trial_course_id),
  FOREIGN KEY (tenant_id,trial_course_id) REFERENCES admissions.trial_course(tenant_id,id),
  FOREIGN KEY (tenant_id,campus_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE admissions.campus_trial_course IS
  '校区可预约试听课程范围：校区与试听课程的多对多选择，保存为集合替换。';

CREATE INDEX campus_trial_course_campus
  ON admissions.campus_trial_course(tenant_id,campus_id);

ALTER TABLE admissions.campus_trial_course ENABLE ROW LEVEL SECURITY;
ALTER TABLE admissions.campus_trial_course FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON admissions.campus_trial_course
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT,DELETE ON admissions.campus_trial_course TO ts_app;

-- 试听事件新增校区课程范围更新动作；动作名超过原 varchar(20)，同时放宽列宽。
ALTER TABLE audit.trial_event ALTER COLUMN action TYPE varchar(40);
ALTER TABLE audit.trial_event DROP CONSTRAINT IF EXISTS trial_event_action_check;
ALTER TABLE audit.trial_event ADD CONSTRAINT trial_event_action_check CHECK (action IN (
  'COURSE_CREATED','COURSE_UPDATED','BOOKED','ATTENDED','NO_SHOW','CANCELED','CONVERTED',
  'CAMPUS_TRIAL_COURSES_UPDATED'));
