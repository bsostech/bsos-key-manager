-- 第一次初始化資料庫時由官方映像檔以超級使用者用 psql 執行（/docker-entrypoint-initdb.d），之後不再跑。
-- 用 .sql 而不是 .sh：官方映像檔直接用 psql（ON_ERROR_STOP）執行，不看檔案有沒有執行權限（不是 shell 腳本）。
-- 密碼從祕密檔讀；之後換密碼照 deploy/README.md 用 psql 的 \password（直接寫 ALTER ROLE … PASSWORD 會把原文記進語句日誌）。

-- 密碼由 psql 自己從祕密檔讀進變數（:'x' 會加引號並跳脫），不拼進 SQL 字串，也不放指令參數（ps 看得到）
\set owner_pw `cat /run/secrets/CUSTODY_OWNER_PASSWORD`
\set app_pw `cat /run/secrets/CUSTODY_APP_PASSWORD`
\set ro_pw `cat /run/secrets/CUSTODY_READONLY_PASSWORD`
-- 這個連線不記語句：CREATE ROLE 屬於 ddl，不關掉會把密碼原文寫進日誌（只有超級使用者能關）
set log_statement = 'none';
-- 擁有者不可是超級使用者：log_statement 只有超級使用者能改，擁有者才關不掉自己的稽核
create role custody_owner login nosuperuser nocreaterole nocreatedb password :'owner_pw';
create role custody_app login password :'app_pw';
create role custody_readonly login password :'ro_pw';
grant create on database :"DBNAME" to custody_owner;
alter role custody_app set search_path = custody;
alter role custody_readonly set search_path = custody;
-- 資料庫稽核：全域只記 ddl，擁有者與超級使用者做的每件事都記
alter role custody_owner set log_statement = 'all';
alter role :"USER" set log_statement = 'all';
