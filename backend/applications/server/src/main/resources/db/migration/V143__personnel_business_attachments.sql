ALTER TABLE infra.business_attachment
  DROP CONSTRAINT business_attachment_owner_kind_check,
  ADD CONSTRAINT business_attachment_owner_kind_check
    CHECK (owner_kind IN ('CONTRACT','RECEIPT','CASH_REFUND','SERVICE_FEE_REFUND','PERSONNEL'));

ALTER TABLE infra.business_attachment_pending
  DROP CONSTRAINT business_attachment_pending_owner_kind_check,
  ADD CONSTRAINT business_attachment_pending_owner_kind_check
    CHECK (owner_kind IN ('CONTRACT','RECEIPT','CASH_REFUND','SERVICE_FEE_REFUND','PERSONNEL'));
