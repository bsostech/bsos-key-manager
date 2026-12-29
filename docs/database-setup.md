# 資料庫與環境變數

後端要連得上資料庫才啟動得了。用 `deploy/` 的 compose 部署時，第 1、2 節建帳號與資料庫的步驟 `deploy/postgres/10-roles.sql` 和 compose 已經做掉了，第 4 節的清理由後端自己跑，只要看第 5 節的環境變數。自己準備資料庫就要整份照著做，用 SQL Server 的話一定要看。

## 1. 資料庫帳號

三個帳號，由資料庫管理員建立，migration 只負責授權：

| 帳號 | 用途 | 權限 |
|---|---|---|
| `custody_owner` | Flyway 建表，擁有所有物件 | 該 schema 的 DDL。應用程式執行期不使用 |
| `custody_app` | 應用程式執行期 | 依表授權；沒有 DDL、沒有 `TRUNCATE` |
| `custody_readonly` | 稽核與報表 | 逐表白名單加兩個 view；碰不到雜湊欄位 |

授權逐表明列，不用 PostgreSQL 的 `alter default privileges`，也不用 SQL Server 的 schema 層授權，避免日後新表自動拿到不該有的權限。`flyway_schema_history` 對應用程式與唯讀帳號不開放。

新增資料表時，在同一個 migration 裡補上該表的授權。

## 2. 建立資料庫環境

migration 預設下面這些都已經在了（帳號、資料庫、schema 與幾個資料庫層的設定），所以要先手動做。測試用的容器走的是同一套步驟（`backend/src/test/java/tw/bsos/hsmsigning/support/`），密碼換成自己的。

**PostgreSQL（14 以上）**

```sql
-- <db> 是資料庫名稱，自己取；用 deploy/ 部署時叫 custody。還沒有這個資料庫就先建
create database <db>;
create role custody_owner login password '<owner>';
create role custody_app login password '<app>';
create role custody_readonly login password '<readonly>';
grant create on database <db> to custody_owner;
-- 應用程式的 SQL 不一定帶 schema 前綴，登入帳號要有預設 schema
alter role custody_app set search_path = custody;
alter role custody_readonly set search_path = custody;
```

**SQL Server（2019 以上）**

```sql
-- 定序一定要用 UTF-8 的二進位定序：欄位是 varchar，中文靠它存；用預設定序中文會變問號。
-- 只設在資料庫，不要設在伺服器層級。
create database custody collate Latin1_General_100_BIN2_UTF8;
alter database custody set read_committed_snapshot on;
create login custody_owner with password = '<owner>', check_policy = off;
create login custody_app with password = '<app>', check_policy = off;
create login custody_readonly with password = '<readonly>', check_policy = off;
use custody;
alter database scoped configuration set identity_cache = off;   -- 重啟後流水號不跳號
create user custody_owner for login custody_owner;
alter role db_owner add member custody_owner;
create schema custody authorization custody_owner;
create user custody_app for login custody_app with default_schema = custody;
create user custody_readonly for login custody_readonly with default_schema = custody;
```

因為是二進位定序，**比對區分大小寫**，查系統目錄時物件名稱要用大寫，例如 `INFORMATION_SCHEMA.TABLES`。

資料庫稽核（誰登入、誰改了結構）也是這時候由資料庫管理員設。PostgreSQL 的做法在 `deploy/README.md`「資料庫稽核」。

## 3. Migration

```
backend/src/main/resources/db/migration/
  common/        廠商無關的資料修補（目前為空）
  postgresql/    V1 起依序編號
  sqlserver/     同名同版本
```

1. 兩個資料庫資料夾的檔名必須相同；寫表結構的檔案各寫各家的語法。
2. 版本用整數依序往上加：`V<版本>__描述.sql`（例如 `V2__…`），不用時間戳。同一個版本要拆成幾個檔時才加次版號：`V<主>_<次>__描述.sql`（例如 `V1_1__log_triggers.sql`）。
3. 初始管理員帳號不在 migration 裡：一次性初始密碼不能寫進腳本，由環境變數提供。
4. 已經發布的檔案不能再改（連註解也算，Flyway 會比對內容），只能新增更大的編號。

服務本身不跑 migration，也不拿擁有者密碼。第一次部署與每次升級，在啟動服務之前用同一個 jar 跑一次 `migrate` 指令（建置出來的是 `backend/target/hsm-signing-backend-<版本>.jar`，映像檔裡是 `/app/app.jar`）：

```
java -jar hsm-signing-backend-<版本>.jar migrate
```

- 只讀 `CUSTODY_DB_URL`、`CUSTODY_OWNER_USER`、`CUSTODY_OWNER_PASSWORD` 三個設定：環境變數有值就用，沒有就讀 `/run/secrets/` 底下同名的檔案。擁有者密碼建議放檔案（只有執行的帳號讀得到），不要寫在指令列或環境變數：前者留在 shell 的歷史紀錄，後者同一台主機上的其他程式看得到（`docker inspect`、`/proc`）。
- 依 JDBC 網址套用 `common` 加上 `postgresql` 或 `sqlserver` 的腳本，跑到最新版就結束，不啟動服務。
- 成功以 0 結束；失敗印出原因，以 1 結束，這時不要啟動服務。已經是最新版時什麼都不做，所以每次啟動前都跑也可以。
- 擁有者密碼只給這一次，不要放進服務的環境變數或祕密資料夾。用 `deploy/` 部署時由 `migrate` 容器做（後端的映像檔，`command: ["migrate"]`）。

## 4. 呼叫紀錄的保存期限

呼叫紀錄表 `call_log` 是一般的資料表，只能新增。超過保存期限的資料由後端自己清掉，兩種資料庫都一樣，不用另外排程：

- **期限**：存在只能新增的表 `call_log_retention`，生效的是所有列裡最長的（只能延長，所以也就是最新的那一列），初始 24 個月（migration 寫入）。以天為單位：過期的意思是 `logged_at` 早於「資料庫時鐘的 UTC 今天，減掉保存月數的那一天 00:00（UTC）」，例如保存 24 個月時，2026-12-23 這一天裡的期限都是 2024-12-23 00:00 UTC。月底減月份會落到較短月份的最後一天（3/29、3/30、3/31 減 1 個月都是 2/28），期限只會往後走。資料庫的 `custody.call_log_cutoff()` 回傳目前的期限。
- **清理**：後端跑每日系統檢查的那條執行緒，啟動後 5 分鐘第一次，之後每隔 `custody.health.interval`（預設 24 小時）呼叫一次擁有者的清理函式（PostgreSQL 是 `custody.call_log_purge()`，SQL Server 是預存程序 `custody.call_log_purge`）。函式沒有參數，以擁有者的權限執行（PostgreSQL 是 `SECURITY DEFINER`；SQL Server 靠擁有權鏈：預存程序、表與函式都屬於 schema `custody` 的擁有者，不用另外授權，也不要對個別物件改擁有者），由資料庫的時鐘算期限，每次最多刪 2,000 筆最舊的過期資料；後端隔 200 毫秒再呼叫，直到沒有剩，每次最多 5 分鐘。同時只跑一個，另一個呼叫什麼都不做。清理出錯只在後端日誌記一行 `hsm-call-log`，不影響 API 與系統檢查；過期的資料超過期限 3 天還在，或清理超過 3 天沒有跑完一次，系統檢查的「呼叫紀錄的保存期限」會警告；清理刪了資料之後馬上重跑一次系統檢查，警告不用等到下一個間隔才消失。
- **權限**：應用程式帳號只多這個函式的 EXECUTE（另有只讀的 `call_log_cutoff()`，系統檢查讀期限用），對 `call_log` 仍然沒有 DELETE、UPDATE；唯讀帳號不能執行。觸發器讓修改一律被拒，刪除只放行過期的列：擁有者直接下 `DELETE` 也刪不掉保存期限內的資料。PostgreSQL 另外擋住 `TRUNCATE`；SQL Server 擁有者的 `TRUNCATE` 擋不住，靠資料庫稽核。
- **紀錄**：每一批在只能新增的表 `call_log_purge_log` 留一列（時間、期限、當時的保存月數、筆數、流水號與時間範圍、呼叫的帳號），刪 0 筆也留，看得出清理有在跑。PostgreSQL 的資料庫日誌另有一行 `call_log_purge: deleted …`。

**刪除不能復原。** 要保留的資料請在刪除之前從後台的呼叫紀錄匯出 CSV（一次最多 10 萬筆，不含請求與回應本文；一個月的量要分幾次匯出）。

**延長保存期限**：以擁有者帳號新增一列，下一次清理就照新的期限。只能延長，比目前短的會被拒絕（例如 24 → 12），上限 1200 個月；已經刪掉的資料不會回來。時間與帳號由資料庫填，`note` 寫原因：

```sql
insert into custody.call_log_retention (months, note) values (60, '法遵要求保存 5 年');
```

SQL Server 的寫法相同（`INSERT INTO custody.call_log_retention (months, note) VALUES (60, N'法遵要求保存 5 年');`）。目前生效的保存月數：`select max(months) from custody.call_log_retention`；每一次變更：`select months, set_at, set_by, note from custody.call_log_retention order by seq`。

### 擁有者帳號與稽核

觸發器擋得住應用程式帳號，擋不住擁有者：擁有者可以停用或刪掉觸發器、自己寫 `call_log_purge_log` 的列、直接刪過期的呼叫紀錄。這在資料庫層做不到完全禁止，觸發器的作用是讓這些事一定要多一個看得見的步驟（停用觸發器、改函式），再由稽核查出來：

- **留下紀錄**：PostgreSQL 的擁有者設了 `log_statement='all'`，而且不是超級使用者，關不掉自己的紀錄（`deploy/postgres/10-roles.sql`，做法見 `deploy/README.md`「資料庫稽核」）。SQL Server 由資料庫管理員設 SQL Server Audit，記下登入、結構異動與紀錄表的刪除、修改（範例見下面的「SQL Server Audit 的範例」）。紀錄要外拋到主機以外，例如營運單位的日誌伺服器（syslog 伺服器或 SIEM），做法見 `deploy/README.md`「外拋到日誌伺服器」；本機的紀錄之後被改或刪掉時，日誌伺服器上還有一份。
- **建議的告警**：在日誌伺服器設下面的規則（見下表）。
- **怎麼對帳**：`call_log_purge_log` 證明的是後端清了什麼（呼叫者是應用程式帳號）；擁有者自己做的事要看資料庫的稽核紀錄，不能只看這張表。

建議在日誌伺服器設的告警。PostgreSQL 的那一欄是外拋出去的資料庫日誌裡找得到的字樣（`log_line_prefix` 帶 `user=`），SQL Server 的那一欄是下面範例的稽核紀錄（`action_id`、`object_name`、`statement`）。語句照輸入的原樣記下，比對要不分大小寫（例如 `disable trigger`）。PostgreSQL 跨多行的語句每一行各是一筆，只有第一行帶 `user=`，關鍵字落在後面幾行時那一筆沒有帳號名稱，所以第一列（擁有者帳號連線）是一定抓得到的那一條，其他列是輔助：

| 告警 | PostgreSQL | SQL Server |
|---|---|---|
| 擁有者帳號在部署、migration 以外的時間連線 | `connection authorized: user=custody_owner` | `LGIS`，`server_principal_name` 是 `custody_owner` |
| 停用或刪除觸發器 | `DISABLE TRIGGER`、`DROP TRIGGER` | `AL`、`DR`，`statement` 有 `DISABLE TRIGGER`、`DROP TRIGGER` |
| 改寫、取代或刪除觸發器用的函式 | `CREATE OR REPLACE FUNCTION`、`ALTER FUNCTION`、`DROP FUNCTION`（加 `CASCADE` 會連觸發器一起刪） | `AL`，`statement` 有 `ALTER FUNCTION`、`ALTER PROCEDURE`、`ALTER TRIGGER` |
| 刪除或改名紀錄表 | `DROP TABLE`、`ALTER TABLE` … `RENAME` | `DR`；改名（`sp_rename`）是 `AL`，`object_name` 是原本的表名 |
| 對紀錄表下 `TRUNCATE` | `TRUNCATE`（PostgreSQL 的觸發器會擋下，留下 `ERROR` 與語句） | `statement` 有 `TRUNCATE`（會同時有一筆 `AL` 與一筆 `DL`；SQL Server 的觸發器不會攔下 `TRUNCATE`） |
| 擁有者刪除、修改或自己寫入紀錄表 | `user=custody_owner` 的 `DELETE`、`UPDATE`、`INSERT` | `DL`、`UP`，`server_principal_name` 不是 `custody_app`；`IN`，`server_principal_name` 是 `custody_owner` |
| 停用、修改或刪除稽核設定 | 超級使用者的 `ALTER ROLE` … `log_statement`、`ALTER SYSTEM`（擁有者改不了自己的紀錄設定） | `AL`、`DR`，`object_name` 是 `hsm_audit`、`hsm_audit_login` 或 `hsm_audit_custody` |

後端每次清理也會留下紀錄，不用告警：PostgreSQL 是 `user=custody_app` 的 `call_log_purge: deleted …`，SQL Server 是 `custody_app` 對 `call_log` 的 `DL`（語句是 `custody.call_log_purge` 裡的 `WITH batch AS …`）。

#### SQL Server Audit 的範例

記錄所有登入（成功與失敗）、稽核設定本身的異動（停用、修改、刪除稽核或稽核規格）、`custody` 資料庫的結構與權限異動（含停用觸發器、`ALTER PROCEDURE`、`TRUNCATE`）、擁有者對 schema `custody` 的 `INSERT`、`UPDATE`、`DELETE`、`EXECUTE`，以及任何帳號對六張紀錄表的 `DELETE`、`UPDATE`。以 sysadmin 執行，在 SQL Server 2019（Linux 容器）測過：

```sql
-- 稽核檔放的資料夾要先建好、屬於 mssql（Linux：install -d -m 700 -o mssql /var/opt/mssql/audit）
use master;
create server audit hsm_audit
  to file (filepath = '/var/opt/mssql/audit/', maxsize = 100 mb, max_rollover_files = 100);
create server audit specification hsm_audit_login for server audit hsm_audit
  add (successful_login_group), add (failed_login_group),
  add (audit_change_group)                     -- 稽核與稽核規格的建立、修改、停用、刪除，含資料庫層的 hsm_audit_custody
  with (state = on);
alter server audit hsm_audit with (state = on);
go
use custody;
create database audit specification hsm_audit_custody for server audit hsm_audit
  add (schema_object_change_group),            -- CREATE、ALTER、DROP，含 DISABLE TRIGGER 與 TRUNCATE
  add (database_object_change_group),
  add (schema_object_permission_change_group),
  add (database_permission_change_group),
  add (database_principal_change_group),
  add (database_role_member_change_group),
  add (insert, update, delete, execute on schema::custody by custody_owner),   -- 擁有者自己寫紀錄表（例如 call_log_purge_log）；應用程式帳號的正常寫入不記
  add (delete, update on custody.call_log by public),
  add (delete, update on custody.call_log_retention by public),
  add (delete, update on custody.call_log_purge_log by public),
  add (delete, update on custody.admin_log by public),
  add (delete, update on custody.sign_request by public),
  add (delete, update on custody.sign_request_approval by public)
  with (state = on);
go
```

- `succeeded` 看的是權限檢查：擁有者的 `UPDATE` 被觸發器拒絕時，紀錄仍是 `1`，要看資料庫的錯誤才知道有沒有改到。應用程式帳號被拒的 `DELETE` 是 `0`。
- 應用程式帳號每次建立連線也會留一筆 `LGIS`。
- 稽核檔滿 100 個（每個 100 MB）會刪最舊的；寫不進稽核檔時預設照常服務（`on_failure = continue`）。

查稽核紀錄：

```sql
select event_time, action_id, succeeded, server_principal_name, client_ip, object_name, statement
from sys.fn_get_audit_file('/var/opt/mssql/audit/hsm_audit_*.sqlaudit', default, default)
order by event_time;
```

**外拋**：SQL Server on Linux 的稽核只能寫到檔案（`TO APPLICATION_LOG`、`TO SECURITY_LOG` 建得起來，但一啟動就因為寫不進事件記錄而停止）。稽核檔是二進位格式，rsyslog 不能直接讀，所以定時用上面的查詢取出新的紀錄、一筆一行寫進 journald，再由外拋的設定送出。下面分三步：建只能讀稽核紀錄的帳號、讓主機信任 SQL Server 的憑證、定時跑腳本。在 SQL Server 2019 與 2022（Linux 容器）測過。

**第一步，建外拋用的帳號。** 直接讀稽核檔的權限很大（SQL Server 2019 要 `CONTROL SERVER`，等於能管整台伺服器；2022 起是 `VIEW SERVER SECURITY AUDIT`），不要給外拋的帳號。改成把查詢包成一支預存程序，用憑證簽章，讀檔的權限只給憑證對應的登入（這種登入不能用來連線）；外拋的帳號只能執行這支預存程序。以 sysadmin 執行：

```sql
use master;
go
create procedure dbo.hsm_audit_export @after datetime2(7) as
begin
  set nocount on;
  -- 時間是 UTC。只取 5 秒以前的：SQL Server 寫進稽核檔有延遲，太新的可能還沒寫完
  select convert(varchar(27), event_time, 121), action_id, succeeded, server_principal_name, client_ip,
         database_name, object_name, replace(replace(statement, char(13), ' '), char(10), ' ')
  from sys.fn_get_audit_file('/var/opt/mssql/audit/hsm_audit_*.sqlaudit', default, default)
  where event_time > @after and event_time < dateadd(second, -5, sysutcdatetime())
  order by event_time;
end
go
-- <簽章密碼> 只在這一段用，隨機產生，不用留：簽完就刪掉私鑰，之後沒有人能用這張憑證再簽別的程式
create certificate hsm_audit_export_cert
  encryption by password = '<簽章密碼>' with subject = 'hsm_audit_export', expiry_date = '2099-12-31';
add signature to dbo.hsm_audit_export by certificate hsm_audit_export_cert with password = '<簽章密碼>';
alter certificate hsm_audit_export_cert remove private key;
create login hsm_audit_export_signer from certificate hsm_audit_export_cert;
grant control server to hsm_audit_export_signer;   -- SQL Server 2022 起改成 grant view server security audit
create login hsm_audit_reader with password = '<外拋帳號的密碼>';
create user hsm_audit_reader for login hsm_audit_reader;
grant execute on dbo.hsm_audit_export to hsm_audit_reader;
go
```

| 帳號 | 需要的權限 | 說明 |
|---|---|---|
| `hsm_audit_reader`（腳本用它連線） | 連線（`CONNECT SQL`，建登入時就有）、`master` 裡 `dbo.hsm_audit_export` 的 `EXECUTE` | 不加任何伺服器角色，也不在 `custody` 建使用者：不能直接查業務資料表（稽核語句裡帶的值仍看得到）、不能直接讀稽核檔、不能停用稽核 |
| `hsm_audit_export_signer`（憑證對應的登入） | 2019 是 `CONTROL SERVER`，2022 起是 `VIEW SERVER SECURITY AUDIT` | 不能登入，只在執行簽章過的預存程序時生效 |

預存程序一改內容，簽章就失效，外拋會因為權限不足而失敗。要改的時候，把預存程序、`hsm_audit_export_signer` 與 `hsm_audit_export_cert` 刪掉，照上面重建，再重新授權 `EXECUTE`。

**第二步，讓主機信任 SQL Server 的憑證。** 腳本以 TLS 連線並驗 SQL Server 的憑證，要符合兩件事：

- **SQL Server 用營運單位 CA 發的伺服器憑證**，憑證的 SAN 有腳本 `-S` 填的那個名稱（例如 `sql.bank.example`）。沒有設憑證時，SQL Server 用自己產生的自簽憑證，驗不過。SQL Server on Linux 的設定方式（重啟才生效）。憑證與私鑰要放在 `mssql` 帳號讀得到的資料夾：放 `/etc/ssl/private` 之類只有 root 能進的地方，SQL Server 重啟後會因為讀不到私鑰而自己關掉。

  ```bash
  install -d -m 700 -o mssql /var/opt/mssql/tls
  install -m 400 -o mssql mssql.pem mssql.key /var/opt/mssql/tls/
  /opt/mssql/bin/mssql-conf set network.tlscert /var/opt/mssql/tls/mssql.pem
  /opt/mssql/bin/mssql-conf set network.tlskey /var/opt/mssql/tls/mssql.key
  systemctl restart mssql-server
  ```

- **跑腳本的主機信任簽它的 CA**。把 CA 憑證（PEM）放進系統的信任清單。憑證是中繼 CA 簽的，根 CA 與中繼 CA 都要放，一個檔案一張：SQL Server 連線時只送自己的憑證，把中繼 CA 接在它的憑證檔後面也不會送出來：

  ```bash
  # RHEL
  cp sql-ca.pem /etc/pki/ca-trust/source/anchors/hsm-sql-ca.pem && update-ca-trust
  # Ubuntu（副檔名一定要是 .crt）
  cp sql-ca.pem /usr/local/share/ca-certificates/hsm-sql-ca.crt && update-ca-certificates
  ```

確認驗得過（會問密碼，要印出 `1`）：`sqlcmd -N -S sql.bank.example -U hsm_audit_reader -Q "select 1"`。出現 `unable to get local issuer certificate` 是主機缺了根 CA 或中繼 CA，`self-signed certificate`（舊版 OpenSSL 是 `self signed certificate`）是 SQL Server 還在用自簽憑證，`subject name does not match host name` 是 `-S` 的名稱不在憑證上。

**第三步，定時跑腳本。** 在有 `sqlcmd`（`mssql-tools18`）與外拋設定的主機上，把密碼放進只有 root 讀得到的檔案（`/etc/hsm-mssql-audit/password`，權限 600，只有一行），用 systemd timer 或 cron 以 root 每分鐘跑一次：

```bash
#!/bin/bash
set -euo pipefail
umask 077                                          # 暫存檔是稽核內容（含完整語句），只有 root 讀得到
SQLCMDPASSWORD=$(cat /etc/hsm-mssql-audit/password); export SQLCMDPASSWORD   # 不寫在指令列，同一台主機的其他人看得到
state=/var/lib/hsm-mssql-audit/last; install -d -m 700 "${state%/*}"
exec 9> "$state.lock"; flock -n 9 || exit 0        # 上一次還沒跑完就跳過
last=$(cat "$state" 2>/dev/null || echo 2000-01-01)
# -N：一定加密，並驗 SQL Server 的憑證（CA 與名稱）
# -b：查詢出錯時結束碼不是 0（錯誤訊息印在標準輸出，不加會被當成稽核紀錄送出）
sqlcmd -b -N -S sql.bank.example -U hsm_audit_reader -h -1 -W -s '|' \
  -Q "exec master.dbo.hsm_audit_export @after = '$last'" > "$state.new"
[[ -s "$state.new" ]] || exit 0
next=$(tail -n 1 "$state.new" | cut -d'|' -f1)
[[ $next =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}\ [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{7}$ ]] || { echo "unexpected sqlcmd output: $next" >&2; exit 1; }
logger -t mssql-audit --size 65536 < "$state.new"  # logger 預設一行最多 1 KiB，長的語句會被截斷
echo "$next" > "$state.tmp" && mv "$state.tmp" "$state"
```

日誌伺服器上每一筆是一行 `mssql-audit: <時間（UTC）>|<action_id>|<succeeded>|<帳號>|<來源 IP>|<資料庫>|<物件>|<語句>`。這個帳號每次查詢的登入也會被記下，下一次一起送出。查詢失敗（密碼錯、權限被拿掉、憑證驗不過、連不上）時腳本以非 0 結束、不送也不前進，修好後從上次送到的地方接著送。

**僅測試環境**：測試用的 SQL Server 只有自簽憑證時，可以在 `sqlcmd` 加 `-C`，連線仍然加密但不驗憑證。正式環境不要加：網路上的其他機器可以冒充 SQL Server，拿到帳號的密碼，或回傳假的稽核紀錄。

SQL Server 裝在 Windows 上時，稽核可以改寫到 Windows 的事件記錄（`TO APPLICATION_LOG` 或 `TO SECURITY_LOG`），由營運單位既有的事件轉送送出。

### 還原到另一台資料庫

SQL Server 的資料庫使用者靠 SID 對到伺服器的登入。資料庫還原或搬到另一台伺服器後，三個使用者會對不上同名的登入（孤立使用者），要重新對應：

```sql
ALTER USER custody_owner WITH LOGIN = custody_owner;
ALTER USER custody_app WITH LOGIN = custody_app;
ALTER USER custody_readonly WITH LOGIN = custody_readonly;
```

或是在新的伺服器建登入時指定跟原本相同的 SID（`CREATE LOGIN … WITH SID = …`）。`sp_change_users_login` 已經不建議使用。

## 5. 環境變數

| 名稱 | 內容 | 必要 |
|---|---|---|
| `CUSTODY_DB_URL` | JDBC 網址 | 是 |
| `CUSTODY_APP_USER`、`CUSTODY_APP_PASSWORD` | 應用程式執行期的帳號 | 是 |
| `CUSTODY_OWNER_USER`、`CUSTODY_OWNER_PASSWORD` | 擁有者帳號，只有 `migrate` 指令用（第 3 節）。服務本身不讀，不要給它 | 跑 `migrate` 時 |
| `CUSTODY_ADMIN_TOTP_KEY` | 驗證器密鑰的加密鑰匙，Base64 的 32 bytes。沒設定服務不啟動 | 是 |
| `CUSTODY_ADMIN_INITIAL_PASSWORD` | 管理員的一次性初始密碼。第一次部署才給，綁定驗證器後清掉（用 `deploy/` 部署時是把祕密檔的內容清空，見 `deploy/README.md`「管理員第一次登入」） | 第一次 |
| `CUSTODY_ADMIN_TOTPISSUER` | 驗證器 App 顯示的服務名稱，預設 `BSOS Key Manager`，用自己的品牌時換掉（跟前端品牌的 `mfaIssuer` 相同）。只在綁定驗證器時寫進 QR code，改了只影響之後綁定的帳號；不能是空的、不能有冒號，否則服務不啟動 | 否 |
| `CUSTODY_SECURITY_CHANGECOOLDOWN` | 冷卻期，預設 `24h`（例如 `48h`、`3d`），1 小時到 30 天，設錯服務不啟動。換客戶端憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址要等這段時間才生效；改掉客戶聯絡 Email 後，舊信箱在這段時間內繼續收安全相關的通知信。見 `docs/design.md`「冷卻期」「安全通知與聯絡 Email」 | 否 |
| `CUSTODY_GATEWAY_TRUSTEDSOURCES` | 閘道的 IP 或網段（CIDR，逗號分隔）。只有從這些來源連進來的請求，後端才採用它帶的客戶端憑證與客戶端 IP 標頭。預設是空的 | 要用客戶 API 時 |
| `CUSTODY_GATEWAY_SHARED_SECRET` | 閘道與後端之間的共用祕密。設了 `CUSTODY_GATEWAY_TRUSTEDSOURCES` 就一定要設，否則服務不啟動 | 要用客戶 API 時 |
| `CUSTODY_GATEWAY_CERTSOURCE` | 閘道怎麼把客戶端憑證交給後端：`fingerprint`（預設，閘道算好 SHA-256 指紋）或 `certificate`（閘道轉整張憑證，後端自己算指紋並檢查效期）。`deploy/` 的 nginx 用 `certificate` | 否 |
| `CUSTODY_HSM_PKCS11_LIBRARY` | HSM 的 PKCS#11 函式庫路徑。沒設就是不接 HSM：簽名、新增客戶、變更地址回 503 `HSM_UNAVAILABLE` | 接 HSM 時 |
| `CUSTODY_HSM_PKCS11_SLOT` | HSM 的 slot 編號，預設 0 | 否 |
| `CUSTODY_HSM_PIN` | HSM 分割區的 PIN | 接 HSM 時 |
| `CUSTODY_HSM_KEYLABELPREFIX` | HSM 金鑰代號的前綴，預設 `KM-SIGN`：新建的金鑰叫 `<前綴>-<客戶編號>-<序號>`。只收大寫英文、數字與連字號，最多 32 字。資料庫重建而 HSM 裡還留著舊金鑰時一定要換，否則新增客戶會沿用 HSM 裡同代號的舊金鑰 | 否 |

其他能調的設定和預設值，看 `backend/src/main/resources/application.properties` 裡的註解。

SQL Server 的 JDBC 網址要加 `sendStringParametersAsUnicode=false`：欄位是 `varchar`，用 `nvarchar` 參數會讓比對變成掃描。

### 客戶 API 要閘道的三個設定一起對

後台 API 不靠這三個設定，沒設也能登入。客戶 API 每個請求都要驗客戶端憑證，而憑證是閘道驗完之後用標頭交給後端的，所以後端要先知道哪些來源是閘道：

1. **`CUSTODY_GATEWAY_TRUSTEDSOURCES` 沒設**：後端不信任任何來源帶的標頭，每個客戶 API 請求都當成沒帶憑證：API Key 與客戶狀態通過之後，卡在憑證這一關，回 `403 CLIENT_CERT_REQUIRED`。只設共用祕密沒有用。
2. **設了來源、沒設共用祕密**：服務不啟動。只看來源 IP 不夠，同一個網段上的其他機器也能送自己填的憑證標頭。
3. **兩個都設**：請求要從信任的來源連進來，而且帶著值相同的 `X-Gateway-Secret` 標頭（只能出現一次），後端才採用憑證標頭；不符合就當成沒帶憑證。
4. **`CUSTODY_GATEWAY_CERTSOURCE` 決定讀哪個標頭**：`fingerprint` 讀 `client_cert_sha256_fingerprint`，`certificate` 讀 `Client-Cert`；只讀選定的那一個，同名標頭出現兩次當成沒帶憑證。要跟閘道實際送的一致。

本機開發不經閘道、想直接打後端時，可以把來源設成本機並設 `CUSTODY_GATEWAY_ALLOWTRUSTWITHOUTSECRET=true` 免掉共用祕密，做法在 `tools/example-client/README.md`「直連本機後端與經閘道」。這個設定只給本機開發用。

換成自己的 API proxy 時，proxy 那一側要做到的事在 `deploy/README.md`「閘道介接規格」。
