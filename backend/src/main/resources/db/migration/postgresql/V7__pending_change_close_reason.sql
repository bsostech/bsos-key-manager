-- 待生效的變更結案時存下結束原因的代碼，已結束的變更列表直接讀它，不再從 close_note 的字樣推。由 custody_owner 執行。
-- 代碼與後端 PendingChangeService 的 REASON_* 與 Failure 相同：
--   生效    cooldown-elapsed（冷卻期到期）、institution-approved（客戶提早同意）
--   取消    admin-cancelled（管理員取消）、superseded（被新的啟用碼取代）
--   沒有生效（套用時條件不成立）
--           address-changed（簽名地址已變更）、cert-fingerprint-in-use（新憑證的指紋已登記在另一家客戶）、
--           activation-code-unusable（啟用碼已作廢或已使用）、lock-key-already-removed（簽核鎖位址已移除）、
--           lock-key-last-required（簽名地址要求簽核鎖，至少要留一個簽核鎖位址）
-- 還在等生效（pending）的一定是 null，結案的一定要有代碼（ck_pending_change_close_reason_set）。
set search_path to custody;

alter table pending_change add close_reason varchar(32);
alter table pending_change add constraint ck_pending_change_close_reason check (close_reason in (
  'cooldown-elapsed', 'institution-approved', 'admin-cancelled', 'superseded',
  'address-changed', 'cert-fingerprint-in-use', 'activation-code-unusable', 'lock-key-already-removed', 'lock-key-last-required'));
alter table pending_change add constraint ck_pending_change_close_reason_set check (
     (status = 'pending' and close_reason is null)
  or (status <> 'pending' and close_reason is not null));

grant update (close_reason) on pending_change to custody_app;
