-- A16-01：客户可独立记录一个逐校启用的来源分类；招生渠道实体保持独立。
ALTER TABLE admissions.customer
  ADD COLUMN source_category_id uuid;

ALTER TABLE admissions.customer
  ADD CONSTRAINT customer_source_category_tenant_fk
    FOREIGN KEY (tenant_id, source_category_id)
    REFERENCES admissions.source_category(tenant_id, id);

CREATE INDEX customer_source_category
  ON admissions.customer(tenant_id, school_id, source_category_id, created_at DESC)
  WHERE source_category_id IS NOT NULL;
