-- 已发布价格的课程、课时和分摊金额是报名快照的来源。
ALTER TABLE product.product_composition ADD COLUMN amount numeric(14,2) CHECK (amount>=0);
ALTER TABLE product.product_composition ADD COLUMN position integer NOT NULL DEFAULT 0 CHECK (position>=0);
CREATE TABLE product.price_course (
  tenant_id uuid NOT NULL,
  price_version_id uuid NOT NULL,
  position integer NOT NULL CHECK (position > 0),
  curriculum_id uuid NOT NULL,
  curriculum_name varchar(100) NOT NULL,
  hours numeric(10,2) NOT NULL CHECK (hours > 0),
  amount numeric(14,2) NOT NULL CHECK (amount >= 0),
  PRIMARY KEY (price_version_id, position),
  UNIQUE (price_version_id, curriculum_id),
  FOREIGN KEY (tenant_id, price_version_id) REFERENCES product.price_version(tenant_id,id),
  FOREIGN KEY (tenant_id, curriculum_id) REFERENCES product.curriculum(tenant_id,id)
);

-- 只回填仍可售的版本。较早的历史报名沿用已固化明细。
ALTER TABLE product.price_version NO FORCE ROW LEVEL SECURITY;
ALTER TABLE product.product NO FORCE ROW LEVEL SECURITY;
ALTER TABLE product.curriculum NO FORCE ROW LEVEL SECURITY;
ALTER TABLE product.product_composition NO FORCE ROW LEVEL SECURITY;
WITH live_courses AS (
  SELECT pv.tenant_id, pv.id, pv.price, pv.hours AS total_hours,
         pc.curriculum_id, c.name, pc.hours,
         row_number() OVER course_order AS position,
         count(*) OVER (PARTITION BY pv.id) AS course_count,
         min(pc.hours) OVER (PARTITION BY pv.id) AS min_hours,
         sum(pc.hours) OVER (PARTITION BY pv.id) AS assigned_hours,
         sum(pc.hours) OVER course_order AS running_hours
  FROM product.price_version pv
  JOIN product.product p ON p.id=pv.product_id
  JOIN product.product_composition pc ON pc.product_id=p.id
  JOIN product.curriculum c ON c.id=pc.curriculum_id
  WHERE pv.status='PUBLISHED' AND pv.hours>0
  WINDOW course_order AS (PARTITION BY pv.id ORDER BY (pc.curriculum_id=p.curriculum_id) DESC,pc.position,pc.created_at,pc.curriculum_id)
)
INSERT INTO product.price_course(tenant_id,price_version_id,position,curriculum_id,curriculum_name,hours,amount)
SELECT tenant_id,id,position,curriculum_id,name,hours,
       round(price*running_hours/total_hours,2)-round(price*(running_hours-hours)/total_hours,2)
FROM live_courses
WHERE course_count>1 AND min_hours>0 AND assigned_hours=total_hours;

INSERT INTO product.price_course(tenant_id,price_version_id,position,curriculum_id,curriculum_name,hours,amount)
SELECT pv.tenant_id,pv.id,1,c.id,c.name,pv.hours,pv.price
FROM product.price_version pv
JOIN product.product p ON p.id=pv.product_id
JOIN product.curriculum c ON c.id=p.curriculum_id
WHERE pv.status='PUBLISHED' AND pv.hours>0
  AND (SELECT count(*) FROM product.product_composition pc WHERE pc.product_id=p.id)<=1;

ALTER TABLE product.price_version FORCE ROW LEVEL SECURITY;
ALTER TABLE product.product FORCE ROW LEVEL SECURITY;
ALTER TABLE product.curriculum FORCE ROW LEVEL SECURITY;
ALTER TABLE product.product_composition FORCE ROW LEVEL SECURITY;
ALTER TABLE product.price_course ENABLE ROW LEVEL SECURITY;
ALTER TABLE product.price_course FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON product.price_course
  USING (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid)
  WITH CHECK (tenant_id=nullif(current_setting('app.tenant_id',true),'')::uuid);
GRANT SELECT,INSERT ON product.price_course TO ts_app;
