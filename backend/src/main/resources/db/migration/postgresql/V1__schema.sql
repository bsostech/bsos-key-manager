-- V1 schema（PostgreSQL 14+）。由 custody_owner 執行。狀態值與 types.ts 一致（小寫）。
create schema if not exists custody authorization custody_owner;
set search_path to custody;

create table institution (
  id                          varchar(40)   primary key,
  code                        varchar(16)   not null,
  name                        varchar(200)  not null,
  tax_id                      varchar(8)    not null,
  contact_name                varchar(100)  not null,
  contact_email               varchar(254)  not null,
  contact_phone               varchar(40),
  note                        varchar(1000),
  status                      varchar(16)   not null,
  suspended_at                timestamptz,
  suspend_reason              varchar(300),
  suspended_by                varchar(16),
  cert_fingerprint            varchar(64)   not null,
  cert_subject                varchar(500),
  cert_expires_at             timestamptz   not null,
  cert_registered_at          timestamptz   not null,
  address_seq_next            integer       not null default 1,
  ip_allowlist_updated_at     timestamptz,
  created_at                  timestamptz   not null default now(),
  updated_at                  timestamptz   not null default now(),
  constraint uq_institution_code unique (code),
  constraint ck_institution_status check (status in ('active', 'suspended')),
  constraint ck_institution_suspended_by check (suspended_by in ('admin', 'institution')),
  constraint ck_institution_suspended check (
       (status = 'suspended' and suspended_at is not null and suspended_by is not null)
    or (status = 'active' and suspended_at is null and suspended_by is null and suspend_reason is null))
);
create unique index uq_institution_tax_id on institution (tax_id);           -- 一家公司只能登記成一個客戶
create index ix_institution_cert_expires on institution (cert_expires_at);
create unique index uq_institution_cert_fingerprint on institution (cert_fingerprint);  -- 一客戶一張憑證；啟用時由憑證指紋找客戶

create table institution_ip_allowlist (
  institution_id  varchar(40)  not null references institution (id),
  cidr            varchar(43)  not null,
  primary key (institution_id, cidr)
);

-- 改掉的聯絡 Email：notify_until 之前，安全相關的信也寄給它（冷卻期）。只新增、不改不刪，順便留下聯絡 Email 的異動歷史
create table institution_previous_contact (
  institution_id  varchar(40)   not null references institution (id),
  email           varchar(254)  not null,
  changed_at      timestamptz   not null,
  notify_until    timestamptz   not null,
  changed_by      varchar(64)   not null,
  constraint pk_institution_previous_contact primary key (institution_id, changed_at, email)
);

create table signing_address (
  id              varchar(40)   primary key,
  institution_id  varchar(40)   not null references institution (id),
  seq             integer       not null,
  hsm_key_label   varchar(64)   not null,
  address         varchar(42)   not null,
  public_key      varchar(132)  not null,
  created_at      timestamptz   not null default now(),
  retired_at      timestamptz,
  constraint uq_signing_address_seq   unique (institution_id, seq),
  constraint uq_signing_address_label unique (hsm_key_label),
  constraint uq_signing_address_addr  unique (address)
);

-- 使用中 = retired_at 為空。每個客戶同時只有一個使用中地址；要支援多地址時刪掉這個索引即可
create unique index uq_signing_address_active on signing_address (institution_id) where retired_at is null;

create table api_key (
  id              varchar(40)  primary key,
  institution_id  varchar(40)  not null references institution (id),
  key_hash        varchar(64)  not null,
  hint            varchar(24)  not null,
  status          varchar(16)  not null,
  created_by      varchar(16)  not null,
  created_at      timestamptz  not null default now(),
  grace_until     timestamptz,
  revoked_at      timestamptz,
  revoked_by      varchar(16),
  last_used_at    timestamptz,
  constraint uq_api_key_hash unique (key_hash),
  constraint ck_api_key_status     check (status in ('active', 'grace', 'revoked')),
  constraint ck_api_key_created_by check (created_by in ('activation', 'institution')),
  constraint ck_api_key_revoked_by check (revoked_by in ('admin', 'institution', 'system')),
  constraint ck_api_key_grace check (
       (status = 'grace' and grace_until is not null)
    or (status <> 'grace' and grace_until is null)),
  constraint ck_api_key_revoked check (
       (status = 'revoked' and revoked_at is not null and revoked_by is not null)
    or (status <> 'revoked' and revoked_at is null and revoked_by is null))
);
create index ix_api_key_inst_status on api_key (institution_id, status);

create table activation_code (
  id              varchar(40)   primary key,
  institution_id  varchar(40)   not null references institution (id),
  code_hash       varchar(255)  not null,            -- argon2id PHC 字串；不是查找鍵，啟用時由憑證找出客戶後只比對該客戶的列
  hint            varchar(24)   not null,
  status          varchar(16)   not null,
  created_by      varchar(64)   not null,
  created_at      timestamptz   not null default now(),
  -- 重發的啟用碼在冷卻期過了才能用（null＝產生當下就能用，新增客戶時的啟用碼）。
  -- 到期 = 能用的時間（usable_from，沒有就是 created_at）+ 72h，不另存
  usable_from     timestamptz,
  activated_at    timestamptz,
  activated_ip    varchar(45),
  api_key_id      varchar(40)   references api_key (id),
  constraint ck_activation_code_status check (status in ('pending', 'activated', 'superseded')),
  constraint ck_activation_code_activated check (
       (status = 'activated' and activated_at is not null and api_key_id is not null)
    or (status <> 'activated' and activated_at is null and api_key_id is null))
);
create index ix_activation_code_inst on activation_code (institution_id, created_at);

create table sign_request (
  id              varchar(40)   primary key,
  request_id      varchar(40)   not null,
  institution_id  varchar(40)   not null references institution (id),
  api_key_id      varchar(40)   not null references api_key (id),
  address         varchar(42)   not null references signing_address (address),
  digest          varchar(66)   not null,
  reference       varchar(64),
  idempotency_key varchar(128),
  status          varchar(16)   not null,
  signature_hex   varchar(132),
  error_code      varchar(40),
  error_message   varchar(500),
  latency_ms      integer       not null,
  created_at      timestamptz   not null default now(),
  constraint uq_sign_request_request_id unique (request_id),
  constraint ck_sign_request_status check (status in ('signed', 'rejected')),
  constraint ck_sign_request_outcome check (
       (status = 'signed' and signature_hex is not null and error_code is null)
    or (status = 'rejected' and signature_hex is null and error_code is not null))
);
create index ix_sign_request_inst_created   on sign_request (institution_id, created_at);
create index ix_sign_request_inst_reference on sign_request (institution_id, reference);

-- 呼叫紀錄：一般的資料表，只能新增。超過保存期限（call_log_retention）的列由後端每天呼叫擁有者的
-- call_log_purge()（V1_4）分批刪除；刪除的觸發器只放行過期的列（V1_1）。
create table call_log (
  seq             bigint generated always as identity,
  request_id      varchar(40)    not null,
  logged_at       timestamptz    not null default clock_timestamp(),
  institution_id  varchar(40),
  api_key_id      varchar(40),
  method          varchar(8)     not null,
  path            varchar(1000)  not null,
  endpoint        varchar(64)    not null,
  http_status     integer        not null,
  error_code      varchar(40),
  error_message   varchar(500),
  latency_ms      integer        not null,
  ip              varchar(45)    not null,
  reference       varchar(64),
  summary         varchar(300)   not null,
  request_body    text,
  response_body   text,
  constraint pk_call_log primary key (seq),
  constraint uq_call_log_request_id unique (request_id)
);
create index ix_call_log_logged_at   on call_log (logged_at);
create index ix_call_log_inst_seq    on call_log (institution_id, seq);     -- 後台依客戶查、依流水號排序
create index ix_call_log_inst_time   on call_log (institution_id, logged_at);   -- 客戶資料的近 7 天呼叫
create index ix_call_log_error_seq   on call_log (error_code, seq);         -- 後台依錯誤碼篩選（下拉選單，完全相同比對）
-- 每天刪掉約一天份：死掉的列累積到全表 1% 就清理，不等預設的 20%
alter table call_log set (autovacuum_vacuum_scale_factor = 0.01);

-- 呼叫紀錄的保存期限（月）：只能新增，生效的是所有列裡最長的。只能延長、不能縮短，上限 1200（100 年），由觸發器檢查（V1_1）。
-- 只有擁有者能新增；set_at、set_by 由觸發器填資料庫時間與連線的帳號。初始的 24 個月在 V1_4 寫入。
create table call_log_retention (
  seq     bigint generated always as identity primary key,
  months  integer       not null,
  set_at  timestamptz   not null default clock_timestamp(),
  set_by  varchar(128)  not null default session_user,
  note    varchar(300),
  constraint ck_call_log_retention_months check (months between 1 and 1200)
);

-- 呼叫紀錄的清理紀錄：call_log_purge() 每一批寫一列（筆數 0 也寫，看得出清理有在跑），只能新增。
-- 期限、流水號與時間範圍、當時的保存月數與呼叫的帳號；沒有刪到列時範圍是 null。
create table call_log_purge_log (
  seq             bigint generated always as identity primary key,
  purged_at       timestamptz   not null default clock_timestamp(),
  cutoff          timestamptz   not null,
  months          integer       not null,
  deleted         integer       not null,
  min_seq         bigint,
  max_seq         bigint,
  min_logged_at   timestamptz,
  max_logged_at   timestamptz,
  caller          varchar(128)  not null
);

create table admin_log (
  seq          bigint generated always as identity primary key,
  logged_at    timestamptz   not null default clock_timestamp(),
  admin        varchar(64)   not null,
  admin_name   varchar(100)  not null,
  action       varchar(40)   not null,
  target_id    varchar(40),
  target_name  varchar(200),
  detail       text          not null,
  ip           varchar(45)   not null,
  result       varchar(8)    not null,
  constraint ck_admin_log_result check (result in ('ok', 'failed'))
);
create index ix_admin_log_target    on admin_log (target_id, seq);
create index ix_admin_log_logged_at on admin_log (logged_at);

create table mail_notification (
  id                      varchar(40)   primary key,
  subject                 varchar(300)  not null,
  body                    text          not null,
  enabled                 boolean       not null,
  to_institution_contact  boolean       not null,
  last_sent_at            timestamptz,
  updated_at              timestamptz
);

create table mail_notification_recipient (
  notification_id  varchar(40)   not null references mail_notification (id),
  email            varchar(254)  not null,
  primary key (notification_id, email)
);

-- 產生出來的通知信：只存不寄。主旨、內文、收件人是產生當下依範本與收件人設定算好的結果，
-- 之後改範本不影響已產生的信。dedupe_key 讓排程重跑或服務重啟時，同一個事件不會產生第二封
-- （事件觸發的信用自己的代號當 dedupe_key）。
create table mail_message (
  id               varchar(40)   primary key,
  notification_id  varchar(40)   not null references mail_notification (id),
  institution_id   varchar(40)   references institution (id),
  dedupe_key       varchar(200)  not null,
  subject          varchar(300)  not null,
  body             text          not null,
  created_at       timestamptz   not null,
  unique (notification_id, dedupe_key)
);
create index ix_mail_message_created_at on mail_message (created_at);

create table mail_message_recipient (
  message_id  varchar(40)   not null references mail_message (id),
  email       varchar(254)  not null,
  primary key (message_id, email)
);

-- 內建寄送通知信（SMTP）：每封信的每個收件人一列，記寄送狀態。
-- 只在寄信功能開啟時，跟 mail_message 在同一個交易寫入；關閉期間產生的信沒有這一列，永遠不寄。
-- 寄送程式用短交易認領（attempts 加 1、lease_until 設成認領到期時間），在交易外寄 SMTP，寄完寫回結果；
-- 認領逾期（寄的那個實例掛了）可以再被認領。created_at 照抄 mail_message.created_at，24 小時寄送期限從這裡算。
create table mail_delivery (
  message_id       varchar(40)   not null,
  email            varchar(254)  not null,
  status           varchar(10)   not null,
  attempts         integer       not null,
  next_attempt_at  timestamptz   not null,
  lease_until      timestamptz,
  last_error       varchar(500),   -- 500 字；SQL Server 版以 UTF-8 位元組計，寫 1500
  sent_at          timestamptz,
  failed_at        timestamptz,
  created_at       timestamptz   not null,
  primary key (message_id, email),
  foreign key (message_id, email) references mail_message_recipient (message_id, email),
  constraint ck_mail_delivery_status check (status in ('pending', 'sent', 'failed'))
);
create index ix_mail_delivery_due on mail_delivery (status, next_attempt_at);  -- 認領：還沒寄出、時間到了的
create index ix_mail_delivery_created_at on mail_delivery (created_at);        -- 後台寄送紀錄依日期篩選、寄送狀態算最舊的未寄出
create index ix_mail_delivery_failed_at on mail_delivery (failed_at);          -- 失敗數（最近 24 小時、最近 7 天）

-- 速率限制的計數：每家客戶每個 UTC 整分鐘一列，兩把 API Key 共用；舊窗口由呼叫時順便清掉
create table rate_limit_counter (
  institution_id  varchar(40)  not null,
  window_start    timestamptz  not null,
  hits            integer      not null,
  primary key (institution_id, window_start)
);

-- 簽名的冪等代號：同一家客戶、同一個 Idempotency-Key 只對應一筆簽名。
-- 沒有外鍵到 sign_request：要先搶代號，才有簽名紀錄那一列。7 天有效，過期在讀取時判斷。
create table sign_idempotency (
  institution_id   varchar(40)  not null references institution (id),
  idempotency_key  varchar(128) not null,
  sign_request_id  varchar(40)  not null,
  created_at       timestamptz  not null default now(),
  approvals_hash   varchar(64),   -- approvals 的指紋（排序後的 SHA-256；沒有附為 null）：同一個代號配不同的 approvals 回 409
  primary key (institution_id, idempotency_key)
);

-- 管理員帳號：admin，加上選用的備援管理員 backup（部署設定開啟才有）。密碼與驗證器密鑰只存雜湊與密文；失敗次數與鎖定直接放在這一列，
-- 由單一 UPDATE 原子地累加，服務重啟或多個實例都不會讓計數歸零。
-- initial_password_expires_at 有值表示目前的密碼還是一次性的初始密碼，綁定驗證器並設定新密碼時清掉。
-- initial_password_seed_hash 是最近一次發放的初始密碼的雜湊，綁定後也留著：帳號作廢（沒有驗證器、也沒有初始密碼）後重新開啟時，
-- 拿同一組初始密碼來不重新發放，免得知道舊初始密碼的人搶先綁定。
create table admin_account (
  username                     varchar(64)   primary key,
  display_name                 varchar(100)  not null,
  password_hash                varchar(200)  not null,
  initial_password_expires_at  timestamptz,
  initial_password_seed_hash   varchar(200),
  totp_secret_enc              bytea,
  totp_key_version             integer,
  totp_last_step               bigint,
  failure_count                integer       not null default 0,
  failure_window_start         timestamptz,
  locked_until                 timestamptz,
  password_changed_at          timestamptz,
  created_at                   timestamptz   not null default now(),
  updated_at                   timestamptz   not null default now(),
  constraint ck_admin_account_totp check (
       (totp_secret_enc is null and totp_key_version is null)
    or (totp_secret_enc is not null and totp_key_version is not null))
);

-- 管理員的登入狀態：權杖本身只在 cookie，這裡只存 SHA-256。
-- password_ok = 密碼通過、等驗證碼；enroll = 首次綁定、等驗證碼與新密碼（pending_totp_enc 是還沒生效的密鑰）；
-- reset = 忘記密碼、密碼重設碼已通過、等第二道驗證與新密碼（rescue_kit_at 記下是哪一套信封，信封換新後舊的流程不能完成）；
-- active = 已登入（重新綁定驗證器的中途，pending_totp_enc 暫存還沒生效的新密鑰，pending_at 記下什麼時候開始，逾時作廢）。
create table admin_session (
  token_hash        varchar(64)  primary key,
  username          varchar(64)  not null references admin_account (username),
  state             varchar(16)  not null,
  pending_totp_enc  bytea,
  rescue_kit_at     timestamptz,
  pending_at        timestamptz,
  ip                varchar(45)  not null,
  created_at        timestamptz  not null default now(),
  last_seen_at      timestamptz  not null default now(),
  constraint ck_admin_session_state check (state in ('password_ok', 'enroll', 'reset', 'active'))
);
create index ix_admin_session_username on admin_session (username);

-- 救援信封：備援碼信封裝 8 組備援碼（代替驗證器），密碼重設碼信封裝 1 組密碼重設碼（代替密碼）。
-- 只存雜湊（argon2id）；換新就整套刪掉重建，所以這張表裡永遠只有目前那一套。used_at 有值表示已用掉。
create table admin_rescue_code (
  username   varchar(64)  not null references admin_account (username),
  kind       varchar(8)   not null,
  slot       integer      not null,
  code_hash  varchar(200) not null,
  issued_at  timestamptz  not null,
  used_at    timestamptz,
  primary key (username, kind, slot),
  constraint ck_admin_rescue_kind check (kind in ('backup', 'reset'))
);

-- 系統檢查異常信：每個檢查項目上一次排程看到的等級。等級變嚴重才產生信，降回正常就重設，之後再變差會再產生。
-- 一項一列，item_key 是主機結果檔的 key，另有 stale（檢查超過 2 天沒有執行）。
create table system_health_level (
  item_key    varchar(40)  primary key,
  level       varchar(10)  not null check (level in ('ok', 'warning', 'critical')),
  updated_at  timestamptz  not null
);

-- 簽核鎖：一個簽名地址一套，設定只在後台由人工操作（要求與否、簽核鎖位址）。要求時，登記的（未移除的）簽核鎖位址每一個都要簽。
-- 簽名請求附的簽核鎖簽名在送 HSM 之前驗證；放行的簽核鎖位址記在 sign_request_approval，只能新增。
-- 每個簽名地址的設定。沒有這一列＝不要求。新增或移除簽核鎖位址也會更新 updated_at／updated_by（後台的「最近變更」）。
-- 變更簽名地址時整列複製到新地址，舊地址的這一列保留供查詢。
create table address_sign_lock (
  address     varchar(42)  primary key references signing_address (address),
  required    boolean      not null,
  updated_at  timestamptz  not null,
  updated_by  varchar(64)  not null
);

-- 簽核鎖位址（公開識別，小寫）。移除只填 removed_at，不刪列；同一個簽名地址底下未移除的位址不重複。
-- proof_message／proof_signature 是新增時的持有證明（後台產生的綁定文字與持有人的 EIP-191 簽名），留著事後可以重驗；
-- 同一個簽名地址底下，同一段綁定文字只能用一次。變更簽名地址時未移除的列複製到新地址（登記時間與持有證明照舊）。
create table sign_lock_key (
  id               varchar(40)   primary key,
  address          varchar(42)   not null references signing_address (address),
  lock_address     varchar(42)   not null,
  note             varchar(40),
  proof_message    varchar(400)  not null,
  proof_signature  varchar(132)  not null,
  bound_at         timestamptz   not null,
  removed_at       timestamptz,
  constraint ck_sign_lock_key_lock_address check (lock_address ~ '^0x[0-9a-f]{40}$')
);
create unique index uq_sign_lock_key_active on sign_lock_key (address, lock_address) where removed_at is null;
create unique index uq_sign_lock_key_proof on sign_lock_key (address, proof_message);

-- 每一筆簽名由哪幾把簽核鎖放行：與 sign_request 相同，只能新增（權限只有 SELECT、INSERT，觸發器擋修改、刪除與清空）。
create table sign_request_approval (
  sign_request_id  varchar(40)  not null references sign_request (id),
  lock_address     varchar(42)  not null,
  primary key (sign_request_id, lock_address)
);

-- 冷卻期：換客戶端憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址，先通知客戶，冷卻期過了才生效；客戶可以用 API 提早同意，
-- 管理員可以在後台取消。一列是一筆待生效的變更。kind：
--   cert-replace          換客戶端憑證（cert_* 是新憑證）
--   activation-reissue    重發啟用碼（target_id 是新的啟用碼；舊 API Key 當下就撤銷，冷卻期只管新啟用碼什麼時候能用）
--   sign-lock-disable     關閉簽核鎖（address 是簽名地址）
--   sign-lock-key-remove  移除簽核鎖位址（address 是簽名地址，target_id 是 sign_lock_key.id）
-- status：pending 等生效；applied 已生效（closed_by 是 system＝冷卻期到了、institution＝客戶提早同意）；
-- cancelled 管理員取消或被新的啟用碼取代；failed 到期時條件已不成立（例如簽名地址已變更），沒有生效。
-- close_reason 是結案的原因代碼，與後端 PendingChangeService 的 REASON_* 與 Failure 相同：
--   生效    cooldown-elapsed（冷卻期到期）、institution-approved（客戶提早同意）
--   取消    admin-cancelled（管理員取消）、superseded（被新的啟用碼取代）
--   沒有生效（套用時條件不成立）
--           address-changed（簽名地址已變更）、cert-fingerprint-in-use（新憑證的指紋已登記在另一家客戶）、
--           activation-code-unusable（啟用碼已作廢或已使用）、lock-key-already-removed（簽核鎖位址已移除）、
--           lock-key-last-required（簽名地址要求簽核鎖，至少要留一個簽核鎖位址）
create table pending_change (
  id               varchar(40)   primary key,
  institution_id   varchar(40)   not null references institution (id),
  kind             varchar(32)   not null,
  status           varchar(16)   not null,
  summary          varchar(300)  not null,
  address          varchar(42),
  target_id        varchar(40),
  cert_fingerprint varchar(64),
  cert_subject     varchar(500),
  cert_expires_at  timestamptz,
  requested_by     varchar(64)   not null,
  requested_at     timestamptz   not null,
  effective_at     timestamptz   not null,
  closed_at        timestamptz,
  closed_by        varchar(64),
  close_note       varchar(300),
  close_reason     varchar(32),
  -- 客戶提早同意時簽核鎖要簽的文字（含變更內容），登記時算好、之後不改
  approval_message varchar(1000)  not null,
  constraint ck_pending_change_kind check (kind in ('cert-replace', 'activation-reissue', 'sign-lock-disable', 'sign-lock-key-remove')),
  constraint ck_pending_change_status check (status in ('pending', 'applied', 'cancelled', 'failed')),
  constraint ck_pending_change_close_reason check (close_reason in (
    'cooldown-elapsed', 'institution-approved', 'admin-cancelled', 'superseded',
    'address-changed', 'cert-fingerprint-in-use', 'activation-code-unusable', 'lock-key-already-removed', 'lock-key-last-required')),
  constraint ck_pending_change_closed check (
       (status = 'pending' and closed_at is null and closed_by is null and close_reason is null)
    or (status <> 'pending' and closed_at is not null and closed_by is not null and close_reason is not null))
);
create index ix_pending_change_due on pending_change (status, effective_at);
create index ix_pending_change_inst on pending_change (institution_id, status);
