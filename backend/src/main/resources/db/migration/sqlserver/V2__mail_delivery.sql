-- 內建寄送通知信（SMTP）：每封信的每個收件人一列，記寄送狀態。由 custody_owner 執行。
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
-- 認領：還沒寄出、時間到了的
CREATE INDEX ix_mail_delivery_due ON custody.mail_delivery (status, next_attempt_at);
-- 後台寄送紀錄依日期篩選、寄送狀態算最舊的未寄出
CREATE INDEX ix_mail_delivery_created_at ON custody.mail_delivery (created_at);
-- 失敗數（最近 24 小時、最近 7 天）
CREATE INDEX ix_mail_delivery_failed_at ON custody.mail_delivery (failed_at);
GO

-- 應用程式帳號：新增，UPDATE 只開放寄送狀態的欄位；不能改是哪封信、寄給誰，也不能刪
GRANT SELECT, INSERT ON custody.mail_delivery TO custody_app;
GRANT UPDATE (status, attempts, next_attempt_at, lease_until, last_error, sent_at, failed_at) ON custody.mail_delivery TO custody_app;
DENY DELETE ON custody.mail_delivery TO custody_app;   -- 同 V1_3 的慣例：SQL Server 明確 DENY，PostgreSQL 不授權就不能刪
GRANT SELECT ON custody.mail_delivery TO custody_readonly;
