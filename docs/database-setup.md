# 資料庫與環境變數

後端要連得上資料庫才啟動得了。用 `deploy/` 的 compose 部署時，第 1、2 節建帳號與資料庫的步驟 `deploy/postgres/10-roles.sql` 和 compose 已經做掉了，第 4 節的排程也有，只要看第 5 節的環境變數。自己準備資料庫就要整份照著做，用 SQL Server 的話一定要看。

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

## 4. 呼叫紀錄的分割與保存期限

呼叫紀錄表 `call_log` 照台北時間一個月一個分割，過了保存期限就整個月卸下。所以有兩件事要定期做：

1. 每天呼叫 `call_log_ensure_partitions(4)`，把這個月到四個月後的分割先建好。PostgreSQL 遇到沒建的月份會寫入失敗。SQL Server 不會失敗（兩端各有一個不設限的分割），但資料會全堆在同一個分割裡。
2. 卸下到期的月份：先把那個月匯出備份、數出筆數，再呼叫 `call_log_drop_month(<月份第一天>, <筆數>)`。筆數跟資料庫對不上就不卸；這個月和還沒到的月份也不讓卸。

PostgreSQL 可以用後端的維護模式做這兩件事：同一個 jar 或映像檔，啟動參數給 `call-log-maintenance`（`java -jar app.jar call-log-maintenance`，容器是 `command: ["call-log-maintenance"]`）。它不建立 Spring context、不開服務的埠，只用擁有者帳號開一條連線，啟動時先跑一輪，之後每 24 小時一輪；失敗記一行 `hsm-call-log CRIT`，5 分鐘後再試。到期的月份匯出到固定的資料夾 `/archive`（`call_log_YYYY_MM.csv.gz`，附 `.sha256`），逐筆數過、跟資料庫一致才卸下；跑在容器裡時把備份資料夾掛到 `/archive`。要的環境變數：

| 名稱 | 內容 | 必要 |
|---|---|---|
| `CUSTODY_DB_URL` | JDBC 網址，`jdbc:postgresql:` 開頭 | 是 |
| `CUSTODY_OWNER_USER`、`CUSTODY_OWNER_PASSWORD` | 擁有者帳號。密碼也可以放祕密檔 `/run/secrets/CUSTODY_OWNER_PASSWORD`（沒設環境變數時讀它） | 是 |
| `HSM_CALL_LOG_RETENTION_MONTHS` | 保存幾個月，1 到 1200 的整數，預設 60 | 否 |

設定錯的話一啟動就印出哪個設定錯並結束（結束碼 1），不會連資料庫。JVM 選項建議加上 `-XX:+ExitOnOutOfMemoryError`（compose 裡的寫法見 `deploy/compose.yaml`）：記憶體不夠時由 JVM 印出原因再結束，不然可能只看到結束碼、沒有任何一行說明。

用 `deploy/` 部署的話不用管：排程容器 `call-log-maintenance` 就是用後端的映像檔跑維護模式（`deploy/README.md`「排程」）。PostgreSQL 由資料庫管理員自己準備、不用 `deploy/` 的 compose 時，可以照上面跑維護模式，也可以不跑，用自己的排程工具做這兩件事：每天以擁有者帳號跑 `select custody.call_log_ensure_partitions(4)`；到期的月份用 `copy (select * from custody.call_log_YYYY_MM order by seq) to stdout with (format csv, header)` 匯出、用 CSV 解析器數過筆數（本文可能有換行，不能數行數），再跑 `select custody.call_log_drop_month('<月份第一天>', <筆數>)`。

SQL Server 沒有現成的排程，要自己建。例如用 SQL Server Agent 每天跑 `EXEC custody.call_log_ensure_partitions 4`；到期的月份用 `bcp` 匯出、數過筆數，再跑 `EXEC custody.call_log_drop_month '<月份第一天>', <筆數>`。卸下是擁有者帳號在改結構，記得開 SQL Server Audit 留紀錄。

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
