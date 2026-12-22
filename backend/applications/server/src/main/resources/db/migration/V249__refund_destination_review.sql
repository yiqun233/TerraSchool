ALTER TABLE approval.request ADD COLUMN destination_review boolean NOT NULL DEFAULT false;
ALTER TABLE funds.cash_refund ADD COLUMN original_payer varchar(100),
 ADD COLUMN bank_tail varchar(4) CHECK(bank_tail ~ '^[0-9]{4}$');
