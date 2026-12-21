-- 冷卻期：換客戶端憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址，先通知客戶，冷卻期過了才生效；客戶可以用 API 提早同意，
-- 管理員可以在後台取消。由 custody_owner 執行。kind 與 status 的意思見 PostgreSQL 版的同名檔案。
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
  approval_message varchar(1000)     NOT NULL,
  CONSTRAINT ck_pending_change_kind CHECK (kind IN ('cert-replace', 'activation-reissue', 'sign-lock-disable', 'sign-lock-key-remove')),
  CONSTRAINT ck_pending_change_status CHECK (status IN ('pending', 'applied', 'cancelled', 'failed')),
  CONSTRAINT ck_pending_change_closed CHECK (
       (status = 'pending' AND closed_at IS NULL AND closed_by IS NULL)
    OR (status <> 'pending' AND closed_at IS NOT NULL AND closed_by IS NOT NULL))
);
CREATE INDEX ix_pending_change_due ON custody.pending_change (status, effective_at);
CREATE INDEX ix_pending_change_inst ON custody.pending_change (institution_id, status);
GO

-- 重發的啟用碼在這個時間之前不能用（NULL＝產生當下就能用，新增客戶時的啟用碼）。72 小時的效期從這個時間起算
ALTER TABLE custody.activation_code ADD usable_from datetimeoffset(6) NULL;
GO

ALTER VIEW custody.v_activation_code AS
  SELECT id, institution_id, hint, status, created_by, created_at, activated_at, activated_ip, api_key_id, usable_from
  FROM custody.activation_code;
GO

-- 應用程式帳號：新增，UPDATE 只開放結案的欄位；不能改變更的內容與生效時間，也不能刪
GRANT SELECT, INSERT ON custody.pending_change TO custody_app;
GRANT UPDATE (status, closed_at, closed_by, close_note) ON custody.pending_change TO custody_app;
DENY DELETE ON custody.pending_change TO custody_app;
GRANT SELECT ON custody.pending_change TO custody_readonly;
