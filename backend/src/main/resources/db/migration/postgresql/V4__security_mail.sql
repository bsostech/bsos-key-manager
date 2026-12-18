-- 安全相關的通知信不能停用、一定寄給客戶技術聯絡人；聯絡 Email 改掉後，舊信箱在冷卻期內繼續收安全通知。由 custody_owner 執行。
-- 升級前在後台停用過、或拿掉客戶技術聯絡人的安全相關信，改回啟用、寄給客戶技術聯絡人（後端產生信時也不看這兩個設定）。
-- 清單與後端 MailType.security() 相同。
set search_path to custody;

update mail_notification set enabled = true, to_institution_contact = true
where id in ('activation-done', 'address-changed', 'cert-changed', 'sign-lock-changed', 'key-revoked', 'institution-status', 'contact-email-changed');

-- 改掉的聯絡 Email：notify_until 之前，安全相關的信也寄給它。只新增、不改不刪，順便留下聯絡 Email 的異動歷史
create table institution_previous_contact (
  institution_id  varchar(40)   not null references institution (id),
  email           varchar(254)  not null,
  changed_at      timestamptz   not null,
  notify_until    timestamptz   not null,
  changed_by      varchar(64)   not null,
  constraint pk_institution_previous_contact primary key (institution_id, changed_at, email)
);

grant select, insert on institution_previous_contact to custody_app;
grant select on institution_previous_contact to custody_readonly;
