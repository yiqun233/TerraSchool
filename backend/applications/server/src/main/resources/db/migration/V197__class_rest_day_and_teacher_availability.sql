-- V197：班级休息日与教师可授周期模板。
--
-- 设计取舍：
-- 1. 班级休息日只影响单个班级的排课写入；学校整日停课仍由 teaching.school_closure 表达，两者叠加生效。
--    休息日只约束新增/调课，已排课次不自动删除，课表与冲突提示按提示性冲突展示。
-- 2. 教师可授时段是周期模板（周几 + 时段 + 生效区间），只作排课候选提示，不硬阻断排课；
--    撤销用 revoked_at 软撤销，历史模板保持可读。
-- 3. 两类写入都沿用“请求号 + 完整指纹 + 唯一索引”的幂等口径：休息日一请求一行；
--    教师可授时段批量请求一行一条模板，重复请求按同一请求号返回原结果。
-- 4. 权限复用既有 TEACHING_READ / TEACHING_MAINTAIN，不新增动作码。

-- 班级休息日：单班在指定日期不排课。
CREATE TABLE teaching.class_rest_day (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  class_id uuid NOT NULL,
  rest_date date NOT NULL,
  note varchar(200),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL CHECK (length(fingerprint) = 64),
  UNIQUE(tenant_id,class_id,rest_date),
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  FOREIGN KEY (tenant_id,class_id) REFERENCES teaching.class(tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id)
);
COMMENT ON TABLE teaching.class_rest_day IS
  '班级休息日：单班指定日期不排课，与学校整日停课叠加生效';
COMMENT ON COLUMN teaching.class_rest_day.request_id IS
  '添加请求号；同一租户+账号内用于重试幂等';
CREATE INDEX class_rest_day_class_date
  ON teaching.class_rest_day(tenant_id,class_id,rest_date);

ALTER TABLE teaching.class_rest_day ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.class_rest_day FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.class_rest_day
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT, DELETE ON teaching.class_rest_day TO ts_app;

-- 教师可授时段：周内周期模板，按生效区间生效；撤销后不再参与提示。
CREATE TABLE teaching.teacher_availability (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  teacher_id uuid NOT NULL,
  weekday smallint NOT NULL CHECK (weekday BETWEEN 1 AND 7),
  starts_at time NOT NULL,
  ends_at time NOT NULL,
  effective_from date NOT NULL,
  effective_to date,
  note varchar(200),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  revoked_at timestamptz,
  revoked_by uuid,
  request_id uuid,
  fingerprint varchar(64) CHECK (fingerprint IS NULL OR length(fingerprint) = 64),
  UNIQUE(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id) REFERENCES organization.unit(tenant_id,id),
  FOREIGN KEY (tenant_id,school_id,teacher_id) REFERENCES organization.teacher(tenant_id,school_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES identity.account(tenant_id,id),
  /* 起止时间必须同日内正向，生效区间也必须正向 */
  CHECK (ends_at > starts_at),
  CHECK (effective_to IS NULL OR effective_to >= effective_from),
  CHECK ((revoked_at IS NULL) = (revoked_by IS NULL)),
  CHECK ((request_id IS NULL) = (fingerprint IS NULL))
);
COMMENT ON TABLE teaching.teacher_availability IS
  '教师可授周期模板：周几 + 时段 + 生效区间，只作排课候选提示，不硬阻断排课';
COMMENT ON COLUMN teaching.teacher_availability.weekday IS '周内序号：1=周一 … 7=周日（ISO-8601）';
COMMENT ON COLUMN teaching.teacher_availability.revoked_at IS '软撤销时间；为空表示模板仍生效';
CREATE INDEX teacher_availability_teacher_weekday
  ON teaching.teacher_availability(tenant_id,teacher_id,weekday);
CREATE INDEX teacher_availability_school
  ON teaching.teacher_availability(tenant_id,school_id,revoked_at);
-- 同一条未撤销模板只允许存在一次；生效区间按“无结束日期=INFINITY”比较。
CREATE UNIQUE INDEX teacher_availability_unique
  ON teaching.teacher_availability(tenant_id,teacher_id,weekday,starts_at,ends_at,effective_from,
    coalesce(effective_to, 'infinity'::date))
  WHERE revoked_at IS NULL;
-- 同一批量/复制请求逐条落库，重试按请求号返回原结果。
CREATE UNIQUE INDEX teacher_availability_request
  ON teaching.teacher_availability(tenant_id,created_by,request_id,teacher_id,weekday,starts_at)
  WHERE request_id IS NOT NULL;

ALTER TABLE teaching.teacher_availability ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.teacher_availability FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.teacher_availability
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT, INSERT, UPDATE ON teaching.teacher_availability TO ts_app;

-- 成功审计动作：保留既有全部取值，只追加本段新增动作。
DO $$
DECLARE
  previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format('ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check
      CHECK ((%s) OR action IN (''CLASS_REST_DAY_ADDED'',''CLASS_REST_DAY_REMOVED'',
      ''TEACHER_AVAILABILITY_ADDED'',''TEACHER_AVAILABILITY_REVOKED'',
      ''TEACHER_AVAILABILITY_COPIED''))', previous);
END $$;
