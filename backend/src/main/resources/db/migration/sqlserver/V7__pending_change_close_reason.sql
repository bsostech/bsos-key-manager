-- 待生效的變更結案時存下結束原因的代碼，已結束的變更列表直接讀它，不再從 close_note 的字樣推。由 custody_owner 執行。
-- 代碼的意思見 PostgreSQL 版的同名檔案。pending 的是 NULL。這個版本之前結案的不回填。
ALTER TABLE custody.pending_change ADD close_reason varchar(32) NULL;
GO

ALTER TABLE custody.pending_change ADD CONSTRAINT ck_pending_change_close_reason CHECK (close_reason IN (
  'cooldown_elapsed', 'institution_approved', 'admin_cancelled', 'superseded',
  'address_changed', 'cert_fingerprint_in_use', 'activation_code_unusable', 'lock_key_already_removed', 'lock_key_last_required'));
GO

GRANT UPDATE (close_reason) ON custody.pending_change TO custody_app;
