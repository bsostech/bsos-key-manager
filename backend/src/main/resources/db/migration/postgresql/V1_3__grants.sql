set search_path to custody;
grant usage on schema custody to custody_app, custody_readonly;

-- 應用程式帳號：逐表明列，不用 alter default privileges
grant select, insert, update on institution, signing_address, api_key, activation_code,
  mail_notification to custody_app;
grant select, insert, update, delete on institution_ip_allowlist, mail_notification_recipient, rate_limit_counter to custody_app;
-- 產生出來的通知信：只能新增
grant select, insert on mail_message, mail_message_recipient to custody_app;
-- 寄送狀態：新增，UPDATE 只開放寄送狀態的欄位；不能改是哪封信、寄給誰，也不能刪
grant select, insert on mail_delivery to custody_app;
grant update (status, attempts, next_attempt_at, lease_until, last_error, sent_at, failed_at) on mail_delivery to custody_app;
-- 改掉的聯絡 Email：只新增
grant select, insert on institution_previous_contact to custody_app;
-- 管理員帳號與登入狀態：唯讀帳號不給（有密碼雜湊與驗證器密文）
grant select, insert, update on admin_account to custody_app;
grant select, insert, update, delete on admin_session, admin_rescue_code to custody_app;
-- 紀錄表：只能新增，且不能指定 seq 與時間戳
grant select on admin_log, call_log, sign_request to custody_app;
-- 呼叫紀錄沒有 DELETE：過期的列只能經由擁有者的 call_log_purge() 刪（EXECUTE 在 V1_4 授權）。保存期限與清理紀錄只能讀
grant select on call_log_retention, call_log_purge_log to custody_app;
-- 系統檢查讀目前的期限，跟資料庫刪除時用的是同一個算法（兩個函式都只讀）
grant execute on function call_log_cutoff(), call_log_cutoff_for(integer) to custody_app;
grant insert (admin, admin_name, action, target_id, target_name, detail, ip, result) on admin_log to custody_app;
grant insert (request_id, institution_id, api_key_id, method, path, endpoint, http_status, error_code,
  error_message, latency_ms, ip, reference, summary, request_body, response_body) on call_log to custody_app;
grant insert (id, request_id, institution_id, api_key_id, address, digest, reference, idempotency_key,
  status, signature_hex, error_code, error_message, latency_ms) on sign_request to custody_app;
-- 冪等代號：沒有 UPDATE；created_at 由資料庫產生，不能指定（7 天有效期的依據）
grant select, delete on sign_idempotency to custody_app;
grant insert (institution_id, idempotency_key, sign_request_id, approvals_hash) on sign_idempotency to custody_app;
grant select, insert, update on system_health_level to custody_app;
-- 簽核鎖：設定可改；簽核鎖位址只能新增與標記移除（只開放 removed_at 的 UPDATE）；放行紀錄只能新增
grant select, insert, update on address_sign_lock to custody_app;
grant select, insert on sign_lock_key to custody_app;
grant update (removed_at) on sign_lock_key to custody_app;
grant select on sign_request_approval to custody_app;
grant insert (sign_request_id, lock_address) on sign_request_approval to custody_app;
-- 待生效的變更：新增，UPDATE 只開放結案的欄位；不能改變更的內容與生效時間，也不能刪
grant select, insert on pending_change to custody_app;
grant update (status, closed_at, closed_by, close_note, close_reason) on pending_change to custody_app;

-- 唯讀帳號：白名單。api_key、activation_code 的基底表不開放，只給去掉雜湊欄位的 view
grant usage on schema custody to custody_readonly;
grant select on institution, institution_ip_allowlist, institution_previous_contact, signing_address, sign_request, call_log, admin_log,
  mail_notification, mail_notification_recipient, mail_message, mail_message_recipient, mail_delivery, v_api_key, v_activation_code,
  system_health_level, address_sign_lock, sign_lock_key, sign_request_approval, pending_change, call_log_retention, call_log_purge_log to custody_readonly;
