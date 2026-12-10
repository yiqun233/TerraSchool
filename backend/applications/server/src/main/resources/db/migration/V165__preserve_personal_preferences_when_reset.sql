ALTER TABLE identity.list_view_user_preference
  ADD COLUMN personal_enabled boolean NOT NULL DEFAULT true;

UPDATE identity.list_view_user_preference
  SET personal_enabled=false
  WHERE preference IS NULL;

ALTER TABLE identity.list_view_user_preference
  ADD CONSTRAINT list_view_user_preference_enabled_check
  CHECK (NOT personal_enabled OR preference IS NOT NULL);
