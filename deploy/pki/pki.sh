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
# 主機上放 compose 檔與 .env 的資料夾；設定資料夾（HSM_CONFIG）照那裡的 .env
DEPLOY_DIR="${HSM_DEPLOY_DIR:-/opt/hsm/deploy}"
# 有這個檔就是「不信任自建 client-ca」：信任清單只放 extra/ 的 CA（pki.sh self-ca off／on 切換）
SELF_CA_OFF="$ROOT/self-ca-off"

die() { echo "pki.sh: $*" >&2; exit 1; }
audit() { mkdir -p "$ROOT"; printf '%s\t%s\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "${USER:-?}" "$*" >> "$AUDIT"; }

# 效期（天）：兩個 CA 各自設定，不設就是下面的預設（跟 client-ca/vars、server-ca/vars 一樣，手動操作用那兩個檔）
days() { local v="${!1:-$2}"; [[ "$v" =~ ^[1-9][0-9]{0,5}$ ]] || die "${1} 要填正整數的天數（現在是 ${v}）"; printf '%s' "$v"; }
CLIENT_CA_DAYS="$(days HSM_PKI_CLIENT_CA_DAYS 1825)"
CLIENT_CERT_DAYS="$(days HSM_PKI_CLIENT_CERT_DAYS 365)"
CLIENT_CRL_DAYS="$(days HSM_PKI_CLIENT_CRL_DAYS 365)"
SERVER_CA_DAYS="$(days HSM_PKI_SERVER_CA_DAYS 1825)"
SERVER_CERT_DAYS="$(days HSM_PKI_SERVER_CERT_DAYS 730)"

# 效期用環境變數交給 easy-rsa：vars 檔的 set_var 只在變數沒設時才設，所以這裡的值優先。
# server-ca 的撤銷清單沒有放上主機，不設，照 vars 檔
ers() {
  local ca="$1" days=(); shift
  if [[ "$ca" == client-ca ]]; then
    days=(EASYRSA_CA_EXPIRE="$CLIENT_CA_DAYS" EASYRSA_CERT_EXPIRE="$CLIENT_CERT_DAYS" EASYRSA_CRL_DAYS="$CLIENT_CRL_DAYS")
  else
    days=(EASYRSA_CA_EXPIRE="$SERVER_CA_DAYS" EASYRSA_CERT_EXPIRE="$SERVER_CERT_DAYS")
  fi
  env "${days[@]}" easyrsa --batch --pki="$ROOT/$ca" --vars="$HERE/$ca/vars" "$@"
}
need_ca() { [[ -f "$ROOT/$1/ca.crt" ]] || die "$1 還沒建立，先跑 pki.sh init"; }
self_ca_off() { [[ -f "$SELF_CA_OFF" ]]; }
# 不信任自建 client-ca 時，發證、撤銷、重簽撤銷清單都沒有意義：發出去的憑證連不進來，撤銷清單也不會放上主機
need_self_ca() {
  self_ca_off || return 0
  die "已設定不信任自建 client-ca（pki.sh self-ca off），${1}沒有作用：信任清單只有 extra/ 的 CA。客戶端憑證由那些 CA 發、撤銷也由它們做，拿到新的撤銷清單放進 extra/ 再 push。要改回信任自建 client-ca：pki.sh self-ca on"
}

# 結束時收拾：暫存資料夾、共用的 ssh 連線。確認時回答不是 yes、ssh 失敗都是直接結束，所以掛在 EXIT
CLEANUP=() SSH_HOST="" SSH_CM="" SO=()
cleanup() {
  if [[ -n "$SSH_CM" ]]; then ssh -o ControlPath="$SSH_CM/cm" -O exit "$SSH_HOST" >/dev/null 2>&1 || true; rm -rf "$SSH_CM"; fi
  if (( ${#CLEANUP[@]} )); then rm -rf "${CLEANUP[@]}"; fi
}
trap cleanup EXIT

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
  local cas=(client-ca server-ca)
  if self_ca_off; then
    cas=(server-ca)
    confirm "在 $ROOT 建立 server-ca（已經有的會略過），發用 IP 連時的伺服器憑證，CA 有效 ${SERVER_CA_DAYS} 天" \
      "已設定不信任自建 client-ca（pki.sh self-ca off），不建 client-ca" \
      "CA 名稱是「${CA_NAME} server-ca」，寫進 CA 憑證、建立後不能改（HSM_PKI_CA_NAME 可改）" \
      "會要你設一組私鑰密碼（輸入兩次），再用它簽出第一份撤銷清單（輸入一次）" \
      "之後：密碼存進密碼管理工具，接著 issue-server-ip"
  else
    confirm "在 $ROOT 建立兩個 CA（已經有的會略過）：" \
      "  client-ca：發客戶的客戶端憑證，閘道只信任它；CA 有效 ${CLIENT_CA_DAYS} 天" \
      "  server-ca：發用 IP 連時的伺服器憑證；CA 有效 ${SERVER_CA_DAYS} 天" \
      "CA 名稱是「${CA_NAME} client-ca」「${CA_NAME} server-ca」，寫進 CA 憑證、建立後不能改（HSM_PKI_CA_NAME 可改）" \
      "每個 CA 會要你設一組私鑰密碼（輸入兩次），再用它簽出第一份撤銷清單（輸入一次）" \
      "之後：兩組密碼存進密碼管理工具，接著 issue-server-ip"
  fi
  # easy-rsa 3.2.1（RHEL 9 的 EPEL）建 PKI 資料夾時不會連上層一起建
  [[ -d "$ROOT" ]] || install -d -m 700 "$ROOT"
  for ca in "${cas[@]}"; do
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
  need_self_ca "發客戶端憑證"
  need_ca client-ca
  [[ "$name" =~ ^[A-Za-z0-9_.-]+$ ]] || die "名稱只能用英數與 _ . -"
  check_csr "$csr"
  [[ ! -f "$ROOT/client-ca/issued/$name.crt" ]] || die "已經有名稱 $name 的憑證；續發請先 revoke 舊的或換一個名稱"
  confirm "用 client-ca 發一張客戶端憑證，名稱 ${name}，有效 ${CLIENT_CERT_DAYS} 天" \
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

# 嚴格的 IPv4（每段 0-255，不收前導 0）與 IPv6（十六進位，最多一個 ::，不收內嵌 IPv4 的寫法）
is_ipv4() {
  local o='(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])'
  [[ "$1" =~ ^$o\.$o\.$o\.$o$ ]]
}
is_ipv6() {
  local a="$1" n g groups=()
  [[ "$a" == *:* && "$a" =~ ^[0-9A-Fa-f:]+$ && "$a" != *:::* ]] || return 1
  n="${a//[^:]/}"
  if [[ "$a" == *::* ]]; then
    # :: 在頭尾時冒號會多算一個
    [[ "${a#*::}" != *::* ]] || return 1
    if [[ "$a" == ::* || "$a" == *:: ]]; then (( ${#n} <= 8 )) || return 1; else (( ${#n} <= 7 )) || return 1; fi
  else
    (( ${#n} == 7 )) || return 1
  fi
  [[ "$a" != :[!:]* && "$a" != *[!:]: ]] || return 1
  IFS=: read -r -a groups <<<"$a"
  for g in "${groups[@]}"; do [[ -z "$g" || ${#g} -le 4 ]] || return 1; done
}

cmd_issue_server_ip() {
  (( $# )) || die "用法：pki.sh issue-server-ip <位址> [位址…]（IP 或 DNS 名稱，可以填好幾個）"
  local name="server-ip" a sans=()
  # 每個位址都寫進 SAN：IP 寫成 IP:，其他當 DNS 名稱；第一個也當 CN
  for a in "$@"; do
    if is_ipv4 "$a" || is_ipv6 "$a"; then
      sans+=("IP:${a}")
    elif [[ "$a" =~ ^[0-9.]+$ || "$a" == *:* ]]; then
      die "不是合法的 IP：${a}"
    elif [[ "$a" =~ ^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*$ ]]; then
      sans+=("DNS:${a}")
    else
      die "不是 IP 也不是 DNS 名稱：${a}"
    fi
  done
  local list; list="$(IFS=,; echo "${sans[*]}")"
  local url="$1"; [[ "$1" == *:* ]] && url="[$1]"
  need_ca server-ca
  # 重發（換位址、到期前）：舊憑證改名成 server-ip-<序號>.crt 存進 expired 留紀錄（easy-rsa 的 expire 只能存一份，
  # 第二次重發會撞名）；舊的申請檔、私鑰、合併檔不再用。發證紀錄（index.txt）不動
  local old="$ROOT/server-ca/issued/$name.crt"
  local now="（目前沒有）"; [[ -f "$old" ]] && now="$(cert_line "$old")"
  confirm "用 server-ca 發「用 IP 連」的伺服器憑證，寫上 ${list}，有效 ${SERVER_CERT_DAYS} 天，產生新的私鑰" \
    "目前的：${now}；發好之後舊的改存 expired、不再使用（沒發成就留著原本的）" \
    "會要 server-ca 的私鑰密碼" \
    "之後：push <主機> 放上去才會生效；連線網址的主機要是上面其中一個（例如 https://${url}）"
  # 同一個名稱已有檔案時 easy-rsa 不肯發，先把舊的移到一旁；沒發成就搬回去。
  # 中途被中斷時舊的留在 reissue.* 裡，不自動刪
  local f files=("issued/$name.crt" "reqs/$name.req" "private/$name.key" "inline/$name.inline" "inline/private/$name.inline")
  local aside; aside="$(mktemp -d "$ROOT/server-ca/reissue.XXXXXX")"
  for f in "${files[@]}"; do
    if [[ -f "$ROOT/server-ca/$f" ]]; then mkdir -p "$aside/$(dirname "$f")"; mv "$ROOT/server-ca/$f" "$aside/$f"; fi
  done
  if ! ers server-ca --nopass --req-cn="$1" --san="$list" build-server-full "$name"; then
    for f in "${files[@]}"; do
      rm -f "$ROOT/server-ca/$f"
      if [[ -f "$aside/$f" ]]; then mv "$aside/$f" "$ROOT/server-ca/$f"; fi
    done
    rm -rf "$aside"
    die "沒有發證（server-ca 私鑰密碼錯了？），原本的 server-ip 沒有動，再跑一次即可"
  fi
  if [[ -f "$aside/issued/$name.crt" ]]; then
    mkdir -p "$ROOT/server-ca/expired"
    mv "$aside/issued/$name.crt" "$ROOT/server-ca/expired/$name-$(openssl x509 -in "$aside/issued/$name.crt" -noout -serial | cut -d= -f2).crt"
  fi
  rm -rf "$aside"
  audit "issue-server-ip ${list} serial=$(openssl x509 -in "$ROOT/server-ca/issued/$name.crt" -noout -serial | cut -d= -f2)"
  echo "已發證：$ROOT/server-ca/issued/$name.crt（私鑰 $ROOT/server-ca/private/$name.key）"
}

# 給了主機就一次做完「撤銷、重產撤銷清單、放上主機、reload」；沒給只重產，之後自己 push
cmd_revoke() {
  local name="${1:?用法：pki.sh revoke <名稱> [主機]}" host="${2:-}"
  need_self_ca "撤銷"
  need_ca client-ca
  local crt="$ROOT/client-ca/issued/$name.crt"
  [[ -f "$crt" ]] || die "找不到名稱 $name 的有效憑證（pki.sh status 看名稱）"
  local after="跑 pki.sh push <主機> 才會生效" where=() line
  if [[ -n "$host" ]]; then
    # 先問主機的設定資料夾、確認 sudo 不用密碼，確認畫面列出實際要寫的位置；有任何問題就什麼都不改
    remote_target "$host"
    after="接著放上 ${host} 的 ${REMOTE_CONFIG}/tls/，$(remote_reload_note)"
    where=("$(remote_config_line)")
    # 會接著 push，extra/ 與後台憑證的問題也先列出來。後台憑證有問題不擋撤銷：主機上 nginx -t 過了才 reload，沒過會換回舊檔並回報
    check_remote_admin "$host" warn
    check_extra
    while IFS= read -r line; do where+=("$line"); done < <(warning_lines)
  fi
  confirm "撤銷客戶端憑證 ${name}：$(cert_line "$crt")" \
    "重產撤銷清單（會要 client-ca 的私鑰密碼，有效 ${CLIENT_CRL_DAYS} 天），${after}" \
    ${where[@]+"${where[@]}"} \
    "撤銷之後這張憑證就連不進來，不能復原；客戶要重新交 CSR 發新的，後台也要更換憑證指紋"
  # revoke 而不是 revoke-issued：easy-rsa 3.2.1（RHEL 9 的 EPEL）只有 revoke，新版兩個都有、作用相同
  ers client-ca revoke "$name" keyCompromise
  audit "revoke $name"
  # 撤銷已經寫進 CA，不能復原；撤銷清單沒重產就推上去，這張憑證還連得進來，所以停在這裡、不推
  ers client-ca gen-crl || die "已撤銷 ${name}，但撤銷清單沒有重產（例如密碼打錯），這張憑證還連得進來；跑 pki.sh crl 重產，再 push"
  if [[ -n "$host" ]]; then cmd_push "$host"; return; fi
  echo "已撤銷 ${name}，撤銷清單已重產；跑 pki.sh push <主機> 才會生效"
}

# 撤銷清單有效 HSM_PKI_CLIENT_CRL_DAYS 天（預設 365），到期前重簽（過期了 nginx 會拒絕這個 CA 發的所有憑證）
cmd_crl() {
  need_self_ca "重簽撤銷清單"
  need_ca client-ca
  confirm "重簽 client-ca 的撤銷清單，有效 ${CLIENT_CRL_DAYS} 天（目前的下次更新：$(crl_next_update)）" \
    "會要 client-ca 的私鑰密碼" \
    "之後：push <主機> 放上去才會生效"
  ers client-ca gen-crl
  audit "crl next-update=$(crl_next_update)"
  echo "撤銷清單已重簽，下次更新：$(crl_next_update)；跑 pki.sh push <主機> 才會生效"
}

cmd_status() {
  if self_ca_off; then echo "信任清單：只有 extra/ 的 CA（不信任自建 client-ca，pki.sh self-ca on 改回）"; fi
  for ca in client-ca server-ca; do
    [[ -f "$ROOT/$ca/ca.crt" ]] || { echo "${ca}：尚未建立"; continue; }
    echo "== ${ca}（CA 到期 $(openssl x509 -in "$ROOT/$ca/ca.crt" -noout -enddate | cut -d= -f2)）"
    # index.txt：V＝有效、R＝已撤銷、E＝已過期；第 2 欄是到期日（YYMMDDHHMMSSZ）
    awk -F'\t' '{ n=$NF; sub(/.*CN=/, "", n); printf "  %s  到期 20%s-%s-%s  %s\n", $1, substr($2,1,2), substr($2,3,2), substr($2,5,2), n }' "$ROOT/$ca/index.txt"
  done
  if self_ca_off; then
    echo "extra/ 的撤銷清單："; extra_crl_lines | sed 's/^/  /'
  elif [[ -f "$ROOT/client-ca/crl.pem" ]]; then
    echo "撤銷清單下次更新：$(crl_next_update)"
  fi
}

# 切換信任清單要不要放自建 client-ca。設定存在這個 CA 資料夾（self-ca-off 這個檔），之後每次 push 都照它；
# 資料夾另外複製了一份的話，那一份要自己再設
cmd_self_ca() {
  case "${1:-}" in
    off)
      self_ca_off && { echo "已經是不信任自建 client-ca，沒有變更"; return; }
      confirm "之後 push 的信任清單只放 extra/ 的 CA 與撤銷清單，不放自建的 client-ca" \
        "自建 client-ca 發的憑證都會連不進來；issue-client、revoke、crl 停用" \
        "push 時檢查 extra/：至少要有一個 CA；每個 .pem 只放一張 CA 憑證，要有同名、由它簽、還沒過期的 .crl；不能有多出來的 .crl。不合就拒絕推送" \
        "設定存在 ${SELF_CA_OFF}（只對這個 CA 資料夾有效）；之後：push <主機> 放上去才會生效"
      mkdir -p "$ROOT"
      echo "有這個檔，pki.sh push 只把 extra/ 的 CA 放進信任清單；pki.sh self-ca on 會刪掉它" > "$SELF_CA_OFF"
      audit "self-ca off"
      echo "已設定不信任自建 client-ca；跑 pki.sh push <主機> 才會生效" ;;
    on)
      self_ca_off || { echo "已經信任自建 client-ca，沒有變更"; return; }
      need_ca client-ca
      confirm "之後 push 的信任清單放回自建的 client-ca（加上 extra/ 的 CA）" \
        "自建 client-ca 以前發的、沒撤銷也還沒過期的憑證，push 之後又連得進來；不該再用的先 revoke" \
        "issue-client、revoke、crl 恢復使用。停用期間不能 crl，自建的撤銷清單可能快過期或已過期（下次更新：$(crl_next_update)），過期了閘道會擋下 client-ca 發的所有憑證，先 crl 重簽再 push" \
        "之後：push <主機> 放上去才會生效"
      rm -f "$SELF_CA_OFF"
      audit "self-ca on"
      echo "已改回信任自建 client-ca；跑 pki.sh push <主機> 才會生效" ;;
    *) die "用法：pki.sh self-ca off|on（off：信任清單只放 extra/ 的 CA）" ;;
  esac
}

# pem_each <檔案> <openssl 指令…>：檔案裡每一個 PEM 區塊各跑一次（openssl 只讀第一個區塊）
pem_each() { local f="$1"; shift; awk -v cmd="$*" '/-----BEGIN /{c=""} {c=c $0 "\n"} /-----END /{printf "%s", c | cmd; close(cmd)}' "$f"; }

# extra/ 每個撤銷清單的發行者與下次更新
extra_crl_lines() {
  local f
  for f in "$ROOT"/extra/*.crl; do
    [[ -f "$f" ]] || continue
    pem_each "$f" openssl crl -noout -issuer -nextupdate | paste - - \
      | sed -e 's/^issuer=//' -e 's/\tnextUpdate=/，下次更新 /' -e "s|^|$(basename "$f")：|"
  done
}

# openssl 印的日期（例如 Jan  1 00:00:00 2027 GMT）換成秒數：GNU date 與 macOS 的 date 寫法不同
to_epoch() { date -u -d "$1" +%s 2>/dev/null || date -u -j -f '%b %e %T %Y %Z' "$1" +%s; }

# 這份撤銷清單（檔案裡的第一份）還沒過期
crl_fresh() {
  local until; until="$(to_epoch "$(openssl crl -in "$1" -noout -nextupdate | cut -d= -f2)" 2>/dev/null)" || return 1
  (( until > $(date -u +%s) ))
}

# extra_problem <.pem>：不符合「一張 CA 配一份撤銷清單」時印出原因，合格就什麼都不印。
# .pem 只有一張 CA 憑證（CA:TRUE），有同名的 .crl，那份 .crl 只有一份、由這張 CA 簽、還沒過期。
# 一個 .pem 只收一張：閘道對鏈上每個 CA 都要撤銷清單，根 CA 與中繼 CA 分成兩組檔案放，才能一對一檢查
extra_problem() {
  local p="$1" c="${1%.pem}.crl" n text
  n="$(grep -c -- '-----BEGIN' "$p" || true)"
  [[ "$n" == 1 ]] && grep -q -- '-----BEGIN CERTIFICATE-----' "$p" \
    || { echo "${p} 要剛好一張 CA 憑證（現在有 ${n} 個 PEM 區塊）；根 CA 與中繼 CA 各放一個 .pem，各配一個 .crl"; return; }
  text="$(openssl x509 -in "$p" -noout -text 2>/dev/null || true)"
  [[ "$text" == *CA:TRUE* ]] || { echo "${p} 讀不出來，或不是 CA 憑證（沒有 CA:TRUE）"; return; }
  [[ -f "$c" ]] || { echo "${p} 沒有同名的撤銷清單 $(basename "$c")，閘道會擋下這個 CA 發的所有憑證"; return; }
  n="$(grep -c -- '-----BEGIN' "$c" || true)"
  [[ "$n" == 1 ]] || { echo "${c} 要剛好一份撤銷清單（現在有 ${n} 個 PEM 區塊）"; return; }
  openssl crl -in "$c" -CAfile "$p" -noout >/dev/null 2>&1 || { echo "${c} 讀不出來，或不是 $(basename "$p") 這張 CA 簽的"; return; }
  crl_fresh "$c" || echo "${c} 已經過期（下次更新 $(openssl crl -in "$c" -noout -nextupdate | cut -d= -f2)），閘道會擋下這個 CA 發的所有憑證；向對方拿新的撤銷清單"
}

# pem_split <檔案> <資料夾>：每個 PEM 區塊各存一個檔
pem_split() { mkdir -p "$2"; awk -v d="$2" '/-----BEGIN /{f=d "/" ++i} f{print > f} /-----END /{close(f); f=""}' "$1"; }

# extra_usable <.pem>：沒有照「一張配一份」放、但閘道收得下的（例如根 CA 與中繼 CA 放同一個檔）。
# 每個區塊都要是 CA 憑證，至少一張在 extra/ 的某個 .crl 裡有它簽、還沒過期的撤銷清單；一張都沒有的話閘道本來就會擋。
# 用到的 .crl 放進 USABLE_CRLS，沒有可用撤銷清單的 CA 放進 USABLE_LACKING
USABLE_CRLS=() USABLE_LACKING=()
extra_usable() {
  local tmp ca c b text found good=0
  USABLE_CRLS=() USABLE_LACKING=()
  tmp="$(mktemp -d)"; CLEANUP+=("$tmp")
  pem_split "$1" "$tmp/ca"
  for c in "$ROOT"/extra/*.crl; do
    [[ -f "$c" ]] || continue
    pem_split "$c" "$tmp/crl/$(basename "$c")"
    # 有一份讀不出來，閘道就整個檔都讀不了
    for b in "$tmp/crl/$(basename "$c")"/*; do
      openssl crl -in "$b" -noout >/dev/null 2>&1 || { rm -rf "$tmp/crl/$(basename "$c")"; break; }
    done
  done
  for ca in "$tmp/ca"/*; do
    text="$(openssl x509 -in "$ca" -noout -text 2>/dev/null || true)"
    [[ "$text" == *CA:TRUE* ]] || return 1
    found=0
    for b in "$tmp/crl"/*/*; do
      [[ -f "$b" ]] && openssl crl -in "$b" -CAfile "$ca" -noout >/dev/null 2>&1 && crl_fresh "$b" || continue
      found=1; USABLE_CRLS+=("$ROOT/extra/$(basename "$(dirname "$b")")")
    done
    if (( found )); then good=1; else USABLE_LACKING+=("$(openssl x509 -in "$ca" -noout -subject | sed 's/^subject=//')"); fi
  done
  (( good ))
}

# 推送前逐一檢查 extra/，要推的放進 EXTRA_PEMS、EXTRA_CRLS。有不合格的（含對不上 .pem 的 .crl）：
# 只信任 extra/ 時信任清單全靠它，拒絕推送，也不能一個 CA 都沒有。信任自建 client-ca 時：閘道收得下的照舊放進去、記在 EXTRA_WARNED，
# 不然推出去就把連得進來的客戶斷線；閘道本來就會擋的略過、記在 EXTRA_SKIPPED。其他照推：一家客戶的撤銷清單過期，不能擋住別家的撤銷
EXTRA_PEMS=() EXTRA_CRLS=() EXTRA_SKIPPED=() EXTRA_SKIPPED_FILES=() EXTRA_WARNED=()
add_crl() { local c; for c in ${EXTRA_CRLS[@]+"${EXTRA_CRLS[@]}"}; do [[ "$c" != "$1" ]] || return 0; done; EXTRA_CRLS+=("$1"); }
check_extra() {
  local f c why
  EXTRA_PEMS=() EXTRA_CRLS=() EXTRA_SKIPPED=() EXTRA_SKIPPED_FILES=() EXTRA_WARNED=()
  if self_ca_off; then
    compgen -G "$ROOT/extra/*.pem" >/dev/null || die "已設定不信任自建 client-ca，但 ${ROOT}/extra/ 沒有任何 .pem，信任清單會是空的，拒絕推送"
  fi
  for f in "$ROOT"/extra/*.pem; do
    [[ -f "$f" ]] || continue
    why="$(extra_problem "$f")"
    if [[ -z "$why" ]]; then
      EXTRA_PEMS+=("$f"); add_crl "${f%.pem}.crl"
    elif self_ca_off; then
      die "${why}，拒絕推送"
    elif extra_usable "$f"; then
      EXTRA_PEMS+=("$f"); for c in "${USABLE_CRLS[@]}"; do add_crl "$c"; done
      EXTRA_WARNED+=("$why")
      for c in ${USABLE_LACKING[@]+"${USABLE_LACKING[@]}"}; do EXTRA_WARNED+=("  其中「${c}」沒有可用的撤銷清單（沒有或已過期），閘道會擋下經過它的憑證"); done
    else
      EXTRA_SKIPPED+=("$why") EXTRA_SKIPPED_FILES+=("$(basename "$f")")
    fi
  done
  # 對不上 .pem 的 .crl；上面的合併檔用到的不算
  for f in "$ROOT"/extra/*.crl; do
    [[ -f "$f" && ! -f "${f%.crl}.pem" ]] || continue
    for c in ${EXTRA_CRLS[@]+"${EXTRA_CRLS[@]}"}; do [[ "$c" != "$f" ]] || continue 2; done
    why="${f} 沒有同名的 CA 憑證 $(basename "${f%.crl}").pem"
    if self_ca_off; then die "${why}，拒絕推送"; fi
    EXTRA_SKIPPED+=("$why") EXTRA_SKIPPED_FILES+=("$(basename "$f")")
  done
}
# 稽核紀錄的推送那一行加上 extra/ 略過的檔名：HSM_PKI_YES=1 自動跑時警告只在 stderr，事後要查得到哪一次少了哪家
skipped_note() { (( ${#EXTRA_SKIPPED_FILES[@]} )) || return 0; local IFS=,; printf ' skipped=%s' "${EXTRA_SKIPPED_FILES[*]}"; }
# 確認畫面與推送結果共用：extra/ 略過了哪些、照舊放進去但要拆檔的，以及後台憑證的問題
warning_lines() {
  if (( ${#EXTRA_SKIPPED[@]} )); then
    echo "警告：extra/ 有 ${#EXTRA_SKIPPED[@]} 個不合格，不放進信任清單；這些 CA 與它們往下的中繼 CA 發的憑證都連不進來，改好再 push 一次："
    printf '  %s\n' "${EXTRA_SKIPPED[@]}"
  fi
  if (( ${#EXTRA_WARNED[@]} )); then
    echo "警告：extra/ 有檔案沒有照「一個 .pem 一張 CA、同名的 .crl 一份撤銷清單」放，閘道收得下，這次照舊放進信任清單；請拆開："
    printf '  %s\n' "${EXTRA_WARNED[@]}"
  fi
  [[ -z "$ADMIN_WARNING" ]] || echo "警告：${ADMIN_WARNING}"
}

# ssh 只用一般的設定，連線方式由 ~/.ssh/config 決定；共用一條連線，金鑰有密碼的話只問一次
ssh_open() {
  [[ -z "$SSH_CM" ]] || return 0
  SSH_HOST="$1"; SSH_CM="$(mktemp -d)"
  SO=(-o ControlMaster=auto -o ControlPath="$SSH_CM/cm" -o ControlPersist=60)
}

# 在主機的部署資料夾載入 .env 再執行後面的指令。只在主機上跑：兩段遠端腳本都用 declare -f 把它帶過去
# 載入等於以 root 執行 .env 的內容：部署資料夾、.env 實際所在的資料夾與 .env 本身，有一個擁有者不是 root、或群組與其他人能寫就不載入，
# 結束碼 3（host/check-env.sh 是同一個檢查，原因寫在那裡，要一起改）
denv() {
  sudo -n sh -c '
    cd "$1" || exit 1
    env="$(readlink -f ./.env)" bad="" now=""
    for p in "$(pwd -P)" "$(dirname "$env")" "$env"; do
      [ -z "$(find "$p" -maxdepth 0 -uid 0 ! -perm /022)" ] || continue
      case "$bad" in *" \"$p\""*) continue ;; esac
      bad="$bad \"$p\"" now="$now $(stat -c "%n（%U:%G %a）" "$p")"
    done
    if [ -n "$bad" ]; then
      echo "pki.sh：主機上的 .env 與它所在的資料夾，擁有者要是 root、群組與其他人不能寫，沒有載入。不符合的：${now}。先確認內容沒有被別人改過，再到主機上執行：sudo chown root${bad} && sudo chmod go-w${bad}" >&2
      exit 3
    fi
    set -a && . "$env" >/dev/null && set +a && shift && exec "$@"' sh "$HSM_DEPLOY_DIR" "$@" </dev/null
}

# 問主機要寫到哪裡：有 .env 就照它的 HSM_CONFIG（沒填跟 compose 一樣用 /opt/hsm/config），還沒有 .env 時用預設位置。
# 也先確認 sudo 不用密碼：要密碼時 sudo test 會失敗，不能當成「還沒有 .env」。有任何問題就停，什麼都不改。
# 設定 REMOTE_CONFIG（設定資料夾）、REMOTE_ENV（1＝已有 .env）與 REMOTE_ADMIN（.env 的 HSM_ADMIN_CERT）
REMOTE_CONFIG="" REMOTE_ENV="" REMOTE_ADMIN=""
remote_target() {
  [[ -z "$REMOTE_CONFIG" ]] || return 0
  ssh_open "$1"
  local out kind path admin
  out="$({ declare -f denv; cat <<'REMOTE'; } | ssh "${SO[@]}" "$1" "HSM_DEPLOY_DIR='${DEPLOY_DIR}' bash -s"
    sudo -n true 2>/dev/null </dev/null || { echo nosudo; exit 0; }
    if sudo -n test -f "$HSM_DEPLOY_DIR/.env" </dev/null; then
      c="$(denv sh -c 'printf "%s\n%s" "${HSM_CONFIG:-/opt/hsm/config}" "${HSM_ADMIN_CERT:-server-ip}"')" || { [ $? = 3 ] && echo envperm || echo badenv; exit 0; }
      printf 'env %s\n' "$c"
    else
      echo "none /opt/hsm/config"
    fi
REMOTE
)" || die "連不上 ${1}（ssh 失敗），什麼都沒有改"
  { read -r kind path; read -r admin || true; } <<<"$out"
  case "$kind" in
    env|none) ;;
    nosudo) die "${1} 上的 sudo 要密碼（或這個帳號不能用 sudo）：放檔案、進閘道都要用不必輸入密碼的 sudo。什麼都沒有改" ;;
    envperm) die "${1} 上的 ${DEPLOY_DIR}/.env 或它所在的資料夾，擁有者或權限不對（修正的指令見上面），什麼都沒有改" ;;
    badenv) die "${1} 上的 ${DEPLOY_DIR}/.env 載入失敗（內容寫錯），什麼都沒有改" ;;
    *) die "看不懂 ${1} 的回應：${out}" ;;
  esac
  # 路徑會放進遠端指令，只收單純的絕對路徑
  [[ "$path" =~ ^/[A-Za-z0-9._/-]*$ ]] || die "${1} 的 ${DEPLOY_DIR}/.env 裡 HSM_CONFIG 要是絕對路徑，而且只能有英數與 . _ - /：${path}"
  REMOTE_CONFIG="$path" REMOTE_ADMIN="${admin:-server-ip}"
  if [[ "$kind" == env ]]; then REMOTE_ENV=1; else REMOTE_ENV=0; fi
}
# check_remote_admin <主機> stop|warn：後台另用一張憑證時，檢查主機上那張能不能用（host/check-admin-cert.sh），先呼叫 remote_target。
# 效期不對不影響閘道，一律只警告；其他問題閘道下次啟動會起不來，stop 時中止、warn 時也只警告。警告放進 ADMIN_WARNING。
# server-ip 由 push 自己放，不看主機上舊的那張。只檢查一次：revoke 檢查過，接著的 push 不再擋
ADMIN_CHECKED="" ADMIN_WARNING=""
check_remote_admin() {
  [[ -z "$ADMIN_CHECKED" ]] || return 0
  ADMIN_CHECKED=1
  [[ "$REMOTE_ENV" == 1 && "$REMOTE_ADMIN" != server-ip ]] || return 0
  local why rc=0
  # 名稱要放進遠端指令的引號裡，先擋掉英數與 . _ - 以外的字元；其他規則（. 與 ..）由 check-admin-cert.sh 自己檢查
  if [[ "$REMOTE_ADMIN" =~ ^[A-Za-z0-9._-]+$ ]]; then
    why="$(ssh "${SO[@]}" "$1" "sudo -n bash -s -- '${REMOTE_CONFIG}' '${REMOTE_ADMIN}'" 2>&1 < "$HERE/../host/check-admin-cert.sh")" || rc=$?
    why="${why#錯誤：}"
  else
    why="${DEPLOY_DIR}/.env 的 HSM_ADMIN_CERT 只能有英數與 . _ -：${REMOTE_ADMIN}" rc=1
  fi
  case $rc in
    0) return 0 ;;
    2) ADMIN_WARNING="${why}。閘道照常運作，但瀏覽器會擋後台，要換一張" ;;
    255) die "連不上 ${1}（ssh 失敗：${why}），什麼都沒有改" ;;
    *) [[ "$2" == warn ]] || die "${1} 的${why}。閘道下次啟動會起不來，什麼都沒有改"
       ADMIN_WARNING="${why}。閘道下次啟動會起不來，客戶 API 會跟後台一起停，改好之前不要重建或重啟閘道" ;;
  esac
}
remote_config_line() {
  if [[ "$REMOTE_ENV" == 1 ]]; then echo "主機的設定資料夾：${REMOTE_CONFIG}（${DEPLOY_DIR}/.env 的 HSM_CONFIG）"
  else echo "主機的設定資料夾：${REMOTE_CONFIG}（主機上還沒有 ${DEPLOY_DIR}/.env，還沒部署，用預設位置）"; fi
}
remote_reload_note() {
  if [[ "$REMOTE_ENV" == 1 ]]; then echo "reload 閘道並確認閘道讀到新的撤銷清單；之後的新連線照新的撤銷清單檢查"
  else echo "還沒部署所以不 reload，閘道第一次啟動時讀到"; fi
}

# 把幾個 PEM 檔接成一個；前一個檔最後沒有換行時補一個，不然下一個檔的 BEGIN 會黏在 END 那一行，那份就讀不到
cat_pem() { local f; for f in "$@"; do cat "$f"; [[ -z "$(tail -c 1 "$f")" ]] || echo; done; }

# 整理成主機設定資料夾（.env 的 HSM_CONFIG，預設 /opt/hsm/config）底下的固定檔名：公開的憑證檔放 tls/，伺服器私鑰放 tls-keys/
# （為什麼分開見 deploy/README.md「檔案放哪」）。--out 只整理到資料夾（交給有主機權限的維運人員），否則 scp 到主機並 reload 閘道。
# 結束碼：0＝完成（或主機還沒部署，只放檔案）；2＝檔案已放上，但閘道沒有在執行；1＝失敗
cmd_push() {
  local out="" host=""
  if [[ "${1:-}" == --out ]]; then out="${2:?用法：pki.sh push --out <資料夾>}"; else host="${1:?用法：pki.sh push <主機>|--out <資料夾>}"; fi
  local stage; stage="$(mktemp -d)"; CLEANUP+=("$stage")
  mkdir "$stage/tls" "$stage/tls-keys"
  # 客戶自帶憑證：它們的 CA 憑證與撤銷清單放 ~/hsm-pki/extra/，檢查合格的一起併進信任清單
  check_extra
  local pems=(${EXTRA_PEMS[@]+"${EXTRA_PEMS[@]}"}) crls=(${EXTRA_CRLS[@]+"${EXTRA_CRLS[@]}"})
  if ! self_ca_off; then
    need_ca client-ca
    pems=("$ROOT/client-ca/ca.crt" ${pems[@]+"${pems[@]}"})
    crls=("$ROOT/client-ca/crl.pem" ${crls[@]+"${crls[@]}"})
  fi
  cat_pem "${pems[@]}" > "$stage/tls/client-ca.pem"
  cat_pem "${crls[@]}" > "$stage/tls/client-ca.crl"
  local has_key=0
  if [[ -f "$ROOT/server-ca/issued/server-ip.crt" ]]; then
    cat "$ROOT/server-ca/issued/server-ip.crt" > "$stage/tls/server-ip.crt"
    install -m 600 "$ROOT/server-ca/private/server-ip.key" "$stage/tls-keys/server-ip.key"
    has_key=1
  fi
  chmod 644 "$stage"/tls/*

  if [[ -n "$out" ]]; then
    mkdir -p "$out/tls" "$out/tls-keys"; cp -p "$stage"/tls/* "$out/tls/"
    if (( has_key )); then cp -p "$stage"/tls-keys/* "$out/tls-keys/"; fi
    audit "push --out ${out}$(skipped_note)"
    warning_lines >&2
    echo "已整理到 ${out}/tls 與 ${out}/tls-keys，交給有主機權限的維運人員放進主機設定資料夾（.env 的 HSM_CONFIG，預設 /opt/hsm/config）底下同名的資料夾（步驟見 deploy/pki/README.md）"
    return
  fi
  remote_target "$host"
  check_remote_admin "$host" stop
  local C="$REMOTE_CONFIG"
  if [[ $CONFIRMED == 0 ]]; then
    local srv="（沒有）"; [[ -f "$stage/tls/server-ip.crt" ]] && srv="$(cert_line "$stage/tls/server-ip.crt")"
    local trusted=() crl_lines=() line
    while IFS= read -r line; do trusted+=("  ${line#subject=}"); done < <(pem_each "$stage/tls/client-ca.pem" openssl x509 -noout -subject)
    while IFS= read -r line; do crl_lines+=("  ${line}"); done < <(crl_summary)
    local warnings=()
    while IFS= read -r line; do warnings+=("$line"); done < <(warning_lines)
    confirm "$(remote_config_line)" \
      ${warnings[@]+"${warnings[@]}"} \
      "放上 ${host} 的 ${C}/tls/：$(cd "$stage/tls" && echo *)" \
      "放上 ${host} 的 ${C}/tls-keys/：$( (( has_key )) && echo server-ip.key || echo （沒有）)" \
      "伺服器憑證：${srv}" \
      "信任的客戶端 CA（${#trusted[@]} 個）：" "${trusted[@]}" \
      "撤銷清單下次更新：" "${crl_lines[@]}" \
      "主機上原本的檔案留一份 .bak；閘道設定檢查通過才 reload，現有連線不中斷" \
      "之後：$(remote_reload_note)"
  fi
  ssh "${SO[@]}" "$host" 'rm -rf ~/hsm-tls-incoming && mkdir -p ~/hsm-tls-incoming'
  scp -q -r "${SO[@]}" "$stage"/tls "$stage"/tls-keys "$host":hsm-tls-incoming/
  # 剛放上的撤銷清單的 SHA-256，reload 後跟閘道容器裡讀到的比對
  local crl_sha; crl_sha="$(openssl dgst -sha256 -r "$stage/tls/client-ca.crl" | cut -d' ' -f1)"
  # 變數由本機帶過去（heredoc 裡的變數在遠端展開）；Docker 或 Podman、要疊哪些 compose 檔都看那裡的 .env
  local rc=0
  { declare -f denv; cat <<'REMOTE'; } | ssh "${SO[@]}" "$host" "HSM_DEPLOY_DIR='${DEPLOY_DIR}' C='${C}' HAS_ENV='${REMOTE_ENV}' CRL_SHA='${crl_sha}' bash -s" || rc=$?
    set -e
    # 舊私鑰的備份不留在主機上：不管結果如何，結束時都用覆寫刪除（下面要換回舊檔時，先換回再刪）
    trap 'sudo find "$C/tls-keys" -maxdepth 1 -name "*.key.bak" -exec shred -u {} + 2>/dev/null || true' EXIT
    # 已存在就不建，免得主機稽核留 success=no。tls-keys/ 只有 root 與閘道的群組（101）進得去，下面看它裡面的檔都要 sudo
    [ -d "$C/tls" ] || sudo install -d -m 755 "$C/tls"
    [ -d "$C/tls-keys" ] || sudo install -d -m 750 -o root -g 101 "$C/tls-keys"
    backed=""
    for d in tls tls-keys; do
      for f in ~/hsm-tls-incoming/$d/*; do
        if [ ! -f "$f" ]; then continue; fi
        b="$C/$d/$(basename "$f")"
        if sudo test -f "$b"; then sudo cp -p "$b" "$b.bak"; backed="$backed $b"; fi
        if [ $d = tls-keys ]; then sudo install -m 600 -o 101 -g 101 "$f" "$b"; else sudo install -m 644 "$f" "$b"; fi
      done
    done
    # 暫放的私鑰跟舊私鑰的備份一樣用覆寫刪除
    for k in ~/hsm-tls-incoming/tls-keys/*; do if [ -f "$k" ]; then shred -u "$k"; fi; done
    rm -rf ~/hsm-tls-incoming
    if [ "$HAS_ENV" != 1 ]; then
      # 還沒部署：檔案放好就好，閘道第一次啟動時會讀到
      echo "主機上還沒有 $HSM_DEPLOY_DIR/.env（還沒部署），檔案已放在 ${C}，閘道第一次啟動時會讀到；這次不 reload、不比對撤銷清單"
      exit 0
    fi
    compose() { denv sh -c 'exec ${HSM_COMPOSE:-docker compose} "$@"' sh "$@"; }
    # 先分清楚「閘道沒有在執行」與「compose 本身跑不起來」：前者 ps 成功但沒有閘道容器
    if ! ids="$(compose ps -q gateway)"; then
      echo "pki.sh：檔案已放在 ${C}，但照 $HSM_DEPLOY_DIR/.env 的 HSM_COMPOSE 跑不了 compose（HSM_COMPOSE 填錯，或 compose 檔有問題），找不到閘道。新的撤銷清單還沒生效" >&2
      exit 1
    fi
    if [ -z "$ids" ]; then
      echo "pki.sh：檔案已放在 ${C}，閘道沒有在執行，啟動時會讀到；這次沒有 reload、沒有比對撤銷清單" >&2
      exit 2
    fi
    gw() { compose exec -T gateway "$@"; }
    if ! gw true >/dev/null; then
      echo "pki.sh：檔案已放在 ${C}，但進不了 gateway 容器，新的撤銷清單還沒生效" >&2
      exit 1
    fi
    if ! gw nginx -t; then
      # 換回原本的檔案，閘道重啟或自動 reload 時才不會讀到壞掉的檔案；原本沒有的檔案留著
      for b in $backed; do sudo cp -p "$b.bak" "$b"; done
      echo "pki.sh：閘道設定檢查（nginx -t）沒過，沒有 reload，已把 ${C} 裡換掉的檔案換回原本的；閘道照舊用已經載入的那一份" >&2
      exit 1
    fi
    gw nginx -s reload
    got="$(gw cat /etc/nginx/tls/client-ca.crl | sha256sum | cut -d' ' -f1)"
    if [ "$got" != "$CRL_SHA" ]; then
      echo "pki.sh：閘道讀到的撤銷清單跟剛放上 $C/tls/ 的不同，新的撤銷清單沒有生效、被撤銷的憑證可能還連得進來。多半是閘道掛的不是這個資料夾：改過 .env 的 HSM_CONFIG 之後閘道沒有重建（compose up -d 重建後再 push 一次）" >&2
      exit 1
    fi
    echo "閘道已 reload，讀到的撤銷清單跟剛放上的相同"
REMOTE
  # 主機上的檔案可能已經換了，不管結果如何都記一筆
  local result
  case $rc in 0) result=ok ;; 2) result=gateway-not-running ;; *) result="failed(exit $rc)" ;; esac
  audit "push $host config=$C result=$result crl-sha256=$crl_sha crl-next-update=$(crl_summary | paste -sd ' ' -)$(skipped_note)"
  warning_lines >&2
  case $rc in
    0) echo "已放上 ${host} 的 ${C}；撤銷清單下次更新："; crl_summary | sed 's/^/  /' ;;
    2) echo "pki.sh：已放上 ${host} 的 ${C}，但閘道沒有在執行，還沒 reload；閘道啟動時會讀到（結束碼 2）" >&2; exit 2 ;;
    *) die "放上 ${host} 沒有完成（原因見上面），新的撤銷清單沒有生效" ;;
  esac
}

fingerprint() { openssl x509 -in "$1" -noout -fingerprint -sha256 | cut -d= -f2 | tr -d :; }
crl_next_update() { openssl crl -in "$ROOT/client-ca/crl.pem" -noout -nextupdate | cut -d= -f2; }
# 放上主機的撤銷清單到哪天要重簽：信任自建 client-ca 時看它的；只信任 extra/ 時逐份列出
crl_summary() { if self_ca_off; then extra_crl_lines; else crl_next_update; fi; }

check_easyrsa
case "${1:-}" in
  init) shift; cmd_init "$@" ;;
  issue-client) shift; cmd_issue_client "$@" ;;
  issue-server-ip) shift; cmd_issue_server_ip "$@" ;;
  revoke) shift; cmd_revoke "$@" ;;
  crl) shift; cmd_crl "$@" ;;
  status) shift; cmd_status "$@" ;;
  push) shift; cmd_push "$@" ;;
  self-ca) shift; cmd_self_ca "$@" ;;
  *) cat <<EOF
用法：pki.sh <指令>
  init                            建立 client-ca 與 server-ca（各一層，CA 各 ${CLIENT_CA_DAYS}／${SERVER_CA_DAYS} 天）
  issue-client <csr> <名稱>       用客戶交來的 CSR 發客戶端憑證（${CLIENT_CERT_DAYS} 天），印出要登記的指紋
  issue-server-ip <位址> [位址…]  發用 IP 連時的伺服器憑證（${SERVER_CERT_DAYS} 天），IP 與 DNS 名稱都寫進 SAN；重發也用這個
  revoke <名稱> [主機]            撤銷客戶端憑證並重產撤銷清單；給了主機就順便放上去並 reload
  crl                             重簽撤銷清單（有效 ${CLIENT_CRL_DAYS} 天）
  status                          列出發過的憑證、到期日、撤銷清單下次更新
  push <主機> | --out <資料夾>    放上主機設定資料夾（照主機 .env 的 HSM_CONFIG）並 reload 閘道、確認閘道讀到新的撤銷清單；
                                  或只整理檔案交給有主機權限的維運人員。結束碼 2：檔案已放上但閘道沒有在執行
  self-ca off|on                  off：信任清單只放 extra/ 的 CA，不放自建 client-ca（設定存在 CA 資料夾）；on：改回
CA 資料夾：\$HSM_PKI_DIR（預設 ~/hsm-pki）；每次操作記在其中的 audit.log
CA 名稱：\$HSM_PKI_CA_NAME（預設 BSOS Key Manager），init 時寫進 CA 憑證，之後不能改
主機上的部署資料夾：\$HSM_DEPLOY_DIR（預設 /opt/hsm/deploy），push 讀那裡的 .env
效期（天）：HSM_PKI_CLIENT_CA_DAYS、HSM_PKI_CLIENT_CERT_DAYS、HSM_PKI_CLIENT_CRL_DAYS、HSM_PKI_SERVER_CA_DAYS、HSM_PKI_SERVER_CERT_DAYS
會改東西的指令先列出要做什麼，輸入 yes 才執行；腳本自動呼叫時設 HSM_PKI_YES=1 略過
EOF
  [[ -z "${1:-}" ]] || exit 1 ;;
esac
