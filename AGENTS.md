# 貢獻規範

這份檔案是在這個 repo 貢獻時要先讀的規範，人與 AI 助手（Claude Code、Codex、Cursor、Copilot 等）都適用；怎麼回報問題、送 pull request 的流程在 `CONTRIBUTING.md`。功能總覽在 `README.zh-TW.md`（英文版是 `README.md`），每個功能的規則在 `docs/design.md`，部署在 `deploy/README.md`，API 契約與資料庫環境在 `docs/`。**改任何東西之前先讀 `README.zh-TW.md`、`docs/design.md` 與相關的那一份**。

## 這是什麼

營運單位以 HSM 代為保管客戶區塊鏈私鑰的服務，產品文案稱「本服務」。前端（`frontend/`）是管理後台與給客戶的 API 文件，內建示範模式（`frontend/src/mock/`：模擬的後端、HSM 與客戶 API）；後端（`backend/`）提供真正的客戶 API 與後台 API，以 PKCS#11 對接 HSM。

## 絕對規則

- **整個 repo 不得出現任何真實的客戶或營運單位名稱**（程式、註解、變數與參數命名、測試資料、commit 訊息都一樣）；產品文案稱「本服務」，指營運的單位寫「營運單位」，對客戶的聯絡窗口寫「服務窗口」，部署與維護主機的人寫「維運人員」，登入後台的人寫「管理員」（各名稱的定義在 `docs/design.md`「用語」）；範例網域用 `bank.example`，HSM 金鑰代號前綴預設 `KM-SIGN`（可設定，見 `docs/database-setup.md` 的 `CUSTODY_HSM_KEYLABELPREFIX`）。
- **文案全部繁體中文，中文用全形標點**（，。：；（）「」）；程式碼、數字、英文維持半形。例外是放在 GitHub 上給外部貢獻者看的幾份，用英文：`README.md`（中文版是 `README.zh-TW.md`，兩份要一起改）、`CONTRIBUTING.md`、`CODE_OF_CONDUCT.md`、`CHANGELOG.md`、`.github/` 底下的範本。`SECURITY.md`、`TRADEMARKS.md` 中英都有（英文在前、中文在後），兩段要一起改。
- **用語固定**：產品名依品牌設定（`brand.json` 的 `productName`），共用的文案與通知信不寫產品名，稱「本服務」或「簽名服務」；後台稱「客戶」（不用「租戶」「機構」，程式與 API 識別字仍用 `institution`；客戶 API 文件稱「機構」，跟 API 的識別字一致）；「HSM 金鑰代號」（不是「HSM 金鑰」）；「客戶單號（reference）」；「輪替後寬限中」；「服務窗口」；「救援信封」（兩封：「備援碼信封」「密碼重設碼信封」）「備援碼」「密碼重設碼」；「銷毀」不用「註銷」；簽名的對象叫「摘要（digest）」，介面欄位名與文件每節第一次出現時都加括號，API 欄位名維持 `hash`。
- **文案從操作者的任務出發**，不講系統機制；畫面不顯示 API 代碼或規格代號（`Y/N`、`processType` 之類留在資料層）。
- **版本號只有一個**，寫在根目錄的 `VERSION`。前端與範例程式的 `package.json`、`package-lock.json`、後端的 `pom.xml`、`docs/openapi.yaml`、客戶 API 文件的版本都跟著它；`tools/check-version.sh` 會檢查，CI 也會跑。平常的修改不動版本號，只在 `CHANGELOG.md` 的 `[Unreleased]` 記一筆；發版時才一起改，並把 `[Unreleased]` 的內容移到那一版的段落、寫上日期。
- **給客戶看的正式文件**（客戶 API 文件）以已上線的系統口吻撰寫，不提示範模式與模擬；通篇不用破折號「——」。

## 品牌

- 名稱、標誌、品牌色、登入頁抬頭、後台頁首的標誌、客戶 API 文件的名稱、示範模式的瀏覽器儲存名稱與驗證器 App 顯示的服務名稱（示範模式用），全部放在 `frontend/src/brand/<品牌>/`（`brand.json`、`HeaderLogo.tsx`、`LoginHeader.tsx`、`theme.css`、`api-doc.css`、`api-doc-logo.svg`）。客戶 API 文件的名稱是 `brand.json` 的 `apiDocName`，沒設就顯示「簽名服務」。
- 品牌在**建置時**選擇：預設 `bsos`（BSOS Key Manager）；要用自己的品牌，照 `frontend/src/brand/bsos/` 加一個資料夾，建置時設 `VITE_BRAND=<品牌>`。驗證器 App 顯示的服務名稱在前端是 `brand.json` 的 `mfaIssuer`（只有示範模式用），後端是部署設定 `CUSTODY_ADMIN_TOTPISSUER`（`deploy/.env` 的 `HSM_TOTP_ISSUER`，預設「BSOS Key Manager」），兩邊要相同。
- 品牌資料夾以外要跟著品牌換的有三處：上面後端的驗證器名稱（部署設定），以及 `frontend/tsconfig.json`、`tsconfig.app.json` 裡 `@brand/*` 的路徑（`TRADEMARKS.md` 也列了）。改品牌色或標誌只改自己那個品牌的資料夾，不會影響另一個品牌的產物。
- 新的品牌相關字樣或顏色請加在品牌資料夾，不要寫死在元件或 `index.css`。

## 介面慣例

- 版面：暖米底、置中白卡、卡片頂端只有頁籤；品牌與使用者選單在卡片外。
- 第一層動作開**置中彈窗**，第二層細節也在彈窗內；清單不擺表單、不擺整排按鈕。彈窗標題只放標題，是誰、哪天放內容區。
- 篩選列放標題下方、沒有欄位標題、順序照表格欄位；沒有按鈕，條件一改就套用：下拉選了就套用，搜尋停一下（300 毫秒）或按 Enter 才套用，起訖日兩端都填好或都清空才套用（寫在共用的篩選元件，頁面不用自己做）；日期不預設，只有紀錄頁（呼叫紀錄、操作紀錄、通知信寄送紀錄）預設最近 7 天（紀錄會一直變多）。
- 表單欄位同高（表單 `h-10`、篩選列 `h-9`）；按鈕膠囊形、內距寬鬆；內文 `text-[13px]`，表格內文與表頭同級，彈窗內文不大過標題。
- 字體 Inter＋Noto Sans TC；數字用 `tabular-nums`；狀態標籤低飽和柔色；品牌色（各品牌 `theme.css` 的 `--brand-accent`）只用在主要按鈕、選中頁籤、焦點環。
- 圖示用 `@phosphor-icons/react`。從 shadcn 取來的元件（`components/ui/` 的 `select.tsx`、`sheet.tsx`、`sonner.tsx`）沿用它原本的 `lucide-react`。

## 程式慣例

- TypeScript strict，`erasableSyntaxOnly`（不能用建構子參數屬性）、`noUnusedLocals`。
- 改客戶 API 行為時，**三處要同步**：`frontend/src/mock/institution-api.ts`、`frontend/public/docs/institution-api.html`、`docs/openapi.yaml`。
- 新增管理員操作：加進 `frontend/src/mock/types.ts` 的 `AdminAction`、`frontend/src/pages/AdminLogsPage.tsx` 的 `ACTION_GROUPS`，並透過 `admin-api.ts` 的 `log()` 寫操作紀錄（只能新增）。會改變登入要件或客戶可用性的操作走 `requirePassword`（密碼閘門），換驗證器／換救援信封再加 `requireSecondFactor`。
- 後台資料來源有兩種：`mock`（`frontend/src/mock/`，瀏覽器裡的模擬後端，預設）與 `prod`（`frontend/src/api/prod/`，呼叫真的後台 API）。畫面一律透過 `frontend/src/api/` 呼叫，兩邊都要符合 `src/api/types.ts` 的 `AdminApi`；改後台操作時 mock 與 prod 兩邊都要改，prod 的契約以 `docs/admin-api.md` 為準。
- prod 的建置產物不含示範模式的程式（示範模式會拿到金鑰明文、能清空資料，不能出現在正式環境），建置會自己檢查，發現就失敗（`vite.config.ts` 的 `noDemoInProd`）。`frontend/src/mock/` 裡只有 `store.ts`、`endpoints.ts`、`types.ts` 是兩種模式共用的，會進 prod 產物；其他檔案與 `components/demo/` 只能在條件直接寫 `import.meta.env.MODE === 'prod'` 的分支裡動態載入（`api/index.ts`、`api/logs.ts`、`App.tsx`），不要把條件包進另一個匯出的常數（建置時不會跨檔案折疊）。示範用的畫面與字樣放 `components/demo/`。
- 聯絡電話的格式規則前後端各有一份，要一起改：後端的驗證與前端 `frontend/src/lib/institution-profile.ts` 用同一個正規表示式，前後空白以 Java 的 `strip()` 為準。改完跑 `frontend` 的 `npm run check:phone`，它會比對兩邊的正規表示式，並用後端測試的同一組例子驗。
- 後台的客戶操作（編輯、更換憑證、變更地址、重新產生啟用碼、更新白名單、撤銷 API Key、停用、恢復，以及新增客戶）成功後，畫面直接用回應更新、不再重抓。改這些操作的回應時要保持「就是完整的客戶詳情」這個形狀，後端有測試鎖住；錯誤碼下拉選單的清單與客戶 API 文件一致，也有測試把關。
- 客戶詳情的「近 7 天呼叫」區間用後台 API 回的 `recentCalls.from`、`recentCalls.to`；畫面顯示的區間與「查看 API 呼叫紀錄」預帶的篩選都用這兩個值，前端不要自己算。
- 狀態形狀改變時，`frontend/src/mock/store.ts` 的 `STORAGE_KEY` 升版、舊 key 加進 `LEGACY_KEYS`，`seed.ts` 的 `version` 同步。
- 前端或後端的相依套件有增減或升版時，重跑 `python3 tools/notices/notices.py` 更新 `third_party/` 的第三方聲明，一起提交。
- 密碼、備援碼、密碼重設碼、API Key、啟用碼等祕密值：不要寫進對話回覆、日誌或文件範例以外的地方。

## 怎麼跑、怎麼驗

前端在 `frontend/`，後端在 `backend/`（Java）。

```bash
cd frontend
npm install
npm run dev        # http://localhost:5187（strictPort），模擬後端，不需要後端
npm run dev:prod   # 接真的後台 API（Vite 把 /admin 代理到 localhost:18080，後端要先跑起來）
npx tsc -b --noEmit
npm run build      # 接後端的產物；npm run build:demo 是示範模式的產物
```

後端需要 JDK 25 與 Docker（測試用 Testcontainers 啟動 PostgreSQL 與 SQL Server）：

```bash
cd backend
./mvnw test
```

Testcontainers 找不到 Docker 時（Docker 的 socket 不在預設位置），用環境變數 `DOCKER_HOST` 指過去。

啟動服務（`./mvnw spring-boot:run`，`http://localhost:18080/actuator/health`）要先備好資料庫與環境變數，見 `docs/database-setup.md`；客戶 API 另外要設閘道的來源、共用祕密與憑證的交付方式（`CUSTODY_GATEWAY_TRUSTEDSOURCES`、`CUSTODY_GATEWAY_SHARED_SECRET`、`CUSTODY_GATEWAY_CERTSOURCE`），三個設定的關係見同一份的第 5 節。

- 示範帳號與預設密碼見 `README.zh-TW.md`「快速開始」；首次登入會要求綁定驗證器並產生救援信封。
- mock 模式：所有狀態在瀏覽器 localStorage；要回到初始狀態，用右上使用者選單「重設示範資料」或清除網站資料。換一個瀏覽器會再看到「綁定驗證器」，這是示範模式把祕密存在瀏覽器的結果，不是漏洞。prod 模式的狀態在後端，換瀏覽器登入直接進驗證碼。
- 改到畫面後一定要在瀏覽器實際看過（不要只靠型別檢查）；改到登入或密碼閘門要走一遍流程。

## AI 輔助的貢獻

可以用 AI 工具寫程式與文件，送出的人對內容負全責，審查標準與手寫的相同。

- **在 PR 說明揭露**：寫明哪些部分用了 AI 工具、用的是哪個工具，以及你自己逐行讀過、理解的範圍。
- **附測試證據**：貼上實際跑過的指令與結果（型別檢查、後端測試）；改到畫面附截圖，改到登入或密碼閘門寫明走過哪些流程。沒有跑過的不要寫成通過。
- **commit 訊息不留工具頁尾**：不要有 `Co-Authored-By` 的工具署名、`Generated with` 字樣或對話（session）連結；PR 說明也一樣。
- **diff 要小**：一個 PR 只做一件事，不夾帶順手的重構、重新排版或沒被要求的檔案；工具產生的計畫、分析之類的中間檔不要進版控。
