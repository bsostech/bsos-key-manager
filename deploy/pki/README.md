# 自建 CA 操作手冊

客戶端憑證與「用 IP 連」的伺服器憑證，正式環境建議由營運單位自有的 CA 發：

- 伺服器憑證與私鑰放成主機上的 `tls/server-ip.crt` 與 `tls-keys/server-ip.key`（SAN 列主機的 IP，私鑰不加密；權限與指令見「手動操作」最後的放檔步驟）。
- 客戶端憑證的 CA 與它的撤銷清單照「只信任行內或客戶的 CA」放進 `extra/`，用 `pki.sh self-ca off` 與 `pki.sh push` 整理並放上主機，不用 `init`。

沒有可用的 CA 時，可以用 easy-rsa 自己建 CA 來發，就是這份手冊其餘的做法。`pki.sh` 把下面的手動步驟串起來；腳本不能用時，照這份手冊一步一步做。

## 前提

- 發證用的機器（不是跑服務的那一台）安裝 easy-rsa 3.2 以上：Ubuntu `apt install easy-rsa`、RHEL `dnf install easy-rsa`（EPEL）、macOS `brew install easy-rsa`。easy-rsa 是 GPLv2，不放進 repo，`pki.sh` 只以指令呼叫它。
- CA 資料夾預設 `~/hsm-pki`（環境變數 `HSM_PKI_DIR` 可改），裡面有 CA 私鑰與發證清單（`index.txt`），**不進 repo、不放主機**。
- CA 名稱預設是 `BSOS Key Manager client-ca`、`BSOS Key Manager server-ca`，環境變數 `HSM_PKI_CA_NAME` 可改前半段（例如填你們公司或服務的名稱）。名稱寫進 CA 憑證，管理員與客戶匯入、檢視憑證時會看到；建立後不能改，要改只能整套 CA 重建、所有憑證重發。
- 會改東西的指令（`status`、`push --out` 以外）先列出要做什麼、做完要接著做什麼，輸入 `yes` 才執行；腳本自動呼叫時設 `HSM_PKI_YES=1` 略過。
- CA 私鑰以密碼加密。私鑰檔備份兩份分地保存，私鑰檔與密碼分兩人保管。
- 每次操作 `pki.sh` 會在 `~/hsm-pki/audit.log` 記一行（時間、執行的帳號、動作、序號、指紋）；你們內部對這類操作另有申請或登記的規定時，照自己的規定做。

## 兩個 CA

| CA | 發什麼 | 效期 | 誰信任它 |
|---|---|---|---|
| `client-ca` | 客戶的客戶端憑證（EKU `clientAuth`） | CA 1825 天、客戶端憑證 365 天、撤銷清單 365 天 | 閘道（`client-ca.pem`） |
| `server-ca` | 用 IP 連時的伺服器憑證 `server-ip`（EKU `serverAuth`，SAN 列主機的 IP 與 DNS 名稱） | CA 1825 天、伺服器憑證 730 天 | 管理員電腦與客戶程式（要匯入 `server-ca` 的 CA 憑證） |

用網域連時的伺服器憑證由 Let's Encrypt 或你自己的 CA 發，不經過 `pki.sh`（見 `deploy/README.md`「用網域連」）。演算法一律 ECDSA P-256；客戶交 RSA 2048 以上的 CSR 也收。

### 效期

上表是預設值。兩個 CA 各自用環境變數改，不設就是預設；確認畫面與 `pki.sh` 的用法說明照實際的值顯示。

| 環境變數 | 預設（天） | 什麼時候用到 |
|---|---|---|
| `HSM_PKI_CLIENT_CA_DAYS` | 1825 | `init` 建 `client-ca` |
| `HSM_PKI_CLIENT_CERT_DAYS` | 365 | `issue-client` |
| `HSM_PKI_CLIENT_CRL_DAYS` | 365 | `init`、`revoke`、`crl` 產生撤銷清單 |
| `HSM_PKI_SERVER_CA_DAYS` | 1825 | `init` 建 `server-ca` |
| `HSM_PKI_SERVER_CERT_DAYS` | 730 | `issue-server-ip` |

值要是 1 到 999999 的整數，不是就拒絕執行。CA 的效期只在 `init` 時寫進 CA 憑證，之後改變數不影響已經建好的 CA。每次執行都要帶同樣的值（例如寫進自己的 shell 設定），不然下次發證或重簽撤銷清單又回到預設。`server-ca` 的撤銷清單沒有放上主機、沒有地方用，所以沒有變數。

## 指令

下面的 `hsm-vm` 是 `~/.ssh/config` 裡給主機取的名稱，換成你自己的。

```bash
deploy/pki/pki.sh init                          # 第一次：建立兩個 CA（會要求輸入 CA 私鑰密碼）
deploy/pki/pki.sh issue-server-ip 203.0.113.10  # 發主機的伺服器憑證；換 IP 或到期前重發也用這個
deploy/pki/pki.sh issue-server-ip 203.0.113.10 10.0.0.5 hsm.bank.internal   # 可以填好幾個 IP 與 DNS 名稱，全部寫進 SAN，第一個也當 CN
deploy/pki/pki.sh issue-client client-a.csr client-a   # 用客戶交來的 CSR 發證，印出後台要登記的指紋與到期日
deploy/pki/pki.sh revoke client-a hsm-vm        # 撤銷、重產撤銷清單、放上主機並 reload，一次做完
deploy/pki/pki.sh crl                           # 撤銷清單每年重簽一次
deploy/pki/pki.sh status                        # 發過的憑證、到期日、撤銷清單下次更新
deploy/pki/pki.sh push hsm-vm                   # 放上主機並 reload 閘道（撤銷、重簽、發伺服器憑證之後都要做）
deploy/pki/pki.sh push --out ./to-operator          # 只整理檔案，交給有主機權限的維運人員放（自己沒有主機權限時）
deploy/pki/pki.sh self-ca off                   # 信任清單不放自建 client-ca，只放 extra/ 的 CA（見下面「只信任行內或客戶的 CA」）
```

`issue-server-ip` 的位址：IPv4 每段 0 到 255；IPv6 用十六進位的寫法（例如 `2001:db8::1`），連線網址要加方括號（`https://[2001:db8::1]`）；其他當 DNS 名稱，只有數字與點的（例如 `10.0.0`）不收。先發新的，發成了才把舊的改存 `expired/`；位址不合或 CA 私鑰密碼打錯時，原本的 `server-ip` 不動。

`push <主機>`（以及 `revoke <名稱> <主機>`）先讀主機上 `/opt/hsm/deploy/.env` 的 `HSM_CONFIG`，把檔案放進那個資料夾底下的 `tls/`、`tls-keys/`；`.env` 沒填 `HSM_CONFIG` 時跟 compose 一樣用 `/opt/hsm/config`。部署資料夾不在 `/opt/hsm/deploy` 時用環境變數 `HSM_DEPLOY_DIR` 指定。確認畫面會列出實際的路徑。`.env` 在主機上以 root 載入，它、它實際所在的資料夾與部署資料夾，擁有者都要是 root、群組與其他人不能寫（群組是 root 或維運人員的群組都可以）；不符合就不載入，印出修正的指令。主機上的 `sudo` 要不必輸入密碼；要密碼（或讀不到 `.env`、`.env` 的權限不符、ssh 連不上）時在改任何東西之前就停，`revoke <名稱> <主機>` 也不會先在本機撤銷。`.env` 的 `HSM_ADMIN_CERT` 不是 `server-ip` 時，也先檢查主機上那張後台憑證（`deploy/README.md`「後台另用一張憑證」）：`push` 遇到檔案不在、閘道讀不到、不成對時在改任何東西之前就停，只是過期或還沒生效時警告、照常推送；`revoke <名稱> <主機>` 一律只警告、照常撤銷。

放好之後照 `.env` 的 `HSM_COMPOSE` 進閘道容器，`nginx -t` 通過才 reload，再比對閘道容器裡讀到的 `client-ca.crl` 跟剛放上的是不是同一份。結束碼：

| 結束碼 | 情況 |
|---|---|
| 0 | 閘道已 reload，讀到的撤銷清單跟剛放上的相同。或主機上還沒有 `.env`（還沒部署）：檔案放在預設位置 `/opt/hsm/config`，不 reload、不比對，印出原因，閘道第一次啟動時讀到 |
| 2 | 有 `.env`，但閘道沒有在執行（compose 列不出 `gateway` 容器）：檔案已放好，閘道啟動時讀到。改了 `HSM_CONFIG`、第一次啟動之前 push 就是這個情況 |
| 1 | 失敗，不印「已放上」：照 `HSM_COMPOSE` 跑不了 compose（`HSM_COMPOSE` 填錯、compose 檔有問題）或進不了 `gateway` 容器；`nginx -t` 沒過（已把換掉的檔案換回 `.bak` 的那一份，閘道照舊用已經載入的那一份）；閘道讀到的撤銷清單跟剛放上的不同（多半是改了 `.env` 的 `HSM_CONFIG` 之後閘道沒有重建，還掛著舊的資料夾，`compose up -d` 重建後再 push 一次） |

不管結果如何，只要動到主機就在 `audit.log` 記一筆（含結果與撤銷清單的 SHA-256；`extra/` 有略過的檔案時加上 `skipped=` 與檔名，`push --out` 也是）；主機上舊私鑰的備份 `server-ip.key.bak` 都用覆寫刪除，不留在主機上。

`issue-client` 會先檢查 CSR：簽名正確、金鑰是 EC P-256 或 RSA 2048 以上、沒有要求 CA 權限。客戶自己產生私鑰，私鑰不經營運單位的手；測試程式（`tools/example-client/`）用的私鑰自己產生。

## 撤銷要做兩件事

1. `pki.sh revoke <名稱> <主機>`：閘道 reload 之後的新連線就擋下這張憑證，客戶收到 `403 CLIENT_CERT_MISMATCH`。reload 之前已經連上、還沒關掉的連線由舊的 worker 照舊的撤銷清單處理，連線關掉、重新連線時才被擋。
2. 後台「更換憑證」登記新指紋：冷卻期（預設 24 小時）過後後端只認新指紋，舊憑證在後端也失效（第二道防線）；冷卻期內靠第 1 步的撤銷擋下舊憑證。

## 撤銷清單過期等於全部斷線

撤銷清單過期時，nginx 會拒絕 `client-ca` 發的**所有**憑證。撤銷清單有效 1 年：

- 每年重簽一次（`pki.sh crl`、`pki.sh push`），在行事曆設提醒。
- 後端的每日系統檢查在到期前 30 天開始警告（`deploy/README.md`「每日系統檢查」）。
- `pki.sh status` 與 `pki.sh push` 都會印出下次更新日。

## 手動操作（不用 pki.sh）

以 `client-ca` 為例，`server-ca` 換資料夾與設定檔即可。`E` 代表：

```bash
E="easyrsa --pki=$HOME/hsm-pki/client-ca --vars=deploy/pki/client-ca/vars"
```

| 動作 | 指令 |
|---|---|
| 建 CA | `$E init-pki`、`$E --req-cn="BSOS Key Manager client-ca" build-ca`（名稱可換成自己的）、`$E gen-crl` |
| 檢查 CSR | `openssl req -in x.csr -noout -verify -text`：看簽名 OK、金鑰類型與長度、沒有 `CA:TRUE` |
| 發客戶端憑證 | `$E import-req x.csr client-a`、`$E sign-req client client-a` |
| 要登記的指紋 | `openssl x509 -in ~/hsm-pki/client-ca/issued/client-a.crt -noout -fingerprint -sha256`，去掉冒號 |
| 發伺服器憑證 | （server-ca）`$E --nopass --req-cn=<IP> --san=IP:<IP> build-server-full server-ip`，多個位址寫成 `--san=IP:<IP>,IP:<IP2>,DNS:<名稱>`；重發前把舊的 `issued/server-ip.crt` 改名搬到 `expired/`，並刪掉 `reqs/server-ip.req`、`private/server-ip.key` 與 `inline/`、`inline/private/` 底下的 `server-ip.inline`（`$E expire` 只能存一份，第二次重發會撞名） |
| 撤銷 | `$E revoke client-a keyCompromise`、`$E gen-crl` |
| 重簽撤銷清單 | `$E gen-crl` |
| 查撤銷清單到期 | `openssl crl -in ~/hsm-pki/client-ca/crl.pem -noout -nextupdate` |

效期跟 `pki.sh` 的環境變數不同：手動操作照 `client-ca/vars`、`server-ca/vars` 的預設，要改就加 `--days=<天數>`。

放上主機（固定檔名，閘道設定不用改）。位置是主機設定資料夾底下，也就是 `/opt/hsm/deploy/.env` 的 `HSM_CONFIG`（預設 `/opt/hsm/config`），下面的指令用預設值：

| 來源 | 主機上的位置（設定資料夾底下） | 權限 |
|---|---|---|
| `client-ca/ca.crt` | `tls/client-ca.pem` | 644 |
| `client-ca/crl.pem` | `tls/client-ca.crl` | 644 |
| `server-ca/issued/server-ip.crt` | `tls/server-ip.crt` | 644 |
| `server-ca/private/server-ip.key` | `tls-keys/server-ip.key` | 600，擁有者 uid 101（閘道容器的使用者） |

先把檔案整理成主機用的檔名：照上表複製並改名，或用 `deploy/pki/pki.sh push --out <資料夾>`，它會照上表改名、分成 `tls/`、`tls-keys/` 兩個子資料夾，並把客戶自帶的 CA 與撤銷清單併進去。`--out` 的 `tls-keys/` 裡有伺服器憑證的私鑰 `server-ip.key`，放上主機後把整個資料夾刪掉。下面以換 CA 憑證與撤銷清單為例，在 `<資料夾>/tls` 裡：

```bash
scp client-ca.pem client-ca.crl hsm-vm:
ssh hsm-vm
cd /opt/hsm/config/tls                              # 改過 HSM_CONFIG 的換成 <HSM_CONFIG>/tls
sudo cp -p client-ca.pem client-ca.pem.bak; sudo cp -p client-ca.crl client-ca.crl.bak   # 留一份舊的，出錯可以換回
sudo install -m 644 ~/client-ca.crl client-ca.crl
sudo install -m 644 ~/client-ca.pem client-ca.pem
# 換伺服器憑證時：sudo install -m 644 ~/server-ip.crt server-ip.crt; sudo install -m 600 -o 101 -g 101 ~/server-ip.key ../tls-keys/server-ip.key
cd /opt/hsm/deploy                                  # 放 compose 檔與 .env 的資料夾；Podman 把下面的 docker compose 換成 podman compose
sudo docker compose exec gateway nginx -t           # 設定與檔案都正確才 reload
sudo docker compose exec gateway nginx -s reload
openssl crl -in /opt/hsm/config/tls/client-ca.crl -noout -nextupdate
sudo docker compose exec -T gateway cat /etc/nginx/tls/client-ca.crl | sha256sum; sha256sum ~/client-ca.crl   # 兩個要相同，不同就是閘道掛的不是這個資料夾
```

## 客戶自帶憑證

客戶若用自己 CA 發的憑證：把對方的 CA 憑證放 `~/hsm-pki/extra/<名稱>.pem`、對方的撤銷清單放 `~/hsm-pki/extra/<名稱>.crl`，`pki.sh push` 檢查合格才併進信任清單與撤銷清單。後台照樣登記那張憑證的指紋，安全靠後端比對指紋。對方的撤銷清單要定期取得更新，過期時只影響那個 CA 發的憑證。

`push` 每次都逐一檢查 `extra/`：

- 每個 `.pem` 剛好一張 CA 憑證（`CA:TRUE`）；每個 `.pem` 都有同名的 `.crl`（例如 `bank.pem` 配 `bank.crl`），裡面剛好一份撤銷清單、由那張 CA 簽、還沒過期；沒有對不上 `.pem` 的 `.crl`。閘道對沒有撤銷清單、或撤銷清單過期的 CA，會擋下它發的所有憑證。
- 一個 `.pem` 只收一張：根 CA 加中繼 CA 的，分成兩組檔案（例如 `bank-root.pem`／`bank-root.crl`、`bank-issuing.pem`／`bank-issuing.crl`）。閘道對鏈上的每個 CA 都要撤銷清單，一張配一份才檢查得出缺了哪一份。
- 沒有照這樣放、但閘道收得下的（例如根 CA 與中繼 CA 放在同一個 `.pem`，在 `extra/` 裡找得到它們簽、還沒過期的撤銷清單）：照舊放進信任清單，並警告要拆開。
- 閘道本來就會擋的（沒有撤銷清單、過期、不是那張 CA 簽的），以及讀不出來或不是 CA 憑證的：不放進信任清單，其他照推，一家客戶的撤銷清單過期不會擋住別家的撤銷。這些 CA 發的憑證連不進來；略過的是根 CA 時，它往下的中繼 CA 發的也一樣。
- 兩種情況都在確認畫面與執行結果寫出是哪一個檔、什麼原因。`self-ca off` 時改成有任何不合格就拒絕推送（見下一節）。

**加入前要有人核准**：多信任一個 CA，就多一個發得出進得了閘道的憑證的單位。加入前由營運單位指定的人核准（例如資安負責人）；核准人不能是動手的那位維運人員，也不能是後台管理員（持有 `admin` 或 `backup` 帳號的人），否則管理員可以自己核准 CA、再把那個 CA 發的憑證登記給客戶。營運單位裡找不到這樣的人時，這道核准就不成立，請在核准紀錄寫明，加入外部 CA 只剩冷卻期與通知信這一層把關（見 `docs/design.md`「信任模型與殘餘風險」）。

核准紀錄寫明客戶，以及檔案裡**每一張** CA 憑證的主體與 SHA-256 指紋。客戶給的檔案常常是根 CA 加中繼 CA，`openssl x509` 只會讀第一張，所以逐張算：

```bash
awk '/-----BEGIN [A-Z0-9 ]*CERTIFICATE-----/{c=""} {c=c $0 "\n"} /-----END [A-Z0-9 ]*CERTIFICATE-----/{cmd="openssl x509 -noout -subject -fingerprint -sha256"; printf "%s", c | cmd; close(cmd)}' <檔案>
grep -c -- '-----BEGIN' <檔案>
```

`<檔案>` 換成 `~/hsm-pki/extra/<名稱>.pem`。第一行每一張印一組 `subject=` 與 `sha256 Fingerprint=`；標頭不是 `CERTIFICATE` 的 CA（例如 `TRUSTED CERTIFICATE`）閘道一樣會信任，所以也要列出來。第二行是檔案裡 `-----BEGIN` 區塊的數目，要跟第一行印出的組數相同。數目對不上，或出現 `Could not find or decode` 之類的錯誤，表示檔案裡有列不出來的內容，查清楚之前不要放進去。

主機上 `client-ca.pem` 的每次異動都記在稽核紀錄，標籤 `hsm-config`（`sudo ausearch -k hsm-config`）。`pki.sh push` 每次都會重寫 `client-ca.pem`（本服務的 client-ca 加上 `extra/` 裡的 CA；`self-ca off` 時只有 `extra/` 裡的），所以 push 留下的異動是正常的；定期對照時，在主機上用上面的兩行指令列出 `/opt/hsm/config/tls/client-ca.pem` 裡每一張 CA 的指紋並核對張數，除了本服務自己的 client-ca，每一張都要對得上一筆核准紀錄。見 `deploy/README.md`「主機上的稽核」。

**不收自簽憑證**：閘道對每個信任的 CA 都要求撤銷清單，自簽憑證沒有 CA 能替它發撤銷清單，放進信任清單也會被擋（`FAILED:unable to get certificate CRL`）。客戶要用自己的憑證，就要用他們自己的 CA 發，並提供那個 CA 的撤銷清單。

## 只信任行內或客戶的 CA

銀行要求閘道只信任行內 CA（或客戶自己的 CA）時，把那些 CA 照上一節放進 `extra/`，再設定不信任自建的 client-ca：

```bash
deploy/pki/pki.sh self-ca off     # 設定存在 CA 資料夾（~/hsm-pki/self-ca-off），之後每次 push 都照它，不用每次帶參數
deploy/pki/pki.sh push hsm-vm     # 放上去才生效
deploy/pki/pki.sh self-ca on      # 改回信任自建 client-ca
```

設定只對這一個 CA 資料夾有效：資料夾另外複製一份（換電腦、備份還原）時，`self-ca-off` 這個檔要跟著帶過去，不然那一份 push 出去又會信任自建的 client-ca。

設定之後：

- `push` 的信任清單 `client-ca.pem` 只有 `extra/*.pem`，撤銷清單 `client-ca.crl` 只有 `extra/*.crl`，不再需要自建的 client-ca（沒跑過 `init` 也能 push）。自建 client-ca 發的憑證都連不進來。
- `push` 對 `extra/` 的檢查跟上一節相同，但有任何一個不合格就拒絕執行、主機不動，也至少要有一個 `.pem`：信任清單全靠 `extra/`，不能少推一個。
- `issue-client`、`revoke`、`crl` 拒絕執行並說明原因：客戶端憑證由 `extra/` 的 CA 發，撤銷也由那個 CA 做，拿到新的撤銷清單放進 `extra/` 再 `push`。
- `init` 只建 `server-ca`；`server-ip` 的伺服器憑證可以照常由 `server-ca` 發。伺服器憑證也由自有的 CA 發時不用 `init`，自己放好 `server-ip.crt` 與 `server-ip.key` 即可：沒有 `server-ca` 發的 `server-ip` 時，`push` 不會帶伺服器憑證，不會蓋掉放好的那一份。
- 確認畫面與 `status` 列出 `extra/` 每一份撤銷清單的下次更新。它們由對方 CA 簽，到期前要向對方拿新的。

改回 `self-ca on` 時要注意：自建 client-ca 以前發的、沒撤銷也還沒過期的憑證，push 之後又連得進來，不該再用的先 `revoke`。停用期間不能跑 `crl`，自建的撤銷清單可能快過期或已經過期，先 `crl` 重簽再 `push`。

## 測試

`deploy/pki/test.sh`（pki.sh 的離線測試）在暫存資料夾建 CA 跑一遍，只要 easy-rsa 3.2 以上與 openssl，不連主機、不用 ssh。範圍是在發證用的機器上做的事：效期設定、發伺服器憑證、整理信任清單（含 `extra/` 與 `self-ca`），以及後台憑證的檢查（`host/check-admin-cert.sh`，`push`、`revoke` 的部分用假的 ssh）。全部通過回 0，失敗的項目印 `FAIL`。

```bash
deploy/pki/test.sh
```

CI（`.github/workflows/ci.yml` 的 `pki` job）會跑它：Ubuntu 的 apt 只有 easy-rsa 3.1，所以 CI 從 easy-rsa 官方的 GitHub release 下載固定版本，核對 SHA-256 才用；換版本時 `EASYRSA_VERSION` 與 `EASYRSA_SHA256` 一起改。真的放上主機的部分（`push <主機>`、`revoke <名稱> <主機>`）不在範圍內，只有「`.env` 的權限不符就停」由 `deploy/host/test-setup.sh` 測，其他要在測試主機上照上面「指令」那一節試。
