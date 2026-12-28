-- 待生效的變更結案時存下結束原因的代碼，已結束的變更列表直接讀它，不再從 close_note 的字樣推。由 custody_owner 執行。
-- 代碼的意思見 PostgreSQL 版的同名檔案。pending 的一定是 NULL，結案的一定要有代碼。
ALTER TABLE custody.pending_change ADD close_reason varchar(32) NULL;
GO

ALTER TABLE custody.pending_change ADD CONSTRAINT ck_pending_change_close_reason CHECK (close_reason IN (
  'cooldown-elapsed', 'institution-approved', 'admin-cancelled', 'superseded',
  'address-changed', 'cert-fingerprint-in-use', 'activation-code-unusable', 'lock-key-already-removed', 'lock-key-last-required'));
ALTER TABLE custody.pending_change ADD CONSTRAINT ck_pending_change_close_reason_set CHECK (
     (status = 'pending' AND close_reason IS NULL)
  OR (status <> 'pending' AND close_reason IS NOT NULL));
GO

GRANT UPDATE (close_reason) ON custody.pending_change TO custody_app;
