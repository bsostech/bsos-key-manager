-- 待生效的變更結案時存下結束原因的代碼，已結束的變更列表直接讀它，不再從 close_note 的字樣推。由 custody_owner 執行。
-- 代碼與後端 PendingChangeService 的 REASON_* 與 Failure 相同：
--   生效    cooldown_elapsed（冷卻期到期）、institution_approved（客戶提早同意）
--   取消    admin_cancelled（管理員取消）、superseded（被新的啟用碼取代）
--   沒有生效（套用時條件不成立）
--           address_changed（簽名地址已變更）、cert_fingerprint_in_use（新憑證的指紋已登記在另一家客戶）、
--           activation_code_unusable（啟用碼已作廢或已使用）、lock_key_already_removed（簽核鎖位址已移除）、
--           lock_key_last_required（簽名地址要求簽核鎖，至少要留一個簽核鎖位址）
-- pending 的是 null。這個版本之前結案的不回填。
set search_path to custody;

alter table pending_change add close_reason varchar(32);
alter table pending_change add constraint ck_pending_change_close_reason check (close_reason in (
  'cooldown_elapsed', 'institution_approved', 'admin_cancelled', 'superseded',
  'address_changed', 'cert_fingerprint_in_use', 'activation_code_unusable', 'lock_key_already_removed', 'lock_key_last_required'));

grant update (close_reason) on pending_change to custody_app;
