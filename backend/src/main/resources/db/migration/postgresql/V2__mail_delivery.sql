-- 內建寄送通知信（SMTP）：每封信的每個收件人一列，記寄送狀態。由 custody_owner 執行。
-- 只在寄信功能開啟時，跟 mail_message 在同一個交易寫入；關閉期間產生的信沒有這一列，永遠不寄。
-- 寄送程式用短交易認領（attempts 加 1、lease_until 設成認領到期時間），在交易外寄 SMTP，寄完寫回結果；
-- 認領逾期（寄的那個實例掛了）可以再被認領。created_at 照抄 mail_message.created_at，24 小時寄送期限從這裡算。
set search_path to custody;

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
-- 認領：還沒寄出、時間到了的
create index ix_mail_delivery_due on mail_delivery (status, next_attempt_at);
-- 後台寄送紀錄依日期篩選、寄送狀態算最舊的未寄出
create index ix_mail_delivery_created_at on mail_delivery (created_at);
-- 失敗數（最近 24 小時、最近 7 天）
create index ix_mail_delivery_failed_at on mail_delivery (failed_at);

-- 應用程式帳號：新增，UPDATE 只開放寄送狀態的欄位；不能改是哪封信、寄給誰，也不能刪
grant select, insert on mail_delivery to custody_app;
grant update (status, attempts, next_attempt_at, lease_until, last_error, sent_at, failed_at) on mail_delivery to custody_app;
grant select on mail_delivery to custody_readonly;
