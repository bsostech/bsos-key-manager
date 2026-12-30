-- V1 schema（SQL Server 2019+）。由 custody_owner 執行。狀態值與 types.ts 一致（小寫）。
-- 文字欄位用 UTF-8 定序的 varchar：長度為位元組，可能含中文的欄位為 n×3；識別碼、雜湊、地址等 ASCII 欄位維持 n。
IF SCHEMA_ID(N'custody') IS NULL EXEC(N'CREATE SCHEMA custody');
GO

CREATE TABLE custody.institution (
  id                          varchar(40)       NOT NULL PRIMARY KEY,
  code                        varchar(16)       NOT NULL,
  name                        varchar(600)      NOT NULL,
  tax_id                      varchar(8)        NOT NULL,
  contact_name                varchar(300)      NOT NULL,
  contact_email               varchar(254)      NOT NULL,
  contact_phone               varchar(40),
  note                        varchar(3000),
  status                      varchar(16)       NOT NULL,
  suspended_at                datetimeoffset(6),
  suspend_reason              varchar(900),
  suspended_by                varchar(16),
  cert_fingerprint            varchar(64)       NOT NULL,
  cert_subject                varchar(1500),
  cert_expires_at             datetimeoffset(6) NOT NULL,
  cert_registered_at          datetimeoffset(6) NOT NULL,
  address_seq_next            int               NOT NULL CONSTRAINT df_institution_addr_seq DEFAULT 1,
  ip_allowlist_updated_at     datetimeoffset(6),
  created_at                  datetimeoffset(6) NOT NULL CONSTRAINT df_institution_created DEFAULT SYSDATETIMEOFFSET(),
  updated_at                  datetimeoffset(6) NOT NULL CONSTRAINT df_institution_updated DEFAULT SYSDATETIMEOFFSET(),
  CONSTRAINT uq_institution_code UNIQUE (code),
  CONSTRAINT ck_institution_status CHECK (status IN ('active', 'suspended')),
  CONSTRAINT ck_institution_suspended_by CHECK (suspended_by IN ('admin', 'institution')),
  CONSTRAINT ck_institution_suspended CHECK (
       (status = 'suspended' AND suspended_at IS NOT NULL AND suspended_by IS NOT NULL)
    OR (status = 'active' AND suspended_at IS NULL AND suspended_by IS NULL AND suspend_reason IS NULL))
);
CREATE UNIQUE INDEX uq_institution_tax_id ON custody.institution (tax_id);           -- 一家公司只能登記成一個客戶
CREATE INDEX ix_institution_cert_expires ON custody.institution (cert_expires_at);
CREATE UNIQUE INDEX uq_institution_cert_fingerprint ON custody.institution (cert_fingerprint);  -- 一客戶一張憑證；啟用時由憑證指紋找客戶
GO

CREATE TABLE custody.institution_ip_allowlist (
  institution_id  varchar(40) NOT NULL REFERENCES custody.institution (id),
  cidr            varchar(43) NOT NULL,
  PRIMARY KEY (institution_id, cidr)
);

-- 改掉的聯絡 Email：notify_until 之前，安全相關的信也寄給它（冷卻期）。只新增、不改不刪，順便留下聯絡 Email 的異動歷史
CREATE TABLE custody.institution_previous_contact (
  institution_id  varchar(40)       NOT NULL REFERENCES custody.institution (id),
  email           varchar(254)      NOT NULL,
  changed_at      datetimeoffset(6) NOT NULL,
  notify_until    datetimeoffset(6) NOT NULL,
  changed_by      varchar(64)       NOT NULL,
  CONSTRAINT pk_institution_previous_contact PRIMARY KEY (institution_id, changed_at, email)
);

CREATE TABLE custody.signing_address (
  id              varchar(40)       NOT NULL PRIMARY KEY,
  institution_id  varchar(40)       NOT NULL REFERENCES custody.institution (id),
  seq             int               NOT NULL,
  hsm_key_label   varchar(64)       NOT NULL,
  address         varchar(42)       NOT NULL,
  public_key      varchar(132)      NOT NULL,
  created_at      datetimeoffset(6) NOT NULL CONSTRAINT df_signing_address_created DEFAULT SYSDATETIMEOFFSET(),
  retired_at      datetimeoffset(6),
  CONSTRAINT uq_signing_address_seq   UNIQUE (institution_id, seq),
  CONSTRAINT uq_signing_address_label UNIQUE (hsm_key_label),
  CONSTRAINT uq_signing_address_addr  UNIQUE (address)
);

-- 使用中 = retired_at 為空。每個客戶同時只有一個使用中地址；要支援多地址時刪掉這個索引即可
CREATE UNIQUE INDEX uq_signing_address_active ON custody.signing_address (institution_id) WHERE retired_at IS NULL;
GO

CREATE TABLE custody.api_key (
  id              varchar(40)       NOT NULL PRIMARY KEY,
  institution_id  varchar(40)       NOT NULL REFERENCES custody.institution (id),
  key_hash        varchar(64)       NOT NULL,
  hint            varchar(24)       NOT NULL,
  status          varchar(16)       NOT NULL,
  created_by      varchar(16)       NOT NULL,
  created_at      datetimeoffset(6) NOT NULL CONSTRAINT df_api_key_created DEFAULT SYSDATETIMEOFFSET(),
  grace_until     datetimeoffset(6),
  revoked_at      datetimeoffset(6),
  revoked_by      varchar(16),
  last_used_at    datetimeoffset(6),
  CONSTRAINT uq_api_key_hash UNIQUE (key_hash),
  CONSTRAINT ck_api_key_status     CHECK (status IN ('active', 'grace', 'revoked')),
  CONSTRAINT ck_api_key_created_by CHECK (created_by IN ('activation', 'institution')),
  CONSTRAINT ck_api_key_revoked_by CHECK (revoked_by IN ('admin', 'institution', 'system')),
  CONSTRAINT ck_api_key_grace CHECK (
       (status = 'grace' AND grace_until IS NOT NULL)
    OR (status <> 'grace' AND grace_until IS NULL)),
  CONSTRAINT ck_api_key_revoked CHECK (
       (status = 'revoked' AND revoked_at IS NOT NULL AND revoked_by IS NOT NULL)
    OR (status <> 'revoked' AND revoked_at IS NULL AND revoked_by IS NULL))
);
CREATE INDEX ix_api_key_inst_status ON custody.api_key (institution_id, status);
GO

CREATE TABLE custody.activation_code (
  id              varchar(40)       NOT NULL PRIMARY KEY,
  institution_id  varchar(40)       NOT NULL REFERENCES custody.institution (id),
  code_hash       varchar(255)      NOT NULL,            -- argon2id PHC 字串；不是查找鍵，啟用時由憑證找出客戶後只比對該客戶的列
  hint            varchar(24)       NOT NULL,
  status          varchar(16)       NOT NULL,
  created_by      varchar(192)      NOT NULL,
  created_at      datetimeoffset(6) NOT NULL CONSTRAINT df_activation_code_created DEFAULT SYSDATETIMEOFFSET(),
  -- 重發的啟用碼在冷卻期過了才能用（NULL＝產生當下就能用，新增客戶時的啟用碼）。
  -- 到期 = 能用的時間（usable_from，沒有就是 created_at）+ 72h，不另存
  usable_from     datetimeoffset(6),
  activated_at    datetimeoffset(6),
  activated_ip    varchar(45),
  api_key_id      varchar(40)       REFERENCES custody.api_key (id),
  CONSTRAINT ck_activation_code_status CHECK (status IN ('pending', 'activated', 'superseded')),
  CONSTRAINT ck_activation_code_activated CHECK (
       (status = 'activated' AND activated_at IS NOT NULL AND api_key_id IS NOT NULL)
    OR (status <> 'activated' AND activated_at IS NULL AND api_key_id IS NULL))
);
CREATE INDEX ix_activation_code_inst ON custody.activation_code (institution_id, created_at);
GO

-- 量大且主鍵為隨機字串的表：主鍵非叢集，叢集索引放查詢主軸。大小寫敏感欄位逐欄指定 BIN2_UTF8 定序（5.2）。
CREATE TABLE custody.sign_request (
  id              varchar(40)       NOT NULL CONSTRAINT pk_sign_request PRIMARY KEY NONCLUSTERED,
  request_id      varchar(40)       NOT NULL,
  institution_id  varchar(40)       NOT NULL REFERENCES custody.institution (id),
  api_key_id      varchar(40)       NOT NULL REFERENCES custody.api_key (id),
  address         varchar(42)       NOT NULL REFERENCES custody.signing_address (address),
  digest          varchar(66)       NOT NULL,
  reference       varchar(192)      COLLATE Latin1_General_100_BIN2_UTF8,
  idempotency_key varchar(128)      COLLATE Latin1_General_100_BIN2_UTF8,
  status          varchar(16)       NOT NULL,
  signature_hex   varchar(132),
  error_code      varchar(40),
  error_message   varchar(1500),
  latency_ms      int               NOT NULL,
  created_at      datetimeoffset(6) NOT NULL CONSTRAINT df_sign_request_created DEFAULT SYSDATETIMEOFFSET(),
  CONSTRAINT uq_sign_request_request_id UNIQUE (request_id),
  CONSTRAINT ck_sign_request_status CHECK (status IN ('signed', 'rejected')),
  CONSTRAINT ck_sign_request_outcome CHECK (
       (status = 'signed' AND signature_hex IS NOT NULL AND error_code IS NULL)
    OR (status = 'rejected' AND signature_hex IS NULL AND error_code IS NOT NULL))
);
CREATE CLUSTERED INDEX cx_sign_request ON custody.sign_request (institution_id, created_at);
CREATE INDEX ix_sign_request_inst_reference ON custody.sign_request (institution_id, reference);
GO

-- 呼叫紀錄：一般的資料表，只能新增。超過保存期限（call_log_retention）的列由後端每天呼叫擁有者的
-- custody.call_log_purge（V1_4）分批刪除；刪除的觸發器只放行過期的列（V1_1）。
CREATE TABLE custody.call_log (
  seq             bigint IDENTITY(1,1) NOT NULL,
  request_id      varchar(40)       NOT NULL,
  logged_at       datetimeoffset(6) NOT NULL CONSTRAINT df_call_log_logged_at DEFAULT SYSDATETIMEOFFSET(),
  institution_id  varchar(40),
  api_key_id      varchar(40),
  method          varchar(8)        NOT NULL,
  path            varchar(3000)     NOT NULL,
  endpoint        varchar(192)      NOT NULL,
  http_status     int               NOT NULL,
  error_code      varchar(40),
  error_message   varchar(1500),
  latency_ms      int               NOT NULL,
  ip              varchar(45)       NOT NULL,
  reference       varchar(192)      COLLATE Latin1_General_100_BIN2_UTF8,
  summary         varchar(900)      NOT NULL,
  request_body    varchar(max),
  response_body   varchar(max),
  CONSTRAINT pk_call_log PRIMARY KEY CLUSTERED (seq),
  CONSTRAINT uq_call_log_request_id UNIQUE (request_id)
);
CREATE INDEX ix_call_log_logged_at   ON custody.call_log (logged_at);
CREATE INDEX ix_call_log_inst_seq    ON custody.call_log (institution_id, seq);        -- 後台依客戶查、依流水號排序
CREATE INDEX ix_call_log_inst_time   ON custody.call_log (institution_id, logged_at);  -- 客戶資料的近 7 天呼叫
CREATE INDEX ix_call_log_error_seq   ON custody.call_log (error_code, seq);            -- 後台依錯誤碼篩選（下拉選單，完全相同比對）
GO

-- 呼叫紀錄的保存期限（月）：只能新增，生效的是所有列裡最長的。只能延長、不能縮短，上限 1200（100 年），由觸發器檢查（V1_1）。
-- 只有擁有者能新增；set_at、set_by 由預設值填資料庫時間與登入的帳號，觸發器檢查沒被指定成別的。初始的 24 個月在 V1_4 寫入。
CREATE TABLE custody.call_log_retention (
  seq     bigint IDENTITY(1,1) PRIMARY KEY,
  months  int               NOT NULL,
  set_at  datetimeoffset(6) NOT NULL CONSTRAINT df_call_log_retention_set_at DEFAULT SYSDATETIMEOFFSET(),
  set_by  varchar(128)      NOT NULL CONSTRAINT df_call_log_retention_set_by DEFAULT ORIGINAL_LOGIN(),
  note    varchar(900),
  CONSTRAINT ck_call_log_retention_months CHECK (months BETWEEN 1 AND 1200)
);
GO

-- 呼叫紀錄的清理紀錄：custody.call_log_purge 每一批寫一列（筆數 0 也寫，看得出清理有在跑），只能新增。
-- 期限、流水號與時間範圍、當時的保存月數與呼叫的帳號；沒有刪到列時範圍是 NULL。
CREATE TABLE custody.call_log_purge_log (
  seq             bigint IDENTITY(1,1) PRIMARY KEY,
  purged_at       datetimeoffset(6) NOT NULL CONSTRAINT df_call_log_purge_log_purged_at DEFAULT SYSDATETIMEOFFSET(),
  cutoff          datetimeoffset(6) NOT NULL,
  months          int               NOT NULL,
  deleted         int               NOT NULL,
  min_seq         bigint,
  max_seq         bigint,
  min_logged_at   datetimeoffset(6),
  max_logged_at   datetimeoffset(6),
  caller          varchar(128)      NOT NULL
);
GO

CREATE TABLE custody.admin_log (
  seq          bigint IDENTITY(1,1) PRIMARY KEY,
  logged_at    datetimeoffset(6) NOT NULL CONSTRAINT df_admin_log_logged_at DEFAULT SYSDATETIMEOFFSET(),
  admin        varchar(192)      NOT NULL,
  admin_name   varchar(300)      NOT NULL,
  action       varchar(40)       NOT NULL,
  target_id    varchar(40),
  target_name  varchar(600),
  detail       varchar(max)      NOT NULL,
  ip           varchar(45)       NOT NULL,
  result       varchar(8)        NOT NULL,
  CONSTRAINT ck_admin_log_result CHECK (result IN ('ok', 'failed'))
);
CREATE INDEX ix_admin_log_target    ON custody.admin_log (target_id, seq);
CREATE INDEX ix_admin_log_logged_at ON custody.admin_log (logged_at);
GO

CREATE TABLE custody.mail_notification (
  id                      varchar(40)       NOT NULL PRIMARY KEY,
  subject                 varchar(900)      NOT NULL,
  body                    varchar(max)      NOT NULL,
  enabled                 bit               NOT NULL,
  to_institution_contact  bit               NOT NULL,
  last_sent_at            datetimeoffset(6),
  updated_at              datetimeoffset(6)
);

CREATE TABLE custody.mail_notification_recipient (
  notification_id  varchar(40)  NOT NULL REFERENCES custody.mail_notification (id),
  email            varchar(254) NOT NULL,
  PRIMARY KEY (notification_id, email)
);

-- 產生出來的通知信：只存不寄。主旨、內文、收件人是產生當下依範本與收件人設定算好的結果，
-- 之後改範本不影響已產生的信。dedupe_key 讓排程重跑或服務重啟時，同一個事件不會產生第二封
-- （事件觸發的信用自己的代號當 dedupe_key）。
CREATE TABLE custody.mail_message (
  id               varchar(40)       NOT NULL PRIMARY KEY,
  notification_id  varchar(40)       NOT NULL REFERENCES custody.mail_notification (id),
  institution_id   varchar(40)       NULL REFERENCES custody.institution (id),
  dedupe_key       varchar(200)      NOT NULL,
  subject          varchar(900)      NOT NULL,
  body             varchar(max)      NOT NULL,
  created_at       datetimeoffset(6) NOT NULL,
  CONSTRAINT uq_mail_message_dedupe UNIQUE (notification_id, dedupe_key)
);
CREATE INDEX ix_mail_message_created_at ON custody.mail_message (created_at);

CREATE TABLE custody.mail_message_recipient (
  message_id  varchar(40)  NOT NULL REFERENCES custody.mail_message (id),
  email       varchar(254) NOT NULL,
  PRIMARY KEY (message_id, email)
);

-- 內建寄送通知信（SMTP）：每封信的每個收件人一列，記寄送狀態。
-- 只在寄信功能開啟時，跟 mail_message 在同一個交易寫入；關閉期間產生的信沒有這一列，永遠不寄。
-- 寄送程式用短交易認領（attempts 加 1、lease_until 設成認領到期時間），在交易外寄 SMTP，寄完寫回結果；
-- 認領逾期（寄的那個實例掛了）可以再被認領。created_at 照抄 mail_message.created_at，24 小時寄送期限從這裡算。
-- 認領用 updlock＋readpast＋rowlock：資料庫開了 READ_COMMITTED_SNAPSHOT，readpast 要搭配 updlock 才能用。
CREATE TABLE custody.mail_delivery (
  message_id       varchar(40)       NOT NULL,
  email            varchar(254)      NOT NULL,
  status           varchar(10)       NOT NULL,
  attempts         int               NOT NULL,
  next_attempt_at  datetimeoffset(6) NOT NULL,
  lease_until      datetimeoffset(6) NULL,
  last_error       varchar(1500)     NULL,   -- UTF-8 定序的長度是位元組：500 字 × 3
  sent_at          datetimeoffset(6) NULL,
  failed_at        datetimeoffset(6) NULL,
  created_at       datetimeoffset(6) NOT NULL,
  CONSTRAINT pk_mail_delivery PRIMARY KEY (message_id, email),
  CONSTRAINT fk_mail_delivery_recipient FOREIGN KEY (message_id, email) REFERENCES custody.mail_message_recipient (message_id, email),
  CONSTRAINT ck_mail_delivery_status CHECK (status IN ('pending', 'sent', 'failed'))
);
CREATE INDEX ix_mail_delivery_due ON custody.mail_delivery (status, next_attempt_at);  -- 認領：還沒寄出、時間到了的
CREATE INDEX ix_mail_delivery_created_at ON custody.mail_delivery (created_at);        -- 後台寄送紀錄依日期篩選、寄送狀態算最舊的未寄出
CREATE INDEX ix_mail_delivery_failed_at ON custody.mail_delivery (failed_at);          -- 失敗數（最近 24 小時、最近 7 天）
GO

-- 速率限制的計數：每家客戶每個 UTC 整分鐘一列，兩把 API Key 共用；舊窗口由呼叫時順便清掉
CREATE TABLE custody.rate_limit_counter (
  institution_id  varchar(40)       NOT NULL,
  window_start    datetimeoffset(6) NOT NULL,
  hits            int               NOT NULL,
  PRIMARY KEY (institution_id, window_start)
);
GO

-- 簽名的冪等代號：同一家客戶、同一個 Idempotency-Key 只對應一筆簽名。
-- 沒有外鍵到 sign_request：要先搶代號，才有簽名紀錄那一列。7 天有效，過期在讀取時判斷。
CREATE TABLE custody.sign_idempotency (
  institution_id   varchar(40)       NOT NULL REFERENCES custody.institution (id),
  idempotency_key  varchar(128)      NOT NULL,
  sign_request_id  varchar(40)       NOT NULL,
  created_at       datetimeoffset(6) NOT NULL CONSTRAINT df_sign_idempotency_created DEFAULT SYSDATETIMEOFFSET(),
  approvals_hash   varchar(64)       NULL,   -- approvals 的指紋（排序後的 SHA-256；沒有附為 null）：同一個代號配不同的 approvals 回 409
  PRIMARY KEY (institution_id, idempotency_key)
);
GO

-- 管理員帳號：admin，加上選用的備援管理員 backup（部署設定開啟才有）。密碼與驗證器密鑰只存雜湊與密文；失敗次數與鎖定直接放在這一列，
-- 由單一 UPDATE 原子地累加，服務重啟或多個實例都不會讓計數歸零。
-- initial_password_expires_at 有值表示目前的密碼還是一次性的初始密碼，綁定驗證器並設定新密碼時清掉。
-- initial_password_seed_hash 是最近一次發放的初始密碼的雜湊，綁定後也留著：帳號作廢（沒有驗證器、也沒有初始密碼）後重新開啟時，
-- 拿同一組初始密碼來不重新發放，免得知道舊初始密碼的人搶先綁定。
CREATE TABLE custody.admin_account (
  username                     varchar(64)       NOT NULL PRIMARY KEY,
  display_name                 nvarchar(100)     NOT NULL,
  password_hash                varchar(200)      NOT NULL,
  initial_password_expires_at  datetimeoffset(6) NULL,
  initial_password_seed_hash   varchar(200)      NULL,
  totp_secret_enc              varbinary(512)    NULL,
  totp_key_version             int               NULL,
  totp_last_step               bigint            NULL,
  failure_count                int               NOT NULL CONSTRAINT df_admin_account_failures DEFAULT 0,
  failure_window_start         datetimeoffset(6) NULL,
  locked_until                 datetimeoffset(6) NULL,
  password_changed_at          datetimeoffset(6) NULL,
  created_at                   datetimeoffset(6) NOT NULL CONSTRAINT df_admin_account_created DEFAULT SYSDATETIMEOFFSET(),
  updated_at                   datetimeoffset(6) NOT NULL CONSTRAINT df_admin_account_updated DEFAULT SYSDATETIMEOFFSET(),
  CONSTRAINT ck_admin_account_totp CHECK (
       (totp_secret_enc IS NULL AND totp_key_version IS NULL)
    OR (totp_secret_enc IS NOT NULL AND totp_key_version IS NOT NULL))
);
GO

-- 管理員的登入狀態：權杖本身只在 cookie，這裡只存 SHA-256。
-- password_ok = 密碼通過、等驗證碼；enroll = 首次綁定、等驗證碼與新密碼（pending_totp_enc 是還沒生效的密鑰）；
-- reset = 忘記密碼、密碼重設碼已通過、等第二道驗證與新密碼（rescue_kit_at 記下是哪一套信封，信封換新後舊的流程不能完成）；
-- active = 已登入（重新綁定驗證器的中途，pending_totp_enc 暫存還沒生效的新密鑰，pending_at 記下什麼時候開始，逾時作廢）。
CREATE TABLE custody.admin_session (
  token_hash        varchar(64)       NOT NULL PRIMARY KEY,
  username          varchar(64)       NOT NULL REFERENCES custody.admin_account (username),
  state             varchar(16)       NOT NULL,
  pending_totp_enc  varbinary(512)    NULL,
  rescue_kit_at     datetimeoffset(6) NULL,
  pending_at        datetimeoffset(6) NULL,
  ip                varchar(45)       NOT NULL,
  created_at        datetimeoffset(6) NOT NULL CONSTRAINT df_admin_session_created DEFAULT SYSDATETIMEOFFSET(),
  last_seen_at      datetimeoffset(6) NOT NULL CONSTRAINT df_admin_session_seen DEFAULT SYSDATETIMEOFFSET(),
  CONSTRAINT ck_admin_session_state CHECK (state IN ('password_ok', 'enroll', 'reset', 'active'))
);
CREATE INDEX ix_admin_session_username ON custody.admin_session (username);
GO

-- 救援信封：備援碼信封裝 8 組備援碼（代替驗證器），密碼重設碼信封裝 1 組密碼重設碼（代替密碼）。
-- 只存雜湊（argon2id）；換新就整套刪掉重建，所以這張表裡永遠只有目前那一套。used_at 有值表示已用掉。
CREATE TABLE custody.admin_rescue_code (
  username   varchar(64)       NOT NULL REFERENCES custody.admin_account (username),
  kind       varchar(8)        NOT NULL,
  slot       int               NOT NULL,
  code_hash  varchar(200)      NOT NULL,
  issued_at  datetimeoffset(6) NOT NULL,
  used_at    datetimeoffset(6) NULL,
  PRIMARY KEY (username, kind, slot),
  CONSTRAINT ck_admin_rescue_kind CHECK (kind IN ('backup', 'reset'))
);
GO

-- 系統檢查異常信：每個檢查項目上一次排程看到的等級。等級變嚴重才產生信，降回正常就重設，之後再變差會再產生。
-- 一項一列，item_key 是主機結果檔的 key，另有 stale（檢查超過 2 天沒有執行）。
CREATE TABLE custody.system_health_level (
  item_key    varchar(40)       NOT NULL PRIMARY KEY,
  level       varchar(10)       NOT NULL CHECK (level IN ('ok', 'warning', 'critical')),
  updated_at  datetimeoffset(6) NOT NULL
);
GO

-- 簽核鎖：一個簽名地址一套，設定只在後台由人工操作（要求與否、簽核鎖位址）。要求時，登記的（未移除的）簽核鎖位址每一個都要簽。
-- 簽名請求附的簽核鎖簽名在送 HSM 之前驗證；放行的簽核鎖位址記在 sign_request_approval，只能新增。

-- 每個簽名地址的設定。沒有這一列＝不要求。新增或移除簽核鎖位址也會更新 updated_at／updated_by（後台的「最近變更」）。
-- 變更簽名地址時整列複製到新地址，舊地址的這一列保留供查詢。
CREATE TABLE custody.address_sign_lock (
  address     varchar(42)       NOT NULL PRIMARY KEY REFERENCES custody.signing_address (address),
  required    bit               NOT NULL,
  updated_at  datetimeoffset(6) NOT NULL,
  updated_by  varchar(192)      NOT NULL
);
GO

-- 簽核鎖位址（公開識別，小寫）。移除只填 removed_at，不刪列；同一個簽名地址底下未移除的位址不重複。
-- proof_message／proof_signature 是新增時的持有證明（後台產生的綁定文字與持有人的 EIP-191 簽名），留著事後可以重驗；
-- 同一個簽名地址底下，同一段綁定文字只能用一次。變更簽名地址時未移除的列複製到新地址（登記時間與持有證明照舊）。
-- 定序是二進位，LIKE 的範圍以字碼比對：[^0-9a-f] 擋掉大寫與其他字元。
CREATE TABLE custody.sign_lock_key (
  id               varchar(40)       NOT NULL PRIMARY KEY,
  address          varchar(42)       NOT NULL REFERENCES custody.signing_address (address),
  lock_address     varchar(42)       NOT NULL,
  note             varchar(120),
  proof_message    varchar(400)      NOT NULL,
  proof_signature  varchar(132)      NOT NULL,
  bound_at         datetimeoffset(6) NOT NULL,
  removed_at       datetimeoffset(6),
  CONSTRAINT ck_sign_lock_key_lock_address CHECK (
    LEN(lock_address) = 42 AND lock_address LIKE '0x%' AND SUBSTRING(lock_address, 3, 40) NOT LIKE '%[^0-9a-f]%')
);
CREATE UNIQUE INDEX uq_sign_lock_key_active ON custody.sign_lock_key (address, lock_address) WHERE removed_at IS NULL;
CREATE UNIQUE INDEX uq_sign_lock_key_proof ON custody.sign_lock_key (address, proof_message);
GO

-- 每一筆簽名由哪幾把簽核鎖放行：與 sign_request 相同，只能新增（權限只有 SELECT、INSERT，觸發器擋修改與刪除）。
-- SQL Server 沒有 TRUNCATE 觸發器，擁有者的 TRUNCATE 靠資料庫稽核。
CREATE TABLE custody.sign_request_approval (
  sign_request_id  varchar(40)  NOT NULL REFERENCES custody.sign_request (id),
  lock_address     varchar(42)  NOT NULL,
  CONSTRAINT pk_sign_request_approval PRIMARY KEY (sign_request_id, lock_address)
);
GO

-- 冷卻期：換客戶端憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址，先通知客戶，冷卻期過了才生效；客戶可以用 API 提早同意，
-- 管理員可以在後台取消。kind、status 與 close_reason 的意思見 PostgreSQL 版 V1__schema.sql 的同一張表。
CREATE TABLE custody.pending_change (
  id               varchar(40)       NOT NULL PRIMARY KEY,
  institution_id   varchar(40)       NOT NULL REFERENCES custody.institution (id),
  kind             varchar(32)       NOT NULL,
  status           varchar(16)       NOT NULL,
  summary          varchar(900)      NOT NULL,
  address          varchar(42)       NULL,
  target_id        varchar(40)       NULL,
  cert_fingerprint varchar(64)       NULL,
  cert_subject     varchar(1500)     NULL,
  cert_expires_at  datetimeoffset(6) NULL,
  requested_by     varchar(64)       NOT NULL,
  requested_at     datetimeoffset(6) NOT NULL,
  effective_at     datetimeoffset(6) NOT NULL,
  closed_at        datetimeoffset(6) NULL,
  closed_by        varchar(64)       NULL,
  close_note       varchar(900)      NULL,
  close_reason     varchar(32)       NULL,
  approval_message varchar(1000)     NOT NULL,
  CONSTRAINT ck_pending_change_kind CHECK (kind IN ('cert-replace', 'activation-reissue', 'sign-lock-disable', 'sign-lock-key-remove')),
  CONSTRAINT ck_pending_change_status CHECK (status IN ('pending', 'applied', 'cancelled', 'failed')),
  CONSTRAINT ck_pending_change_close_reason CHECK (close_reason IN (
    'cooldown-elapsed', 'institution-approved', 'admin-cancelled', 'superseded',
    'address-changed', 'cert-fingerprint-in-use', 'activation-code-unusable', 'lock-key-already-removed', 'lock-key-last-required')),
  CONSTRAINT ck_pending_change_closed CHECK (
       (status = 'pending' AND closed_at IS NULL AND closed_by IS NULL AND close_reason IS NULL)
    OR (status <> 'pending' AND closed_at IS NOT NULL AND closed_by IS NOT NULL AND close_reason IS NOT NULL))
);
CREATE INDEX ix_pending_change_due ON custody.pending_change (status, effective_at);
CREATE INDEX ix_pending_change_inst ON custody.pending_change (institution_id, status);
GO
