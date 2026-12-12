-- 簽核鎖不再有門檻：要求簽核鎖的簽名地址，登記的（未移除的）簽核鎖位址每一個都要簽。由 custody_owner 執行。
-- 拿掉 address_sign_lock 的 threshold 欄位與它的檢查條件；required、updated_at、updated_by 照舊。
-- 已經要求簽核鎖的地址，升級後改為登記的每一個簽核鎖都要簽（原本門檻低於位址數的，要的簽名會變多）。
-- 沒有設定過的地址（沒有這一列）仍是不要求。
set search_path to custody;

alter table address_sign_lock drop constraint ck_address_sign_lock_threshold;
alter table address_sign_lock drop column threshold;
