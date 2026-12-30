-- 逐表明列，不用 schema 層授權。之後新增資料表時，在同一個 migration 裡補上該表的授權。
GRANT SELECT, INSERT, UPDATE ON custody.institution TO custody_app;
GRANT SELECT, INSERT, UPDATE ON custody.signing_address TO custody_app;
GRANT SELECT, INSERT, UPDATE ON custody.api_key TO custody_app;
GRANT SELECT, INSERT, UPDATE ON custody.activation_code TO custody_app;
GRANT SELECT, INSERT, UPDATE ON custody.mail_notification TO custody_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON custody.institution_ip_allowlist TO custody_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON custody.mail_notification_recipient TO custody_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON custody.rate_limit_counter TO custody_app;
GRANT SELECT, INSERT ON custody.mail_message TO custody_app;   -- 產生出來的通知信：只能新增
GRANT SELECT, INSERT ON custody.mail_message_recipient TO custody_app;
DENY UPDATE, DELETE ON custody.mail_message TO custody_app;
DENY UPDATE, DELETE ON custody.mail_message_recipient TO custody_app;
GRANT SELECT, INSERT ON custody.mail_delivery TO custody_app;   -- 寄送狀態：UPDATE 只開放寄送狀態的欄位；不能改是哪封信、寄給誰，也不能刪
GRANT UPDATE (status, attempts, next_attempt_at, lease_until, last_error, sent_at, failed_at) ON custody.mail_delivery TO custody_app;
DENY DELETE ON custody.mail_delivery TO custody_app;
GRANT SELECT, INSERT ON custody.institution_previous_contact TO custody_app;   -- 改掉的聯絡 Email：只新增
DENY UPDATE, DELETE ON custody.institution_previous_contact TO custody_app;
GRANT SELECT, INSERT, UPDATE ON custody.admin_account TO custody_app;   -- 唯讀帳號不給（有密碼雜湊與驗證器密文）
GRANT SELECT, INSERT, UPDATE, DELETE ON custody.admin_session TO custody_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON custody.admin_rescue_code TO custody_app;   -- 唯讀帳號不給（有雜湊）
GRANT SELECT, INSERT, DELETE ON custody.sign_idempotency TO custody_app;   -- 沒有 UPDATE
DENY UPDATE ON custody.sign_idempotency TO custody_app;
GRANT SELECT, INSERT ON custody.admin_log TO custody_app;
GRANT SELECT, INSERT ON custody.call_log TO custody_app;
GRANT SELECT, INSERT ON custody.sign_request TO custody_app;
DENY UPDATE, DELETE ON custody.admin_log TO custody_app;
DENY UPDATE, DELETE ON custody.call_log TO custody_app;
DENY UPDATE, DELETE ON custody.sign_request TO custody_app;
-- 呼叫紀錄沒有 DELETE：過期的列只能經由擁有者的 custody.call_log_purge 刪（EXECUTE 在 V1_4 授權，靠擁有權鏈，DENY 不影響它）。保存期限與清理紀錄只能讀
GRANT SELECT ON custody.call_log_retention TO custody_app;
GRANT SELECT ON custody.call_log_purge_log TO custody_app;
GRANT EXECUTE ON custody.call_log_cutoff TO custody_app;   -- 系統檢查讀目前的期限，跟資料庫刪除時用的是同一個算法
DENY INSERT, UPDATE, DELETE ON custody.call_log_retention TO custody_app, custody_readonly;
DENY INSERT, UPDATE, DELETE ON custody.call_log_purge_log TO custody_app, custody_readonly;
DENY SELECT, INSERT, UPDATE, DELETE ON custody.flyway_schema_history TO custody_app, custody_readonly;
GRANT SELECT, INSERT, UPDATE ON custody.system_health_level TO custody_app;
GRANT SELECT, INSERT, UPDATE ON custody.address_sign_lock TO custody_app;
GRANT SELECT, INSERT ON custody.sign_lock_key TO custody_app;   -- 簽核鎖位址：只能新增與標記移除（只開放 removed_at 的 UPDATE）
GRANT UPDATE (removed_at) ON custody.sign_lock_key TO custody_app;
DENY DELETE ON custody.sign_lock_key TO custody_app;
GRANT SELECT, INSERT ON custody.sign_request_approval TO custody_app;
DENY UPDATE, DELETE ON custody.sign_request_approval TO custody_app;
GRANT SELECT, INSERT ON custody.pending_change TO custody_app;   -- 待生效的變更：UPDATE 只開放結案的欄位；不能改變更的內容與生效時間，也不能刪
GRANT UPDATE (status, closed_at, closed_by, close_note, close_reason) ON custody.pending_change TO custody_app;
DENY DELETE ON custody.pending_change TO custody_app;

GRANT SELECT ON custody.institution TO custody_readonly;
GRANT SELECT ON custody.institution_ip_allowlist TO custody_readonly;
GRANT SELECT ON custody.institution_previous_contact TO custody_readonly;
GRANT SELECT ON custody.signing_address TO custody_readonly;
GRANT SELECT ON custody.sign_request TO custody_readonly;
GRANT SELECT ON custody.call_log TO custody_readonly;
GRANT SELECT ON custody.admin_log TO custody_readonly;
GRANT SELECT ON custody.mail_notification TO custody_readonly;
GRANT SELECT ON custody.mail_message TO custody_readonly;
GRANT SELECT ON custody.mail_message_recipient TO custody_readonly;
GRANT SELECT ON custody.mail_notification_recipient TO custody_readonly;
GRANT SELECT ON custody.mail_delivery TO custody_readonly;
GRANT SELECT ON custody.v_api_key TO custody_readonly;
GRANT SELECT ON custody.v_activation_code TO custody_readonly;
GRANT SELECT ON custody.system_health_level TO custody_readonly;
GRANT SELECT ON custody.address_sign_lock TO custody_readonly;
GRANT SELECT ON custody.sign_lock_key TO custody_readonly;
GRANT SELECT ON custody.sign_request_approval TO custody_readonly;
GRANT SELECT ON custody.pending_change TO custody_readonly;
GRANT SELECT ON custody.call_log_retention TO custody_readonly;
GRANT SELECT ON custody.call_log_purge_log TO custody_readonly;
DENY SELECT ON custody.api_key TO custody_readonly;
DENY SELECT ON custody.activation_code TO custody_readonly;
