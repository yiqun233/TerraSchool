-- 保留当前系统人事附件中的对象键和审计归属；不复制对象，也不删除旧表数据。
INSERT INTO infra.business_attachment
    (id, tenant_id, school_id, owner_kind, owner_id, slot_id, version, expected_version,
     status, actor_id, request_id, file_id, object_key, original_name, content_type,
     content_size, sha256, created_at)
SELECT a.id,
       a.tenant_id,
       a.school_id,
       'PERSONNEL',
       a.employee_id,
       a.id,
       1,
       NULL,
       CASE WHEN a.active THEN 'ACTIVE' ELSE 'REMOVED' END,
       a.actor_id,
       md5('personnel-attachment:' || a.id::text)::uuid,
       md5(a.tenant_id::text || ':' || a.sha256)::uuid,
       a.object_key,
       a.original_name,
       'application/octet-stream',
       a.content_size,
       a.sha256,
       a.created_at
FROM organization.personnel_attachment a
ON CONFLICT (id) DO NOTHING;
