-- 冷卻期：換客戶端憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址，先通知客戶，冷卻期過了才生效；客戶可以用 API 提早同意，
-- 管理員可以在後台取消。由 custody_owner 執行。
set search_path to custody;

-- 一筆待生效的變更。kind：
--   cert-replace          換客戶端憑證（cert_* 是新憑證）
--   activation-reissue    重發啟用碼（target_id 是新的啟用碼；舊 API Key 當下就撤銷，冷卻期只管新啟用碼什麼時候能用）
--   sign-lock-disable     關閉簽核鎖（address 是簽名地址）
--   sign-lock-key-remove  移除簽核鎖位址（address 是簽名地址，target_id 是 sign_lock_key.id）
-- status：pending 等生效；applied 已生效（closed_by 是 system＝冷卻期到了、institution＝客戶提早同意）；
-- cancelled 管理員取消或被新的同類變更取代；failed 到期時條件已不成立（例如簽名地址已變更），沒有生效。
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
  -- 客戶提早同意時簽核鎖要簽的文字（含變更內容），登記時算好、之後不改
  approval_message varchar(1000)  not null,
  constraint ck_pending_change_kind check (kind in ('cert-replace', 'activation-reissue', 'sign-lock-disable', 'sign-lock-key-remove')),
  constraint ck_pending_change_status check (status in ('pending', 'applied', 'cancelled', 'failed')),
  constraint ck_pending_change_closed check (
       (status = 'pending' and closed_at is null and closed_by is null)
    or (status <> 'pending' and closed_at is not null and closed_by is not null))
);
create index ix_pending_change_due on pending_change (status, effective_at);
create index ix_pending_change_inst on pending_change (institution_id, status);

-- 重發的啟用碼在這個時間之前不能用（null＝產生當下就能用，新增客戶時的啟用碼）。72 小時的效期從這個時間起算
alter table activation_code add usable_from timestamptz;

create or replace view v_activation_code as
  select id, institution_id, hint, status, created_by, created_at, activated_at, activated_ip, api_key_id, usable_from
  from activation_code;

-- 應用程式帳號：新增，UPDATE 只開放結案的欄位；不能改變更的內容與生效時間，也不能刪
grant select, insert on pending_change to custody_app;
grant update (status, closed_at, closed_by, close_note) on pending_change to custody_app;
grant select on pending_change to custody_readonly;
