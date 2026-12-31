# 後台 API

管理後台呼叫的 API（`/admin/`）的契約。

## 共通約定

- 路徑前綴 `/admin`。登入狀態在名為 `custody_admin` 的 cookie（`HttpOnly`、`Secure`、`SameSite=Strict`，路徑 `/admin`），瀏覽器自動帶，前端程式讀不到。
- 會改變狀態的請求（`POST`、`PUT`、`PATCH`）一律要帶標頭 `X-Custody-Admin: 1`；請求若帶 `Origin`，主機必須與本站相同。不符回 `403 CSRF_REJECTED`。
- 目前後台沒有開 CORS，擋跨站請求靠三道防線：cookie 的 `SameSite=Strict`、自訂標頭 `X-Custody-Admin`、`Origin` 檢查。自訂標頭這一道的前提是沒有 CORS。將來若為了讓前端呼叫後台而開 CORS，只准前端的那一個網址，不可設成全部允許，並回來重新檢視這段檢查。
- 所有回應附 `Cache-Control: no-store`。
- 錯誤格式：`{"error":{"code":"…","message":"…"},"requestId":"req_…"}`；鎖定時另有 `lockedUntil`（ISO 8601）。每個回應（成功或失敗）都帶 `X-Request-Id` 標頭（閘道自己擋下的除外：限速的 429 見下面的錯誤碼表，來源 IP 不在名單的 403 與 Host 不符的 421 見 `deploy/README.md`「閘道」），和錯誤本文的 `requestId`、服務日誌每一行前面的 `[req_…]` 是同一個；不在請求裡的日誌（啟動、排程）前面是空的 `[]`。
- 非預期的錯誤一律回 `500 INTERNAL_ERROR`，訊息固定是「系統內部錯誤」，不帶堆疊或內部訊息，細節只進服務日誌（以 `requestId` 對照）；路徑不存在回 `404 NOT_FOUND`、方法不對回 `405 METHOD_NOT_ALLOWED`，格式相同。
- 所有回應（後台與客戶 API，含閘道自己回的錯誤）附 `X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY`、`Strict-Transport-Security`、`Referrer-Policy: no-referrer`、`Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`。後台頁面與客戶 API 文件的靜態檔也由後端送，CSP 只有 `frame-ancestors 'none'`：後台頁面本身的 CSP 在前端 prod 建置時加進 `index.html`（meta 不支援 `frame-ancestors`），客戶 API 文件有內嵌的樣式與程式。
- 登入狀態失效（`UNAUTHENTICATED`、`SESSION_EXPIRED`、`SESSION_IP_CHANGED`）的回應不清瀏覽器上的 cookie：回應可能是上一次登入留在路上的請求晚到，這時清掉的會是新登入的 cookie。失效的 cookie 留著沒有作用，下次登入會換掉；只有 `POST /admin/logout` 會清。前端收到這三種回應（與 `ACCOUNT_LOCKED`）時，也只在請求是這一次登入送出的才回到登入頁。
- 已登入的請求每次都算一次活動，閒置 15 分鐘自動登出。不算活動的只有兩種，照樣檢查登入、來源 IP 與閒置：`GET /admin/system-health`，以及帶 `X-Custody-Background: 1` 的客戶列表讀取（`GET /admin/institutions`、`GET /admin/institutions/details`；後台停在客戶管理時每 60 秒背景重抓）。這個標頭只在這兩支 `GET` 有效，其他端點或其他方法帶了照樣算活動；它只會讓登入狀態更早失效，不需要另外授權。背景讀取遇到閒置逾時一樣回 `401 SESSION_EXPIRED`。

## 端點

| 端點 | 說明 |
|---|---|
| `POST /admin/login` | 帳號與密碼。回 `next`：`verify`（已綁定驗證器，下一步輸入 6 位數）或 `enroll`（首次登入，附 `secret` 與 `otpauth` 給驗證器 App 綁定）。同時發一個暫時的 cookie，5 分鐘內要完成下一步 |
| `POST /admin/login/verify` | 第二道驗證：`code`（6 位數）或 `backupCode`（一組備援碼）擇一；首次綁定（`enroll`）只能用 `code`，且另帶 `newPassword`。通過就換一個新的 cookie 並回 `username`、`displayName`；首次綁定會同時作廢初始密碼，並在回應的 `rescueKit` 附救援信封明文（只回傳這一次）；用備援碼登入會回 `usedBackupCode` 與 `remainingBackup` |
| `POST /admin/password-reset` | 忘記密碼第一步：`username` 與 `resetCode`（密碼重設碼）。對了發一個暫時的 cookie，5 分鐘內走 `POST /admin/login/verify`，帶 `code` 或 `backupCode` 加 `newPassword`；成功後密碼重設碼（與用到的備援碼）作廢，其他登入狀態全部作廢。忘記密碼不比對新密碼是否與目前相同，沒有任何回應能讓只拿到重設碼的人探測目前的密碼 |
| `GET /admin/session` | 目前是否已登入。回 `username`、`displayName`、`idleTimeoutMinutes`，以及 `rescue`（信封現況，見下）。每次呼叫都算一次活動，閒置 15 分鐘自動登出 |
| `GET /admin/rescue` | 信封現況：`issued`、`issuedAt`、`remainingBackup`（剩幾組備援碼）、`resetAvailable`（重設碼還在不在）、`regenerateAdvised`（用掉任何一組就為 true，後台據此提醒重新產生） |
| `POST /admin/rescue/regenerate` | 重新產生救援信封：`password`，加 `code` 或 `backupCode` 擇一。舊的整套作廢，回新的 `rescueKit`（只回傳這一次） |
| `POST /admin/mfa/start` | 重新綁定驗證器（換手機）第一步：`password`，加 `code` 或 `backupCode` 擇一。通過才回新的 `secret` 與 `otpauth`，還沒生效 |
| `POST /admin/mfa/finish` | 第二步：`code` 是**新密鑰**產生的 6 位數，要在開始後 5 分鐘內完成，逾時作廢。通過才換掉驗證器，救援信封一併換新（回 `rescueKit`），其他登入狀態作廢，目前這個換新 cookie |
| `POST /admin/logout` | 登出 |
| `POST /admin/password` | `current`（目前密碼）與 `next`（新密碼）。成功後其他登入狀態全部作廢，目前的換新 cookie |

## 密碼規則

至少 12 碼、同時包含英文字母與數字、不可與目前密碼相同。不合規則回 `400 INVALID_PASSWORD`（不計入鎖定）。

## 救援信封

備援碼信封裝 8 組備援碼（`XXXX-XXXX`，代替驗證器），密碼重設碼信封裝 1 組密碼重設碼（`RST-XXXXX-XXXXX-XXXXX-XXXXX`，代替密碼），交給兩位非管理員分開保管，任何一個人單獨都登不進後台。明文只在產生當下回傳一次，資料庫只存 argon2id 雜湊；每一組只能用一次，輸入時不分大小寫、不必打連字號。

- 首次綁定驗證器時產生第一套，操作紀錄是 `RESCUE_ISSUE`（產生救援信封）；重新產生或重新綁定驗證器時，舊的整套作廢，操作紀錄是 `RESCUE_REGENERATE`（重新產生救援信封）。
- 用備援碼登入、用密碼重設碼重設密碼，都會留一筆操作紀錄，並讓 `regenerateAdvised` 變成 true。
- 備援碼與重設碼的失敗，和登入失敗合併計入同一套鎖定。
- 密碼重設碼加備援碼一起用，可以不靠管理員的手機重設密碼，這是兩位保管人合作才做得到的設計。
- 兩封都遺失時，軟體不提供重設密碼或清除驗證器綁定的功能。

## 鎖定

登入密碼錯、驗證碼錯、備援碼錯、密碼重設碼錯、改密碼時目前密碼錯、高風險操作再驗密碼錯、再驗 6 位數或備援碼錯，從第一次失敗起 15 分鐘內合計 5 次就鎖定 15 分鐘（過了這 15 分鐘重新計算），並讓所有登入狀態失效。鎖定中任何登入嘗試回 `423 ACCOUNT_LOCKED`（連密碼正確也一樣），時間到自動解鎖。每次失敗都留一筆操作紀錄（結果 `failed`）。

## 錯誤碼

| 狀態 | 代碼 | 什麼時候 |
|---|---|---|
| 400 | `INVALID_REQUEST`、`INVALID_JSON` | 缺欄位（包括沒有輸入密碼，或只輸入密碼、沒有第二道驗證；都不計入鎖定）、驗證碼與備援碼同時輸入、本文不是合法 JSON |
| 400 | `INVALID_PASSWORD` | 新密碼不符規則 |
| 401 | `INVALID_CREDENTIALS` | 帳號或密碼錯誤；帳號含 NUL 字元（U+0000）時當成不存在的帳號，回應相同（忘記密碼則是 `INVALID_RESET_CODE`） |
| 401 | `INVALID_CODE` | 6 位數或備援碼錯誤，或這一組已經用過 |
| 401 | `INVALID_RESET_CODE` | 密碼重設碼錯誤、已使用，或信封已換新使得這個流程失效 |
| 401 | `PASSWORD_INVALID` | 改密碼或高風險操作時，再驗的密碼錯誤 |
| 401 | `INITIAL_PASSWORD_EXPIRED` | 初始密碼已過期，請聯絡維運人員重新發放 |
| 401 | `UNAUTHENTICATED`、`SESSION_EXPIRED`、`SESSION_IP_CHANGED` | 尚未登入、登入已逾時、閒置超過 15 分鐘，或連線的 IP 與登入時不同 |
| 403 | `CSRF_REJECTED` | 缺少 `X-Custody-Admin` 標頭，或 `Origin` 與本站不符 |
| 409 | `INVALID_STATE` | 重新綁定驗證器時，帳號還沒有綁定驗證器 |
| 423 | `ACCOUNT_LOCKED` | 帳號鎖定中，附 `lockedUntil` |
| 429 | `RATE_LIMITED` | 同時驗證的人數過多，附 `Retry-After` |
| 429 | `RATE_LIMITED` | 閘道限速：同一個來源 IP 每秒 10 次（瞬間最多 30 次）、同時最多 20 個連線。由閘道直接回，附 `Retry-After: 1`，不帶 `X-Request-Id`，本文也沒有 `requestId` |

## 客戶管理

都要已登入；會改變資料的請求要帶 `X-Custody-Admin` 標頭。標示「要密碼」的高風險操作，請求本文要帶 `password`（目前管理員的密碼），驗錯計入同一套鎖定並留一筆操作紀錄；每個動作都會留操作紀錄（動作類別用英文代碼）。

| 端點 | 要密碼 | 說明 |
|---|---|---|
| `GET /admin/institutions` | | 客戶列表：`displayStatus` 是 `pending`（待啟用）、`active`（啟用中）、`self-suspended`（客戶凍結）、`suspended`（已停用）；附目前的 `activeAddress`。帶 `X-Custody-Background: 1` 時不算一次活動（見「共通約定」） |
| `GET /admin/institutions/{id}` | | 客戶詳情：資料、`clientCert`、`ipAllowlist`、`addresses`（含歷史）、`apiKeys`（只有提示碼與狀態）、`activationCodes`（只有提示碼與狀態，沒有明文；`usableFrom` 是開始能用的時間，`expiresAt` 從它起算 72 小時）、`pendingChanges`（還在冷卻期的變更，見下面「冷卻期」）、`recentCalls`（近 7 天的呼叫統計，欄位見表格下方）、`changeCooldownHours`（部署設定的冷卻期，整數小時，後台的說明文字照它顯示） |
| `GET /admin/institutions/details?ids=<id>,<id>,…` | | 一次取多家客戶的詳情：`ids` 以逗號分隔，最多 100 家，沒帶或超過回 `400 INVALID_REQUEST`。回 `{ "data": [ … ] }`，每一項與 `GET /admin/institutions/{id}` 相同；順序照 `ids`，重複的只回一次，不存在的略過（不回 404）。只讀，不寫操作紀錄。後台載入客戶列表時用它：列表一次、批次詳情每 100 家一次（100 家以內就是兩次）。帶 `X-Custody-Background: 1` 時不算一次活動（見「共通約定」） |
| `POST /admin/institutions` | | 新增客戶：`name`、`taxId`、`contactName`、`contactEmail`、`contactPhone`、`note`、`ipAllowlist`、`clientCert`（`fingerprint`、`expiresAt`、`subject`）。向 HSM 產生簽名私鑰、登記憑證與白名單、產生一次性啟用碼。回應是新客戶的完整詳情（與 `GET /admin/institutions/{id}` 相同），另附 `signingAddress`、`activationCode`（明文只有這一次）與 `activationExpiresAt` |
| `PATCH /admin/institutions/{id}` | 改聯絡 Email 時 | 編輯客戶資料（不含憑證與地址）：本文要帶完整的 `name`、`taxId`、`contactName`、`contactEmail`、`contactPhone`、`note`，整筆覆蓋；沒帶的選填欄位（`contactPhone`、`note`）會被清空。`contactEmail` 跟現在的不同（大小寫不同也算）時要帶 `password`；改了之後新舊信箱都收到「聯絡 Email 變更」，舊信箱在冷卻期內繼續收安全相關的通知信，詳情的 `previousContactEmails` 列出還在續收的舊信箱（`email`、`changedAt`、`notifyUntil`）。操作紀錄 `CUSTOMER_UPDATE` 的說明會寫續收到什麼時候 |
| `POST /admin/institutions/{id}/client-cert` | 要 | 更換憑證：`fingerprint`、`expiresAt`、`subject`。走冷卻期：當下只登記一筆待生效的變更（`pendingChanges`），冷卻期過了或客戶提早同意才換；已經有一筆在等時回 `409 CHANGE_PENDING`，新憑證就是目前的憑證回 `409 INVALID_STATE` |
| `POST /admin/institutions/{id}/address` | 要 | 變更地址：`assetsMigrated` 必須為 `true`（已與客戶確認資產已搬遷）、`reason`。向 HSM 產生新私鑰，舊地址保留為歷史、之後簽名回 `410`；回應的 `addressChange` 有新舊地址 |
| `POST /admin/institutions/{id}/activation-code` | 要 | 重新產生啟用碼：舊的 API Key 全部撤銷、未用的啟用碼作廢（當下生效），客戶回到待啟用；回應附 `activationCode`（只有這一次）、`activationUsableFrom`（冷卻期結束、開始能用的時間）與 `activationExpiresAt`（從能用的時間起算 72 小時）。新啟用碼登記成待生效的變更，客戶提早同意就從那時起能用；還在等的上一次重發結案（取代） |
| `PUT /admin/institutions/{id}/ip-allowlist` | 要 | 更新白名單：`ips`，IPv4 單一位址或 CIDR，最多 20 筆，空陣列表示不檢查來源 IP；沒帶 `ips` 回 `400 INVALID_REQUEST` |
| `POST /admin/institutions/{id}/api-keys/{keyId}/revoke` | 要 | 撤銷 API Key（記為管理員撤銷） |
| `POST /admin/institutions/{id}/suspend` | 要 | 停用客戶：`reason`（選填）；客戶所有 API 回 `INSTITUTION_SUSPENDED`。停用當下已經開始處理的簽名請求照常簽完（見 `docs/design.md`「認證順序」） |
| `POST /admin/institutions/{id}/resume` | 要 | 恢復客戶：`reissue` 選填。客戶自助凍結的預設一併撤銷全部 API Key 並重發啟用碼，管理員停用的預設不撤銷；明確傳 `reissue` 可以覆蓋預設。重發走的路跟重新產生啟用碼相同（冷卻期、`activationUsableFrom`） |
| `GET /admin/institutions/{id}/ended-changes` | | 已結束的變更（生效、取消、失敗），回 `{ "data": [ … ] }`，結束時間新的在前，欄位見下面「冷卻期」。只讀，不寫操作紀錄；客戶不存在回 `404 INSTITUTION_NOT_FOUND` |
| `POST /admin/institutions/{id}/pending-changes/{changeId}/cancel` | 要 | 取消一筆還在冷卻期的變更。取消重新產生的啟用碼時那組啟用碼作廢，當初撤銷的 API Key 不會恢復。已生效、已取消的回 `409 CHANGE_NOT_PENDING`，不是這家客戶的回 `404 CHANGE_NOT_FOUND`。操作紀錄 `PENDING_CHANGE_CANCEL`（取消待生效的變更） |

編輯客戶資料、更換憑證、變更地址、重新產生啟用碼、更新白名單、撤銷 API Key、停用、恢復、取消待生效的變更這九個操作成功時，回應就是操作後的完整客戶詳情（與 `GET /admin/institutions/{id}` 相同），變更地址另附 `addressChange`，重新產生啟用碼與恢復時有重發另附 `activationCode`、`activationUsableFrom`、`activationExpiresAt`。新增客戶的回應去掉附帶的欄位後，同樣與單筆詳情相同。

`recentCalls` 是近 7 天的呼叫統計，區間是台北時間 6 天前的 00:00 到今天結束，跟呼叫紀錄以日期篩選同一區間的筆數相同：

- `from`、`to`：統計區間的台北日期（`YYYY-MM-DD`），`to` 是今天、`from` 是 6 天前。
- `total`：呼叫總數。
- `failed`：HTTP 400 以上的筆數，跟呼叫紀錄的「失敗」篩選相同。「呼叫異常」通知信的失敗率只算 500 以上，另外單獨算 401、403（被拒絕）的次數，兩者不同。
- `lastAt`：最近一次呼叫的時間，沒有呼叫為 `null`。

驗證規則：

- **統一編號**：8 碼且通過檢核；不能與其他客戶重複（`409 TAX_ID_IN_USE`）。
- **Email**：符合格式，只收半形字元。
- **文字欄位**：公司名稱、聯絡人、Email、備註、憑證主體，以及停用與變更地址的原因，不可含 NUL 字元（U+0000），否則回 `400 INVALID_REQUEST`。
- **聯絡電話**：選填。去掉前後空白後 7 到 30 個字，只收半形數字、加號、減號、括號、空白（U+0020）與 `#`，其中數字至少 7 個，不合回 `400 INVALID_REQUEST`。tab、換行、全形字元都不收；不換行空白（U+00A0）不算空白，夾在頭尾也不收。空字串或全是空白視同沒填，存成空值。
- **憑證指紋**：64 碼十六進位的 SHA-256，可含冒號，大小寫不拘；不能與其他客戶重複。
- **憑證到期日**（`clientCert.expiresAt`）：`YYYY-MM-DD`，不可早於今天（台北時間），算到當天最後一刻。它只用在後台的到期標示與到期提醒信；客戶 API 放不放行看憑證本身的效期，不看這個日期（`deploy/README.md`「閘道介接規格」）。

新增客戶與變更地址是兩個系統一起動：HSM 的私鑰要在資料庫交易之外先要（慢、可能失敗），然後一個資料庫交易寫入客戶、地址、啟用碼與操作紀錄。HSM 沒有回應就整個沒做（`503 HSM_UNAVAILABLE`）；HSM 成功、資料庫失敗時，HSM 裡會留下一把沒用到的私鑰，金鑰代號是固定的（客戶編號加序號），重試時會沿用同一把，不會越積越多。沿用前先用同代號的私鑰簽一個隨機摘要、再用公鑰驗，確認私鑰在、能簽名、而且跟公鑰是同一對，不符合就拒絕（`409 HSM_KEY_PAIR_INVALID`）；試簽時 HSM 沒有回應或回了異常的簽章值，回 `503 HSM_UNAVAILABLE`；不看金鑰是不是 HSM 產生的，事先匯入的金鑰成對就照常沿用。沿用時在同一個交易裡多記一筆「沿用既有金鑰」（`HSM_KEY_REUSE`）的操作紀錄，寫出金鑰代號與地址，對象是這家客戶。

停用中的客戶仍可更換憑證、更新白名單、撤銷 API Key、編輯資料；重新產生啟用碼與變更地址也不擋，但停用中客戶的所有 API 都被擋下，新啟用碼要等恢復後才能用（恢復時預設會視情況再重發一組）。

通知信（客戶建立、簽名地址變更、憑證更換、API Key 撤銷與啟用碼重新產生、停用與恢復、待生效變更通知、變更未生效通知）在同一個交易裡產生（見下面「郵件通知管理」）：操作成功才有信，操作回滾信也不會留下。

| 狀態 | 代碼 | 什麼時候 |
|---|---|---|
| 400 | `ASSETS_NOT_CONFIRMED` | 變更地址沒有確認資產已搬遷 |
| 404 | `INSTITUTION_NOT_FOUND`、`KEY_NOT_FOUND` | 客戶或 API Key 不存在（別家的 Key 當作不存在） |
| 409 | `TAX_ID_IN_USE` | 新增或編輯客戶時，統一編號已有另一家客戶使用 |
| 409 | `CERT_FINGERPRINT_IN_USE` | 憑證指紋已登記在另一家客戶 |
| 409 | `HSM_KEY_ALREADY_REGISTERED` | HSM 裡這個金鑰代號的金鑰已經登記在別的簽名地址（例如資料庫還原後客戶編號重來）：不會把別人的金鑰綁給新客戶，請洽維運人員處理，不要重試 |
| 409 | `HSM_KEY_PAIR_INVALID` | HSM 裡這個金鑰代號的公鑰在，但找不到同代號的私鑰、私鑰不能用來簽名（沒有簽名權限，或金鑰類型、曲線不對），或私鑰跟公鑰不是同一對：不沿用、也不另外產生，訊息寫出代號，後端日誌記一筆警告，請洽維運人員處理，不要重試 |
| 409 | `HSM_KEY_LABEL_DUPLICATE` | HSM 裡同一個金鑰代號有不只一把金鑰：不猜用哪一把，後端日誌記一筆含代號的警告，請洽維運人員處理，不要重試 |
| 409 | `INVALID_STATE` | 停用已停用的客戶、恢復沒被停用的客戶 |
| 409 | `KEY_ALREADY_REVOKED` | API Key 已是撤銷狀態（寬限期已過的也算） |
| 409 | `CHANGE_PENDING` | 同一種變更已經有一筆在冷卻期（憑證更換、關閉簽核鎖、同一個簽核鎖位址的移除）；要改內容先取消那一筆 |
| 404 | `CHANGE_NOT_FOUND` | 取消時，變更不存在或不是這家客戶的 |
| 409 | `CHANGE_NOT_PENDING` | 取消時，變更已經生效、取消或結案 |
| 503 | `HSM_UNAVAILABLE` | HSM 暫時無法使用，客戶尚未建立或地址尚未變更 |
| 503 | `CONCURRENT_OPERATION` | 同一家客戶的另一個操作正在處理，或客戶編號、金鑰代號剛好被另一個新增或變更地址使用，附 `Retry-After` |

### 冷卻期

更換憑證、重新產生啟用碼（含恢復時重發）、關閉簽核鎖、移除簽核鎖位址不當下生效：操作成功時登記一筆待生效的變更、產生「待生效變更通知」（`change-pending`，安全通知），冷卻期（部署設定 `CUSTODY_SECURITY_CHANGECOOLDOWN`，預設 24 小時）過了由後端排程（每 30 秒）套用。重新產生啟用碼時撤銷舊 API Key 當下生效，冷卻期只管新啟用碼什麼時候能用。新增簽核鎖位址、開啟簽核鎖、變更地址、撤銷 API Key、停用照舊當下生效。

客戶詳情的 `pendingChanges` 是還在等的變更，依生效時間排序，每筆有 `id`（變更編號，`chg_…`）、`kind`（`cert-replace`、`activation-reissue`、`sign-lock-disable`、`sign-lock-key-remove`）、`summary`、`address`（簽核鎖變更的簽名地址，其他種類是 `null`）、`targetId`（移除簽核鎖位址是那一把的編號、重發啟用碼是啟用碼的編號，其他是 `null`；後台用它和 `address` 標出哪一把在等移除）、`requestedBy`、`requestedAt`、`effectiveAt`、`approvalMessage`（客戶提早同意時簽核鎖要簽的文字：標頭、客戶編號、變更編號，接著是變更內容，例如新憑證的完整指紋、要移除的簽核鎖位址；登記時算好存在 `pending_change`，驗簽比對同一份，格式見 `docs/openapi.yaml`）。

結束的方式有三種：

- **冷卻期到了**：後端套用，操作紀錄記一筆同一個動作代碼、管理員是 `system`、說明寫「待生效的變更生效（變更編號…，冷卻期到期）」；憑證更換產生「憑證更換」，簽核鎖產生「簽核鎖設定變更」。
- **客戶提早同意**：客戶 API `POST /v1/pending-changes/{id}/approve`（`docs/openapi.yaml`），用目前登記的客戶端憑證，簽名地址要求簽核鎖時另附每一個簽核鎖對 `approvalMessage` 的簽名；操作紀錄同上，說明寫「客戶提早同意」。後台不能代替客戶同意。
- **管理員取消**：`POST …/pending-changes/{changeId}/cancel`（要密碼），操作紀錄 `PENDING_CHANGE_CANCEL`。再重新產生一次啟用碼時，還在等的上一次重發也會自動取消，同樣記一筆 `PENDING_CHANGE_CANCEL`（說明寫「被新的啟用碼取代，自動取消」）。

結束之後從 `pendingChanges` 移除，改列在 `GET /admin/institutions/{id}/ended-changes`。每筆有 `id`、`kind`、`summary`、`requestedBy`、`requestedAt`、`effectiveAt`（原定的生效時間）跟 `pendingChanges` 相同，另有：

- `status`：`applied`（已生效）、`cancelled`（已取消）、`failed`（沒有生效）。
- `reason`：結束的原因，結案時寫進 `pending_change.close_reason` 的代碼。
  - 已生效：`cooldown-elapsed`（冷卻期到期）、`institution-approved`（客戶提早同意）。
  - 已取消：`admin-cancelled`（管理員取消）、`superseded`（被新的啟用碼取代）。
  - 沒有生效，套用時哪個條件不成立：`address-changed`（簽名地址已變更，簽核鎖的變更；變更地址時當下結案）、`cert-fingerprint-in-use`（新憑證的指紋已登記在另一家客戶）、`activation-code-unusable`（啟用碼已作廢或已使用）、`lock-key-already-removed`（簽核鎖位址已移除）、`lock-key-last-required`（簽名地址要求簽核鎖，至少要留一個簽核鎖位址）。客戶提早同意時才不成立的，`closedBy` 是 `institution`。
- `closedAt`：結束的時間。
- `closedBy`：`system`（冷卻期到了、變更地址時結案）、`institution`（客戶提早同意，含同意時條件不成立而結案為失敗）或取消的管理員帳號（被取代的是重新產生啟用碼的那位）。
- `note`：結案時記下的說明（跟操作紀錄的寫法相同，例如「冷卻期到期」「新憑證的指紋已登記在另一家客戶」）；分辨原因請用 `reason`，不要比對這段文字。

取消（含被取代）與下面的結案為失敗，都產生「變更未生效通知」（`change-not-applied`，安全通知），收件人跟「待生效變更通知」相同：客戶技術聯絡人、冷卻期內的舊聯絡 Email，加上這種信設定的指定信箱。

套用時再檢查一次條件：簽名地址已變更（簽核鎖的變更）、新憑證的指紋已登記在別家、簽核鎖位址已移除、要求簽核鎖時會一個都不剩、啟用碼已作廢，都不套用，結案為失敗，記一筆結果 `failed` 的操作紀錄。變更簽名地址時，舊地址上還在等的簽核鎖變更（關閉簽核鎖、移除簽核鎖位址）在同一個交易裡就結案為失敗並寄「變更未生效通知」，不等到冷卻期結束，也不轉到新地址。客戶用重發的啟用碼完成啟用時，冷卻期已過、排程還沒輪到的那筆重發在同一個交易裡結案為生效，跟排程套用的結果相同。待生效的變更存在 `pending_change`，應用程式帳號只能新增與結案（UPDATE 只開放狀態與結案欄位），不能刪。

## 簽核鎖（sign-lock）

簽核鎖設定掛在客戶**目前的簽名地址**上（一個地址一套）；變更簽名地址時，設定複製到新地址。

客戶詳情（`GET /admin/institutions/{id}`、`/details` 的每一項，以及會改客戶的操作回應）多一個 `signLock`：

```json
"signLock": {
  "required": true,
  "keys": [
    { "id": "slk_…", "lockAddress": "0x70997970c51812dc3a010c7d01b50e0d17dc79c8", "note": "經辦", "boundAt": "2026-11-20T03:05:00Z" }
  ],
  "updatedAt": "2026-11-20T03:06:00Z"
}
```

沒有設定過時為 `{ "required": false, "keys": [], "updatedAt": null }`。`keys` 只列未移除的，依登記時間排序；`lockAddress` 一律小寫。`required` 為 `true` 時，`keys` 裡的每一個位址都要簽，客戶的簽名請求才會送 HSM。

| 端點 | 要密碼 | 說明 |
|---|---|---|
| `POST /admin/institutions/{id}/sign-lock/keys` | 要 | 新增簽核鎖位址：`lockAddress`、`note`（選填，最長 40 字）、`challenge`（綁定文字）、`signature`（持有人以該位址對綁定文字的 EIP-191 簽名） |
| `POST /admin/institutions/{id}/sign-lock/keys/{keyId}/remove` | 要 | 移除簽核鎖位址（只標記移除時間，不刪資料） |
| `PUT /admin/institutions/{id}/sign-lock` | 要 | 開啟或關閉：`required`（布林） |

三個操作成功時，回應與其他客戶操作相同：操作後的完整客戶詳情。

**綁定文字**由後台畫面產生，後端只驗格式與欄位，不另外發 challenge，也沒有期限：

```
Key Manager sign-lock binding
Customer: <客戶編號>
Address: <目前簽名地址，小寫>
Lock: <要新增的簽核鎖位址，小寫>
Nonce: <16 碼小寫十六進位>
```

行與行之間只用 `\n`、沒有結尾換行。後端檢查：五行逐字符合、`Customer` 與 `Address` 是這家客戶目前的值、`Lock` 等於請求的 `lockAddress`；再以 EIP-191 從 `signature` 還原簽名者，必須等於 `lockAddress`。同一段綁定文字在同一個簽名地址底下只能用一次（含已移除的位址），`Nonce` 讓每次產生的文字都不同。

規則：

- 新增：同一地址底下未移除的位址不可重複；最多 10 個（一筆簽名請求最多附 10 個簽核鎖簽名）。`required` 為 `true` 時，新增的位址立即成為必簽。
- 移除：走冷卻期（見「冷卻期」），過了才標記移除。`required` 為 `true` 時至少要留一個，已經在等移除的位址也算拿掉了；要全部移除，先關閉簽核鎖。同一個位址已經在等移除時回 `409 CHANGE_PENDING`。
- 開啟或關閉：開啟當下生效；關閉走冷卻期，已經有一筆在等時回 `409 CHANGE_PENDING`。沒有未移除的位址時不能開啟；`required` 沒變時回 `409 INVALID_STATE`（關閉在等生效時 `required` 還是 `true`）。
- 操作紀錄的動作：`SIGN_LOCK_KEY_ADD`（新增簽核鎖位址）、`SIGN_LOCK_KEY_REMOVE`（移除簽核鎖位址）、`SIGN_LOCK_ENABLE`（開啟簽核鎖）、`SIGN_LOCK_DISABLE`（關閉簽核鎖）。
- 新增與開啟在同一個交易產生「簽核鎖設定變更」通知信（`sign-lock-changed`）；移除與關閉當下產生「待生效變更通知」，生效時才產生「簽核鎖設定變更」。

| 狀態 | 代碼 | 什麼時候 |
|---|---|---|
| 400 | `INVALID_LOCK_ADDRESS` | `lockAddress` 不是 `0x` 加 40 碼十六進位 |
| 400 | `LOCK_PROOF_INVALID` | 綁定文字格式或欄位不符、已經用過，或簽名還原不出 `lockAddress` |
| 400 | `INVALID_REQUEST` | `required` 不是布林、`note` 太長或含 NUL 字元等 |
| 404 | `LOCK_KEY_NOT_FOUND` | 簽核鎖位址不存在或已移除 |
| 409 | `LOCK_KEY_ALREADY_REGISTERED` | 這個位址已登記在這個簽名地址底下 |
| 409 | `LOCK_KEY_COUNT_INVALID` | 沒有位址時開啟、要求簽核鎖時移除最後一個、位址已達 10 個 |

## 紀錄查詢與匯出

都要已登入；匯出會寫一筆操作紀錄，所以是 `POST` 並要帶 `X-Custody-Admin` 標頭。順序一律以流水號為準，新的在前；`from`、`to` 是台北時間的整天（`YYYY-MM-DD`，`to` 取到當天最後一刻），也可以用帶時區的 ISO 8601；回應的時間是 UTC。

| 端點 | 說明 |
|---|---|
| `GET /admin/call-logs` | 客戶 API 呼叫紀錄。篩選：`keyword`（請求編號、客戶單號、說明、錯誤碼、來源 IP）、`institutionId`、`endpoint`、`result`（`ok` 是 HTTP 狀態未滿 400，`failed` 是 400 以上）、`errorCode`（完全相同，大寫英文與底線）、`from`、`to`；分頁：`page`、`pageSize`（預設 20、最多 100）。回 `data` 與 `page`（`page`、`pageSize`、`total`、`more`）；每筆的 `signRequestId` 見下方 |
| `GET /admin/call-logs/error-codes` | 錯誤碼下拉選單的清單：`data` 是客戶 API 會寫進呼叫紀錄的錯誤碼，與客戶 API 文件列的相同 |
| `GET /admin/call-logs/{requestId}` | 單筆呼叫紀錄，附請求與回應本文（寫入時已遮罩，查詢與匯出拿不到原文；遮哪些欄位見 `docs/design.md`「呼叫紀錄的遮罩」） |
| `GET /admin/admin-logs` | 管理員操作紀錄。篩選：`keyword`（對象、說明、管理員）、`institutionId`、`action`（操作代碼）、`from`、`to`；分頁同上。每筆的 `action` 是 `{code, label}`，`label` 是中文名稱；沒有對應中文名稱的代碼（例如退回前一版後，新版留下的紀錄），`label` 就直接顯示代碼 |
| `POST /admin/call-logs/export` | 匯出呼叫紀錄 CSV，請求本文是上面的篩選欄位（沒有分頁） |
| `POST /admin/admin-logs/export` | 匯出管理員操作紀錄 CSV |

關鍵字做「包含」比對，不分大小寫，`%`、`_`、`[`、`\` 都當一般字元；只搜尋上面列的短欄位，不搜尋請求與回應本文。

- 呼叫紀錄的關鍵字是完整的請求編號（`req_` 加 14 個英數）時，改成完全相同比對，用索引找，沒有其他限制。
- 其他關鍵字用不到索引，所以要帶 `institutionId`，或 `from` 到 `to`（沒帶 `to` 就算到現在）在 31 天內，否則回 `400 KEYWORD_RANGE_TOO_WIDE`；匯出也一樣。
- 錯誤碼要篩選請用 `errorCode`（有索引），不受上面的限制。
- 筆數只數到上限 1 萬筆（`custody.logs.max-count`）：超過時 `total` 就是上限、`more` 是 `true`，`page` 最多到上限能分的頁數，更後面的資料要縮小範圍再查。兩種紀錄都一樣。
- 後台畫面預設帶最近 7 天；後端不另設預設區間。
- 呼叫紀錄每筆（列表與單筆）的 `signRequestId` 是這次呼叫寫下的簽名紀錄編號（`sr_…`）：簽出與被 HSM 拒絕的簽名呼叫有值；冪等重送沒有自己的簽名紀錄（簽名紀錄只記第一次的請求編號），是 `null`，它的說明寫「冪等重送 sr_…」；其他呼叫是 `null`。

### 匯出 CSV

- 欄位：呼叫紀錄是時間、客戶、API、說明、結果、HTTP 狀態、錯誤碼、耗時、來源 IP、請求編號、簽名紀錄編號（同 `signRequestId`，冪等重送與沒有簽名紀錄的呼叫留空）、客戶單號；操作紀錄是序號、時間、管理員、操作（中文）、對象、說明、來源 IP、結果。時間是台北時間。
- 每個儲存格一律加雙引號（內部的雙引號重複一次，換行留在引號內）；以 `=`、`+`、`-`、`@`、Tab、換行或 CR 開頭（前面有空白也算）的值前面加單引號，開在試算表裡不會被當成公式執行。
- UTF-8 加 BOM（Excel 才認得中文），換行用 CRLF，檔名是 `call-logs-<from>-<to>.csv` 或 `admin-logs-<from>-<to>.csv`，沒填的那一端寫 `all`。
- 筆數上限 10 萬筆（`custody.export.max-rows`），超過回 `400 EXPORT_TOO_LARGE`，要求縮小日期範圍或加上條件，這種被拒絕的匯出不留紀錄。
- 每次匯出在操作紀錄多一筆（`CALL_LOG_EXPORT`、`ADMIN_LOG_EXPORT`，說明是期間、客戶、API 或操作、筆數）。順序是：有上限的查詢 → 寫操作紀錄（真實筆數）→ 才把內容交出去；紀錄寫不進去就什麼都不給。匯出操作紀錄時，這一筆匯出紀錄不在檔案裡。

| 狀態 | 代碼 | 什麼時候 |
|---|---|---|
| 400 | `EXPORT_TOO_LARGE` | 符合條件的紀錄超過上限 |
| 400 | `KEYWORD_RANGE_TOO_WIDE` | 呼叫紀錄用關鍵字搜尋，但沒指定客戶、日期區間又超過 31 天 |
| 400 | `INVALID_REQUEST` | `result`、`errorCode`、`action`、`from`、`to` 不合法 |
| 404 | `CALL_LOG_NOT_FOUND` | 查無這個請求編號 |

## 郵件通知管理

十三種通知信的範本、啟用與否、收件人，以及寄送紀錄與寄測試信。查詢只要已登入；修改與寄測試信要帶 `X-Custody-Admin` 標頭。信存在 `mail_message`（主旨、內文、收件人是產生當下算好的結果）；開啟內建寄送（`CUSTODY_MAIL_SMTP_ENABLED`，預設關閉）時由後端寄出，規則見 `docs/design.md`「通知信怎麼送出去」。

| 端點 | 說明 |
|---|---|
| `GET /admin/mail-notifications` | `data` 是十三種信，每種有 `id`、`name`、`trigger`、`description`、`placeholders`（可代入的欄位）、`security`（安全相關的信，不能停用、一定寄給客戶技術聯絡人）、`subject`、`body`、`enabled`、`toInstitutionContact`、`recipients`、`lastSentAt`（最近一次產生，畫面寫「最近產生」）、`updatedAt`、`failedLast7Days`（最近 7 天寄送失敗的收件人數，寄信功能關閉時是 `null`）；`sendingEnabled` 是寄信功能是否開啟；`smtp` 是目前生效的寄信設定，寄信功能關閉時是 `null`：`host`、`port`、`security`（`starttls`、`tls`、`none`）、`username`（不認證時 `null`）、`from`、`certificate`（`system` 系統內建的 CA、`ca-file` 另加 CA 檔、`skip-verify` 不驗證、`none` 不加密），以及從寄送紀錄查的 `lastSentAt`、`lastFailedAt`、`lastError`。不含密碼，後台也不能修改這些設定（由部署設定決定） |
| `PATCH /admin/mail-notifications/{id}` | 要密碼：`password`。其餘只送要改的欄位：`subject`、`body`、`enabled`、`toInstitutionContact`、`recipients`。回改完的那一種信。寫一筆操作紀錄 `MAIL_NOTIFICATION_UPDATE`（更新郵件通知），說明的格式見表格下方；送來的內容和現有的一樣時不存、不寫操作紀錄，照樣回 200 與現有的那一種信（密碼照樣要驗） |
| `POST /admin/mail-notifications/{id}/restore-default` | 要密碼：`password`。主旨與內文還原成預設，啟用與否與收件人不動。回還原後的那一種信。同樣寫一筆操作紀錄；本來就是預設內容時不存、不寫 |
| `GET /admin/mail-deliveries` | 寄送紀錄：每封信的每個收件人一列，依產生時間新的在前。篩選 `type`（通知信的 `id`）、`status`（`pending`、`sent`、`failed`）、`from`、`to`（產生日期，台北時間，規則同紀錄查詢），分頁 `page`、`pageSize`（預設 20、最多 100）。每列有 `messageId`、`type`、`typeName`、`institutionId`、`subject`、`email`、`status`（多一種 `sending`：正在寄、還沒寫回結果）、`attempts`、`lastError`、`createdAt`、`nextAttemptAt`（還沒寄出時的下次嘗試時間）、`sentAt`、`failedAt`；`page` 有 `page`、`pageSize`、`total`。寄信功能關閉時只看得到開啟期間的紀錄 |
| `POST /admin/mail-deliveries/export` | 匯出寄送紀錄的 CSV：本文 `type`、`status`、`from`、`to`（同上）。規則同「匯出 CSV」（上限、公式防護、BOM 與 CRLF、先寫操作紀錄才交出內容）；欄位是產生時間、信件、客戶、主旨、收件人、狀態、嘗試次數、寄出時間、失敗時間、下次嘗試、最後錯誤，檔名 `mail-deliveries-<from>-<to>.csv`。操作紀錄 `MAIL_DELIVERY_EXPORT`（匯出通知信寄送紀錄），說明是期間、信件、狀態、筆數 |
| `POST /admin/mail-notifications/test` | 寄測試信：`email`。內容固定、不含客戶資料，當下直接寄出，不存進 `mail_message`、不進寄送紀錄。成功回 `email`。成功與失敗都寫一筆操作紀錄 `MAIL_TEST_SEND`（寄測試信），說明是收件信箱，失敗時加上原因。不再驗一次密碼，每位管理員每分鐘最多 5 封 |

- 安全相關的信（`security` 為 `true`：啟用完成、簽名地址變更、憑證更換、簽核鎖設定變更、API Key 撤銷、客戶停用與恢復、聯絡 Email 變更、待生效變更通知、變更未生效通知）不能停用、也不能拿掉客戶技術聯絡人：送 `enabled: false` 或 `toInstitutionContact: false` 回 `409 SECURITY_MAIL_REQUIRED`，在驗密碼之前擋下、不算猜測；主旨、內文與指定信箱照樣可以改。後端產生這幾種信時也不看這兩個設定，並在主旨前加事件標籤（例如 `[憑證更換] `）、內文最前面加事件摘要（事件、客戶、時間與這個事件的指紋或地址，最後一行分隔線，空一行再接範本內文）；標籤與摘要不是範本的欄位，`subject`、`body` 不含它們，改範本拿不掉。產生出來的信（`mail_message`、寄送紀錄的 `subject`）含標籤與摘要。
- `MAIL_NOTIFICATION_UPDATE` 的說明：第一行是改了哪幾項，以「；」分隔（`還原預設範本`、`啟用`／`停用`、`加入客戶技術聯絡人`／`移除客戶技術聯絡人`、`修改收件人`、`修改主旨`、`修改內文`）。有改收件人、主旨或內文時，之後每一項空一行，依序列出 `【收件人】`、`【主旨】`、`【內文】` 的改前與改後：收件人與主旨是 `改前：…`、`改後：…` 各一行（收件人以「、」分隔，沒有寫 `（無）`）；內文是 `改前：`、`改後：` 各自一行，下面接整段內文，每一行前面縮排兩個空白（內文裡自己寫的「改後：」不會跟標記混在一起）。只有開關類的變更時只有第一行。
- 主旨一行、最長 300 字；內文最長 10000 字；主旨與內文只能用該種信的 `placeholders` 列的欄位（`{{欄位}}`），用了別的欄位回 `400 INVALID_REQUEST`。收件人最多 20 個，不分大小寫去重。修改與還原預設都要再驗一次密碼（規則同其他「要密碼」的操作：沒帶回 `400 INVALID_REQUEST`，錯了回 `401 PASSWORD_INVALID`、寫一筆操作紀錄 `MAIL_NOTIFICATION_UPDATE`（結果 `failed`）並計入鎖定）；內容檢查在驗密碼之前，格式不對直接回 400、不算猜測。
- 產生一封信：客戶技術聯絡人（有勾選時，安全相關的信一定有）在前，聯絡 Email 改掉後還在冷卻期內的舊信箱（只有安全相關的信）其次，指定信箱在後，不分大小寫去重。該種信停用、或收件人是空的時**不產生**。每次產生更新「最近產生」（`lastSentAt`）。代入的值若有換行（例如停用原因），主旨裡換成空白。
- 事件觸發的信：客戶建立、啟用完成、簽名地址變更、憑證更換、API Key 撤銷（含重新產生啟用碼）、客戶停用與恢復（含客戶自助凍結）、聯絡 Email 變更（新舊信箱都寄）、待生效變更通知、變更未生效通知（待生效的變更取消或沒有生效時）。排程的信：憑證即將到期（到期前 30 天、7 天、當天各一封，停用與自助凍結的客戶不提醒，天數由設定 `custody.mail.cert-reminder-days` 調整）、呼叫異常（每個台北整點窗口，每家使用中的客戶：至少 15 次呼叫且 5xx 失敗率超過 10%，或回 401、403 被拒絕超過 10 次，次數由設定 `custody.mail.call-anomaly.denied-limit` 調整；規則與理由見 `docs/design.md`「呼叫異常怎麼判斷」）、HSM 連線異常（每分鐘健康檢查，連續 3 次失敗）、系統檢查異常（見下一節）。

| 狀態 | 代碼 | 什麼時候 |
|---|---|---|
| 400 | `EXPORT_TOO_LARGE` | 匯出的寄送紀錄超過上限 |
| 400 | `INVALID_REQUEST` | 主旨或內文空白、主旨超過一行或長度、用了不支援的欄位、收件人格式不對或超過 20 個；寄送紀錄（查詢與匯出）的 `type`、`status`、`from`、`to` 不合法；測試信的信箱空白或格式不對 |
| 404 | `NOT_FOUND` | 沒有這種通知信 |
| 409 | `MAIL_SENDING_DISABLED` | 寄信功能沒有開啟時寄測試信 |
| 409 | `SECURITY_MAIL_REQUIRED` | 停用安全相關的信，或拿掉它的客戶技術聯絡人 |
| 429 | `RATE_LIMITED` | 測試信超過每分鐘 5 封，附 `Retry-After` |
| 502 | `MAIL_SEND_FAILED` | 測試信沒有寄出，訊息帶 SMTP 的錯誤（例如連不上、認證失敗、收件人被拒） |

## 系統檢查

後端自己做每日系統檢查（項目、門檻與設定見 `deploy/README.md`「每日系統檢查」）：啟動時先跑完第一次才開始接請求，之後每 24 小時一次（設定 `custody.health.interval`），結果放在記憶體。這支 API 只回最近一次的結果，不會觸發檢查。

| 端點 | 說明 |
|---|---|
| `GET /admin/system-health` | 已登入就能讀；只讀、不寫操作紀錄，也不算一次活動（前端定時讀取，不能讓開著的頁面永遠不閒置登出）。回 `status`、`checkedAt`、`items`；另有 `mailDelivery`（通知信寄送狀態，見下面） |

```json
{
  "status": "warning",
  "checkedAt": "2026-11-13T00:00:03Z",
  "items": [
    { "key": "data-disk", "name": "資料磁碟", "level": "warning", "usedPercent": 83 },
    { "key": "client-ca-crl", "name": "撤銷清單", "level": "ok", "expiresAt": "2027-11-10T09:35:09Z", "daysLeft": 362 }
  ]
}
```

- `checkedAt`：最近一次檢查跑完的時間。
- `status`：`stale`（逾時：最近一次跑完超過 48 小時，項目照回；或服務啟動後還沒跑完第一次，這時 `checkedAt` 為 `null`、`items` 為空，平常不會看到，只有關掉排程或第一次檢查超過 60 秒還沒跑完時才會）；其他情況是所有項目中最嚴重的 `ok`、`warning`、`critical`。
- `items`：每一項有 `key`、`name`、`level`（`ok`、`warning`、`critical`），依項目再有 `expiresAt`（到期時間，UTC）與 `daysLeft`（剩幾天，向下取整，過期不到一天是 `-1`）、`usedPercent`（資料磁碟用量）、`offsetSeconds`（與校時伺服器的偏差，秒）或 `message`（說明，例如「檔案不存在」「讀不出到期日」「保存 24 個月，最舊資料 5 個月」）。`key` 是 `client-ca-crl`、`client-ca`、`server-ip`、`server-domain`、`admin-cert`（後台另用一張憑證時）、`data-disk`、`time-sync`、`call-log-retention`，沒設定的項目不出現。
- 後台登入後讀一次、之後每 10 分鐘讀一次，有警告、嚴重或逾時時在頁首顯示提示列，問題處理好之前不能關掉；全部正常不顯示。
- `mailDelivery`：通知信寄送狀態，寄信功能關閉時是 `null`。有 `level`（`ok`、`warning`、`critical`）、`pending`（還沒寄出的收件人數）、`oldestPendingAt`（最舊一封還沒寄出的信產生的時間）、`failedLast24h`（最近 24 小時寄送失敗的收件人數）、`overdue`（是否有信超過 5 分鐘還沒寄出，前端據此決定提示文字與連到寄送紀錄時預帶的狀態）。有信超過 5 分鐘還沒寄出、或最近 24 小時有寄送失敗是 `warning`，有信超過 1 小時還沒寄出是 `critical`。它是後端自己查資料庫算的，跟每日系統檢查分開：不放進 `items`、不算進 `status`，不受檢查時間與逾時影響，也不產生「系統檢查異常」信（SMTP 壞了，信本來就寄不出去）。頁首提示列另外多一行，連到「通知信寄送紀錄」頁籤。

「系統檢查異常」信（`system-health`）由每小時的排程產生：每一項這次的等級比上次記下的嚴重（`ok` < `warning` < `critical`）就產生一封，同一等級不重複；不論有沒有產生都記下這次的等級（`system_health_level`），降回正常後再變差會再產生一封。恢復不產生信。檢查逾時算一項，產生一封「逾時」。服務啟動後還沒跑完第一次檢查時不判斷；從啟動算起超過 48 小時還是沒有結果，同樣產生一封「逾時」，說明是「服務啟動後一直沒有跑完系統檢查（啟動時間：…）」。

## 給後台操作的開發者

高風險操作（變更地址、更換憑證、重新產生啟用碼、撤銷 API Key、停用客戶、恢復客戶、更新 IP 白名單、取消待生效的變更，簽核鎖的新增位址、移除位址、開啟或關閉，修改通知信與還原預設內容，以及改客戶的聯絡 Email）在**開業務交易之前**呼叫 `AdminGate.requirePassword(principal, 密碼, 操作代碼, 目標編號, 目標名稱)`；換驗證器與換救援信封再呼叫 `requireSecondFactor`（可傳 `SecondFactor(code, backupCode)`，備援碼通過就立刻作廢）。閘門驗錯時先在自己的交易裡提交計次與操作紀錄，再丟出錯誤，所以業務交易的回滾不會帶走它們。

## 初始密碼與環境變數

- `CUSTODY_ADMIN_INITIAL_PASSWORD`：第一次部署給的一次性初始密碼（要符合密碼規則），24 小時內有效。服務啟動時沒有 `admin` 就建立；帳號還沒綁定驗證器而初始密碼已過期，啟動時用同一個環境變數重新發放；已綁定的帳號不看它。綁定完成後請從部署設定拿掉。
- `CUSTODY_BACKUP_ADMIN_ENABLED`、`CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD`：備援管理員 `backup`（選用，`deploy/compose.backup-admin.yaml` 會設好）。開啟時初始密碼的規則跟 `admin` 相同；`CUSTODY_BACKUP_ADMIN_ENABLED` 不是 `true` 時，啟動就作廢已存在的 `backup` 的密碼、驗證器與救援信封，登入中的狀態一起登出，操作紀錄記一筆 `ADMIN_DISABLE`（停用管理員帳號）。作廢後重新開啟時，初始密碼跟作廢前最後發的那一組相同就不發放（日誌警告），要換一組。
- `CUSTODY_ADMIN_TOTP_KEY`：驗證器密鑰的加密鑰匙，Base64 的 32 bytes，沒設定服務不啟動。
- 本機用 `http` 開發時，把 `custody.admin.cookie-secure` 設為 `false`，否則瀏覽器不會送 cookie；傳法見 `README.zh-TW.md`「開發」。
