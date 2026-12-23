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

- **留下紀錄**：PostgreSQL 的擁有者設了 `log_statement='all'`，而且不是超級使用者，關不掉自己的紀錄（`deploy/postgres/10-roles.sql`，做法見 `deploy/README.md`「資料庫稽核」）。SQL Server 要由資料庫管理員設 SQL Server Audit，記下擁有者帳號的登入與每一句。紀錄要轉送到主機以外，例如營運單位的 SIEM（範本 `deploy/host/rsyslog-hsm-forward.conf.example`，預設不啟用），不然有主機權限的人可以一起改掉。
- **建議的告警**：擁有者帳號在部署、migration 以外的時間登入；`DISABLE TRIGGER`、`DROP TRIGGER`，改寫或取代觸發器用的函式（`CREATE OR REPLACE FUNCTION`、`ALTER FUNCTION`、`ALTER PROCEDURE`）；對紀錄表下 `TRUNCATE`。
- **怎麼對帳**：`call_log_purge_log` 證明的是後端清了什麼（呼叫者是應用程式帳號）；擁有者自己做的事要看資料庫的稽核紀錄，不能只看這張表。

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
| `CUSTODY_OWNER_USER`、`CUSTODY_OWNER_PASSWORD` | Flyway 用的帳號。用 `deploy/` 部署時 migration 由另一個容器跑，後端不拿這組 | 後端自己跑 migration 時 |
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
