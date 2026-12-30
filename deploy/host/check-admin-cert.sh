#!/usr/bin/env bash
# 後台另用一張憑證（.env 的 HSM_ADMIN_CERT）時，閘道重建或 reload 之前先檢查那兩個檔。
# 檔名打錯、私鑰沒放、兩個不成對時 nginx 起不來，客戶 API 會跟後台一起停。只讀檔案，不動閘道。
# 名稱只收英數與 . _ -：它直接拼進閘道的 nginx 設定（gateway/templates/ip.conf.template）與後端系統檢查的路徑，
# 有空白或分號 nginx 起不來，有 / 或 .. 時這裡、閘道與後端看的可能不是同一個檔
# 用法：check-admin-cert.sh                       讀上一層的 .env（以 root 跑，tls-keys/ 只有 root 與閘道進得去；載入前先檢查權限，見 check-env.sh）
#       check-admin-cert.sh <設定資料夾> <名稱>   install.sh 與 pki.sh 用；pki.sh 把整份內容經 ssh 送到主機執行，所以帶參數時不能依賴別的檔
# 結束碼：0＝沒問題，或沿用 server-ip（由 pki.sh push 放）；1＝閘道會起不來；2＝只有效期不對（過期或還沒生效）：閘道照樣起得來、
# 也能 reload，但瀏覽器會擋後台。1、2 的原因都印在 stderr，由呼叫的腳本決定要不要中止
set -euo pipefail
die() { echo "錯誤：$*" >&2; exit 1; }
if (( $# == 0 )); then
  HERE="$(cd "$(dirname "$0")" && pwd)"
  # shellcheck source=deploy/host/check-env.sh
  . "$HERE/check-env.sh"
  ENV_FILE="$(checked_env "$(dirname "$HERE")/.env")"
  set -a
  # shellcheck source=/dev/null
  . "$ENV_FILE"
  set +a
  set -- "${HSM_CONFIG:-/opt/hsm/config}" "${HSM_ADMIN_CERT:-server-ip}"
fi
(( $# == 2 )) || die "用法：check-admin-cert.sh [<設定資料夾> <名稱>]"
CONFIG="$1" NAME="$2"
[[ "$NAME" != server-ip ]] || exit 0
CRT="$CONFIG/tls/$NAME.crt" KEY="$CONFIG/tls-keys/$NAME.key"
why() { echo "錯誤：後台憑證（.env 的 HSM_ADMIN_CERT=${NAME}）$*" >&2; }
bad() { why "$@"; exit 1; }
bad_dates() { why "$@"; exit 2; }
[[ "$NAME" =~ ^[A-Za-z0-9._-]+$ && "$NAME" != . && "$NAME" != .. ]] \
  || bad "的名稱只能用英數與 . _ -（不含 .crt），也不能是 . 或 ..：改 .env 再跑一次"
# openssl 印的日期換成秒數：GNU date 與 macOS 的 date 寫法不同
to_epoch() { date -u -d "$1" +%s 2>/dev/null || date -u -j -f '%b %e %T %Y %Z' "$1" +%s; }
# 閘道以 uid 101、gid 101 執行：照擁有者、群組、其他人的順序看它讀不讀得到
gateway_reads() {
  [[ -n "$(find -L "$1" \( -uid 101 -perm -400 \) -o \( ! -uid 101 -gid 101 -perm -040 \) -o \( ! -uid 101 ! -gid 101 -perm -004 \))" ]]
}

command -v openssl >/dev/null || die "找不到 openssl，沒辦法檢查後台憑證"
[[ -f "$CRT" ]] || bad "找不到憑證 ${CRT}：確認名稱沒有打錯（不含 .crt）、檔案已經放好"
[[ -f "$KEY" ]] || bad "找不到私鑰 ${KEY}：確認私鑰已經放好"
gateway_reads "$CRT" || bad "的憑證 ${CRT} 閘道（uid 101）讀不到：權限設成 644"
gateway_reads "$KEY" || bad "的私鑰 ${KEY} 閘道（uid 101）讀不到：擁有者設成 101、權限 600"
# -passin pass:：私鑰有密碼時直接失敗，不停下來問；閘道也讀不了有密碼的私鑰
crt_pub="$(openssl x509 -inform PEM -in "$CRT" -noout -pubkey 2>/dev/null)" || bad "的憑證 ${CRT} 讀不出來：要是 PEM 格式"
key_pub="$(openssl pkey -inform PEM -in "$KEY" -passin pass: -pubout 2>/dev/null)" || bad "的私鑰 ${KEY} 讀不出來：要是 PEM 格式、不能有密碼"
[[ "$crt_pub" == "$key_pub" ]] || bad "的憑證 ${CRT} 與私鑰 ${KEY} 不成對（憑證檔有好幾張時，伺服器憑證要放第一張）"
from="$(openssl x509 -in "$CRT" -noout -startdate | cut -d= -f2)" to="$(openssl x509 -in "$CRT" -noout -enddate | cut -d= -f2)"
now="$(date -u +%s)"
(( $(to_epoch "$from") <= now )) || bad_dates "的憑證 ${CRT} 還沒生效（${from} 起）"
(( $(to_epoch "$to") > now )) || bad_dates "的憑證 ${CRT} 已經過期（${to}）"
