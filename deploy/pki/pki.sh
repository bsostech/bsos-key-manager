#!/usr/bin/env bash
# 自建 CA 的操作。只是把 deploy/pki/README.md 的手動步驟串起來；腳本不能用時照手冊做。
# 以指令呼叫 easy-rsa（GPLv2，維運人員的電腦用 apt／EPEL／Homebrew 安裝），不複製、不 source 它的程式碼。
#
# 兩個 CA 分開：client-ca 發客戶的客戶端憑證（nginx 只信任它），server-ca 發用 IP 連時的伺服器憑證。
# CA 資料夾（含 CA 私鑰）預設在 ~/hsm-pki，不進 repo、不放主機。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="${HSM_PKI_DIR:-$HOME/hsm-pki}"
# CA 的名稱寫進 CA 憑證，管理員與客戶匯入、檢視憑證時會看到；建立後不能改，要改只能整套重建
CA_NAME="${HSM_PKI_CA_NAME:-BSOS Key Manager}"
AUDIT="$ROOT/audit.log"

die() { echo "pki.sh: $*" >&2; exit 1; }
audit() { mkdir -p "$ROOT"; printf '%s\t%s\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "${USER:-?}" "$*" >> "$AUDIT"; }
ers() { local ca="$1"; shift; easyrsa --batch --pki="$ROOT/$ca" --vars="$HERE/$ca/vars" "$@"; }
need_ca() { [[ -f "$ROOT/$1/ca.crt" ]] || die "$1 還沒建立，先跑 pki.sh init"; }

# 會改東西的指令先列出要做什麼、之後要記得做什麼，輸入 yes 才執行。
# 腳本裡自動呼叫（本機測試的 setup.sh）設 HSM_PKI_YES=1 略過
CONFIRMED=0
confirm() {
  echo
  echo "== 即將執行"
  printf '  %s\n' "$@"
  echo
  if [[ "${HSM_PKI_YES:-}" == 1 ]]; then CONFIRMED=1; return; fi
  { : < /dev/tty; } 2>/dev/null || die "需要確認但沒有終端機可以輸入；自動執行請設 HSM_PKI_YES=1"
  local ans; read -r -p "確定執行？輸入 yes 繼續：" ans < /dev/tty
  [[ "$ans" == yes ]] || die "已取消，沒有做任何變更"
  CONFIRMED=1
}
cert_line() { echo "$(openssl x509 -in "$1" -noout -subject | sed 's/.*CN *= *//')，序號 $(openssl x509 -in "$1" -noout -serial | cut -d= -f2)，到期 $(openssl x509 -in "$1" -noout -enddate | cut -d= -f2)"; }

check_easyrsa() {
  command -v easyrsa >/dev/null || die "找不到 easyrsa，請先安裝 easy-rsa 3.2 以上"
  local v; v="$(easyrsa --version | awk '/Version:/ {print $2}')"
  [[ "$(printf '%s\n3.2\n' "$v" | sort -V | head -1)" == "3.2" ]] || die "easy-rsa 版本 $v 太舊，需要 3.2 以上"
}

# 客戶交來的 CSR：簽名要對、金鑰是 EC P-256 或 RSA 2048 以上、不得要求 CA 權限。
# easy-rsa 預設不複製 CSR 的擴充欄位，這裡再擋一次，避免誤設 copy_extensions 時發出 CA 憑證
check_csr() {
  local csr="$1" text
  openssl req -in "$csr" -noout -verify >/dev/null 2>&1 || die "CSR 簽名驗證失敗：$csr"
  text="$(openssl req -in "$csr" -noout -text)"
  if grep -q "id-ecPublicKey" <<<"$text"; then
    grep -qE "NIST CURVE: P-256|prime256v1" <<<"$text" || die "EC 金鑰只收 P-256"
  elif grep -q "rsaEncryption" <<<"$text"; then
    local bits; bits="$(grep -oE "Public-Key: \(([0-9]+) bit\)" <<<"$text" | grep -oE "[0-9]+")"
    (( bits >= 2048 )) || die "RSA 金鑰至少 2048 位元（收到 ${bits}）"
  else
    die "金鑰類型只收 EC P-256 或 RSA"
  fi
  if grep -q "CA:TRUE" <<<"$text"; then die "CSR 要求 CA 權限，拒絕"; fi
}

cmd_init() {
  confirm "在 $ROOT 建立兩個 CA（已經有的會略過）：" \
    "  client-ca：發客戶的客戶端憑證，閘道只信任它" \
    "  server-ca：發用 IP 連時的伺服器憑證" \
    "CA 名稱是「$CA_NAME client-ca」「$CA_NAME server-ca」，寫進 CA 憑證、建立後不能改（HSM_PKI_CA_NAME 可改）" \
    "每個 CA 會要你設一組私鑰密碼（輸入兩次），再用它簽出第一份撤銷清單（輸入一次）" \
    "之後：兩組密碼存進密碼管理工具，接著 issue-server-ip"
  # easy-rsa 3.2.1（RHEL 9 的 EPEL）建 PKI 資料夾時不會連上層一起建
  [[ -d "$ROOT" ]] || install -d -m 700 "$ROOT"
  for ca in client-ca server-ca; do
    [[ -f "$ROOT/$ca/ca.crt" ]] && { echo "$ca 已存在，略過"; continue; }
    ers "$ca" init-pki
    # 正式操作會要求輸入 CA 私鑰密碼；本機測試可設 HSM_PKI_NOPASS=1
    if [[ "${HSM_PKI_NOPASS:-}" == 1 ]]; then
      ers "$ca" --nopass --req-cn="$CA_NAME $ca" build-ca
    else
      ers "$ca" --req-cn="$CA_NAME $ca" build-ca
    fi
    ers "$ca" gen-crl
    audit "init $ca"
  done
}

cmd_issue_client() {
  local csr="${1:?用法：pki.sh issue-client <csr 檔> <名稱>}" name="${2:?用法：pki.sh issue-client <csr 檔> <名稱>}"
  need_ca client-ca
  [[ "$name" =~ ^[A-Za-z0-9_.-]+$ ]] || die "名稱只能用英數與 _ . -"
  check_csr "$csr"
  [[ ! -f "$ROOT/client-ca/issued/$name.crt" ]] || die "已經有名稱 $name 的憑證；續發請先 revoke 舊的或換一個名稱"
  confirm "用 client-ca 發一張客戶端憑證，名稱 ${name}，有效 1 年" \
    "CSR 的主體：$(openssl req -in "$csr" -noout -subject | sed 's/^subject=//')" \
    "會要 client-ca 的私鑰密碼" \
    "之後：把印出的指紋登記到後台這家客戶，憑證交給客戶"
  ers client-ca import-req "$csr" "$name"
  # 簽不成（例如密碼打錯）就把剛匯入的申請撤掉，重跑才不會被「申請已存在」擋下
  ers client-ca sign-req client "$name" || { rm -f "$ROOT/client-ca/reqs/$name.req"; die "沒有發證（client-ca 私鑰密碼錯了？），什麼都沒改，再跑一次即可"; }
  local crt="$ROOT/client-ca/issued/$name.crt"
  audit "issue-client $name serial=$(openssl x509 -in "$crt" -noout -serial | cut -d= -f2) sha256=$(fingerprint "$crt")"
  echo "已發證：$crt"
  echo "後台登記的指紋：$(fingerprint "$crt")"
  echo "到期日：$(openssl x509 -in "$crt" -noout -enddate | cut -d= -f2)"
}

cmd_issue_server_ip() {
  local ip="${1:?用法：pki.sh issue-server-ip <主機 IP>}" name="server-ip"
  need_ca server-ca
  # 重發（換 IP、到期前）：舊憑證改名成 server-ip-<序號>.crt 存進 expired 留紀錄（easy-rsa 的 expire 只能存一份，
  # 第二次重發會撞名）；舊的申請檔、私鑰、合併檔不再用，刪掉才能用同一個名稱再發。發證紀錄（index.txt）不動
  local old="$ROOT/server-ca/issued/$name.crt"
  local now="（目前沒有）"; [[ -f "$old" ]] && now="$(cert_line "$old")"
  confirm "用 server-ca 發「用 IP 連」的伺服器憑證，寫上 ${ip}，有效 2 年，產生新的私鑰" \
    "目前的：${now}；重發後舊的改存 expired、不再使用" \
    "會要 server-ca 的私鑰密碼" \
    "之後：push <主機> 放上去才會生效；連線網址要用 https://${ip}"
  if [[ -f "$old" ]]; then
    mkdir -p "$ROOT/server-ca/expired"
    mv "$old" "$ROOT/server-ca/expired/$name-$(openssl x509 -in "$old" -noout -serial | cut -d= -f2).crt"
    rm -f "$ROOT/server-ca/reqs/$name.req" "$ROOT/server-ca/private/$name.key" "$ROOT/server-ca/inline/$name.inline" \
      "$ROOT/server-ca/inline/private/$name.inline"
  fi
  ers server-ca --nopass --req-cn="$ip" --san="IP:$ip" build-server-full "$name"
  audit "issue-server-ip $ip serial=$(openssl x509 -in "$ROOT/server-ca/issued/$name.crt" -noout -serial | cut -d= -f2)"
  echo "已發證：$ROOT/server-ca/issued/$name.crt（私鑰 $ROOT/server-ca/private/$name.key）"
}

# 給了主機就一次做完「撤銷、重產撤銷清單、放上主機、reload」；沒給只重產，之後自己 push
cmd_revoke() {
  local name="${1:?用法：pki.sh revoke <名稱> [主機]}" host="${2:-}"
  need_ca client-ca
  local crt="$ROOT/client-ca/issued/$name.crt"
  [[ -f "$crt" ]] || die "找不到名稱 $name 的有效憑證（pki.sh status 看名稱）"
  local after="跑 pki.sh push <主機> 才會生效"; [[ -n "$host" ]] && after="接著放上 ${host} 並 reload 閘道，立即生效"
  confirm "撤銷客戶端憑證 ${name}：$(cert_line "$crt")" \
    "重產撤銷清單（會要 client-ca 的私鑰密碼），${after}" \
    "撤銷之後這張憑證就連不進來，不能復原；客戶要重新交 CSR 發新的，後台也要更換憑證指紋"
  # revoke 而不是 revoke-issued：easy-rsa 3.2.1（RHEL 9 的 EPEL）只有 revoke，新版兩個都有、作用相同
  ers client-ca revoke "$name" keyCompromise
  ers client-ca gen-crl
  audit "revoke $name"
  if [[ -n "$host" ]]; then cmd_push "$host"; return; fi
  echo "已撤銷 ${name}，撤銷清單已重產；跑 pki.sh push <主機> 才會生效"
}

# 撤銷清單有效 1 年，每年重簽一次（過期了 nginx 會拒絕這個 CA 發的所有憑證）
cmd_crl() {
  need_ca client-ca
  confirm "重簽 client-ca 的撤銷清單，有效 1 年（目前的下次更新：$(crl_next_update)）" \
    "會要 client-ca 的私鑰密碼" \
    "之後：push <主機> 放上去才會生效"
  ers client-ca gen-crl
  audit "crl next-update=$(crl_next_update)"
  echo "撤銷清單已重簽，下次更新：$(crl_next_update)；跑 pki.sh push <主機> 才會生效"
}

cmd_status() {
  for ca in client-ca server-ca; do
    [[ -f "$ROOT/$ca/ca.crt" ]] || { echo "${ca}：尚未建立"; continue; }
    echo "== ${ca}（CA 到期 $(openssl x509 -in "$ROOT/$ca/ca.crt" -noout -enddate | cut -d= -f2)）"
    # index.txt：V＝有效、R＝已撤銷、E＝已過期；第 2 欄是到期日（YYMMDDHHMMSSZ）
    awk -F'\t' '{ n=$NF; sub(/.*CN=/, "", n); printf "  %s  到期 20%s-%s-%s  %s\n", $1, substr($2,1,2), substr($2,3,2), substr($2,5,2), n }' "$ROOT/$ca/index.txt"
  done
  [[ -f "$ROOT/client-ca/crl.pem" ]] && echo "撤銷清單下次更新：$(crl_next_update)"
}

# 整理成主機 /opt/hsm/config/ 底下的固定檔名：公開的憑證檔放 tls/，伺服器私鑰放 tls-keys/（為什麼分開見 deploy/README.md「檔案放哪」）。
# --out 只整理到資料夾（交給有主機權限的維運人員），否則 scp 到主機並 reload 閘道
cmd_push() {
  need_ca client-ca
  local out="" host=""
  if [[ "${1:-}" == --out ]]; then out="${2:?用法：pki.sh push --out <資料夾>}"; else host="${1:?用法：pki.sh push <主機>|--out <資料夾>}"; fi
  local stage; stage="$(mktemp -d)"
  # 掛在腳本結束時：確認時回答不是 yes、ssh 失敗都是直接結束，不會走到函式返回。路徑現在就展開（結束時 stage 這個區域變數已經不在）
  # shellcheck disable=SC2064
  trap "rm -rf '$stage'" EXIT
  mkdir "$stage/tls" "$stage/tls-keys"
  cp "$ROOT/client-ca/ca.crt" "$stage/tls/client-ca.pem"
  cp "$ROOT/client-ca/crl.pem" "$stage/tls/client-ca.crl"
  local has_key=0
  if [[ -f "$ROOT/server-ca/issued/server-ip.crt" ]]; then
    cat "$ROOT/server-ca/issued/server-ip.crt" > "$stage/tls/server-ip.crt"
    install -m 600 "$ROOT/server-ca/private/server-ip.key" "$stage/tls-keys/server-ip.key"
    has_key=1
  fi
  # 客戶自帶憑證：它們的 CA 憑證與撤銷清單放 ~/hsm-pki/extra/，一起併進信任清單
  if compgen -G "$ROOT/extra/*.pem" >/dev/null; then cat "$ROOT"/extra/*.pem >> "$stage/tls/client-ca.pem"; fi
  if compgen -G "$ROOT/extra/*.crl" >/dev/null; then cat "$ROOT"/extra/*.crl >> "$stage/tls/client-ca.crl"; fi
  chmod 644 "$stage"/tls/*

  if [[ -n "$out" ]]; then
    mkdir -p "$out/tls" "$out/tls-keys"; cp -p "$stage"/tls/* "$out/tls/"
    if (( has_key )); then cp -p "$stage"/tls-keys/* "$out/tls-keys/"; fi
    audit "push --out $out"
    echo "已整理到 ${out}/tls 與 ${out}/tls-keys，交給有主機權限的維運人員放進主機的 /opt/hsm/config/ 底下同名的資料夾（步驟見 deploy/pki/README.md）"
    return
  fi
  if [[ $CONFIRMED == 0 ]]; then
    local srv="（沒有）"; [[ -f "$stage/tls/server-ip.crt" ]] && srv="$(cert_line "$stage/tls/server-ip.crt")"
    confirm "放上 ${host} 的 /opt/hsm/config/tls/：$(cd "$stage/tls" && echo *)" \
      "放上 ${host} 的 /opt/hsm/config/tls-keys/：$( (( has_key )) && echo server-ip.key || echo （沒有）)" \
      "伺服器憑證：${srv}" \
      "撤銷清單下次更新：$(crl_next_update)" \
      "主機上原本的檔案留一份 .bak；閘道設定檢查通過才 reload，現有連線不中斷"
  fi
  # 只用一般 ssh，連線方式由 ~/.ssh/config 決定；共用一條連線，金鑰有密碼的話只問一次
  local cm; cm="$(mktemp -d)"
  local so=(-o ControlMaster=auto -o ControlPath="$cm/cm" -o ControlPersist=60)
  ssh "${so[@]}" "$host" 'rm -rf ~/hsm-tls-incoming && mkdir -p ~/hsm-tls-incoming'
  scp -q -r "${so[@]}" "$stage"/tls "$stage"/tls-keys "$host":hsm-tls-incoming/
  # 部署資料夾由本機帶過去（heredoc 裡的變數在遠端展開）；Docker 或 Podman、要疊哪些 compose 檔都看那裡的 .env
  ssh "${so[@]}" "$host" "HSM_DEPLOY_DIR='${HSM_DEPLOY_DIR:-/opt/hsm/deploy}' bash -s" <<'REMOTE'
    set -e
    C=/opt/hsm/config
    # 已存在就不建，免得主機稽核留 success=no。tls-keys/ 只有 root 與閘道的群組（101）進得去，下面看它裡面的檔都要 sudo
    [ -d $C/tls ] || sudo install -d -m 755 $C/tls
    [ -d $C/tls-keys ] || sudo install -d -m 750 -o root -g 101 $C/tls-keys
    for d in tls tls-keys; do
      for f in ~/hsm-tls-incoming/$d/*; do
        if [ ! -f "$f" ]; then continue; fi
        b="$C/$d/$(basename "$f")"
        if sudo test -f "$b"; then sudo cp -p "$b" "$b.bak"; fi
        if [ $d = tls-keys ]; then sudo install -m 600 -o 101 -g 101 "$f" "$b"; else sudo install -m 644 "$f" "$b"; fi
      done
    done
    # 暫放的私鑰跟下面舊私鑰的備份一樣用覆寫刪除
    for k in ~/hsm-tls-incoming/tls-keys/*; do if [ -f "$k" ]; then shred -u "$k"; fi; done
    rm -rf ~/hsm-tls-incoming
    # 第一次啟動前還沒有閘道，檔案放好就好，閘道起來時會讀到
    gw() { sudo sh -c 'cd "$1" && set -a && . ./.env && set +a && shift && exec ${HSM_COMPOSE:-docker compose} exec -T gateway "$@"' sh "$HSM_DEPLOY_DIR" "$@" </dev/null; }
    if [ -f "$HSM_DEPLOY_DIR/.env" ] && gw true 2>/dev/null; then
      gw nginx -t
      gw nginx -s reload
    else
      echo "主機上的閘道還沒啟動，略過 reload"
    fi
    # 換上新的才刪舊私鑰的備份（檢查失敗時上面就停了，備份還在）；舊私鑰不留在主機上
    sudo find $C/tls-keys -maxdepth 1 -name '*.key.bak' -exec shred -u {} +
REMOTE
  ssh "${so[@]}" -O exit "$host" >/dev/null 2>&1 || true; rm -rf "$cm"
  audit "push $host crl-next-update=$(crl_next_update)"
  echo "已放上 ${host}；撤銷清單下次更新：$(crl_next_update)"
}

fingerprint() { openssl x509 -in "$1" -noout -fingerprint -sha256 | cut -d= -f2 | tr -d :; }
crl_next_update() { openssl crl -in "$ROOT/client-ca/crl.pem" -noout -nextupdate | cut -d= -f2; }

check_easyrsa
case "${1:-}" in
  init) shift; cmd_init "$@" ;;
  issue-client) shift; cmd_issue_client "$@" ;;
  issue-server-ip) shift; cmd_issue_server_ip "$@" ;;
  revoke) shift; cmd_revoke "$@" ;;
  crl) shift; cmd_crl "$@" ;;
  status) shift; cmd_status "$@" ;;
  push) shift; cmd_push "$@" ;;
  *) cat <<'EOF'
用法：pki.sh <指令>
  init                            建立 client-ca 與 server-ca（各一層，CA 5 年）
  issue-client <csr> <名稱>       用客戶交來的 CSR 發客戶端憑證（1 年），印出要登記的指紋
  issue-server-ip <主機 IP>       發用 IP 連時的伺服器憑證（2 年）；重發也用這個
  revoke <名稱> [主機]            撤銷客戶端憑證並重產撤銷清單；給了主機就順便放上去並 reload
  crl                             重簽撤銷清單（有效 1 年，每年一次）
  status                          列出發過的憑證、到期日、撤銷清單下次更新
  push <主機> | --out <資料夾>    放上主機並 reload 閘道（HSM_DEPLOY_DIR 可改主機上的部署資料夾）；或只整理檔案交給有主機權限的維運人員
CA 資料夾：$HSM_PKI_DIR（預設 ~/hsm-pki）；每次操作記在其中的 audit.log
CA 名稱：$HSM_PKI_CA_NAME（預設 BSOS Key Manager），init 時寫進 CA 憑證，之後不能改
會改東西的指令先列出要做什麼，輸入 yes 才執行；腳本自動呼叫時設 HSM_PKI_YES=1 略過
EOF
  [[ -z "${1:-}" ]] || exit 1 ;;
esac
