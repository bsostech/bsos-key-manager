# 部署

BSOS Key Manager 用 compose 起四個容器（用 Let's Encrypt 時多一個），Docker 與 Podman 都能跑。拿到這個資料夾的 compose 檔、備好憑證與祕密，一個 `docker compose up -d` 就照順序啟動；排程在容器與後端裡，不靠主機的 systemd 或 cron。

部署不綁任何雲端或機房。服務跑起來之後不呼叫任何雲端的 API，但有幾個地方要連外：

| 什麼時候 | 連到哪裡 | 連不到時 |
|---|---|---|
| 第一次啟動、換版本 | Docker Hub：閘道（nginx）與資料庫（PostgreSQL）的映像檔 | 改從內部的映像檔倉庫或鏡像站拉（設定 Docker／Podman 的 registry mirror），或在能連外的電腦存成檔案帶進去（見「離線主機」） |
| 從原始碼建映像檔 | Docker Hub（基底映像檔）、Maven Central、npm registry、Ubuntu 與 Debian 的套件庫 | 用內部的鏡像站，或在能連外的電腦建好再推到內部的倉庫 |
| 用網域連、憑證用 Let's Encrypt | Docker Hub（certbot 映像檔）、Let's Encrypt；Let's Encrypt 也要從外面連得到 80 埠 | 只用 IP 連，或用自有 CA 發的網域憑證 |
| 校時 | 環境裡的 NTP | 指向內部的 NTP |
| 每日系統檢查看校時（填了 `HSM_NTP_SERVER`） | 那台校時伺服器（後端連出，UDP 123） | 系統檢查的「校時」一項為嚴重 |
| 開啟寄出通知信（見「9. 寄出通知信」） | 營運單位的 SMTP 伺服器（後端連出） | 信寄不出去，後台頁首提示「通知信寄送」異常，24 小時內恢復的信會補寄 |

所以內網的環境可以部署：只用 IP 連，映像檔由內部的來源提供。只用 IP 連、沒開寄出通知信、沒填 `HSM_NTP_SERVER` 時，後端與資料庫都不連外。

這份文件的順序：

1. **本機跑一次**：先在自己的電腦把整套跑起來看看。
2. **用容器跑起來**：正式環境要備好什麼、怎麼啟動、接 HSM、管理員第一次登入、升級。只假設有一個能跑容器的環境。
3. **主機的要求**：容器管不到、要由你的環境做到的事（儲存、防火牆、校時、稽核），每一項附一台 Linux 主機的參考做法。
4. **日常維運**：排程、每日系統檢查、備份、日誌、每月重建映像檔。
5. **依環境調整的地方**：哪些環節可以換成自己環境裡現成的。
6. **參考**：架構、檔案與祕密、閘道、資料庫稽核。

## 本機跑一次

需要 Docker 與 Docker Compose v2（`docker compose`；OrbStack 也可以）、easy-rsa 3.2 以上、openssl、python3、curl。腳本都用 bash 寫，zsh 直接執行即可。

用 Podman（root）的話，先 `export HSM_CLI=podman HSM_COMPOSE="podman compose"`，下面的指令照打；Compose 的準備見「1. 需要什麼」。`compose.sh` 遇到 `--build` 會先用 `build.sh` 以 `podman build` 建映像檔。

```bash
deploy/local/setup.sh        # 產生本機用的 CA、伺服器與客戶端憑證、祕密，放在 deploy/local/.state/（不進版控）

deploy/local/compose.sh up -d --build           # 從原始碼建映像檔，再依序啟動：資料庫、migration、後端、閘道
deploy/local/seed-test-client.sh                # 直接在資料庫建測試客戶（本機沒有 HSM，後台新增客戶會回 503；要接 SoftHSM 見下面的「本機接 SoftHSM」）
```

`compose.sh` 只是帶上 `.state/env` 的 `docker compose`，兩種連法都開，並疊上 `compose.build.yaml`（從原始碼建映像檔）與 `local/compose.mailpit.yaml`（後端開啟寄出通知信，寄到收信用的 Mailpit，在 `http://127.0.0.1:8025` 看信）。要在本機寄到真正的 SMTP 伺服器（例如測試 Gmail），照「9. 寄出通知信」準備密碼檔，再把 `HSM_MAIL_SMTP_*` 寫進 `deploy/local/.state/mail.env`（`setup.sh` 不會覆寫它）：有這個檔時 `compose.sh` 改疊正式的 `compose.mail.yaml`，刪掉就回到 Mailpit。本機的埠：客戶 API `https://127.0.0.1:10443`，後台 `https://127.0.0.1:18443`；用網域連時 `sign-api.localhost`、`sign-admin.localhost` 走 10443。伺服器憑證由本機產生的 CA 發，瀏覽器會警告，`curl` 要加 `--cacert deploy/local/.state/server-ca.pem`。

```bash
S=${HSM_LOCAL_STATE:-deploy/local/.state}     # 第二套的埠照它 env 裡的 HSM_API_PORT
curl --cacert $S/server-ca.pem --cert $S/clients/test-client.crt --key $S/clients/test-client.key \
  -H "X-API-Key: $(cat $S/clients/test-client.apikey)" https://127.0.0.1:10443/v1/ping
```

閘道驗證（48 項，包含撤銷、過期、SNI 與 Host、限速、後台登記的到期日不擋有效憑證）：先撤銷 `revoked-test` 再跑。

```bash
S=${HSM_LOCAL_STATE:-deploy/local/.state}
HSM_PKI_DIR=$S/pki deploy/pki/pki.sh revoke revoked-test
HSM_PKI_DIR=$S/pki deploy/pki/pki.sh push --out $S/config
chmod 644 $S/config/tls/* $S/config/tls-keys/*
deploy/local/compose.sh exec gateway nginx -s reload    # reload 後等 1 秒再打，舊的 worker 還在收尾
```

`nginx -T`（印出完整設定）會連共用祕密一起印出來，檢查設定用 `nginx -t`。

```bash
deploy/local/verify.sh
```

### 本機接 SoftHSM（簽得出名、變得了地址）

上面的做法沒有 HSM，簽名、新增客戶、變更地址都回 503。要在本機做這些事，改接 SoftHSM2（軟體的 PKCS#11，`Pkcs11HsmClientTest` 測的就是它）。後端程式不變，只換 PKCS#11 函式庫，做法跟接 Luna 的 `compose.luna.yaml` 一樣；SoftHSM 只在 `deploy/local/` 用，正式的映像檔裡沒有。要 Docker Compose 2.24 以上（`compose.softhsm.yaml` 用了 `!reset`）。

```bash
deploy/local/setup.sh
deploy/local/softhsm.sh                  # 從原始碼建後端映像檔再疊上 SoftHSM、產生 PIN、第一次時建 token（資料在 .state/data/softhsm）
export HSM_LOCAL_SOFTHSM=1               # compose.sh 與 seed-test-client.sh 看這個開關
deploy/local/compose.sh up -d --build    # 後端用 softhsm.sh 建好的映像檔，其他照常從原始碼建
deploy/local/seed-test-client.sh         # 多做一件事：在 SoftHSM 產生金鑰，給測試客戶一個使用中的地址
```

接上之後，後台的新增客戶、變更地址、登記簽核鎖都照正式的流程做。改了後端的程式要再跑一次 `softhsm.sh`：開關打開時 `--build` 不會重建後端用的映像檔，免得建出沒有 SoftHSM 的（Podman 上 `build.sh` 會照樣重建一般的後端映像檔，不影響）。要從頭來，資料庫與 SoftHSM 一定要一起清：只清 SoftHSM，資料庫裡的地址會指到已經不在的金鑰，簽不出名；只清資料庫，SoftHSM 裡的舊金鑰還在，新增的客戶會沿用同代號的舊金鑰（見第 7 步「接 Luna HSM」）。

```bash
export HSM_LOCAL_SOFTHSM=1                                                  # 新開的終端機也要先打開開關
deploy/local/compose.sh down
rm -rf deploy/local/.state/data/postgres deploy/local/.state/data/softhsm   # Linux 上檔案可能屬於容器的使用者，要加 sudo
deploy/local/softhsm.sh                                                     # 建一顆空的 HSM
deploy/local/compose.sh up -d --build
deploy/local/seed-test-client.sh
```

### 同一台電腦起第二套

例如給自動化測試一套獨立、每次從乾淨狀態開始的，跟開發用的那套同時跑。兩套要分開的有四樣：狀態資料夾、容器網段、對外的埠、compose 專案名稱。映像檔標籤（`HSM_VERSION`，預設 `local`）兩套從同一份原始碼建就可以共用；要跑不同版本時才分開，不然一套的建置會蓋掉另一套用的映像檔。

```bash
export HSM_LOCAL_STATE=~/km-e2e          # 狀態資料夾：憑證、祕密、資料庫、SoftHSM 都在這裡；之後每支 deploy/local/ 的腳本都看它
HSM_NET_PREFIX=172.31 HSM_API_PORT=20443 HSM_ADMIN_PORT=28443 HSM_ACME_PORT=8081 HSM_MAILPIT_PORT=8026 \
  COMPOSE_PROJECT_NAME=km-e2e deploy/local/setup.sh    # 要跑不同版本的再加 HSM_VERSION=<標籤>
```

`setup.sh` 把這些值寫進狀態資料夾的 `env`，之後 `compose.sh`、`softhsm.sh`、`seed-test-client.sh`、`verify.sh` 只要 `HSM_LOCAL_STATE` 就好，用法跟上面一樣（撤銷 `revoked-test`、`curl` 的範例也看 `HSM_LOCAL_STATE`，埠換成這套的）；重跑 `setup.sh` 也沿用，不必再帶一次。

- `HSM_NET_PREFIX` 是容器網段的前兩段，兩個網段是 `<前綴>.0.0/24`、`.2.0/24`，預設 `172.30`。兩套的網段重疊時，Docker 建網路會直接失敗。用 `172.16` 到 `172.31` 之間的前綴，本機後台的來源名單不用改；`setup.sh` 也會把換過的網段加進名單。
- 資料庫的允許來源（`postgres/pg_hba.conf`）跟著網段換：`setup.sh` 產生一份換過前綴的放在狀態資料夾，`HSM_PG_HBA` 指過去，仍然只准後端與 migration 兩個容器的 IP。
- `HSM_ACME_PORT` 是網域版給 Let's Encrypt 用的 80 埠，本機不會真的申請憑證，換掉不影響功能；`HSM_MAILPIT_PORT` 是 Mailpit 看信的埠。
- 兩套各有自己的 SoftHSM token，金鑰代號不會互相沿用。接同一個 Luna 分割區時，`HSM_KEY_LABEL_PREFIX` 一定要不同（見第 7 步）。
- 不要的時候：`deploy/local/compose.sh down`，再刪掉狀態資料夾（Linux 上要加 sudo）。

## 用容器跑起來

指令以 Linux、root 身分為例；路徑用預設的 `/opt/hsm`，要放別處就改 `.env` 裡的三個資料夾設定，下面的指令跟著換。

### 1. 需要什麼

- **容器執行環境**：Docker Engine 加 Docker Compose v2，或 Podman 加 Docker Compose v2。Podman 要以 root 執行（原因見「參考」的「主機上的注意事項」）。
  - Podman 用 `podman compose` 下指令，背後交給 Docker Compose（Podman 兩個都裝時優先用它），透過 Podman 的 API 操作容器，所以要開 `podman.socket`。RHEL 從 Docker 的套件庫只裝 Compose 這一個外掛，不裝 Docker Engine：`dnf config-manager --add-repo https://download.docker.com/linux/rhel/docker-ce.repo`、`dnf install docker-compose-plugin`，再 `systemctl enable --now podman.socket`（`host/install.sh` 也會開）。
  - 不用 `podman-compose`（EPEL 的那個）：它只等 migration 結束、不看成敗，migration 失敗時後端照樣啟動，也不支援這裡用到的幾個 compose 寫法。
- **這個 repo**：clone 到要跑服務的機器上，例如 `/opt/hsm/src`，再把它的 `deploy/` 用符號連結接到 `/opt/hsm/deploy`（`ln -s src/deploy /opt/hsm/deploy`）。repo 要由 root 擁有、群組與其他人不能寫（用 root 或 `sudo` clone，之後也用 `sudo` 更新）：裡面的腳本、compose 檔與 `.env` 都以 root 執行或載入，能改它們就等於有主機的 root 權限。下面的指令與參考腳本都用 `/opt/hsm/deploy` 這個位置。compose 檔會掛載同一層的 `gateway/`、`postgres/`、`certbot/`。
- **一個映像檔**：後端，含後台頁面；migration 也用它跑（`migrate` 指令）。目前沒有公開發布的映像檔，兩種做法擇一：
  - **從原始碼建**（預設的做法）：`.env` 的 `COMPOSE_FILE` 加上 `compose.build.yaml`、`HSM_SRC` 填 repo 的絕對路徑，啟動時用 `docker compose up -d --build`。Podman 改用 `deploy/build.sh`（照 `.env` 的 `HSM_CLI` 以 `podman build` 建映像檔，標籤是 `HSM_VERSION`），再 `podman compose up -d`：Docker Compose 透過 Podman 的 API 建置時用不到 BuildKit，後端的映像檔建不起來。建置要連外，見最上面的表；Docker 要有 buildx（Ubuntu 是 `docker-buildx` 套件）。
  - **自己建好放進內部的映像檔倉庫**：在能連外的電腦建好、推到倉庫，跑服務的機器只要 `deploy/` 這個資料夾，`.env` 的 `HSM_IMAGE_PREFIX` 填倉庫位置、`HSM_VERSION` 填版本，並把 `COMPOSE_FILE` 裡的 `compose.build.yaml` 拿掉。
- **發證用的機器**（跑 `pki.sh` 的那一台，不是跑服務的機器）：easy-rsa 3.2 以上、openssl。自建 CA 的私鑰留在這台，不放到跑服務的機器上。

#### 離線主機

不能連外、也沒有內部映像檔倉庫的主機，閘道與資料庫的映像檔在能連外的電腦存成檔案帶進去。`compose.yaml` 用 digest 釘這兩個映像檔的版本，但存檔再載入的映像檔沒有這個 digest（Docker 與 Podman 都一樣），所以改在 `.env` 填只有標籤的名稱，並自己核對載入的是同一版：

```bash
# 能連外的電腦：用 compose.yaml 裡含 digest 的名稱拉（主機的 CPU 架構，例如 linux/amd64），加上標籤再存檔，記下每一層的雜湊
G=docker.io/nginx/nginx-unprivileged:1.30.7-alpine     # 換成 compose.yaml 裡 @ 前面的部分
docker pull --platform linux/amd64 "$G@sha256:<compose.yaml 裡的 digest>"
docker tag "$G@sha256:<同上>" "$G"
docker image inspect -f '{{json .RootFS.Layers}}' "$G" > gateway.layers
docker save -o gateway.tar "$G"                        # 資料庫照做一次：docker.io/library/postgres:18

# 主機：載入，核對每一層的雜湊跟帶進來的一樣，再填 .env
docker load -i gateway.tar
[ "$(docker image inspect -f '{{json .RootFS.Layers}}' "$G")" = "$(cat gateway.layers)" ] && echo 一致
```

`.env` 填 `HSM_GATEWAY_IMAGE=docker.io/nginx/nginx-unprivileged:1.30.7-alpine`、`HSM_POSTGRES_IMAGE=docker.io/library/postgres:18`，啟動時加 `--pull never`，找不到映像檔就停下，不會去連 Docker Hub。Podman 把上面的 `docker` 換成 `podman`。後端的映像檔本來就只用標籤，同樣存檔帶進去載入就好。換版本時（`compose.yaml` 的 digest 變了）照做一次。

### 2. 準備資料夾

三個地方，位置由 `.env` 決定：

| 設定 | 預設 | 放什麼 |
|---|---|---|
| `HSM_CONFIG` | `/opt/hsm/config` | 憑證（`tls/`）、伺服器私鑰（`tls-keys/`）、後台來源 IP 名單（`gateway/`） |
| `HSM_DATA` | `/opt/hsm/data` | 資料庫。**要放在會留下來的儲存上**（見「主機的要求」） |
| `HSM_SECRETS_DIR` | `/opt/hsm/config/secrets` | 祕密，一個一個檔 |

容器不是用 root 執行，各自要寫的資料夾得先建好、擁有者設對：

```bash
install -d -m 755 /opt/hsm/config /opt/hsm/config/tls /opt/hsm/config/gateway /opt/hsm/config/mail   # mail/：寄出通知信用到內部 CA 時放 CA 憑證，平常是空的
install -d -m 750 -o root -g 101 /opt/hsm/config/tls-keys               # 伺服器私鑰，只有閘道（群組 101）進得去
install -d -m 755 /opt/hsm/data /opt/hsm/data/postgres
install -d -m 755 /opt/hsm/data/health                                  # 唯讀掛進後端，量資料磁碟的用量；裡面不放東西
```

後台的來源 IP 名單放 `/opt/hsm/config/gateway/admin-allow.conf`，一行一個，最後一行 `deny all;`。跟防火牆開放後台埠的名單相同：

```bash
cat > /opt/hsm/config/gateway/admin-allow.conf <<'ALLOW'
allow 203.0.113.0/24;
allow 198.51.100.7/32;
deny all;
ALLOW
```

### 3. 放祕密

每個祕密一個檔，放進 `HSM_SECRETS_DIR`。值自己產生，不要經過聊天或文件。檔名、檔案的群組（讀它的容器），對照「參考」的「祕密」表：

```bash
D=/opt/hsm/config/secrets
install -d -m 700 "$D"; umask 077
put() { cat > "$D/$1"; chown "root:$2" "$D/$1"; chmod 0440 "$D/$1"; }   # 名稱、檔案的群組
openssl rand -hex 24 | tr -d '\n' | put POSTGRES_PASSWORD 999
openssl rand -hex 24 | tr -d '\n' | put CUSTODY_OWNER_PASSWORD 999      # 資料庫與 migration 都讀：migration 容器加入了群組 999
openssl rand -hex 24 | tr -d '\n' | put CUSTODY_APP_PASSWORD 999        # 資料庫與後端都讀：後端容器加入了群組 999
openssl rand -hex 24 | tr -d '\n' | put CUSTODY_READONLY_PASSWORD 999
openssl rand -base64 32 | tr -d '\n' | put CUSTODY_ADMIN_TOTP_KEY 10001
openssl rand -hex 32 | tr -d '\n' | put CUSTODY_GATEWAY_SHARED_SECRET 10001
openssl rand -hex 12 | tr -d '\n' | put CUSTODY_ADMIN_INITIAL_PASSWORD 10001   # 第一次登入後清空（見第 8 步）；自己設的話至少 12 碼、同時有英文字母與數字，不合規則後端不會啟動
# 閘道讀的是同一個共用祕密寫成的一行 nginx 設定
printf 'proxy_set_header X-Gateway-Secret "%s";\n' "$(cat "$D/CUSTODY_GATEWAY_SHARED_SECRET")" | put gateway_secret.conf 101
# 接 Luna HSM 才會用到的兩個（疊 compose.luna.yaml 時才掛進後端容器）。現在先放空檔把權限設好，第 7 步再覆寫內容
: | put CUSTODY_HSM_PIN 10001
: | put HSM_LUNA_CLIENT_KEY 10001
```

只用擁有者與權限，不用 ACL（不必裝 `acl`）。資料夾 700，主機上 root 以外的帳號讀不到裡面的檔案。資料庫的四個密碼只在資料庫**第一次初始化**時用；之後要換，照「參考」的「換祕密」先在資料庫改再換檔案。`CUSTODY_ADMIN_TOTP_KEY` 不能換。

### 4. 放憑證

客戶端憑證與「用 IP 連」的伺服器憑證，正式環境建議由營運單位自有的 CA 發：伺服器憑證與私鑰放成 `tls/server-ip.crt`（644）與 `tls-keys/server-ip.key`（600、擁有者 uid 101；SAN 列主機的 IP，私鑰不加密）；客戶端憑證的 CA 與它的撤銷清單放進 `extra/`，用 `pki.sh self-ca off` 與 `pki.sh push` 整理並放上主機，不用 `init`（見 [`deploy/pki/README.md`](pki/README.md)「只信任行內或客戶的 CA」）。沒有可用的 CA 時，照下面用 `pki.sh` 自己建 CA 來發，在發證用的機器上：

```bash
deploy/pki/pki.sh init
deploy/pki/pki.sh issue-server-ip <主機 IP>   # 主機有好幾個 IP 或 DNS 名稱就全部列上，例如 <主機 IP> <內部網路 IP> <DNS 名稱>
deploy/pki/pki.sh push <主機>            # 用 ssh 放上去，主機名稱是 ~/.ssh/config 裡取的
# 或：deploy/pki/pki.sh push --out <資料夾>，自己把裡面 tls/、tls-keys/ 的檔案放進 HSM_CONFIG（預設 /opt/hsm/config）底下同名的資料夾
```

`push <主機>` 照主機上 `/opt/hsm/deploy/.env` 的 `HSM_CONFIG` 決定放哪裡；還沒有 `.env`（這一步通常在第 5 步之前）就放預設的 `/opt/hsm/config`。所以改了 `HSM_CONFIG` 的話，填好 `.env` 之後再 push 一次：檔案會放進 `HSM_CONFIG`，閘道還沒啟動，push 印出「閘道沒有在執行」、結束碼 2，第一次啟動前這是正常的。已經部署的主機，push 會 reload 閘道並確認閘道讀到新的撤銷清單，找不到閘道或沒生效就報錯、結束碼 1（見 `deploy/pki/README.md`）。放好之後 `tls/` 有三個檔：`client-ca.pem`、`client-ca.crl`、`server-ip.crt`（644）；`tls-keys/` 有私鑰 `server-ip.key`（600，擁有者 uid 101）。為什麼分兩個資料夾見「檔案放哪」。`push` 只放 `server-ip`，後台要另用一張憑證的見「閘道」的「後台另用一張憑證」。

### 5. 填 `.env`

```bash
cd /opt/hsm/deploy
cp .env.example .env
chown root .env; chmod go-w .env     # host/install.sh、host/luna-install.sh、host/check-admin-cert.sh 與 pki.sh push 以 root 載入它；它或部署資料夾 root 以外的人能寫，就不載入
```

至少要填：

- `HSM_VERSION`：映像檔的版本。從原始碼建就自己取，建議用 git commit（`git rev-parse --short=12 HEAD`）。
- `HSM_SRC`：從原始碼建時填 repo 的絕對路徑，例如 `/opt/hsm/src`。不填的話 compose 會照符號連結的位置去找原始碼，找不到。
- `HSM_IMAGE_PREFIX`：從內部的倉庫拉才要改。
- `HSM_ADMIN_HOST`：主機 IP 加後台埠，例如 `203.0.113.10:8443`。瀏覽器網址列的 Host 不是這個值，閘道會回 `421`。
- `COMPOSE_FILE`：要疊哪些 compose 檔，用冒號隔開。從原始碼建、只用 IP 連、不接 HSM 就是 `compose.yaml:compose.build.yaml`。要用網域連的，先做完第 6 步後面的「用網域連」再啟動：閘道一啟動就要讀網域憑證，檔案不在會起不來。

其他設定的說明都在 `.env.example` 裡。`.env` 不放祕密。

### 6. 啟動與確認

```bash
cd /opt/hsm/deploy
docker compose up -d --build      # 從倉庫拉映像檔的不用 --build
```

啟動的順序由 compose 控制：資料庫回報健康才跑 migration，migration 結束才起後端，後端回報健康才起閘道。migration 失敗時，`up` 會回報失敗，後端、閘道都不會啟動。

確認：

```bash
docker compose ps -a                              # migrate 是 Exited (0)，其他都 Up，postgres、backend 與 gateway 是 healthy
curl -sk https://127.0.0.1/v1/ping                # 沒帶憑證，要回 403 CLIENT_CERT_REQUIRED：閘道有在擋
docker compose logs backend | grep 'hsm-health 檢查完成'          # 每日系統檢查的第一次，後端開始接請求之前就跑完
```

**Podman**（實測 Podman 5.8、Docker Compose 5.8，AlmaLinux 9；Podman 6.1、Docker Compose 5.8，AlmaLinux 10.3；都以 root 執行、SELinux enforcing）：`.env` 的 `HSM_CLI` 改成 `podman`、`HSM_COMPOSE` 改成 `"podman compose"`，先建映像檔再啟動，上面的 `docker compose` 都換成 `podman compose`：

```bash
./build.sh                        # 從倉庫拉映像檔的不用
podman compose up -d              # 不加 --build
```

`host/install.sh` 看 `HSM_CLI` 決定要不要開 `podman.socket` 與 `podman-restart`（沒有後者，重開機後容器不會自己起來）；`pki.sh push`、`pki.sh revoke <名稱> <主機>` 用 `HSM_COMPOSE` 找閘道，沒改的話跑不了 compose、找不到閘道，會報錯結束。

#### 用網域連

預設只用 IP 連。有網域時，下面的事在第一次啟動前做完。在 DNS 加 `sign-api.<網域>`、`sign-admin.<網域>` 兩筆 A 紀錄指到主機（不要加 IPv6 的 AAAA 紀錄，服務目前只聽 IPv4，見「對外只開兩個埠」），`.env` 填 `HSM_API_DOMAIN`、`HSM_ADMIN_DOMAIN`，`COMPOSE_FILE` 加上 `compose.domain.yaml`。閘道要讀 `tls/server-domain.crt` 與 `tls-keys/server-domain.key`：

- **自有 CA 發的**：把憑證與私鑰放成這兩個檔名（憑證 644；私鑰 600、擁有者 uid 101）。之後換新放上同樣的檔名就好，閘道 5 分鐘內會發現，`nginx -t` 通過就 reload（沒過會記在閘道日誌、下一輪再試，見「換憑證」）。
- **Let's Encrypt**：`COMPOSE_FILE` 再加上 `compose.certbot.yaml`。80 埠要從外面連得到。先放一張自簽的讓閘道起得來，certbot 容器拿到正式的就換掉。疊了 certbot 就不要手動換這兩個檔，certbot 只寫它啟動時掛進去的那兩個檔：

```bash
C=/opt/hsm/config
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 7 -subj "/CN=<客戶 API 網域>" \
  -keyout $C/tls-keys/server-domain.key -out $C/tls/server-domain.crt
# certbot 容器以 uid 101 執行（跟閘道相同）：只能覆寫這兩個檔的內容，沒有資料夾的寫入權限
chown 101:101 $C/tls/server-domain.crt $C/tls-keys/server-domain.key; chmod 644 $C/tls/server-domain.crt; chmod 600 $C/tls-keys/server-domain.key
install -d -m 700 -o 101 -g 101 /opt/hsm/config/letsencrypt
install -d -m 755 -o 101 -g 101 /opt/hsm/data/acme      # HSM_DATA 改過的話是 <HSM_DATA>/acme
```

拿不到憑證（DNS 還沒生效、80 埠連不到）時服務照常用自簽的那一張，certbot 每 12 小時再試，原因看 `docker compose logs certbot`。

### 7. 接 Luna HSM

先不接 HSM 把服務跑起來（不接時簽名與新增客戶回 503），確認沒問題再接。

HSM 裡每個簽名地址一把金鑰，代號是 `<前綴>-<客戶編號>-<序號>`，前綴是 `.env` 的 `HSM_KEY_LABEL_PREFIX`（預設 `KM-SIGN`），想換成自己的要在新增第一個客戶之前定好。之後資料庫重建（例如從頭部署）而同一個 HSM 分割區還留著舊金鑰時，一定要換一個新前綴，或先請管理 HSM 的人清掉舊金鑰：新增客戶或變更地址遇到 HSM 裡已有同代號、資料庫又沒登記的金鑰會直接沿用，新客戶會拿到舊客戶的金鑰。沿用前會確認同代號的私鑰在、而且跟公鑰是同一對（用私鑰簽一次再用公鑰驗），不成對（只剩公鑰、私鑰不能簽名，或公私鑰不是同一對）就擋下，回 `409 HSM_KEY_PAIR_INVALID`，訊息與後端日誌寫出代號，要請管理 HSM 的人查看並清掉那組金鑰；成對就沿用，並在操作紀錄留一筆「沿用既有金鑰」，寫出代號、地址與客戶，事後查得到哪些客戶拿的是 HSM 裡原有的金鑰。這項檢查不看金鑰是不是 HSM 產生的，事先匯入的金鑰成對一樣會沿用，所以換前綴或清金鑰仍然要做。Luna 客戶端裝在主機上、唯讀掛進後端容器，容器裡不放廠商的程式；安裝用參考腳本 `host/luna-install.sh`，它假設路徑在 `/opt/hsm` 底下。

先向管理 HSM 的人拿齊這些：分割區的 PIN；連 HSM 用的客戶端憑證與私鑰（要先在 HSM 那端登記好這張憑證與這台主機的 IP）；HSM 的 CA 憑證；`Chrystoki.conf`；Luna 客戶端的安裝檔。安裝腳本靠檔名找檔案，檔名要對：

- 安裝檔的檔名要含 `Luna_Client`、副檔名是 `.tar`（Thales 給的原檔名就是這樣）。
- 其他三個要正好叫 `Chrystoki.conf`、`CAFile.pem`、`client.pem`，拿到的檔名不同就改名。

① 把 PIN 與客戶端私鑰寫進第 3 步放好的兩個空檔。私鑰是祕密，不要放進下面的 `luna-incoming` 資料夾。私鑰先傳到主機上自己的家目錄暫放，再以 root 執行（用 bash）：

```bash
D=/opt/hsm/config/secrets        # 祕密放別處時換成 HSM_SECRETS_DIR 的值
# 兩個檔都要已經存在，覆寫內容才會保留第 3 步設好的權限；不在就先照第 3 步最後兩行放空檔
ls -l "$D/CUSTODY_HSM_PIN" "$D/HSM_LUNA_CLIENT_KEY"
read -rsp 'HSM 分割區的 PIN：' PIN && printf '%s' "$PIN" > "$D/CUSTODY_HSM_PIN"; unset PIN
K=/home/<你登入主機的帳號>/luna-client.key
cat "$K" > "$D/HSM_LUNA_CLIENT_KEY" && shred -u "$K"      # 寫進去之後把暫放的那一份刪掉
```

② 把安裝檔、`Chrystoki.conf`、`CAFile.pem`、`client.pem` 放進主機上的一個資料夾（例如 `~/luna-incoming`），安裝：

```bash
sudo /opt/hsm/deploy/host/luna-install.sh ~/luna-incoming      # 會問是否同意 Thales 的授權條款；最後跑 vtl verify，列出分割區與 slot 編號。連得上之後會把 ~/luna-incoming 整個刪掉
getent group hsmusers | cut -d: -f3                            # 安裝時建的群組，編號下一步要用
```

③ `.env` 填 `HSM_LUNA_GID`（上面的群組編號）、`HSM_LUNA_SLOT`（`vtl verify` 列出的 slot），`COMPOSE_FILE` 加上 `compose.luna.yaml`，再 `docker compose up -d`。

`vtl verify` 列不出分割區，多半是 HSM 那端還沒登記這張憑證或這台主機的 IP。接上後，後端日誌有 `已連上 HSM slot <slot>`，沒有 `HSM 登入失敗`。

要確認 HSM 斷線時服務的反應，有一支測試用的 `host/hsm-cut`：`sudo /opt/hsm/deploy/host/hsm-cut on` 暫時擋住主機與容器連 HSM 的連線（簽名應該在 5 秒內回 `503 HSM_UNAVAILABLE`），`off` 恢復。用完一定要 `off`。

### 8. 管理員第一次登入

後端第一次啟動時，用 `CUSTODY_ADMIN_INITIAL_PASSWORD` 建立管理員 `admin`，初始密碼 **24 小時內有效**。誰先登入，誰就綁定驗證器、拿到救援信封，所以要讓實際當管理員的人自己做。

1. 把發伺服器憑證的那個 CA 的憑證匯入管理員的電腦信任：用營運單位自有的 CA 時就是那個 CA 的憑證；用 `pki.sh` 自建時，檔案在發證用的機器上的 `~/hsm-pki/server-ca/ca.crt`（`HSM_PKI_DIR` 改過就在那個資料夾底下），由維運人員交給管理員。它是公開的憑證，不是祕密。
2. 瀏覽器開 `https://<主機 IP>:8443/`，帳號 `admin`，密碼是初始密碼。
3. 綁定驗證器、列印救援信封、設定新密碼。救援信封是之後忘記密碼或換手機時唯一的辦法，要收好。

過了 24 小時還沒綁定：重啟後端（`docker compose restart backend`），同一組密碼會再有效 24 小時。已經綁定的帳號不受影響。綁定完成後把初始密碼的內容清空（檔案留著、權限不變），再重建後端讓它讀到：

```bash
: > /opt/hsm/config/secrets/CUSTODY_ADMIN_INITIAL_PASSWORD
docker compose up -d --force-recreate --no-deps backend
```

#### 備援管理員（選用）

預設只有 `admin` 一個管理員。開啟備援管理員會多一個帳號 `backup`（顯示名稱「備援管理員」），權限跟 `admin` 相同，各自有密碼、驗證器、救援信封與鎖定：`admin` 被鎖住或不在時，還有人能做緊急操作（例如停用客戶）。操作紀錄記的是實際登入的帳號。沒有管理員管理頁，開啟與停用都靠部署設定。

① 放初始密碼（規則跟 `admin` 的相同），② `.env` 的 `COMPOSE_FILE` 加上 `compose.backup-admin.yaml`，③ 重建後端：

```bash
D=/opt/hsm/config/secrets        # 祕密放別處時換成 HSM_SECRETS_DIR 的值
umask 077; openssl rand -hex 12 | tr -d '\n' > "$D/CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD"
chown root:10001 "$D/CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD"; chmod 0440 "$D/CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD"
docker compose up -d --force-recreate --no-deps backend
```

接著照上面的 1 到 3，由實際擔任備援管理員的人用帳號 `backup` 登入、綁定自己的驗證器、拿自己的救援信封。救援信封跟 `admin` 的一樣交給兩位非管理員分開保管（保管人可以跟 `admin` 的相同）。綁定完成後同樣把初始密碼的內容清空再重建後端。

**停用**：`COMPOSE_FILE` 拿掉 `compose.backup-admin.yaml`，重建後端。啟動時 `backup` 的密碼、驗證器與救援信封全部作廢，登入中的狀態也登出，操作紀錄多一筆「停用管理員帳號」；帳號本身留著，過去的操作紀錄對得上。要再開啟就從 ① 重來，**初始密碼要換一組新的**：還是作廢前那一組的話，後端不會發放，日誌會寫明要換（前一個綁定的人知道舊的那組，發了他就能搶先綁定）。

- 作廢不能復原：維護時用 `docker compose -f compose.yaml …` 之類的指令明寫要疊的檔案而漏了 `compose.backup-admin.yaml`，後端重建一次 `backup` 就作廢了，要從 ① 重來。平常用 `.env` 的 `COMPOSE_FILE` 就不會漏。
- 跑多個後端時，每一個的 `COMPOSE_FILE` 要一致：有的開、有的關，關的那個每次啟動都會作廢 `backup`。

### 9. 寄出通知信（選用）

預設信只產生、存進資料庫，不寄出（見 `docs/design.md`「通知信怎麼送出去」）。開啟內建寄送後，後端用 SMTP 把之後產生的每一封信，分別寄給每個收件人。開啟之前產生的信不會補寄。已經自己接了程式讀表寄信的，兩種做法只能選一種，不然收件人會收到兩封。

只支援 SMTP。Microsoft 365 OAuth、Graph API、Teams、簡訊等其他管道屬於商業版功能或客製開發，見 repo 的 README「關於 BSOS」。

① 向管理郵件的人拿到 SMTP 伺服器的位址、埠、加密方式，以及寄件人信箱。需要認證的話，另外拿一組帳號密碼。大部分機構的內部郵件 relay 用 IP 白名單放行，不需要帳號密碼，這時請對方把這台主機的 IP 加進白名單。

用 Microsoft 365（Exchange Online）的話，自 2026 年 12 月底起，帳號密碼認證（SMTP AUTH Basic）預設停用。請改走內部的 relay，或請管理員在 Microsoft 365 設一個以 IP 放行的 connector，這兩種都不用帳號密碼。

② 防火牆讓主機連得到 SMTP 伺服器。後端容器連出去時走的是主機的網路，所以主機連得到就可以。SMTP 伺服器裝在同一台主機上時，`HSM_MAIL_SMTP_HOST` 不能填 `localhost`（在容器裡指的是容器自己），要填主機的 IP。

③ 放 SMTP 密碼的祕密檔。不需要認證時，放一個空檔：

```bash
D=/opt/hsm/config/secrets        # 祕密放別處時換成 HSM_SECRETS_DIR 的值
put() { cat > "$D/$1"; chown "root:$2" "$D/$1"; chmod 0440 "$D/$1"; }
read -rsp 'SMTP 密碼（不需要認證就直接按 Enter）：' P && printf '%s' "$P" | put CUSTODY_MAIL_SMTP_PASSWORD 10001; unset P
```

④ `.env` 的 `COMPOSE_FILE` 加上 `compose.mail.yaml`，並填 `HSM_MAIL_SMTP_*`：

| 設定 | 預設 | 說明 |
|---|---|---|
| `HSM_MAIL_SMTP_HOST` | （必填） | SMTP 伺服器 |
| `HSM_MAIL_SMTP_SECURITY` | `starttls` | `starttls`、`tls`（一連上就加密）或 `none`（不加密，只給內網不認證的 relay 用，啟動時會印警告） |
| `HSM_MAIL_SMTP_PORT` | 依加密方式 | `starttls` 用 587，`tls` 用 465，`none` 用 25 |
| `HSM_MAIL_SMTP_USERNAME` | （空） | 不填就不認證。填了就一定要有密碼檔；選 `none` 時不能填 |
| `HSM_MAIL_SMTP_FROM` | （必填） | 寄件人，可以帶顯示名稱，例如 `"簽名服務 <noreply@bank.example>"`（要加雙引號） |
| `HSM_MAIL_SMTP_CA_FILE` | （空） | SMTP 伺服器的憑證是內部 CA 或自簽發的時候，把 CA 憑證（PEM）放進 `/opt/hsm/config/mail/`（第 2 步建好的資料夾），這裡填容器裡的路徑，例如 `/opt/hsm/config/mail/smtp-ca.pem`。後端除了系統內建的 CA，也會信任這張 |
| `HSM_MAIL_SMTP_TLS_SKIP_VERIFY` | `false` | 設成 `true` 就不驗證 SMTP 伺服器的憑證，有被中間人攔截的風險，只能臨時應急用，正式環境請改用 CA 檔。不能跟 CA 檔同時設定，啟動時會印警告 |

設定不正確時後端不會啟動，日誌開頭是「內建寄送通知信的設定不正確」。啟動成功時，日誌有一行「內建寄送通知信：開啟，SMTP …」。

⑤ 重建後端：`docker compose up -d --force-recreate --no-deps backend`。接著在後台「郵件通知管理」按「寄信設定」：確認彈窗裡的伺服器資訊跟你填的一樣，再用「寄測試信」寄一封到自己的信箱，確認收得到。

**寄送規則**：
- 每 10 秒寄一批。寄不出去時，依序在 1 分鐘、5 分鐘、30 分鐘、2 小時後重試，之後每 2 小時重試一次。
- 信要在產生後 24 小時內寄出：寄不出去時，下一次重試會超過 24 小時就不再等、直接標記失敗（例如一直連不上時，最後一次嘗試在第 22 小時 36 分左右）；超過 24 小時還沒寄的信，寄出前就標記失敗，不補寄。
- 每封信最多寄 25 秒，超過就斷線，算暫時失敗、照上面的規則重試。
- 伺服器拒收某個收件人（5xx）時，直接標記失敗。認證失敗、寄件人被拒、連不上、逾時都會重試，設定修好之後 24 小時內的信會補寄。
- 後台頁首的「通知信寄送」提示：有信超過 5 分鐘還沒寄出，或 24 小時內有寄送失敗，顯示警告；有信超過 1 小時還沒寄出，顯示嚴重。
- 寄送失敗不會產生「系統檢查異常」信，因為信本來就寄不出去。
- 寄送紀錄在後台的「通知信寄送紀錄」頁籤，也可以用唯讀帳號查 `mail_delivery` 資料表。

**要關掉**：`COMPOSE_FILE` 拿掉 `compose.mail.yaml`，重建後端。關掉期間產生的信不會寄出，之後重新開啟也不會補寄。還沒寄出的信，重新開啟時如果已經超過 24 小時，會直接標記失敗。

**多個後端**：所有後端的寄信設定要一致。同一封信只會由其中一個後端寄出。不過，如果後端剛把信寄出、還沒記下結果就掛了，10 分鐘後這封信會再寄一次，所以收件人偶爾可能收到重複的信。

### 升級與退版

**升級**：把 repo 更新到新版（`.env` 留著），`.env` 的 `HSM_VERSION` 改成新版本，再 `docker compose up -d --build`（從倉庫拉映像檔的不用 `--build`；Podman 先 `./build.sh` 再 `podman compose up -d`）。migration 會先跑，跑完才換後端。資料在 `HSM_DATA`，只換容器。

- 換了祕密檔，compose 看不出有變，要自己重建讀它的容器：`docker compose up -d --force-recreate --no-deps backend gateway`。
- 換了後台來源 IP 名單（`admin-allow.conf`），讓閘道重新載入設定就生效，不用重建：`docker compose exec gateway nginx -s reload`。
- `postgres/pg_hba.conf` 有變的版本（升級說明會寫），要重啟資料庫容器才生效：`docker compose restart postgres`（停幾秒，後端會自己重連）。這個檔是單檔掛進容器，更新 repo 時主機上換成了新檔，容器裡看到的還是舊的那一份，只叫資料庫重讀設定（`pg_reload_conf()`）讀不到新內容。
- 舊版的映像檔不會自動刪：`docker image ls` 看，留這一版與前一版，更舊的 `docker image rm`。
- 要留部署紀錄（哪天換成哪一版）的話自己記，compose 不會記。

後端容器的 stderr 啟動時會有一行 `Picked up JAVA_TOOL_OPTIONS: -Xmx768m`：JVM 自己印的，記憶體上限改用環境變數給，不是錯誤。

**退版**：`HSM_VERSION` 改回前一版，`docker compose up -d`。只適用於資料庫結構沒變的版本：migration 只往前不往回，新版改過資料表之後，舊版的後端不一定能用。這種情況要從升級前的備份還原。

## 主機的要求

下面是容器管不到、要由你的環境做到的事。一台 Linux 主機的參考做法集中在 `host/install.sh`，在第 5 步填好 `.env` 之後、第 6 步啟動之前跑一次，之後改了 `.env` 或升版再跑：它假設部署檔在 `/opt/hsm/deploy`，以 root 跑、讀 `/opt/hsm/deploy/.env`，設定與資料的資料夾照 `.env` 的 `HSM_CONFIG`、`HSM_DATA`（跟 compose 一樣，沒填時是 `/opt/hsm/config`、`/opt/hsm/data`），重跑結果相同。用 Kubernetes 或其他平台時照要求用平台自己的方式做。

參考做法要另外裝的套件（實測 Ubuntu 24.04.5 與 AlmaLinux 10.3 的雲端映像檔）：

- Ubuntu 24.04：`docker.io docker-compose-v2`，從原始碼建映像檔再加 `docker-buildx`。`nftables` 映像檔已經有，沒有的話也要裝。
- RHEL 10：`podman`，加上 Docker 套件庫的 `docker-compose-plugin`（見第 1 步）。`nftables` 與 `container-selinux` 會跟著 `podman` 裝。
- 主機稽核：Ubuntu 的 `auditd`、RHEL 10 的 `audit-rules`（`audit` 映像檔已經有，`augenrules`、`auditctl` 在 `audit-rules` 裡）。銀行主機的基準設定已經做到「設定與祕密的異動要留紀錄」、`.env` 設了 `HSM_HOST_AUDIT=off` 時不用裝。

不用裝 `acl`（祕密只用擁有者與權限，見第 3 步）、`policycoreutils-python-utils`（SELinux 標籤用 `semodule` 載入，見「SELinux」）、`chrony`（用主機原本的校時服務，見「校時」）。

`host/install.sh` 在改主機之前先檢查，不過就中止：`.env`、`.env` 實際所在的資料夾或部署資料夾的擁有者不是 root、或群組與其他人能寫（它以 root 執行 `.env` 的內容；群組是 root 或維運人員的群組都可以，錯誤訊息會印出修正的指令；再上層的資料夾不檢查，也要自己確認只有 root 能改）、找不到 `HSM_CLI` 的容器執行環境或 `HSM_COMPOSE` 不能用、`HSM_BLOCK_METADATA` 或 `HSM_HOST_AUDIT` 不是 `on`／`off`、`HSM_CONFIG`、`HSM_DATA` 或 `HSM_SECRETS_DIR` 不是絕對路徑、用了英數字與 `.` `_` `-` `/` 以外的字、不到兩層（例如 `/var`），或 `HSM_CONFIG` 與 `HSM_DATA` 是同一個資料夾、一個在另一個裡面（稽核規則與 SELinux 標籤直接寫這些路徑）、要擋中繼資料（含設了 `off` 但判斷在雲端）卻沒有 `/usr/sbin/nft`、要留主機稽核（`HSM_HOST_AUDIT` 預設 `on`）卻沒有稽核工具、有網域憑證卻沒有私鑰、後台另用一張憑證（`HSM_ADMIN_CERT`）而那張不能用（見「後台另用一張憑證」）。其他的（時鐘沒同步、SELinux 標籤模組載入失敗、稽核規則沒生效、記憶體裡的祕密資料夾不在 `/run/hsm` 底下）印警告、繼續做完，最後再把所有警告與注意事項（例如 `HSM_HOST_AUDIT=off`）列一次；也都進 journald（`journalctl -t hsm-deploy`）。預期外的指令失敗照樣中止。

**這次改版之前部署的主機**：repo 或 `.env` 屬於別的帳號、或群組與其他人能寫的，要先改成只有 root 能改，否則 `host/install.sh`、`host/luna-install.sh`、`host/check-admin-cert.sh` 與 `pki.sh push` 會停下來、不載入 `.env`。先確認內容沒有被別人改過，再執行（repo 在別處就換掉路徑；`.env` 是指到 repo 外面的符號連結時，那個檔案與它的資料夾也要改）：

```bash
chown -R root /opt/hsm/src; chmod -R go-w /opt/hsm/src
```

其他舊的設定照樣能用，不整理也可以。要整理成新的做法：祕密檔照「祕密」表 `chown root:<群組>`，有 `setfacl` 的話再 `setfacl -b` 拿掉舊的 ACL；之前用 `semanage fcontext` 加的標籤規則留著無妨，要拿掉的話（有裝 `semanage` 才需要）`semanage fcontext -d '/opt/hsm/config(/.*)?'`、`semanage fcontext -d '/opt/hsm/data(/.*)?'`。

### 資料要放在會留下來的儲存上

`HSM_DATA` 放在不會跟著系統碟一起消失的儲存（獨立的磁碟、雲端的持久磁碟、網路儲存都可以），換主機或重灌系統時資料才不受影響。要做到兩件事：

- **儲存沒掛上時，容器不能啟動。** 否則資料庫會在空的資料夾上重新初始化一份，服務看起來正常，原本的資料卻不在裡面，而且從外面看不出來。常見的做法是讓開機在掛載失敗時停下來（例如 `fstab` 不加 `nofail`），或讓容器執行環境的服務相依於這個掛載（例如 systemd 的 `RequiresMountsFor=/opt/hsm/data`），兩個都做更保險。
- **日誌要留得住。** 容器的日誌預設進主機的 journald；要長期保存，就把 journal 也放到這個儲存上，或外拋到日誌伺服器（見「日誌」的「外拋到日誌伺服器」）。

### 對外只開兩個埠

客戶 API 的埠（預設 443）對外；後台的埠（預設 8443）與 SSH 只開給管理員 IP 名單；有網域且用 Let's Encrypt 才開 80。

服務目前只聽 IPv4（compose 檔的埠預設都綁 `0.0.0.0`）：Docker 轉 IPv6 連線時會把來源改成內部閘道的位址，每個 IP 的限速、客戶的 IP 白名單與日誌裡的來源 IP 都會錯。客戶與管理員一律用 IPv4 連；網域只設 A 紀錄。

Docker 對外開的埠不經過主機的 firewalld／ufw，所以要靠主機以外的防火牆（雲端的防火牆規則、機房的網路設備），或設 `HSM_ADMIN_BIND` 讓後台埠只綁管理網段那張網卡的位址，或在 `DOCKER-USER` 鏈加規則。閘道自己也會擋不在 `admin-allow.conf` 裡的來源，兩層都要有。

客戶 API 只給同一台主機上的程式呼叫時，`.env` 的 `HSM_API_BIND` 填 `127.0.0.1`，客戶 API 的埠就只聽主機自己，從外面連不到：

- 有網域時，後台網域（`sign-admin.<網域>`）也在客戶 API 的埠上，會一起只剩這個位址連得到。管理員改用 IP 連後台（`HSM_ADMIN_PORT`）。
- 從主機上連時，閘道看到的來源 IP 不是 `127.0.0.1`，而是容器網路的位址，是 `<HSM_NET_PREFIX>.0.1`（預設 `172.30.0.1`，閘道與後端那個網路的閘道位址；OrbStack 實測，Linux 上的 Docker、Podman 未實測）。容器執行環境的版本不同時可能不一樣，以閘道日誌的 `remote` 欄位為準。客戶的 IP 白名單要填這個位址。同一台主機上的呼叫者都是這個來源 IP，以來源 IP 計的同時連線上限（20 條）與自助凍結的限速是大家一起算的；客戶 API 本身的限速以客戶端憑證計，不受影響。

### 校時

主機要校時，來源用環境裡的 NTP（雲端主機通常已預設好，機房指向內部的 NTP）。資料庫容器和後端都用主機的時鐘，紀錄表的時間戳由資料庫產生，所以對準的是同一個來源。用哪個校時服務都可以：RHEL 預設的 chrony、Ubuntu 預設的 systemd-timesyncd 都行，不必另外裝。`host/install.sh` 看 `timedatectl show -p NTPSynchronized --value`，不是 `yes` 就警告。

HSM 也指向同一個來源；HSM 不是自己管的時候，它的時間由對方的設備決定，簽名紀錄與呼叫紀錄的時間一律以資料庫為準，不用 HSM 的時間。

每日系統檢查可以順便看主機的時鐘準不準：在 `.env` 填 `HSM_NTP_SERVER`，見「每日系統檢查」。

### 設定與祕密的異動要留紀錄

誰在什麼時候改了設定、憑證、祕密與部署檔，要查得到。參考做法：`host/install.sh` 載入 auditd 規則（`host/audit-hsm.rules`），細節見「日誌」的「主機上的稽核」。

主機沒有稽核規則的工具（`/etc/audit/rules.d`、`augenrules`、`auditctl`；Ubuntu 沒裝 `auditd`、RHEL 10 沒裝 `audit-rules`）時，`host/install.sh` 在改主機之前就中止。銀行主機的基準設定（自己的稽核或 EDR 工具）已經做到同樣的監看範圍時，`.env` 設 `HSM_HOST_AUDIT=off`：`host/install.sh` 不裝規則、之前裝過的（`/etc/audit/rules.d/hsm.rules`）拿掉，結束時列一行注意事項。這項要求不會因此消失，只是改由基準設定做到。

### 雲端主機：容器不能連到平台的中繼資料位址

在雲端主機上，中繼資料位址（`169.254.169.254`）拿得到主機的身分權杖；容器被攻破時不該拿得到。參考做法：`host/install.sh` 用 nftables 擋下容器往這個位址的連線（`host/block-metadata.nft`），並讓容器執行環境在規則載入後才啟動（規則沒載入，Docker／`podman-restart` 就不啟動）。找不到 `/usr/sbin/nft` 時 `host/install.sh` 直接中止。

不在雲端就不需要：`.env` 設 `HSM_BLOCK_METADATA=off`，`host/install.sh` 確認主機連不到這個位址後就不裝這段，之前裝過的（`hsm-block-metadata.service`、容器執行環境的 `hsm-metadata.conf`、nftables 的 `hsm_metadata` 表）也一起拿掉，也不需要 nftables。

設了 `off` 但主機連得到這個位址時，`host/install.sh` 當作在雲端，照樣擋，並印出原因（結束前的注意事項會再列一次）。判斷方式是從主機對 `http://169.254.169.254/` 送一次要求，收到任何 HTTP 回應都算，AWS（含只開 IMDSv2）、GCP、Azure 都適用；最多等 3 秒，沒有網路時不會卡住。設 `on`（預設）時直接擋，不做這個判斷。

判斷只看執行當下主機自己連不連得到。中繼資料服務當時是關的，或主機防火牆擋了主機自己的連線時，會判斷成不在雲端，所以雲端主機不要設 `off`。

### SELinux

開著 SELinux 時，掛進容器的設定、資料與祕密資料夾要標成容器可用。compose 檔裡 `HSM_CONFIG` 與 `HSM_DATA` 底下的掛載都加了 `:z`，容器每次啟動時重新標，但祕密檔走 compose 的 `secrets`，沒有標籤選項。實測（AlmaLinux 10.3、Podman 6.1）：

- 硬碟上的祕密（`/opt/hsm/config/secrets`，預設標籤 `usr_t`）容器讀得到，不另外標也可以；從家目錄 `mv` 進來的檔案帶著 `admin_home_t`，讀不到，`restorecon -R` 之後就好。
- 記憶體裡的祕密（`/run/hsm/secrets`）預設是 `var_run_t`，容器讀不到，一定要標。
- `restorecon -RF /opt`（或整台重新標籤）會把 `:z` 標好的資料夾改回 `usr_t`，執行中的資料庫就寫不進去，要等容器重啟才恢復；certbot 寫憑證也一樣。

參考做法：`host/install.sh` 用 `semodule -i` 載入 `host/hsm-signing.cil`，把 `HSM_CONFIG`、`HSM_DATA`（預設 `/opt/hsm/config`、`/opt/hsm/data`；是符號連結時標它指到的實際資料夾）與 `/run/hsm` 標成 `container_file_t`，祕密資料夾不在這幾個位置、也不在 `/run` 底下時（例如 `/srv/hsm/secrets`）一起標，再 `restorecon -R`。模組裡的兩個路徑在載入前換成實際的值；模組名稱固定是 `hsm-signing`，改了路徑重跑時整個換掉，舊位置不再由它標（舊位置現有的檔案留著原本的標籤，`restorecon` 之後才變回預設）。祕密放記憶體時要放在 `/run/hsm` 底下（例如 `/run/hsm/secrets`）：`/run` 的其他位置沒有標，`host/install.sh` 會警告。只用到 `policycoreutils`（映像檔已經有），不用 `semanage`。載入失敗時只警告：容器碰到沒標好的檔案會以權限不足失敗，不會在沒保護的狀態下跑。不要用 `setenforce 0` 或 `label=disable` 繞過。

`compose.luna.yaml` 的掛載沒有加 `:z`，`/usr/safenet/lunaclient` 也不在上面的範圍內：開著 SELinux 接 Luna 沒有實測過，後端讀不到 Luna 的函式庫時先查這裡。

## 日常維運

### 排程

排程都在容器與後端裡，不靠主機的 systemd 或 cron。閘道與 certbot 啟動時先跑一次，之後固定間隔再跑，失敗只記錄、5 分鐘後再試；後端的清理是啟動後 5 分鐘第一次，失敗只記錄，等下一個間隔再跑。每日系統檢查也在後端裡跑，見下一節。

| 容器 | 間隔 | 做什麼 |
|---|---|---|
| `backend` | 每 24 小時（`HSM_HEALTH_INTERVAL`），啟動後 5 分鐘第一次 | 清理過期的呼叫紀錄：呼叫資料庫擁有者的清理函式，每次刪 2,000 筆最舊的過期資料，到沒有剩為止（每次最多 5 分鐘，剩下的下次再清）。保存期限在資料庫裡（初始 24 個月，只能由擁有者延長），見 `docs/database-setup.md` 第 4 節。出錯只在後端日誌記一行 `hsm-call-log`，不影響 API 與系統檢查 |
| `gateway` | 每 5 分鐘（`HSM_CERT_WATCH_SECONDS`） | 看 `tls/`、`tls-keys/` 的檔案有沒有換，換了而且 `nginx -t` 通過就 reload，見「閘道」的「換憑證」 |
| `certbot`（疊 `compose.certbot.yaml` 才有） | 每 12 小時 | Let's Encrypt 申請與續期；換新就把內容寫進 `server-domain.crt`／`.key`，閘道在 5 分鐘內發現並 reload |

刪掉的呼叫紀錄不能復原，也沒有自動備份。要保留的資料請在刪除之前從後台的呼叫紀錄匯出 CSV；每一批刪了多少記在資料庫的 `custody.call_log_purge_log`。

`certbot` 以 uid 101 執行（跟閘道相同），只能覆寫那兩個憑證檔的內容，沒有 `tls`、`tls-keys` 資料夾的寫入權限。

### 每日系統檢查

後端自己檢查，不另外起容器。檢查的項目：

| 項目 | 看什麼 | 警告 | 嚴重 |
|---|---|---|---|
| 撤銷清單 | `tls/client-ca.crl` 的下次更新日 | 30 天內到期 | 已過期 |
| 客戶端憑證的 CA 憑證 | `tls/client-ca.pem` 的到期日 | 30 天內到期 | 已過期 |
| 伺服器憑證（用 IP 連） | `tls/server-ip.crt` 的到期日 | 30 天內到期 | 已過期 |
| 伺服器憑證（用網域連） | `tls/server-domain.crt` 的到期日，疊 `compose.domain.yaml` 才看 | 30 天內到期 | 已過期 |
| 後台憑證（用 IP 連） | `tls/<HSM_ADMIN_CERT>.crt` 的到期日，跟 `server-ip.crt` 不同檔才看 | 30 天內到期 | 已過期 |
| 資料磁碟 | `data/health` 所在儲存（跟資料庫同一個）的用量，算法與 `df` 相同 | 80% | 90% |
| 校時 | 主機的時鐘與 `HSM_NTP_SERVER` 的偏差，填了才看 | 超過 1 秒 | 5 秒內問不到 |
| 呼叫紀錄的保存期限 | 保存幾個月、最舊的資料有幾個月（說明寫「保存 24 個月，最舊資料 5 個月」），以及清理最近一次跑完的時間 | 有超過期限 3 天還沒刪掉的資料，或清理超過 3 天沒有跑完一次（清理停了或一直失敗；還沒清理過時從初始期限寫入的時間算） | 沒有（清理沒跑只會讓資料變多，不影響 API） |

- 憑證或撤銷清單的檔案不存在（「檔案不存在」）、讀不出到期日都是嚴重；資料磁碟的資料夾不存在或量不到用量是「讀不出用量」，也是嚴重。一個檔案放了好幾張憑證時，看最早到期的那張。
- 某一項出錯，那一項記為嚴重，其他項照常檢查。有逾時的只有校時（送出後 5 秒，不含查伺服器名稱的 DNS）與查保存期限（查詢 10 秒，不含等連線池給連線），逾時也記為嚴重；其他項目讀的是本機的檔案與磁碟。檢查用後端自己的一條執行緒，就算卡住也不影響寄信與 HSM 檢查。
- 後端啟動時先跑完第一次才開始接請求，之後每 24 小時一次（`.env` 的 `HSM_HEALTH_INTERVAL` 可以改短，最長 24 小時，是逾時門檻 48 小時的一半）。第一次超過 60 秒還沒跑完（例如某個掛載卡住），後端照樣開始接請求，跑完才有結果；從啟動算起 48 小時都還沒跑完，會產生一封「系統檢查異常」信。
- 結果只放在後端的記憶體，後台頁首的提示列與「系統檢查異常」信讀它；最近一次跑完超過 48 小時算逾時。重啟後端就重新檢查一次，換了憑證不必重啟：`tls/` 整個資料夾唯讀掛進後端，每次都重新讀檔，換了檔案（包括用 `mv` 換）下一次檢查就讀到新的。
- 有警告或嚴重的項目在後端的日誌記一筆 `hsm-health`（預設進 journald），每次跑完再記一行「檢查完成」與每一項的等級，不依賴外部的告警服務：`docker compose logs backend | grep hsm-health`。
- 校時：後端本來就在連得出去的 `hsm` 網路上，直接問那台校時伺服器（SNTP，UDP 123）；容器用主機的時鐘，量到的就是主機的偏差。主機以外的防火牆要讓主機連得到它。
- 多個後端各自檢查、各自放結果，各自判斷要不要產生「系統檢查異常」信（上次的等級記在共用的表）：同一個小時裡兩個後端都看到變差時，可能各產生一封。
- 不用 compose 部署時，路徑與校時伺服器由後端的設定 `custody.health.*` 給（`backend/src/main/resources/application.properties`）：沒給的項目不檢查，什麼都沒給就只查呼叫紀錄的保存期限。

主機稽核規則有沒有生效不在這份檢查裡（後端在容器裡看不到），參考腳本 `host/install.sh` 在執行時檢查並警告，之後用 `sudo auditctl -l` 確認。每家客戶的客戶端憑證到期由後端既有的「客戶端憑證即將到期」信負責，也不在這裡。

### 備份

靠 `HSM_DATA` 所在儲存的定期快照或虛擬化平台的主機備份，**要包含 `HSM_DATA`**。資料庫在執行中被快照屬於「當機一致」：還原後 PostgreSQL 啟動時會用 WAL 自動復原，不需要另外 `pg_dump`。祕密放硬碟（`/opt/hsm/config/secrets`）時也會進備份，備份的存取權限要比照祕密控管；祕密放記憶體時不在備份裡，還原後要由祕密管理工具重新寫回。

### 日誌

**容器的日誌**預設進 journald（`HSM_LOG_DRIVER`）。參考做法 `host/install.sh` 把 journald 設成 `Storage=persistent`、保存 1 年、壓縮（`host/journald-hsm.conf`）；journal 要不要放到資料的儲存上由你決定。

- journald 用預設上限（檔案系統 10%、最多 4G），滿了先刪舊的。要依日誌量調大 `SystemMaxUse` 與磁碟，否則不到一年就會刪掉舊日誌。
- 日誌外拋的範本在 `host/rsyslog-hsm-forward.conf.example`，預設不啟用，做法見下面的「外拋到日誌伺服器」。

#### 外拋到日誌伺服器

把 journald 的日誌即時送到營運單位的日誌伺服器（syslog 伺服器或 SIEM）：主機上的 rsyslog 從 journald 讀，以 TLS（RFC 5425，埠 6514）送出，雙方都驗憑證。送的是 journald 裡的全部日誌，包含閘道、後端、資料庫三個容器（程式名稱是容器名稱，例如 `hsm-signing-postgres-1`）、`host/install.sh` 的警告（`hsm-deploy`）與主機本身的系統日誌。rsyslog 已經在跑時（RHEL 預設裝好並啟動），只送打開之後的日誌，打開以前的不補送；rsyslog 是新裝、還沒啟動過的（沒有 `/var/lib/rsyslog/imjournal.state`），第一次啟動會從 journal 裡最舊的一筆開始送，不想補送就先不放外拋的設定啟動一次。

日誌伺服器要先準備：收 TLS 6514 的位址（RFC 5425，單筆上限至少 64 KB）、它的伺服器憑證（名稱填進下面的設定）、簽它的 CA，以及發給這台主機的客戶端憑證。

```bash
dnf install rsyslog-gnutls                    # TLS 的模組，RHEL 預設沒有裝
install -d -m 700 /opt/hsm/config/log-forward
# 放三個檔：ca.pem（簽日誌伺服器憑證的 CA）、client.crt、client.key（這台主機的客戶端憑證與私鑰，私鑰 600）
cp /opt/hsm/config/rsyslog-hsm-forward.conf.example /etc/rsyslog.d/60-hsm-forward.conf
# 把裡面兩處 logs.bank.example 換成日誌伺服器憑證上的名稱（target 也可以填 IP，但 StreamDriverPermittedPeers 一定要是憑證上的名稱）
rsyslogd -N1                                  # 檢查設定，要看到 End of config validation run，沒有 error
systemctl restart rsyslog
```

- 範本沿用系統 `/etc/rsyslog.conf` 讀 journald 的設定（imjournal）與工作資料夾（`/var/lib/rsyslog`），RHEL 預設就有。
- 日誌伺服器連不上時，日誌先排進本機的佇列，記憶體放不下的部分寫進 `/var/lib/rsyslog/hsm-forward.*`（上限 1 GB），rsyslog 定期重試，連上後照順序補送；這段期間重啟 rsyslog，佇列會存到同一個位置，啟動後接著送。佇列滿了以後新的日誌不再排進去（本機 journald 仍有），所以建議在日誌伺服器設「這台主機超過 N 分鐘沒有日誌」的告警。
- 讀 journald 有速率上限，超過的不送，`journalctl -u rsyslog` 會出現 `begin to drop messages due to rate-limiting`：imjournal 預設 10 分鐘 20,000 筆（全部日誌合計，閘道每個請求一筆，平均每秒約 33 個請求就會超過），在 `/etc/rsyslog.conf` 的 `module(load="imjournal" …)` 加 `Ratelimit.Interval`、`Ratelimit.Burst` 調大（`Ratelimit.Interval="0"` 是不限）。journald 本身另有每個服務的上限（預設 30 秒 10,000 筆，依剩餘磁碟空間再放大幾倍；`RateLimitIntervalSec`、`RateLimitBurst`，`/etc/systemd/journald.conf.d/`），超過的連本機都不會存，`journalctl -u systemd-journald` 會出現 `Suppressed … messages`。
- 本機的 journald 照原本的設定保存，跟外拋無關；本機的日誌被刪掉或輪替掉，已經送到日誌伺服器的那一份不受影響。

確認有送到：

```bash
logger -t hsm-forward-test "外拋測試 $(hostname) $(date +%s)"   # 到日誌伺服器找這一行
journalctl -u rsyslog --since -10min          # 不應該有 cannot connect、suspended、TLS 或憑證的錯誤
```

接著在日誌伺服器確認三個容器的日誌都有：閘道的每一個請求（`hsm-signing-gateway-1`，一行 JSON）、後端（`hsm-signing-backend-1`）、資料庫（`hsm-signing-postgres-1`，擁有者帳號的每一句是 `user=custody_owner`，清理呼叫紀錄是 `call_log_purge: deleted`）。容器日誌裡跨多行的內容（例如 migration 的 SQL、Java 的例外）每一行各是一筆。資料庫稽核要看哪些字樣、建議設哪些告警，見 `docs/database-setup.md` 第 4 節的「擁有者帳號與稽核」。

#### 主機上的稽核

參考做法由 auditd 記錄下面幾個地方的存取；祕密資料夾連讀取也記，誰讀過 HSM 的 PIN 等祕密查得到。紀錄裡的 `auid` 是登入的帳號，sudo 之後也看得到。

| 位置 | 記錄什麼 | 稽核規則的標籤 |
|---|---|---|
| `HSM_CONFIG`（預設 `/opt/hsm/config`；是符號連結時監看它指到的實際資料夾。設定與憑證，含閘道的信任清單 `tls/client-ca.pem`：加入客戶自帶的 CA 要有人核准，見 `pki/README.md`「客戶自帶憑證」） | 寫入、改屬性 | `hsm-config` |
| 祕密資料夾 | 讀取、寫入、改屬性 | `hsm-secrets` |
| `/opt/hsm/deploy`（compose 檔、腳本與 `.env`；是符號連結時監看它指到的實際資料夾） | 寫入、改屬性 | `hsm-deploy` |
| `/etc/systemd/system`（服務設定） | 寫入、改屬性 | `hsm-systemd` |

看稽核紀錄時怎麼分辨正常與異常：

- **升級造成的異動**：升級也會改到這些地方，時間跟你自己的升級紀錄對得上就是正常的。
- **`auid` 是 `unset`**：不是登入的人改的，是系統服務或容器，例如網域憑證由 certbot 容器換上時。
- **`hsm-secrets` 的讀取**：容器啟動時會讀它用到的祕密檔。Docker 上 `auid` 是 `unset`；Podman 上是執行 compose 的那個帳號（開機後自動重啟的是 `unset`）。時間跟容器啟動或部署對得上就是正常的，其他時間的讀取要查是誰、為什麼讀。列出資料夾、`ls -l` 看權限也會留紀錄，備份軟體掃到祕密資料夾也會留一批。
- **升級時的 `success=no`**：`hsm-deploy`（覆蓋舊的部署檔）與 `hsm-secrets`（換掉祕密檔）可能有一批，是遇到已存在的檔案或資料夾時的正常重試。`hsm-config` 在升級時不會有，出現了要查是誰、做了什麼。
- **`pki.sh push` 改到 `tls/client-ca.pem`**：每次 push 都會重寫信任清單（本服務的 client-ca 加上客戶自帶的 CA；`pki.sh self-ca off` 時只有 `extra/` 的 CA），時間跟 push 對得上就是正常的。要確認的是檔案內容：列出裡面每一張 CA 的指紋並核對張數（指令見 `pki/README.md`「客戶自帶憑證」），除了本服務自己的 client-ca，每一張都要對得上一筆核准紀錄。

稽核規則在跑 `host/install.sh` 時載入；`HSM_HOST_AUDIT=off` 時不載入（見「設定與祕密的異動要留紀錄」）。載入失敗（例如主機稽核設定已鎖定 `-e 2`，要重開機才生效）腳本不中止，輸出與 journald（`-t hsm-deploy`）會有警告；之後用 `sudo auditctl -l` 確認四條規則都在（每日系統檢查在容器裡，看不到主機的稽核規則）。

### 每月重建映像檔

基底映像檔用 digest 釘版本，不會自動拿到安全修補。每月更新各 Dockerfile 與 compose 檔的 digest、重建映像檔、用 `trivy image`（開源的映像檔漏洞掃描工具）掃描漏洞，再升級一次。

## 依環境調整的地方

預設假設環境是最小化的：沒有全碟加密、祕密管理工具、PKI、監控系統或日誌伺服器。環境裡有這些時可以換上：

| 環節 | 預設 | 可以換成 |
|---|---|---|
| 祕密 | 維運人員依這份文件放進 `HSM_SECRETS_DIR`（硬碟） | 祕密管理工具（例如 Vault 的 Agent）寫進記憶體資料夾，`HSM_SECRETS_DIR` 改成那個資料夾 |
| 憑證 | 自建 CA（`pki.sh`）、Let's Encrypt | 營運單位自有的 CA 發的（正式環境建議，見第 4 步）放進 `tls/`，私鑰放 `tls-keys/` |
| 閘道 | nginx | 自己的 API proxy（照下方「閘道介接規格」） |
| 日誌 | journald 本機保存 | 有日誌伺服器時打開外拋 |
| 備份 | `HSM_DATA` 所在儲存的快照或主機備份 | 同左，要包含 `HSM_DATA` |
| 主機設定 | 參考腳本 `host/install.sh`（一台 Linux 主機） | 平台自己的做法，照「主機的要求」 |

## 參考

### 架構

| 容器 | 做什麼 | 對外 |
|---|---|---|
| `gateway` | nginx：TLS、客戶端憑證驗證與撤銷檢查、Host 白名單、限速，轉給後端 | 主機 443（客戶 API）、8443（後台）；有網域時另開 80 |
| `backend` | 後端服務，含每日系統檢查與呼叫紀錄的清理 | 無（開啟寄出通知信時連 SMTP 伺服器；填了 `HSM_NTP_SERVER` 時問校時伺服器） |
| `postgres` | PostgreSQL 18，資料放在 `HSM_DATA` | 無 |
| `migrate` | 資料庫好了就用擁有者帳號跑一次 migration（後端映像檔的 `migrate` 指令，不啟動服務），結束後後端才啟動 | 無 |
| `certbot` | 有網域且用 Let's Encrypt 時才有：憑證申請與續期 | 連 Let's Encrypt |

容器用固定 IP，分兩個內部網路（下面是預設的網段；跟主機所在的網路衝突，或同一台主機要起第二套時，用 `.env` 的 `HSM_NET_PREFIX` 換前兩段）：`172.30.0.0/24` 放閘道 `.10` 與後端 `.20`；`172.30.2.0/24` 放後端 `.20`、migration `.30`、資料庫 `.40`，設成 `internal`（連不出容器網路）。後台頁面與客戶 API 文件的靜態檔打包在後端的 jar 裡，由後端送；閘道連不到資料庫。資料庫另外以 `deploy/postgres/pg_hba.conf` 只接受後端與 migration 容器的 IP，就算容器環境沒有擋住跨網路的連線（例如 OrbStack），其他容器也登不進資料庫。後端只信任閘道 `172.30.0.10` 帶的標頭。

#### 兩種連法同時開

| 主機埠 | 用 IP 連 | 用網域連（`compose.domain.yaml`） |
|---|---|---|
| 80 | 不開 | 只回 Let's Encrypt 驗證檔，其他轉 https |
| 443 | 客戶 API（要客戶端憑證），伺服器憑證 `server-ip.crt` | `sign-api.<網域>` 客戶 API、`sign-admin.<網域>` 後台，伺服器憑證 `server-domain.crt` |
| 8443 | 後台（防火牆只開給管理員 IP 名單），伺服器憑證 `server-ip.crt`（`HSM_ADMIN_CERT` 可換成另一張） | 仍然開著（同左），用網域連時不需要用它 |

用 IP 連就是內網沒有 DNS 時的做法。

### 檔案放哪

預設都在 `/opt/hsm` 底下；位置由 `.env` 的 `HSM_CONFIG`、`HSM_DATA`、`HSM_SECRETS_DIR` 決定，下表用預設值。

```
/opt/hsm/
  deploy/   這個資料夾：compose 檔、.env、gateway/、postgres/、certbot/、host/
  config/   設定與憑證：tls/、tls-keys/、gateway/、letsencrypt/（用 Let's Encrypt 時）、luna/（接 HSM 時）、mail/（寄出通知信用到 CA 憑證時）；祕密放硬碟時在 secrets/
  data/     postgres/、health/（後端量資料磁碟用量的位置，空的）、acme/（用 Let's Encrypt 時）
```

參考腳本（`host/luna-install.sh`、`host/hsm-cut`）、`compose.luna.yaml`，以及 `host/systemd/hsm-block-metadata.service`、`host/rsyslog-hsm-forward.conf.example` 寫死 `/opt/hsm`，路徑改了這幾支要跟著改或自己做同樣的事。`host/install.sh` 的資料夾、稽核規則與 SELinux 標籤照 `HSM_CONFIG`、`HSM_DATA`，只有部署檔假設在 `/opt/hsm/deploy`。`HSM_SECRETS_DIR` 是符號連結時，權限、稽核規則與 SELinux 標籤都用它指到的實際路徑，改了連結要再跑一次。`HSM_SECRETS_DIR` 沒填時 compose 與 `host/install.sh` 都用 `/opt/hsm/config/secrets`，不會跟著 `HSM_CONFIG`，改了 `HSM_CONFIG` 就一起填。

| 位置 | 內容 | 權限 |
|---|---|---|
| `/opt/hsm/config/tls/` | `server-ip.crt`、`server-domain.crt`、後台另用的憑證（`HSM_ADMIN_CERT`）、`client-ca.pem`（信任的客戶端 CA）、`client-ca.crl`（撤銷清單），只放公開的憑證檔 | 644 |
| `/opt/hsm/config/tls-keys/` | 伺服器憑證的私鑰 `server-ip.key`、`server-domain.key`、後台另用的私鑰。跟 `tls/` 分開放：整個資料夾只掛給閘道（certbot 另外單檔掛 `server-domain.key`），要讀憑證的容器可以掛整個 `tls/`，換檔後也讀得到新的，又碰不到私鑰 | 資料夾 750、root:101；私鑰 600，擁有者 uid 101（閘道容器的使用者） |
| `HSM_SECRETS_DIR` | 一個祕密一個檔（見下表），由維運人員或祕密管理工具放。預設 `/opt/hsm/config/secrets`（硬碟）；有祕密管理工具在每次開機時寫回來，可以改成記憶體裡的資料夾（例如 `/run/hsm/secrets`），不寫硬碟、不進備份。改了之後跑 `host/install.sh`，硬碟上原本的祕密要等新資料夾裡每一個都有了才會刪，缺的話只會警告 | 擁有者 root，群組是讀它的容器的群組（見下表），資料夾 700，檔案 440 |
| `/opt/hsm/config/mail/` | 開啟寄出通知信時：SMTP 伺服器的 CA 憑證（選用），唯讀掛進後端 | 644 |
| `/opt/hsm/config/gateway/admin-allow.conf` | 後台的來源 IP 名單：`allow 203.0.113.0/24;` 一行一個，最後一行 `deny all;`，與防火牆的管理員 IP 名單相同 | 644 |
| `/opt/hsm/data/postgres` | 資料庫 | 資料庫容器自己管理 |
| `/opt/hsm/data/health` | 空的資料夾，唯讀掛進後端量資料磁碟的用量 | 755，擁有者 root |
| `/opt/hsm/config/luna/` | 接 Luna HSM 時：`Chrystoki.conf`（HSM 位址與逾時，`/etc/Chrystoki.conf` 指向它）、`client.pem`（客戶端憑證）、`CAFile.pem`（HSM 的憑證）。由 `host/luna-install.sh` 放，客戶端私鑰不在這裡 | 644 |
| `/usr/safenet/lunaclient/` | Luna 客戶端（`host/luna-install.sh` 裝），唯讀掛進後端容器 | Thales 安裝程式決定，部分檔案只給 `hsmusers` 群組 |

閘道只認固定檔名，換憑證來源（`pki.sh` 的自建 CA、Let's Encrypt、自有 CA）都不用改閘道設定。自建 CA 的操作見 `deploy/pki/README.md`。

#### 主機上的注意事項

- **Podman 只用 root 執行**（`sudo podman compose`）。非 root 的 Podman 會把容器內的 uid 對應到別的主機 uid，上面「擁有者 uid 101、群組 10001」這類權限就對不上，閘道讀不到私鑰、後端讀不到祕密。

#### 祕密

每個祕密一個檔案，用 compose 的 `secrets` 只掛給需要的容器，出現在容器內的 `/run/secrets/<檔名>`。`docker inspect`、環境變數、錯誤傾印都看不到值。後端以 `spring.config.import=optional:configtree:/run/secrets/` 讀，檔名就是原本的環境變數名。

| 檔名 | 給誰 | 群組（容器使用者） | 說明 |
|---|---|---|---|
| `POSTGRES_PASSWORD` | postgres | 999 | 資料庫超級使用者，只在初始化時用 |
| `CUSTODY_OWNER_PASSWORD` | postgres、migrate | 999 | 擁有者帳號（建表）；後端不拿 |
| `CUSTODY_APP_PASSWORD` | postgres、backend | 999 | 應用程式帳號 |
| `CUSTODY_READONLY_PASSWORD` | postgres | 999 | 唯讀帳號（人工查詢、稽核與報表），只在資料庫初始化時建帳號用 |
| `CUSTODY_ADMIN_TOTP_KEY` | backend | 10001 | 驗證器密鑰的加密鑰匙（Base64 的 32 bytes），**不能換**：換了已綁定的驗證器就解不開 |
| `CUSTODY_ADMIN_INITIAL_PASSWORD` | backend | 10001 | 管理員初始密碼，綁定驗證器後把內容清空 |
| `CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD` | backend | 10001 | 開啟備援管理員時：`backup` 的初始密碼，綁定驗證器後把內容清空（疊 `compose.backup-admin.yaml` 才用到） |
| `CUSTODY_GATEWAY_SHARED_SECRET` | backend | 10001 | 閘道共用祕密 |
| `CUSTODY_MAIL_SMTP_PASSWORD` | backend | 10001 | 開啟寄出通知信時：SMTP 密碼，不需要認證就放空檔（疊 `compose.mail.yaml` 才用到） |
| `CUSTODY_HSM_PIN` | backend | 10001 | 接 HSM 時：分割區的 PIN。分割區預設錯 10 次鎖住，後端錯一次就不再登入 |
| `HSM_LUNA_CLIENT_KEY` | backend | 10001 | 接 Luna 時：連 HSM 的客戶端私鑰（NTLS）。後端容器把它掛在主機上同一個路徑，`Chrystoki.conf` 指向這裡 |
| `gateway_secret.conf` | gateway | 101 | 同一個共用祕密，寫成 `proxy_set_header X-Gateway-Secret "…";` 一行。共用祕密只用十六進位字元（例如 `openssl rand -hex 32`）：`$`、`"` 會被 nginx 當成變數或弄壞設定 |

檔案都是 `root:<群組>`、440。資料庫與 migration、資料庫與後端共用的兩個密碼，群組設成資料庫的 999，migration 與後端在 `compose.yaml` 以 `group_add` 加入群組 999。反過來讓資料庫加入 10001 不行：資料庫的映像檔以 root 啟動後用 gosu 換成 999，換的時候只保留映像檔裡登記的群組，`group_add` 加的會掉。每個容器只掛得到自己用的祕密，加入 999 不會多讀到別的檔案。祕密不進映像檔、compose 檔、repo。

不放在這裡的：自建 CA 的私鑰（發證用的機器）、伺服器憑證私鑰（`/opt/hsm/config/tls-keys/`）、簽名私鑰（永遠在 HSM 裡）。

#### 換祕密

改檔案後只重建用到的容器（`docker compose up -d --force-recreate --no-deps <容器>`），不用重開機。資料庫密碼先在 `psql` 裡用 `\password <帳號>` 改（只送出雜湊值；直接寫 `ALTER ROLE … PASSWORD '…'` 會因為語句日誌把密碼原文記下來），再換檔案；閘道共用祕密兩個檔一起換，`gateway` 與 `backend` 一起重啟。

### 閘道

設定在 `gateway/`：`nginx.conf`（日誌、限速、上游）、`snippets/api.conf`（客戶 API）、`snippets/admin.conf`（後台）、`templates/ip.conf.template`（用 IP 連，一定有）、`templates/domain.conf.template`（用網域連）。容器啟動時把 `HSM_` 開頭的環境變數代入範本。

客戶 API 入口：

- 要求客戶端憑證，檢查由 `client-ca.pem` 的 CA 發、沒被撤銷、沒過期；沒過的直接擋下，回 `403`，錯誤碼沿用客戶 API 的 `CLIENT_CERT_REQUIRED`、`CLIENT_CERT_EXPIRED`、`CLIENT_CERT_MISMATCH`。原因記在連線日誌的 `cert_verify`（例如 `FAILED:certificate revoked`）。
- 每個請求再確認一次憑證已通過驗證；用網域連時 SNI 與 Host 不一致回 `421`。
- 只轉 `/v1/`，其他一律 `404`。
- 轉給後端時：整張憑證放 `Client-Cert`，`X-Forwarded-For` 覆寫成連線來源，加共用祕密，清掉客戶自己帶的同名標頭。

後台入口：

- 來源 IP 不在 `admin-allow.conf` 的回 `403`。閘道自己檢查，因為用網域連時後台跟客戶 API 共用對全網開放的 443，防火牆擋不到。
- 不要求客戶端憑證，`Client-Cert` 清掉。
- Host 白名單：用 IP 連只接受 `主機 IP:8443`，用網域連只接受後台網域，其他回 `421`。
- 只轉 `/admin/`（原樣帶 Host 含埠號，後端要比對 Origin）與後台頁面、客戶 API 文件的 `/`、`/index.html`、`/assets/`、`/docs/` 給後端，其他一律回 `404`（含 `/v1/`、`/actuator/`、source map 與點檔）。

兩個入口共通：

- 路徑帶 `;` 或 `%3B` 一律回 `404`：nginx 把 `;` 當一般字元，後端卻會拿掉 `;` 之後的部分，不擋的話可以讓閘道以為是 `/v1/` 而放行、後端處理的卻是 `/admin/`。後端也會擋，前面換成別的 proxy 也成立。
- 閘道自己回的錯誤（`403`、`404`、`421`、`429`、nginx 內建的 `400` 等）也帶跟後端一樣的安全標頭；轉給後端的回應由後端帶，不重複。

限速（超過回 `429 RATE_LIMITED`，附 `Retry-After`）：

| 對象 | 計數依據 | 每秒 | 瞬間 |
|---|---|---|---|
| 客戶 API | 客戶端憑證 | 20 | 40 |
| 自助凍結（`/v1/suspend`） | 來源 IP，額度與其他 API 分開 | 5 | 10 |
| 後台 API | 來源 IP | 10 | 30 |
| 同時連線（兩邊） | 來源 IP | 最多 20 條 | |

後端另有每家客戶每分鐘 600 次的業務上限，兩層各管各的。

容器加固：唯讀根目錄（可寫的只有 tmpfs）、非 root、`no-new-privileges`、拿掉所有 capabilities。

#### 換憑證

閘道容器裡有一支監看腳本（`gateway/90-reload-on-cert-change.sh`），每 5 分鐘（`.env` 的 `HSM_CERT_WATCH_SECONDS`）看一次 `tls/` 與 `tls-keys/` 裡的所有檔案：伺服器憑證、私鑰、`client-ca.pem`、`client-ca.crl`。有變動就先跑 `nginx -t`，通過才 reload；沒通過（換了憑證、私鑰還沒換，或檔案壞掉）就不動，閘道照舊用已經載入的那一份，日誌記一行「nginx -t 沒過」，下一輪再試。所以換憑證時把憑證與私鑰都放好，最晚 5 分鐘內生效。要馬上生效就自己 reload：

```bash
docker compose exec gateway nginx -t && docker compose exec gateway nginx -s reload
```

`admin-allow.conf` 不在監看範圍，改了要自己 reload。

#### 後台另用一張憑證

用 IP 連時，後台預設跟客戶 API 共用 `server-ip.crt`。後台要用另一張（例如銀行 CA 發的）時：

1. 憑證放 `tls/<名稱>.crt`（644），私鑰放 `tls-keys/<名稱>.key`（600，擁有者 uid 101）。憑證的 SAN 要有 `HSM_ADMIN_HOST` 的 IP（檢查不看這一項）。`pki.sh push` 只放 `server-ip`，這兩個檔自己放。
2. `.env` 填 `HSM_ADMIN_CERT=<名稱>`，先檢查再重建（閘道與後端會重建）。檢查沒過就不要重建：名稱打錯或私鑰沒放時 nginx 起不來，客戶 API 會跟後台一起停。

```bash
sudo /opt/hsm/deploy/host/check-admin-cert.sh && docker compose up -d
```

`check-admin-cert.sh` 看名稱只有英數與 `. _ -`、兩個檔都在、閘道讀得到、憑證與私鑰成對、在效期內，不符合就印出原因；它只讀檔案，不動閘道。結束碼 1 是閘道會起不來，2 是只有效期不對（過期或還沒生效）：閘道照常運作，但瀏覽器會擋後台。其他腳本也會先跑同一個檢查：

| 腳本 | 閘道會起不來 | 只有效期不對 |
|---|---|---|
| `host/install.sh` | 改主機之前中止 | 改主機之前中止 |
| `pki.sh push <主機>` | 改主機之前中止 | 警告，照常推送 |
| `pki.sh revoke <名稱> <主機>` | 警告，照常撤銷 | 警告，照常撤銷 |

撤銷不等後台憑證修好：主機上 `nginx -t` 過了才 reload，沒過會換回原本的檔案並回報撤銷清單沒有生效。

客戶 API 仍出示 `server-ip.crt`。每日系統檢查多一項「後台憑證（用 IP 連）」。之後換新放上同樣的檔名就好，閘道會自己 reload。用網域連的後台仍用 `server-domain.crt`，不受影響。

#### 閘道介接規格（換成自己的 API proxy 時）

若要用自己的 API proxy 取代 nginx，要做到：

1. 終止 mTLS，驗證客戶端憑證的信任鏈、效期與撤銷狀態，沒過的不轉給後端，直接回 `403`，本文照客戶 API 文件的錯誤格式：沒帶憑證 `CLIENT_CERT_REQUIRED`、已過期 `CLIENT_CERT_EXPIRED`，其他（不是信任的 CA 發的、已撤銷）`CLIENT_CERT_MISMATCH`。
   - 信任的每個客戶端 CA 都要有撤銷清單（對應 `client-ca.crl`），到期前換新；沒有撤銷清單的 CA 不信任，否則它發的憑證撤銷不了。
2. 把憑證交給後端，二選一（對應後端設定 `custody.gateway.cert-source`）：
   - `certificate`：整張憑證放 `Client-Cert` 標頭，URL 編碼的 PEM 或 RFC 9440 的 `:Base64 DER:` 都可以。後端每個請求都依這張憑證本身的效期再檢查一次：過期回 `CLIENT_CERT_EXPIRED`，還沒生效回 `CLIENT_CERT_MISMATCH`。
   - `fingerprint`：算好 DER 的 SHA-256，放 `client_cert_sha256_fingerprint` 標頭，十六進位或 Base64 都可以。後端看不到效期，不檢查，效期全由 proxy 負責（第 1 點）。
   - **硬性條件：proxy 至少要能做到其中一種**。
   - 兩種都不看後台登記的到期日，它只用在到期標示與到期提醒信。
3. 先刪掉客戶送來的同名標頭再寫入，不是追加；同名標頭出現兩次，後端當作沒有憑證。
4. 每個請求加共用祕密標頭 `X-Gateway-Secret`，`X-Forwarded-For` 帶客戶端 IP；兩個都一樣先刪掉客戶送來的同名標頭再寫入。
5. 客戶 API 入口只轉 `/v1/`；後台入口原樣帶 Host（含埠號）、清掉憑證標頭。
6. 限速與同時連線數照上面的表（`/v1/suspend` 依來源 IP 另算，不佔每張憑證的額度）；超過回 `429`、加 `Retry-After: 1`，本文 `{"error":{"code":"RATE_LIMITED","message":"請求過於頻繁，請稍後重試"}}`。
7. 後台入口只開給管理員 IP 名單，其他來源回 `403`；Host 只接受「主機 IP:埠」或後台網域，其他回 `421`；用網域連時 SNI 與 Host 不一致也回 `421`。

後端設定 `custody.gateway.trusted-sources` 改成 proxy 的 IP，標頭名稱都可以用 `custody.gateway.*` 改。

### 資料庫稽核

用 PostgreSQL 內建的語句日誌，不裝 pgAudit：

- 全域 `log_statement=ddl`：停用觸發器、`GRANT`／`REVOKE`、`ALTER ROLE`、建立函式都會記。
- 擁有者（`custody_owner`）與超級使用者的每一句都記（`ALTER ROLE … SET log_statement='all'`，在資料庫初始化時由 `postgres/10-roles.sql` 設定）。擁有者不是超級使用者，關不掉自己的紀錄。
- 應用程式帳號想改紀錄表會被拒，被拒的語句由預設的 `log_min_error_statement=error` 記下。
- 六張紀錄表的觸發器是 `ENABLE ALWAYS`。呼叫紀錄的修改一律被拒，刪除只放行過期的列，擁有者也一樣。
- 清理過期的呼叫紀錄（`call_log_purge()`）每一批記一行 `call_log_purge: deleted …`（`user=custody_app`），同樣內容也寫進只能新增的 `custody.call_log_purge_log`。

日誌輸出到容器的 stderr，跟其他容器一樣進 journald：

```bash
journalctl CONTAINER_NAME=hsm-signing-postgres-1 --since today | grep -E 'user=custody_owner|statement:'
```

要把這些紀錄送到主機以外，照「日誌」的「外拋到日誌伺服器」打開外拋。擁有者帳號還能做哪些事、建議的告警規則、SQL Server Audit 的範例與怎麼對帳，見 `docs/database-setup.md` 第 4 節的「擁有者帳號與稽核」。

已知落差：擁有者把「停用觸發器、改資料、再開觸發器」包進自己建的函式再呼叫，只記得到建立函式（含完整內容）與呼叫兩行，要從函式內容回推。環境裡若有 pgAudit，建議對擁有者開 `pgaudit.log='ddl,role,write'`。
