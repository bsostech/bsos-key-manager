<a href="https://www.bsos.co">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/bsos-logo-dark.svg">
    <img alt="BSOS" src="docs/assets/bsos-logo-light.svg" width="200">
  </picture>
</a>

[English](README.md) | 繁體中文

# BSOS Key Manager

BSOS Key Manager 是給營運單位用的簽名服務：用自己的 HSM 替客戶保管區塊鏈私鑰，客戶透過 API 送摘要（digest）來簽名。私鑰在 HSM 裡產生，匯不出來；服務只看得到 32 bytes 的摘要，看不到交易內容。

營運單位在自己的主機上部署一套，管理員用後台管客戶、憑證、簽名地址與紀錄。客戶不進後台，只用 API。

## 功能

- **簽名**：`POST /v1/sign` 只收 32 bytes 的摘要，由 HSM 裡那個客戶專屬的金鑰簽。交易怎麼組、簽完怎麼廣播都在客戶那邊。
- **客戶連線的四道檢查**：API Key、客戶狀態、客戶端憑證（mTLS）、來源 IP 白名單。到得了後端的呼叫不論成敗都留紀錄；閘道在連線階段就擋下的（例如沒帶憑證、憑證已撤銷）不留，只在閘道的日誌。
- **金鑰交付不經人手**：管理員只產生一次性的啟用碼，客戶自己拿它換 API Key。服務只存雜湊，之後客戶可以自己輪替、撤銷。
- **自助凍結**：客戶懷疑外洩時，一支 API 就能把自己整戶停掉，不用等營運單位上班。
- **簽核鎖**：簽名地址可以要求附上客戶簽核人員的簽名，登記的簽核鎖每一個都簽了才送 HSM。
- **冷卻期**：換客戶端憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址，先通知客戶，冷卻期（預設 24 小時）過了才生效。客戶可以用目前的憑證（加上簽核鎖的簽名）提早同意，不是客戶提出的由管理員取消。
- **管理後台**：密碼加驗證器（TOTP）登入，高風險操作要再輸入一次密碼；救援信封處理驗證器遺失與忘記密碼。預設一個管理員，部署時可以多開一個備援管理員，各自有自己的登入要件。
- **紀錄**：客戶 API 呼叫紀錄與管理員操作紀錄。操作紀錄只能新增，改不了也刪不掉，由資料庫權限保證。兩種都能篩選、匯出 CSV。
- **通知信**：憑證到期、地址變更、呼叫異常等 14 種，主旨與內文可在後台編輯；跟客戶簽名能力有關的安全通知不能停用。信會存進資料庫；開啟內建寄送（SMTP，預設關閉）後由後端寄出，寄不出去會自動重試，後台看得到每個收件人的寄送紀錄。也可以不開，自己接寄信系統讀表寄出，做法在 [`docs/design.md`](docs/design.md) 的「通知信怎麼送出去」，設定見 [`deploy/README.md`](deploy/README.md)「9. 寄出通知信」。

每一項的完整規則在 [`docs/design.md`](docs/design.md)。

## 運作方式

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/architecture-dark.svg">
  <img alt="架構：客戶的系統以 mTLS 443、管理員的瀏覽器以 HTTPS 8443 連到營運單位主機上的閘道；閘道把客戶 API、後台 API 與後台頁面都轉給後端；後端連 PostgreSQL，並以 PKCS#11 連主機外的 HSM。" src="docs/assets/architecture-light.svg" width="720">
</picture>

閘道只認 CA，後端認是哪一家：閘道確認憑證是信任的 CA 發的、沒被撤銷、沒過期，再把整張憑證轉給後端；後端自己算指紋，比對這家客戶登記的那一張。後端只信任從閘道來的請求。

HSM 介接走 PKCS#11，在 Thales Luna 上驗證過。資料庫支援 PostgreSQL 與 SQL Server；`deploy/` 的 compose 用的是 PostgreSQL。

這套服務以台灣的營運單位為對象：每個客戶以 8 碼統一編號登記，會照官方規則檢核，客戶啟用時也要帶上。時間存 UTC，但後台、匯出檔與通知信都顯示台北時間（UTC+8），日期篩選、到期日與排程也以台北的日期為準。後台與文件都是繁體中文。

## 快速開始

**1. 先看畫面（不用後端）**

```bash
cd frontend
npm install
npm run dev        # http://localhost:5187
```

這是示範模式：後端、HSM、客戶 API 都在瀏覽器裡模擬，資料存在 localStorage。帳號 `admin`，密碼 `Sign-Demo-2026`，第一次登入會要你綁定驗證器。右上角的使用者選單有「模擬客戶呼叫（示範）」可以試客戶 API，也有「重設示範資料」。

**2. 在本機跑整套**

用容器起閘道、後端（也送後台頁面）與資料庫，連本機用的 CA 與憑證都幫你產生。需要 Docker 與 Docker Compose v2、easy-rsa 3.2 以上、openssl、python3、curl。步驟在 [`deploy/README.md`](deploy/README.md) 的「本機跑一次」。

本機沒有 HSM，簽名、新增客戶與變更地址會回 `503 HSM_UNAVAILABLE`，其他功能都能試。要在本機也簽得出名，照 [`deploy/README.md`](deploy/README.md) 的「本機接 SoftHSM」接上軟體的 HSM。

**3. 正式環境**

clone 下來就能跑：備好憑證與祕密、填一份 `.env`，`docker compose up -d --build` 從原始碼建映像檔並照順序啟動，排程也在容器裡。Docker 與 Podman 都可以，不綁任何雲端。步驟在 [`deploy/README.md`](deploy/README.md) 的「用容器跑起來」；容器管不到、要由你的環境做到的事（儲存、防火牆、校時、稽核）在「主機的要求」，附一台 Linux 主機的參考做法。

## 文件

| 文件 | 內容 |
|---|---|
| [`deploy/README.md`](deploy/README.md) | 部署：容器、閘道、祕密、資料庫稽核、排程、備份與日誌 |
| [`deploy/pki/README.md`](deploy/pki/README.md) | 自建 CA（`pki.sh`）：發客戶端憑證、撤銷、客戶自帶 CA |
| [`docs/database-setup.md`](docs/database-setup.md) | 自己準備資料庫時要做的事、環境變數 |
| [`docs/design.md`](docs/design.md) | 每個功能的規則，以及程式裡靠什麼保證 |
| [`docs/openapi.yaml`](docs/openapi.yaml) | 客戶 API 的 OpenAPI 3.1 規格 |
| [`frontend/public/docs/institution-api.html`](frontend/public/docs/institution-api.html) | 給客戶看的 API 文件，後台右上角的「客戶 API 文件」可以開 |
| [`docs/admin-api.md`](docs/admin-api.md) | 後台 API 的契約 |
| [`tools/example-client/`](tools/example-client/) | 扮演客戶的範例程式：啟用、簽名、在測試鏈廣播 |

## 目錄結構

| 路徑 | 內容 |
|---|---|
| `backend/` | 後端（Java 25、Spring Boot 4、Maven）：客戶 API、後台 API、資料庫 migration、HSM 介接層、通知信 |
| `frontend/` | 管理後台與客戶 API 文件（React、TypeScript、Vite），內建示範模式（`src/mock/`） |
| `deploy/` | compose、閘道設定、自建 CA 的腳本、主機上的腳本與排程 |
| `docs/` | API 規格與說明文件 |
| `tools/` | 範例程式、檢查版本號的腳本、產生第三方聲明的腳本 |
| `third_party/` | 第三方軟體與字型的授權聲明 |

## 開發

需要 JDK 25、Node.js 24 與 Docker（後端測試用 Testcontainers 起 PostgreSQL 與 SQL Server）。

```bash
# 前端
cd frontend
npm run dev          # 示範模式，不用後端
npm run dev:prod     # 接真的後端：把 /admin 代理到 http://localhost:18080（VITE_BACKEND_URL 可改），後端要先跑起來
npx tsc -b --noEmit  # 型別檢查
npm run build        # 產出接後端的版本；npm run build:demo 產出示範模式的版本

# 後端
cd backend
./mvnw test              # PostgreSQL 與 SQL Server 各跑一遍
./mvnw spring-boot:run -Dspring-boot.run.arguments=migrate   # 先用擁有者帳號建表或升級，見 docs/database-setup.md
./mvnw spring-boot:run   # 要先有資料庫與環境變數，見 docs/database-setup.md
```

接後端時帳號一樣是 `admin`，第一次登入用部署時設的 `CUSTODY_ADMIN_INITIAL_PASSWORD`。本機用 http 開發時 Safari 不收 `Secure` 的 cookie，後端要把 `custody.admin.cookie-secure` 設成 `false`：`./mvnw spring-boot:run -Dspring-boot.run.arguments="--custody.admin.cookie-secure=false"`（直接寫 `./mvnw spring-boot:run --custody…` 會被當成 Maven 自己的參數）。

品牌（名稱、標誌、配色）放在 `frontend/src/brand/<品牌>/`，建置時用 `VITE_BRAND` 選，預設是 `bsos`。接後端的建置產物不含示範模式的程式，建置時會自己檢查。

## 參與貢獻

歡迎回報問題與送 pull request，流程見 [`CONTRIBUTING.md`](CONTRIBUTING.md)。用語、程式慣例、介面慣例、怎麼驗證，以及用 AI 工具貢獻時的要求，都寫在 [`AGENTS.md`](AGENTS.md)，動手前請先讀。

發現資安漏洞請不要開公開的 issue，照 [`SECURITY.md`](SECURITY.md) 私下回報。

## 關於 BSOS

BSOS Key Manager 由 [BSOS](https://www.bsos.co) 開發與維護；BSOS 提供穩定幣支付與資產代幣化的合規 Web3 基礎建設。這個 repo 開源的是服務的核心功能；需要商業版功能、正式環境的部署協助或客製開發，請寫信到 contact@bsos.co。

## 授權

採用 [Apache License 2.0](LICENSE)。Copyright 2026 BSOS。授權不包含 BSOS 的名稱與標誌，見 [`TRADEMARKS.md`](TRADEMARKS.md)。用到的第三方軟體與字型列在 [`NOTICE`](NOTICE) 與 [`third_party/`](third_party/)；後端的映像檔裡也帶著一份，在 `/licenses/`。
