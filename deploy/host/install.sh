#!/usr/bin/env bash
# 主機上的設定：資料夾與權限、日誌保存、稽核規則、擋雲端中繼資料、SELinux 標籤。排程都在容器裡（compose.yaml）。
# 一台 Linux 主機的參考做法（deploy/README.md「主機的要求」）：假設部署檔在 /opt/hsm/deploy；設定與資料照 .env 的 HSM_CONFIG、HSM_DATA（預設 /opt/hsm 底下）。
# 以 root 跑，讀同一層上一個資料夾的 .env；第一次啟動前跑一次，之後換了 .env 或升版再跑，重跑結果相同。
# 改主機之前先檢查，不過就中止：.env 與它所在的資料夾只有 root 能改（見 check-env.sh）、
# 容器執行環境與 compose 能用、HSM_BLOCK_METADATA 與 HSM_HOST_AUDIT 只能是 on 或 off、
# HSM_CONFIG、HSM_DATA 與 HSM_SECRETS_DIR 要是絕對路徑、只用英數字與 . _ - /、至少兩層，HSM_CONFIG 與 HSM_DATA 不能重疊、
# 要擋中繼資料就要有 nft、要留主機稽核就要有稽核工具、有網域憑證就要有私鑰、
# 後台另用一張憑證（HSM_ADMIN_CERT）時那張要能用（check-admin-cert.sh）。其他缺的只警告、略過那一段；
# 預期外的指令失敗照樣中止（set -e）。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
die() { echo "錯誤：$1" >&2; exit 1; }
# shellcheck source=deploy/host/check-env.sh
. "$HERE/check-env.sh"
ENV_FILE="$(checked_env "$(dirname "$HERE")/.env")"
set -a
# shellcheck source=/dev/null
. "$ENV_FILE"
set +a
# 不擋部署的問題：印到 stderr，也進 journald（-t hsm-deploy），結束前再列一次
WARNINGS=() NOTES=()
warn() { echo "警告：$1" >&2; logger -t hsm-deploy -p user.warning "$1"; WARNINGS+=("$1"); }
note() { echo "注意：$1" >&2; logger -t hsm-deploy -p user.notice "$1"; NOTES+=("$1"); }
command -v "${HSM_CLI:-docker}" >/dev/null || die "找不到容器執行環境 ${HSM_CLI:-docker}（.env 的 HSM_CLI）：先照 deploy/README.md「1. 需要什麼」裝好"
${HSM_COMPOSE:-docker compose} version >/dev/null 2>&1 || die "${HSM_COMPOSE:-docker compose} 不能用（.env 的 HSM_COMPOSE）：先照 deploy/README.md「1. 需要什麼」裝好 Docker Compose v2"
BLOCK_METADATA="${HSM_BLOCK_METADATA:-on}" HOST_AUDIT="${HSM_HOST_AUDIT:-on}"
[[ "$BLOCK_METADATA" == on || "$BLOCK_METADATA" == off ]] || die ".env 的 HSM_BLOCK_METADATA 只能是 on 或 off（現在是 ${BLOCK_METADATA}）"
[[ "$HOST_AUDIT" == on || "$HOST_AUDIT" == off ]] || die ".env 的 HSM_HOST_AUDIT 只能是 on 或 off（現在是 ${HOST_AUDIT}）"
# 設 off 時確認主機真的不在雲端：連得到中繼資料位址就照樣擋。設 on 本來就會擋，不用判斷。
# 只送一次要求，AWS、GCP、Azure 都涵蓋：帶 GCP 與 Azure 要的標頭；收到任何 HTTP 回應都算（AWS 只開 IMDSv2 時沒帶權杖回 401）。
# 用 bash 的 /dev/tcp：不用另外裝 curl，也不會走 http_proxy（代理伺服器的回應會誤判）。沒有路由時馬上失敗，封包被丟掉時最多等 3 秒
in_cloud() {
  timeout 3 bash -c '
    exec 3<>/dev/tcp/169.254.169.254/80 || exit 1
    printf "GET / HTTP/1.1\r\nHost: 169.254.169.254\r\nMetadata-Flavor: Google\r\nMetadata: true\r\nConnection: close\r\n\r\n" >&3
    IFS= read -r status <&3 && [[ "$status" == HTTP/* ]]' 2>/dev/null
}
NFT_HINT="不在雲端的主機在 .env 設 HSM_BLOCK_METADATA=off"
if [[ "$BLOCK_METADATA" == off ]] && in_cloud; then
  BLOCK_METADATA=on NFT_HINT="這台主機連得到這個位址，設 HSM_BLOCK_METADATA=off 也照樣要擋"
  note ".env 設了 HSM_BLOCK_METADATA=off，但這台主機連得到雲端的中繼資料位址（169.254.169.254），當作在雲端：照樣擋容器連這個位址"
fi
[[ "$BLOCK_METADATA" == off || -x /usr/sbin/nft ]] || die "找不到 /usr/sbin/nft：雲端主機要用它擋容器連中繼資料位址，先裝 nftables；${NFT_HINT}"
[[ "$HOST_AUDIT" == off ]] || { [[ -d /etc/audit/rules.d ]] && command -v augenrules >/dev/null && command -v auditctl >/dev/null; } \
  || die "沒有主機稽核的工具（/etc/audit/rules.d、augenrules、auditctl）：RHEL 10 裝 audit-rules、Ubuntu 裝 auditd；主機的基準設定已經監看設定與祕密的異動時，在 .env 設 HSM_HOST_AUDIT=off"
# 設定與資料的資料夾，預設跟 compose 相同。稽核規則與 SELinux 標籤寫實際路徑（符號連結本身監看、標籤不到裡面的檔案）。
# real_dir <變數名稱> <路徑>：檢查後印出實際路徑。路徑直接寫進規則，所以只收英數字與 . _ - /（LC_ALL=C：其他語系的 A-Z 會對到 é 這類字）；
# 至少兩層，免得 /var、/opt 這種整棵樹被標籤
real_dir() {
  local LC_ALL=C real
  [[ "$2" == /* ]] || die ".env 的 $1 要是絕對路徑（現在是 ${2}）"
  real="$(readlink -m "$2")"
  [[ "$real" =~ ^(/[A-Za-z0-9._-]+){2,}$ ]] || die ".env 的 $1 的實際路徑 ${real} 要至少兩層、只用英數字與 . _ - /：稽核規則與 SELinux 標籤直接寫這個路徑"
  echo "$real"
}
CONFIG="${HSM_CONFIG:-/opt/hsm/config}" DATA="${HSM_DATA:-/opt/hsm/data}"
CONFIG_REAL="$(real_dir HSM_CONFIG "$CONFIG")"
DATA_REAL="$(real_dir HSM_DATA "$DATA")"
# 祕密資料夾後面一律用實際路徑：HSM_SECRETS_DIR 是符號連結時，權限、是不是在記憶體裡、稽核規則看的都是連結指到的資料夾
SECRETS_REAL="$(real_dir HSM_SECRETS_DIR "${HSM_SECRETS_DIR:-/opt/hsm/config/secrets}")"
# 加上結尾的 / 再比，相同與一個在另一個裡面都算
[[ "$CONFIG_REAL/" != "$DATA_REAL/"* && "$DATA_REAL/" != "$CONFIG_REAL/"* ]] \
  || die ".env 的 HSM_CONFIG（${CONFIG_REAL}）與 HSM_DATA（${DATA_REAL}）不能是同一個資料夾，也不能一個在另一個裡面"
# 稽核規則與 SELinux 模組先在暫存資料夾產生：範本改了寫法、換不到實際路徑時在改主機之前就中止，不會靜靜地留著預設路徑。
# render <範本> <輸出檔> <原本的行首> <換成的行首>…
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
render() {
  local template="$1" out="$2" args=()
  shift 2
  while (( $# )); do
    grep -q "^$1" "$template" || die "${template##*/} 裡沒有以「${1}」開頭的行：範本改了寫法，install.sh 的替換要跟著改"
    args+=(-e "s#^$1#$2#")
    shift 2
  done
  sed "${args[@]}" "$template" > "$out"
}
# 稽核規則的設定資料夾與 /opt/hsm/deploy、SELinux 模組的設定與資料資料夾換成實際路徑（原因見後面寫入規則、載入模組的地方）。
# 範本的註解照原樣寫進規則檔，載入的模組也含註解，所以替換的說明寫在這裡、不改範本：路徑沒改時產生的規則檔與模組跟以前一模一樣。
# SELinux 的路徑是正規表示式，. 寫成 [.] 才只對到點本身
DEPLOY_REAL="$(readlink -m /opt/hsm/deploy)"
render "$HERE/audit-hsm.rules" "$WORK/audit-hsm.rules" "-w /opt/hsm/config " "-w ${CONFIG_REAL} " "-w /opt/hsm/deploy " "-w ${DEPLOY_REAL} "
render "$HERE/hsm-signing.cil" "$WORK/hsm-signing.cil" \
  '(filecon "/opt/hsm/config(' "(filecon \"${CONFIG_REAL//./[.]}(" '(filecon "/opt/hsm/data(' "(filecon \"${DATA_REAL//./[.]}("
# 祕密資料夾不在設定、資料資料夾裡也不在 /run 底下時另外標：例如 /srv 底下預設是 var_t，容器讀不到。
# 在那兩個資料夾裡的已經標了，不再寫一條（同樣的規則寫兩次 semodule 會失敗）；/run 底下只標 /run/hsm，其他位置後面會警告
if [[ "$SECRETS_REAL/" != "$CONFIG_REAL/"* && "$SECRETS_REAL/" != "$DATA_REAL/"* && "$SECRETS_REAL" != /run/* ]]; then
  printf '(filecon "%s(/.*)?" any (system_u object_r container_file_t ((s0) (s0))))\n' "${SECRETS_REAL//./[.]}" >> "$WORK/hsm-signing.cil"
fi
TLS_DIR="$CONFIG/tls" KEYS_DIR="$CONFIG/tls-keys"
[[ -z "${HSM_API_DOMAIN:-}" || ! -f "$TLS_DIR/server-domain.crt" || -f "$KEYS_DIR/server-domain.key" ]] \
  || die "有 $TLS_DIR/server-domain.crt 但沒有 $KEYS_DIR/server-domain.key：把網域憑證的私鑰放進去再跑一次"
rc=0; "$HERE/check-admin-cert.sh" "$CONFIG" "${HSM_ADMIN_CERT:-server-ip}" || rc=$?
case $rc in
  0) ;;
  2) die "主機沒有更動；換上在效期內的憑證再跑一次。閘道照常運作，但瀏覽器會擋後台" ;;
  *) die "主機沒有更動；改好再跑一次，在那之前不要重建或重啟閘道，否則客戶 API 與後台會一起停" ;;
esac

# 這幾個資料夾在主機稽核的監看範圍內：已經存在就不再建，否則每次部署都會留下 success=no 的紀錄。
# 755 不是保護用的權限，已存在時不再校正；祕密資料夾的 700 才要每次確認
for d in "$CONFIG" "$TLS_DIR" "$CONFIG/gateway" "$CONFIG/mail"; do [[ -d "$d" ]] || install -d -m 755 "$d"; done
# 伺服器私鑰的資料夾（為什麼跟 tls/ 分開見 deploy/README.md「檔案放哪」）：只有閘道的群組 101 進得去，這個權限是保護用的，每次確認
[[ -d "$KEYS_DIR" ]] || install -d -m 750 -o root -g 101 "$KEYS_DIR"
[[ "$(stat -c %a:%u:%g "$KEYS_DIR")" == 750:0:101 ]] || { chown root:101 "$KEYS_DIR"; chmod 750 "$KEYS_DIR"; }
# 每日系統檢查由後端自己跑，這個資料夾只是唯讀掛進後端量資料磁碟用量，裡面不放東西
install -d -m 755 "$DATA/health"
[[ -n "${HSM_SECRETS_DIR:-}" || "$CONFIG_REAL" == /opt/hsm/config ]] \
  || note "沒填 HSM_SECRETS_DIR，祕密從 /opt/hsm/config/secrets 讀（compose 的預設，不跟著 HSM_CONFIG）；要放在 ${CONFIG}/secrets 就在 .env 填 HSM_SECRETS_DIR"
[[ -d "$SECRETS_REAL" ]] || install -d -m 700 "$SECRETS_REAL"
[[ "$(stat -c %a "$SECRETS_REAL")" == 700 ]] || chmod 700 "$SECRETS_REAL"
# postgres 掛在容器的 /var/lib/postgresql，資料目錄在它底下由容器建立並改成 999 擁有；掛載點本身要能穿過
install -d -m 755 "$DATA/acme" "$DATA/postgres"

# 日誌：本機保存 1 年；外拋到日誌伺服器的範本放著，預設不啟用
install -D -m 644 "$HERE/journald-hsm.conf" /etc/systemd/journald.conf.d/hsm.conf
systemctl restart systemd-journald
# 重啟後 journald 仍寫在 /run/log/journal（記憶體），要等開機時的 flush 才搬到磁碟；不 flush，第一次重開機前的日誌會丟掉
journalctl --flush
install -m 644 "$HERE/rsyslog-hsm-forward.conf.example" "$CONFIG/rsyslog-hsm-forward.conf.example"

# 祕密放記憶體時，開機就先建好空資料夾（稽核規則要監看的路徑得先存在），內容由祕密管理工具寫入；
# 硬碟上若還留著之前的祕密檔，確認每一個都已經在新的資料夾裡（原本有內容的，新的也不能是空檔）才覆寫後刪掉。
# 有缺的就整批不刪：CUSTODY_ADMIN_TOTP_KEY 這類祕密沒辦法重新產生，刪了就救不回來
if [[ "$SECRETS_REAL" == /run/* ]]; then
  printf 'd %s 0700 root root -\n' "$SECRETS_REAL" > /etc/tmpfiles.d/hsm-secrets.conf
  # 硬碟上的祕密資料夾：HSM_SECRETS_DIR 沒填時 compose 用的 /opt/hsm/config/secrets（不跟著 HSM_CONFIG），以及 HSM_CONFIG 底下的 secrets/；
  # 兩個是同一個資料夾（例如 HSM_CONFIG 是指到 /opt/hsm/config 的符號連結）時只看一次
  DISK_SECRETS=(/opt/hsm/config/secrets)
  [[ "$CONFIG/secrets" -ef /opt/hsm/config/secrets ]] || DISK_SECRETS+=("$CONFIG/secrets")
  # 檢查與刪除看同一批檔案（含隱藏檔與子資料夾）：沒檢查過的不刪。
  # 硬碟上是空檔的（例如 SMTP 不認證時的 CUSTODY_MAIL_SMTP_PASSWORD）新資料夾裡有同名檔就算數，否則永遠算缺、整批刪不掉
  found=() missing=() links=()
  for d in "${DISK_SECRETS[@]}"; do
    # 看實際的資料夾：是符號連結時，祕密檔在它指到的地方。跟現在用的資料夾相同、或一個在另一個裡面，就不是留下來的
    d="$(readlink -m "$d")"
    [[ -d "$d" && "$SECRETS_REAL/" != "$d/"* && "$d/" != "$SECRETS_REAL/"* ]] || continue
    found+=("$d")
    while IFS= read -r -d '' f; do
      if [[ -L "$f" ]]; then
        # 資料夾裡的符號連結不刪，它指到的檔案也沒檢查：指到現在用的資料夾就是正常的，指到別處而且還在的要警告
        t="$(readlink -m "$f")"
        [[ ! -e "$t" || "$SECRETS_REAL/" == "$t/"* || "$t/" == "$SECRETS_REAL/"* ]] || links+=("$f")
        continue
      fi
      rel="${f#"$d"/}"
      if [[ -s "$f" ]]; then
        [[ -s "$SECRETS_REAL/$rel" ]] || missing+=("$rel")
      else
        [[ -f "$SECRETS_REAL/$rel" ]] || missing+=("$rel")
      fi
    done < <(find "$d" \( -type f -o -type l \) -print0)
  done
  if (( ${#found[@]} && ${#missing[@]} == 0 )); then
    find "${found[@]}" -type f -exec shred -u {} +
    # 只刪空的資料夾，裡面的符號連結留著；資料夾本身是掛載點時刪不掉，留著空的不影響
    find "${found[@]}" -depth -type d -empty -delete 2>/dev/null || true
  elif (( ${#found[@]} )); then
    warn "硬碟上的祕密（${found[*]}）沒有刪：${SECRETS_REAL} 還缺 ${missing[*]}；祕密管理工具寫好之後再跑一次就會刪"
  fi
  (( ${#links[@]} == 0 )) || warn "硬碟上的祕密資料夾裡有符號連結（${links[*]}），它指到的內容沒有檢查也沒有刪：是祕密的話自己用 shred -u 刪掉，再刪掉連結"
else
  rm -f /etc/tmpfiles.d/hsm-secrets.conf
fi

# 設定、憑證與祕密資料夾的異動留稽核紀錄（祕密資料夾依 HSM_SECRETS_DIR 的實際路徑）；祕密資料夾連讀取也記，誰讀過 PIN 等祕密查得到
# 祕密資料夾的規則放最前面：預設它在 /opt/hsm/config 底下，稽核以第一條符合的規則分類，放後面會被記成 hsm-config。
# /opt/hsm/deploy 常是符號連結，監看連結本身抓不到裡面檔案的異動，所以改監看它指到的實際路徑（設定資料夾也一樣）。
# HSM_HOST_AUDIT=off：由主機的基準設定監看，這裡不裝；之前裝過的拿掉
if [[ "$HOST_AUDIT" == on ]]; then
  { printf -- '-w %s -p rwa -k hsm-secrets\n' "$SECRETS_REAL"; cat "$WORK/audit-hsm.rules"; } > /etc/audit/rules.d/hsm.rules
  chmod 640 /etc/audit/rules.d/hsm.rules
  # 載入失敗（例如主機稽核設定已鎖定 -e 2，要重開機才生效）不擋部署，但要警告；以實際生效的規則為準，不看 augenrules 的結束碼。
  # 每一條連路徑一起比：只比標籤的話，鎖定時改了 HSM_CONFIG，舊路徑的同名規則還在，看起來像生效了
  augenrules --load >/dev/null 2>&1 || true
  active="$(auditctl -l 2>/dev/null || true)"
  while IFS= read -r rule; do
    grep -qxF -- "$rule" <<<"$active" \
      || warn "主機稽核規則 ${rule} 沒有生效（已寫入 /etc/audit/rules.d/hsm.rules，主機稽核設定鎖定時要重開機）；部署繼續"
  done < <(grep -- '^-w ' /etc/audit/rules.d/hsm.rules)
else
  note "HSM_HOST_AUDIT=off，沒有載入主機稽核規則：設定與祕密的異動要由主機的基準設定留紀錄（deploy/README.md「設定與祕密的異動要留紀錄」）"
  if [[ -f /etc/audit/rules.d/hsm.rules ]]; then
    rm -f /etc/audit/rules.d/hsm.rules
    ! command -v augenrules >/dev/null || augenrules --load >/dev/null 2>&1 || true
    ! grep -q -- '-k hsm-' <<<"$(auditctl -l 2>/dev/null)" \
      || warn "已刪掉 /etc/audit/rules.d/hsm.rules，但舊的主機稽核規則還在生效（主機稽核設定鎖定時要重開機）；部署繼續"
  fi
fi

# 主機要校時，用哪個校時服務都可以（chrony、systemd-timesyncd 等）
[[ "$(timedatectl show -p NTPSynchronized --value 2>/dev/null)" == yes ]] \
  || warn "主機時鐘沒有跟 NTP 同步（timedatectl 的 NTPSynchronized 不是 yes）：確認校時服務在跑、連得到 NTP 來源（deploy/README.md「校時」）；部署繼續"

if [[ "$BLOCK_METADATA" == off ]]; then
  # 設 off 而且連不到中繼資料位址：不擋，之前裝過的拿掉。先拿掉容器執行環境的相依再停服務，否則停服務會連帶停掉容器執行環境
  for unit in docker.service podman-restart.service; do rm -f "/etc/systemd/system/$unit.d/hsm-metadata.conf"; done
  systemctl daemon-reload
  systemctl disable --now hsm-block-metadata.service >/dev/null 2>&1 || true
  rm -f /etc/systemd/system/hsm-block-metadata.service
  systemctl daemon-reload
  [[ ! -x /usr/sbin/nft ]] || /usr/sbin/nft delete table inet hsm_metadata 2>/dev/null || true
else
  install -m 644 "$HERE"/systemd/hsm-block-metadata.service /etc/systemd/system/
  for unit in docker.service podman-restart.service; do
    # 擋中繼資料伺服器的規則沒載入就不啟動容器，否則在雲端主機上容器拿得到主機的權杖
    f="/etc/systemd/system/$unit.d/hsm-metadata.conf"
    [[ -d "${f%/*}" ]] || mkdir -p "${f%/*}"    # 已存在就不建：mkdir 已存在的資料夾會在主機稽核留一筆失敗紀錄
    printf '[Unit]\nRequires=hsm-block-metadata.service\nAfter=hsm-block-metadata.service\n' > "$f"
  done
  systemctl daemon-reload
  systemctl enable hsm-block-metadata.service >/dev/null
  # 部署時就生效，不等下次開機：直接載入最新的規則，服務只在還沒啟動過時啟動。不用 restart：容器執行環境 Requires 這個服務，
  # 它一重啟 systemd 會連帶重啟容器執行環境，所有容器（連資料庫）都停掉再起
  /usr/sbin/nft -f "$HERE/block-metadata.nft"
  systemctl start hsm-block-metadata.service
fi
if [[ -n "${HSM_API_DOMAIN:-}" ]]; then
  # 第一次還沒有網域憑證時先放一張自簽的，閘道才起得來回應 HTTP-01 驗證；certbot 容器拿到正式的就換掉
  if [[ ! -f "$TLS_DIR/server-domain.crt" ]]; then
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 7 -subj "/CN=$HSM_API_DOMAIN" \
      -keyout "$KEYS_DIR/server-domain.key" -out "$TLS_DIR/server-domain.crt" 2>/dev/null
  fi
  # certbot 容器以 101 執行（跟閘道相同）：只覆寫這兩個檔的內容，不給它資料夾的寫入權限
  chown 101:101 "$TLS_DIR/server-domain.crt" "$KEYS_DIR/server-domain.key"
  chmod 644 "$TLS_DIR/server-domain.crt"; chmod 600 "$KEYS_DIR/server-domain.key"
  [[ -d "$CONFIG/letsencrypt" ]] || install -d -m 700 -o 101 -g 101 "$CONFIG/letsencrypt"
  chown -R 101:101 "$CONFIG/letsencrypt" "$DATA/acme"
fi

# Podman 沒有常駐的 daemon，開機後要靠 podman-restart 把 restart 政策的容器拉起來；
# podman compose 背後的 Docker Compose 透過 Podman 的 API（podman.socket）操作容器
if [[ "${HSM_CLI:-docker}" == podman ]]; then
  systemctl enable podman-restart.service >/dev/null
  systemctl enable --now podman.socket >/dev/null
fi

# SELinux（RHEL）：設定、資料與記憶體裡的祕密資料夾標成容器可用，原因見 host/hsm-signing.cil 與 deploy/README.md「SELinux」
# 載入換好實際路徑的模組（前面產生的）；模組名稱取自檔名，同名重新載入會整個取代，路徑改過時舊位置的規則不會留著
if command -v selinuxenabled >/dev/null && selinuxenabled; then
  if semodule -i "$WORK/hsm-signing.cil"; then
    for d in "$CONFIG_REAL" "$DATA_REAL" "$SECRETS_REAL" /run/hsm; do [[ ! -d "$d" ]] || restorecon -R "$d"; done
  else
    warn "SELinux 標籤模組 host/hsm-signing.cil 沒有載入（semodule -i 失敗）：容器讀不到記憶體裡的祕密、restorecon 之後寫不進資料庫時會以權限不足失敗；部署繼續"
  fi
  if [[ "$SECRETS_REAL" == /run/* && "$SECRETS_REAL" != /run/hsm && "$SECRETS_REAL" != /run/hsm/* ]]; then
    warn "祕密資料夾 ${SECRETS_REAL} 在 /run 底下但不在 /run/hsm 底下：host/hsm-signing.cil 只標 /run/hsm，容器讀不到；改用 /run/hsm/secrets；部署繼續"
  fi
fi

if (( ${#NOTES[@]} )); then
  echo "完成，有 ${#NOTES[@]} 個注意事項：" >&2
  printf -- '- %s\n' "${NOTES[@]}" >&2
fi
if (( ${#WARNINGS[@]} )); then
  echo "完成，有 ${#WARNINGS[@]} 個警告：" >&2
  printf -- '- %s\n' "${WARNINGS[@]}" >&2
fi
