# 扮演客戶的範例程式

照客戶 API 文件把整條路走一遍：啟用碼換 API Key、拿簽名地址、自己組一筆以太坊交易並算摘要（digest）、呼叫簽名、用回傳的簽章組成交易，在測試鏈廣播。另外簽一筆 EIP-712 結構化資料，驗證同一個 `Idempotency-Key` 重送回原本的結果，以及用已變更的舊地址簽回 `ADDRESS_RETIRED`。

只用 Node.js（版本同 repo 根目錄 `README.zh-TW.md`「開發」）與 viem，程式在 `client.mjs` 一個檔案。

```bash
cd tools/example-client
npm install
npm test        # 自我檢查：用本機產生的私鑰當假的 HSM，確認組交易、算摘要、組回簽章正確（不連網路）
```

## 指令

```bash
node client.mjs activate <啟用碼> <統一編號>   # 換 API Key，存在憑證旁的 .apikey（權限 600，不印出）；統一編號是後台登記這家客戶時填的 8 碼（API 欄位 taxId）
node client.mjs addresses                      # 列出 active 與 retired 的簽名地址
node client.mjs run [<啟用碼> <統一編號>]       # 跑完全部檢查；帶啟用碼時先啟用，從換 API Key 到廣播一條指令跑完（已有 API Key 檔會報錯，先刪掉）
```

`run` 依序做四件事，每件通過印一行「通過」；任何一件失敗就印「失敗」與原因並停下（結束代碼 1）：

1. 一般交易（EIP-1559，轉 1 wei 給自己）：算摘要、簽名、確認簽章算回的地址等於簽名地址、廣播、等到上鏈。
2. EIP-712：簽一筆範例轉帳指示，確認算回的地址等於簽名地址（不廣播，只差在摘要怎麼算）。
3. `Idempotency-Key`：同一個鍵、同樣內容送兩次，第二次回 `replayed: true` 與同一筆簽名紀錄；同一個鍵換內容回 `409 IDEMPOTENCY_CONFLICT`。
4. 已變更的舊地址：用 retired 的地址簽，回 `410 ADDRESS_RETIRED`。這家沒有 retired 的地址時印「未驗」並以結束代碼 3 結束（不算通過），要先在後台「變更地址」。

## 設定（環境變數）

| 變數 | 說明 | 預設 |
|---|---|---|
| `CLIENT_BASE_URL` | 客戶 API 網址，必填，例如 `https://<主機 IP>/v1` | |
| `CLIENT_CERT`、`CLIENT_KEY` | 客戶端憑證與私鑰，`CLIENT_CERT` 必填 | 私鑰是憑證檔名的 `.crt` 換成 `.key` |
| `CLIENT_CA` | 驗伺服器憑證用的 CA（伺服器憑證是 `pki.sh` 發的時候，用 `server-ca` 的 CA 憑證） | 不設時用系統的 CA |
| `CLIENT_API_KEY_FILE` | API Key 存檔 | 憑證檔名的 `.crt` 換成 `.apikey` |
| `CLIENT_RPC_URL` | 測試鏈的 RPC 網址，必填 | |
| `CLIENT_FUNDER_KEY` | 有測試幣的帳號私鑰，簽名地址餘額不足時從這裡轉 0.1 ETH（Besu 用） | |
| `CLIENT_RETIRED_ADDRESS` | 指定要測的舊地址 | 這家第一個 retired 的地址 |
| `CLIENT_GATEWAY_BYPASS` | `1`：直連本機後端、不經閘道，自己帶憑證指紋標頭 | |

簽名地址要有一點測試幣付手續費（至少 0.001 ETH）：anvil 會自動補；有 `CLIENT_FUNDER_KEY` 就從那個帳號轉；都沒有時印出地址後停下（結束代碼 2），請用水龍頭打幣再重跑。

## 三條測試鏈

**anvil**（Foundry）：`anvil`，`CLIENT_RPC_URL=http://127.0.0.1:8545`。

**Besu**：單節點 QBFT（Besu 26 已經不支援 `--network=dev` 挖礦）。在一個空資料夾：

```bash
FUNDER_KEY=0x$(openssl rand -hex 32)
FUNDER=$(node -e "import('viem/accounts').then(m=>console.log(m.privateKeyToAccount(process.argv[1]).address))" $FUNDER_KEY)
cat > qbft.json <<EOF
{"genesis":{"config":{"chainId":1337,"berlinBlock":0,"londonBlock":0,"shanghaiTime":0,"qbft":{"blockperiodseconds":2,"epochlength":30000,"requesttimeoutseconds":4}},
"nonce":"0x0","timestamp":"0x58ee40ba","gasLimit":"0x1fffffffffffff","difficulty":"0x1","mixHash":"0x63746963616c2062797a616e74696e65206661756c7420746f6c6572616e6365","coinbase":"0x0000000000000000000000000000000000000000",
"alloc":{"$FUNDER":{"balance":"0x3635C9ADC5DEA00000"}}},
"blockchain":{"nodes":{"generate":true,"count":1}}}
EOF
besu operator generate-blockchain-config --config-file=qbft.json --to=net --private-key-file-name=key
besu --data-path=data --genesis-file=net/genesis.json --node-private-key-file=$(ls -d net/keys/*/)key \
  --rpc-http-enabled --rpc-http-api=ETH,NET,QBFT --rpc-http-port=8546 --min-gas-price=0 --p2p-port=30399 --discovery-enabled=false
```

這一行 `node -e` 要在 `tools/example-client` 裡跑（用這裡裝的 viem）。之後 `CLIENT_RPC_URL=http://127.0.0.1:8546 CLIENT_FUNDER_KEY=$FUNDER_KEY`。不要加 `--p2p-enabled=false`，QBFT 關掉 P2P 不出塊。

**Sepolia**：自備 RPC 網址，用水龍頭往簽名地址打 0.01 ETH 左右。交易印出 Etherscan 的連結。

## 直連本機後端與經閘道

**本機**（後端直接跑在本機、接 SoftHSM2，不經閘道）：啟動後端時設兩個環境變數：`CUSTODY_GATEWAY_TRUSTEDSOURCES=127.0.0.1/32,::1/128`、`CUSTODY_GATEWAY_ALLOWTRUSTWITHOUTSECRET=true`（把本機當成閘道，免掉共用祕密，只給本機開發用；設定的意思見 `docs/database-setup.md` 第 5 節）。後台新增客戶時白名單填 `127.0.0.1`，憑證指紋填自己產生的測試憑證。

```bash
CLIENT_BASE_URL=http://127.0.0.1:18080/v1 CLIENT_GATEWAY_BYPASS=1 CLIENT_CERT=./local.crt CLIENT_RPC_URL=http://127.0.0.1:8545 \
  node client.mjs run <啟用碼> <統一編號>
```

網址用 `127.0.0.1`，不要用 `localhost`：`localhost` 會連到 `::1`，跟白名單的 `127.0.0.1` 對不上而回 `FORBIDDEN_IP`。

**本機的整套服務**（經閘道、接 SoftHSM）：照 `deploy/README.md` 的「本機接 SoftHSM」起好之後，`seed-test-client.sh` 建的測試客戶已經有 API Key（存在憑證旁的 `.apikey`）與使用中的地址，不用再啟用。在這個資料夾執行：

```bash
S=../../deploy/local/.state    # 第二套（deploy/README.md「同一台電腦起第二套」）換成它的狀態資料夾，10443 換成它的 HSM_API_PORT
CLIENT_BASE_URL=https://127.0.0.1:10443/v1 CLIENT_CERT=$S/clients/test-client.crt CLIENT_CA=$S/server-ca.pem node client.mjs addresses
CLIENT_BASE_URL=https://127.0.0.1:10443/v1 CLIENT_CERT=$S/clients/test-client.crt CLIENT_CA=$S/server-ca.pem CLIENT_RPC_URL=http://127.0.0.1:8545 node client.mjs run
```

`8545` 是本機的 anvil（見「三條測試鏈」）。測試客戶剛建好時沒有舊地址，`run` 的第 4 項會印「未驗」，先在後台「變更地址」再跑。

**經閘道**（部署好的主機）：用 `pki.sh` 發的客戶端憑證，鏈用 Sepolia。

```bash
CLIENT_BASE_URL=https://<主機 IP>/v1 CLIENT_CERT=<客戶端憑證> CLIENT_CA=<server-ca 的 CA 憑證> CLIENT_RPC_URL=<Sepolia RPC> node client.mjs run
```
