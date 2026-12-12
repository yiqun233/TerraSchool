-- 第七批流 A（F15-01 预订教室并释放预订）：教室预订的独立事实、重叠校验与审计动作。
-- 旧系统用 H_Room_Reserve 记录用途、预订人、联系人与部门，与课次、资源不可用是两张表；
-- 这里同样新建 teaching.room_booking，不改写 teaching.resource_block 的既有语义。
-- 迁移号 V230 由本流独占，本迁移不创建其它批次的表。

-- ------------------------------------------------------------------
-- 一、教室预订主表
-- ------------------------------------------------------------------
CREATE TABLE teaching.room_booking (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  tenant_id uuid NOT NULL,
  school_id uuid NOT NULL,
  room_id uuid NOT NULL,
  book_date date NOT NULL,
  starts_at time NOT NULL,
  ends_at time NOT NULL,
  purpose varchar(100) NOT NULL,
  reserved_by varchar(50) NOT NULL,
  contact varchar(50),
  department_id uuid,
  -- 占用来源固定为预订；课次与资源不可用分别有各自的表，不在这里复用来源枚举。
  source varchar(16) NOT NULL DEFAULT 'BOOKING',
  status varchar(16) NOT NULL DEFAULT 'ACTIVE',
  memo varchar(200),
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
  canceled_at timestamptz,
  canceled_by uuid,
  -- 幂等请求：同账号同请求号只有一条预订，换事实重试由服务层报 IDEMPOTENCY_MISMATCH。
  request_id uuid NOT NULL,
  fingerprint varchar(64) NOT NULL,
  version bigint NOT NULL DEFAULT 0,
  UNIQUE(tenant_id,id),
  UNIQUE(tenant_id,created_by,request_id),
  CHECK(ends_at > starts_at),
  CHECK(source = 'BOOKING'),
  CHECK(status IN ('ACTIVE','CANCELED')),
  -- 撤销即释放：ACTIVE 不得带撤销时间，CANCELED 必须带撤销时间，避免两列各说各话。
  CHECK((status = 'ACTIVE' AND canceled_at IS NULL) OR (status = 'CANCELED' AND canceled_at IS NOT NULL)),
  FOREIGN KEY(room_id) REFERENCES organization.room(id),
  FOREIGN KEY(department_id) REFERENCES organization.unit(id)
);
COMMENT ON TABLE teaching.room_booking IS '教室预订：某教室某日某时段被谁为何占用；撤销即释放该时段。';
COMMENT ON COLUMN teaching.room_booking.source IS '占用来源，本表只存 BOOKING；课次与资源不可用不写入本列。';
COMMENT ON COLUMN teaching.room_booking.status IS 'ACTIVE 占用中，CANCELED 已释放；撤销后同教室同时段可再次预订。';
COMMENT ON COLUMN teaching.room_booking.reserved_by IS '预订人姓名快照；旧系统按人名登记，不强制关联账号。';
COMMENT ON COLUMN teaching.room_booking.department_id IS '预订部门；可空，非空时必须属于同一学校。';
COMMENT ON COLUMN teaching.room_booking.request_id IS '幂等请求号；(tenant_id,created_by,request_id) 唯一。';

-- 按学校日期段出列表与导出；按教室日期段校验重叠。
CREATE INDEX room_booking_school_date ON teaching.room_booking(tenant_id,school_id,book_date);
CREATE INDEX room_booking_room_date ON teaching.room_booking(tenant_id,room_id,book_date);

-- 同教室同日时间段的重叠校验：仓库既有做法是事务级咨询锁串行同键写入，
-- 因此这里用触发器而不是需要 btree_gist 扩展的 exclusion 约束，避免给测试库追加扩展依赖。
CREATE OR REPLACE FUNCTION teaching.guard_room_booking_overlap() RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, teaching
AS $guard$
DECLARE
  other_id uuid;
BEGIN
  IF NEW.status <> 'ACTIVE' THEN
    RETURN NEW;
  END IF;
  -- 锁键只含教室与日期：同一教室同一天的预订、撤销、改期写串行，重叠判断才有意义。
  PERFORM pg_advisory_xact_lock(
    hashtextextended('teaching:room-booking:' || NEW.room_id || ':' || NEW.book_date, 0));
  SELECT b.id INTO other_id
    FROM teaching.room_booking b
    WHERE b.room_id = NEW.room_id
      AND b.book_date = NEW.book_date
      AND b.status = 'ACTIVE'
      AND b.id <> NEW.id
      AND b.starts_at < NEW.ends_at
      AND b.ends_at > NEW.starts_at
    LIMIT 1;
  IF other_id IS NOT NULL THEN
    RAISE EXCEPTION USING
      ERRCODE = '23P01',
      MESSAGE = 'ROOM_BOOKING_CONFLICT',
      CONSTRAINT = 'room_booking_no_overlap';
  END IF;
  RETURN NEW;
END;
$guard$;

CREATE TRIGGER room_booking_overlap
  BEFORE INSERT OR UPDATE ON teaching.room_booking
  FOR EACH ROW EXECUTE FUNCTION teaching.guard_room_booking_overlap();

ALTER TABLE teaching.room_booking ENABLE ROW LEVEL SECURITY;
ALTER TABLE teaching.room_booking FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON teaching.room_booking
 USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);

GRANT SELECT,INSERT,UPDATE,DELETE ON teaching.room_booking TO ts_app;

-- ------------------------------------------------------------------
-- 二、审计动作：创建、撤销、导出
-- ------------------------------------------------------------------
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='teaching_event_action_check' AND conrelid='audit.teaching_event'::regclass;
  ALTER TABLE audit.teaching_event DROP CONSTRAINT teaching_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.teaching_event ADD CONSTRAINT teaching_event_action_check CHECK ((%s) OR action IN (''ROOM_BOOKING_CREATED'',''ROOM_BOOKING_CANCELED'',''ROOM_BOOKING_EXPORTED''))',
    previous);
END $$;

-- ------------------------------------------------------------------
-- 三、权限动作：读取与维护
-- ------------------------------------------------------------------
-- 与 V224 同一写法：在旧表达式上取并集，保留其它迁移新增的动作。
DO $$
DECLARE rule record;
BEGIN
  FOR rule IN
    SELECT c.conrelid::regclass AS target, c.conname, pg_get_expr(c.conbin, c.conrelid) AS expression
      FROM pg_constraint c
      WHERE (c.conrelid, c.conname) IN (
        ('identity.role_action'::regclass, 'role_action_action_check'),
        ('identity.account_permission'::regclass, 'account_permission_action_check'))
  LOOP
    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rule.target, rule.conname);
    EXECUTE format(
      'ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR action IN (''ROOM_BOOKING_READ'',''ROOM_BOOKING_MAINTAIN''))',
      rule.target, rule.conname, rule.expression);
  END LOOP;
END $$;
