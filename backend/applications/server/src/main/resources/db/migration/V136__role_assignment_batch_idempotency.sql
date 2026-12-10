-- 批量角色分配在账号授权事务中提交，保留请求结果以安全处理响应丢失后的重试。
CREATE TABLE identity.role_assignment_batch_request (
 tenant_id uuid NOT NULL,
 actor_id uuid NOT NULL,
 request_id uuid NOT NULL,
 fingerprint varchar(64) NOT NULL,
 result_json jsonb NOT NULL,
 created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(tenant_id,actor_id,request_id),
 FOREIGN KEY(tenant_id,actor_id) REFERENCES identity.account(tenant_id,id)
);
ALTER TABLE identity.role_assignment_batch_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE identity.role_assignment_batch_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON identity.role_assignment_batch_request
 USING(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
 WITH CHECK(tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON identity.role_assignment_batch_request TO ts_app;
