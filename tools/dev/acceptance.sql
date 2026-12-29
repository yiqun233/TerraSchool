-- 仅在独立的全新验收库内，和基础合成资料一起提交。
CREATE TEMP TABLE qa_roles(code text, name text, login text, secret text, actions text) ON COMMIT DROP;
INSERT INTO qa_roles VALUES @@ROLES@@;
DO $qa$
DECLARE
  t uuid; h uuid; admin_id uuid; r record; a uuid; role_id_value uuid;
  student_id_value uuid; guardian_id_value uuid; op uuid;
BEGIN
  IF current_database() <> 'teraschool_acceptance' THEN RAISE EXCEPTION 'wrong database'; END IF;
  SELECT tenant_id,id INTO STRICT t,admin_id FROM identity.account WHERE login='local-admin';
  SELECT id INTO STRICT h FROM organization.unit WHERE tenant_id=t AND name='演示学校（总部）';
  UPDATE identity.tenant SET name='独立验收机构' WHERE id=t;
  -- 听课证默认按校区计数，学校和校区均须有编码。
  UPDATE organization.unit SET code=CASE name
    WHEN '演示学校（总部）' THEN 'HQ' WHEN '演示学校（分校）' THEN 'BR'
    WHEN '总部校区' THEN 'HQ01' WHEN '分校校区' THEN 'BR01' END
    WHERE tenant_id=t AND code IS NULL AND kind IN ('SCHOOL','CAMPUS')
      AND name IN ('演示学校（总部）','演示学校（分校）','总部校区','分校校区');
  FOR r IN SELECT * FROM qa_roles LOOP
    INSERT INTO identity.account(tenant_id,login,password_hash,tenant_admin)
      VALUES(t,r.login,'{bcrypt}'||crypt(r.secret,gen_salt('bf',12)),r.code='START_ORG_ADMIN') RETURNING id INTO a;
    INSERT INTO identity.permission_role(tenant_id,code,name) VALUES(t,r.code,r.name) RETURNING id INTO role_id_value;
    INSERT INTO identity.role_action(tenant_id,role_id,action,effect)
      SELECT t,role_id_value,x,'ALLOW' FROM unnest(string_to_array(r.actions,' ')) x;
    INSERT INTO identity.account_role(tenant_id,account_id,role_id,school_id)
      SELECT t,a,role_id_value,id FROM organization.unit WHERE tenant_id=t AND kind='SCHOOL'
        AND (id=h OR r.code IN ('START_ORG_ADMIN','PRINCIPAL','START_FINANCE'));
    INSERT INTO organization.employee(tenant_id,school_id,name,account_id) VALUES(t,h,'验收'||r.name,a);
    IF r.code='START_ORG_ADMIN' THEN
      INSERT INTO identity.account_permission(tenant_id,account_id,school_id,action,effect)
        SELECT t,a,id,'AUTHORIZATION_MANAGE','ALLOW' FROM organization.unit WHERE tenant_id=t AND kind='SCHOOL';
      -- 下载单独授权，仅总部允许；分校用于核对生成与下载分权。
      INSERT INTO identity.account_permission(tenant_id,account_id,school_id,action,effect)
        VALUES(t,a,h,'EXPORT_DOWNLOAD','ALLOW'),(t,a,h,'CUSTOMER_RECYCLE_POLICY_MANAGE','ALLOW');
    ELSIF r.code='START_HR' THEN
      INSERT INTO identity.account_permission(tenant_id,account_id,school_id,action,effect)
        VALUES(t,a,h,'PERSONNEL_ATTACHMENT_DOWNLOAD','ALLOW');
    ELSIF r.code='START_TEACHER' THEN
      UPDATE organization.teacher SET employee_id=(SELECT id FROM organization.employee WHERE account_id=a)
        WHERE school_id=h AND name='张老师';
    ELSIF r.code='START_LEARNING_ADVISOR' THEN
      INSERT INTO identity.role_team_scope(tenant_id,role_id,school_id,resource_kind,access_level)
        VALUES(t,role_id_value,h,'STUDENT','READ'),(t,role_id_value,h,'STUDENT','MAINTAIN');
      UPDATE archive.student SET owner_id=a WHERE school_id=h AND student_no IN ('DEMO-0001','DEMO-0002');
    END IF;
  END LOOP;
  UPDATE organization.employee SET manager_id=(SELECT id FROM organization.employee WHERE school_id=h AND name='验收课程顾问主管')
    WHERE school_id=h AND name='验收课程顾问';
  -- 直属关系用于审批，客户看板只读范围须另行显式配置。
  INSERT INTO identity.role_team_scope(tenant_id,role_id,school_id,resource_kind,access_level)
    SELECT t,id,h,'CUSTOMER','READ' FROM identity.permission_role WHERE tenant_id=t AND code='START_CONSULTANT_LEAD';
  INSERT INTO identity.role_team_member(tenant_id,role_id,school_id,resource_kind,access_level,member_account_id)
    SELECT r.tenant_id,r.id,e.school_id,'CUSTOMER','READ',e.account_id
    FROM identity.permission_role r
    JOIN organization.employee e ON e.tenant_id=r.tenant_id
    JOIN identity.account member ON member.id=e.account_id AND member.tenant_id=r.tenant_id
    JOIN organization.employee lead_emp ON lead_emp.id=e.manager_id AND lead_emp.school_id=e.school_id
    JOIN identity.account leader ON leader.id=lead_emp.account_id AND leader.tenant_id=r.tenant_id
    WHERE r.code='START_CONSULTANT_LEAD' AND member.login='qa-consultant' AND leader.login='qa-consultant-lead' AND r.tenant_id=t AND e.school_id=h;
  SELECT id INTO STRICT student_id_value FROM archive.student WHERE tenant_id=t AND student_no='DEMO-0001';
  INSERT INTO identity.account(tenant_id,login,password_hash,account_kind)
    VALUES(t,'qa-student','{bcrypt}'||crypt(@@qa-student@@,gen_salt('bf',12)),'STUDENT') RETURNING id INTO a;
  INSERT INTO archive.student_account(tenant_id,student_id,account_id,login,bound_by,request_id,fingerprint)
    VALUES(t,student_id_value,a,'qa-student',admin_id,uuidv7(),'seed');
  INSERT INTO identity.account(tenant_id,login,password_hash,account_kind)
    VALUES(t,'qa-guardian','{bcrypt}'||crypt(@@qa-guardian@@,gen_salt('bf',12)),'GUARDIAN') RETURNING id INTO a;
  INSERT INTO archive.guardian(tenant_id,school_id,name,relation,phone,account_id,login,request_id,fingerprint)
    VALUES(t,h,'验收家长','MOTHER','13800000001',a,'qa-guardian',uuidv7(),'seed') RETURNING id INTO guardian_id_value;
  INSERT INTO archive.guardian_student(tenant_id,guardian_id,student_id,is_primary,bound_by,request_id,fingerprint)
    VALUES(t,guardian_id_value,student_id_value,true,admin_id,uuidv7(),'seed');
  INSERT INTO platform.operator(login,password_hash,display_name)
    VALUES('qa-ops','{bcrypt}'||crypt(@@qa-ops@@,gen_salt('bf',12)),'验收运营') RETURNING id INTO op;
  INSERT INTO platform.operator_permission(operator_id,action,effect)
    SELECT op,x,'ALLOW' FROM unnest(ARRAY['TENANT_READ','TENANT_CREATE','TENANT_SUSPEND','TENANT_RESUME','PROVISIONING_READ']) x;
  INSERT INTO platform.audit_event(operator_id,action,changed_fields,trace_id)
    VALUES(op,'PLATFORM_OPERATOR_CREATED','login=qa-ops',uuidv7());
END $qa$;
CREATE TABLE dev.acceptance_ready(created_at timestamptz DEFAULT now());
INSERT INTO dev.acceptance_ready DEFAULT VALUES;
