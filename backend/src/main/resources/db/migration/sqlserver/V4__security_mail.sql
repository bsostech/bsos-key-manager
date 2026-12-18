-- 安全相關的通知信不能停用、一定寄給客戶技術聯絡人；聯絡 Email 改掉後，舊信箱在冷卻期內繼續收安全通知。由 custody_owner 執行。
-- 升級前在後台停用過、或拿掉客戶技術聯絡人的安全相關信，改回啟用、寄給客戶技術聯絡人（後端產生信時也不看這兩個設定）。
-- 清單與後端 MailType.security() 相同。
UPDATE custody.mail_notification SET enabled = 1, to_institution_contact = 1
WHERE id IN ('activation-done', 'address-changed', 'cert-changed', 'sign-lock-changed', 'key-revoked', 'institution-status', 'contact-email-changed');
GO

-- 改掉的聯絡 Email：notify_until 之前，安全相關的信也寄給它。只新增、不改不刪，順便留下聯絡 Email 的異動歷史
CREATE TABLE custody.institution_previous_contact (
  institution_id  varchar(40)       NOT NULL REFERENCES custody.institution (id),
  email           varchar(254)      NOT NULL,
  changed_at      datetimeoffset(6) NOT NULL,
  notify_until    datetimeoffset(6) NOT NULL,
  changed_by      varchar(64)       NOT NULL,
  CONSTRAINT pk_institution_previous_contact PRIMARY KEY (institution_id, changed_at, email)
);
GO

GRANT SELECT, INSERT ON custody.institution_previous_contact TO custody_app;
DENY UPDATE, DELETE ON custody.institution_previous_contact TO custody_app;
GRANT SELECT ON custody.institution_previous_contact TO custody_readonly;
