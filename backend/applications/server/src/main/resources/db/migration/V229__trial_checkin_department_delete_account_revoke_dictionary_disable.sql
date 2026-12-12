-- 第六批流 4（G09-01 试听签到、A03-02 学校档案、A06-01 部门负责人与删除、A10-05 账号撤销、A20-01 字典停用）。
-- 本迁移不新建表：只补列、约束与审计动作取值，全部在旧表达式上做并集，不删除已有写法。
-- 迁移号 V229 由本流独占。

-- ------------------------------------------------------------------
-- 一、G09-01 试听签到：签到时间、签到操作账号和结果备注
-- ------------------------------------------------------------------
ALTER TABLE admissions.trial_booking
  ADD COLUMN checked_in_at timestamptz,
  ADD COLUMN checked_in_by uuid,
  ADD COLUMN outcome_note varchar(500);
COMMENT ON COLUMN admissions.trial_booking.checked_in_at IS '到课签到时间；爽约与取消保持为空。';
COMMENT ON COLUMN admissions.trial_booking.checked_in_by IS '执行签到的操作账号，用于异常签到追溯。';
COMMENT ON COLUMN admissions.trial_booking.outcome_note IS '签到或爽约的结果备注，与状态流转备注分开保存。';

-- 签到记录按校区和时间检索；只覆盖真的签到过的预约。
CREATE INDEX trial_booking_checked_in ON admissions.trial_booking(tenant_id,school_id,checked_in_at)
  WHERE checked_in_at IS NOT NULL;

-- 签到写独立审计动作，NO_SHOW 等既有动作不变。
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='trial_event_action_check' AND conrelid='audit.trial_event'::regclass;
  ALTER TABLE audit.trial_event DROP CONSTRAINT trial_event_action_check;
  EXECUTE format(
    'ALTER TABLE audit.trial_event ADD CONSTRAINT trial_event_action_check CHECK ((%s) OR action IN (''CHECKED_IN''))',
    previous);
END $$;

-- ------------------------------------------------------------------
-- 二、A06-01 部门删除：删除标记同样允许 DEPARTMENT
-- ------------------------------------------------------------------
-- 学校删除时只开放 SCHOOL，部门只能停用；本批补“无成员无引用时软删”，因此放宽到学校和部门两类。
ALTER TABLE organization.unit DROP CONSTRAINT unit_school_only_deleted;
ALTER TABLE organization.unit
  ADD CONSTRAINT unit_deleted_kind_check CHECK (
    kind IN ('SCHOOL','DEPARTMENT') OR deleted_at IS NULL
  );
COMMENT ON CONSTRAINT unit_deleted_kind_check ON organization.unit IS
  '只有学校和部门可以软删除；校区随学校，其它组织类型不允许删除标记。';

CREATE INDEX unit_department_deleted ON organization.unit(tenant_id,school_id,deleted_at DESC)
  WHERE kind='DEPARTMENT' AND deleted_at IS NOT NULL;

-- 失败审计动作：账号撤销与部门删除。取旧表达式再追加，保留后续迁移新增的取值。
DO $$
DECLARE previous text;
BEGIN
  SELECT pg_get_expr(conbin, conrelid) INTO STRICT previous
    FROM pg_constraint
    WHERE conname='operation_failure_action_check' AND conrelid='audit.operation_failure'::regclass;
  ALTER TABLE audit.operation_failure DROP CONSTRAINT operation_failure_action_check;
  EXECUTE format(
    'ALTER TABLE audit.operation_failure ADD CONSTRAINT operation_failure_action_check CHECK ((%s) OR action IN (''ACCOUNT_REVOKE'',''ORGANIZATION_DEPARTMENT_DELETE''))',
    previous);
END $$;

-- ------------------------------------------------------------------
-- 三、A10-05 账号撤销：历史登录名可释放，撤销后原登录名可被新账号复用
-- ------------------------------------------------------------------
ALTER TABLE identity.account_login_history
  ADD COLUMN released_at timestamptz,
  ADD COLUMN released_by uuid;
COMMENT ON COLUMN identity.account_login_history.released_at IS
  '登录名释放时间；账号被撤销时释放，释放后允许新账号重新使用同一登录名。';
COMMENT ON COLUMN identity.account_login_history.released_by IS '释放该登录名的操作账号。';

-- 撤销原因随撤销审计留档；既有改名、停用等动作该列为空。
ALTER TABLE audit.account_lifecycle_event ADD COLUMN reason varchar(200);
COMMENT ON COLUMN audit.account_lifecycle_event.reason IS '账号撤销原因；其它生命周期动作保持为空。';

GRANT SELECT ON identity.account_login_history TO ts_app;
GRANT UPDATE(released_at,released_by) ON identity.account_login_history TO ts_app;

-- 只拦截仍被占用的历史名；已释放的名字允许重新占用，并改记到新持有人。
CREATE OR REPLACE FUNCTION identity.reserve_account_login_history() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, identity
AS $reserve$
DECLARE
  held boolean;
BEGIN
  -- 当前登录名有全局唯一约束；本锁把“检查历史名+登记旧名”与并发开户串行化。
  PERFORM pg_advisory_xact_lock(hashtextextended('identity:account-login-history', 0));

  IF TG_OP = 'INSERT' THEN
    SELECT h.released_at IS NULL INTO held
      FROM identity.account_login_history h WHERE h.login = NEW.login;
    IF FOUND THEN
      IF held THEN
        RAISE EXCEPTION USING
          ERRCODE = '23505',
          MESSAGE = 'ACCOUNT_LOGIN_UNAVAILABLE',
          CONSTRAINT = 'account_login_history_pkey';
      END IF;
      -- 已释放的登录名被新账号重新占用：历史行改记到当前持有人并回到占用状态。
      UPDATE identity.account_login_history
        SET tenant_id = NEW.tenant_id,
            account_id = NEW.id,
            changed_at = CURRENT_TIMESTAMP,
            released_at = NULL,
            released_by = NULL
        WHERE login = NEW.login;
    END IF;
    RETURN NEW;
  END IF;

  IF NEW.login IS DISTINCT FROM OLD.login THEN
    SELECT h.released_at IS NULL INTO held
      FROM identity.account_login_history h WHERE h.login = NEW.login;
    IF FOUND THEN
      IF held THEN
        RAISE EXCEPTION USING
          ERRCODE = '23505',
          MESSAGE = 'ACCOUNT_LOGIN_UNAVAILABLE',
          CONSTRAINT = 'account_login_history_pkey';
      END IF;
      UPDATE identity.account_login_history
        SET tenant_id = OLD.tenant_id,
            account_id = OLD.id,
            changed_at = CURRENT_TIMESTAMP,
            released_at = NULL,
            released_by = NULL
        WHERE login = NEW.login;
    END IF;
    INSERT INTO identity.account_login_history(login, tenant_id, account_id)
      VALUES (OLD.login, OLD.tenant_id, OLD.id)
      ON CONFLICT (login) DO UPDATE
        SET tenant_id = EXCLUDED.tenant_id,
            account_id = EXCLUDED.account_id,
            changed_at = CURRENT_TIMESTAMP,
            released_at = NULL,
            released_by = NULL;
  END IF;
  RETURN NEW;
END;
$reserve$;

-- ------------------------------------------------------------------
-- 四、A20-01 字典项停用：停用时间与操作人留痕（active 与停用审计已存在）
-- ------------------------------------------------------------------
ALTER TABLE organization.dictionary_item
  ADD COLUMN disabled_at timestamptz,
  ADD COLUMN disabled_by uuid;
COMMENT ON COLUMN organization.dictionary_item.disabled_at IS '停用时间；恢复为可用时清空。';
COMMENT ON COLUMN organization.dictionary_item.disabled_by IS '执行停用的操作账号；恢复时清空。';

-- 历史已停用项没有停用人和时间，按最后更新时间回填时间、操作人留空，避免新增约束失效。
UPDATE organization.dictionary_item
  SET disabled_at = updated_at
  WHERE active = false AND disabled_at IS NULL;
