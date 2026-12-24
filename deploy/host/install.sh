#!/usr/bin/env bash
# 主機上的設定：資料夾與權限、日誌保存、稽核規則、擋雲端中繼資料、SELinux 標籤。排程都在容器裡（compose.yaml）。
# 一台 Linux 主機的參考做法（deploy/README.md「主機的要求」）：假設部署檔在 /opt/hsm/deploy、設定與資料在 /opt/hsm 底下。
# 以 root 跑，讀同一層上一個資料夾的 .env；第一次啟動前跑一次，之後換了 .env 或升版再跑，重跑結果相同。
# 改主機之前先檢查，不過就中止：容器執行環境與 compose 能用、HSM_BLOCK_METADATA 與 HSM_HOST_AUDIT 只能是 on 或 off、
# 要擋中繼資料就要有 nft、要留主機稽核就要有稽核工具、有網域憑證就要有私鑰。其他缺的只警告、略過那一段；
# 預期外的指令失敗照樣中止（set -e）。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
set -a; . "$HERE/../.env"; set +a
# 不擋部署的問題：印到 stderr，也進 journald（-t hsm-deploy），結束前再列一次
WARNINGS=() NOTES=()
warn() { echo "警告：$1" >&2; logger -t hsm-deploy -p user.warning "$1"; WARNINGS+=("$1"); }
note() { echo "注意：$1" >&2; logger -t hsm-deploy -p user.notice "$1"; NOTES+=("$1"); }
die() { echo "錯誤：$1" >&2; exit 1; }
command -v "${HSM_CLI:-docker}" >/dev/null || die "找不到容器執行環境 ${HSM_CLI:-docker}（.env 的 HSM_CLI）：先照 deploy/README.md「1. 需要什麼」裝好"
${HSM_COMPOSE:-docker compose} version >/dev/null 2>&1 || die "${HSM_COMPOSE:-docker compose} 不能用（.env 的 HSM_COMPOSE）：先照 deploy/README.md「1. 需要什麼」裝好 Docker Compose v2"
BLOCK_METADATA="${HSM_BLOCK_METADATA:-on}" HOST_AUDIT="${HSM_HOST_AUDIT:-on}"
[[ "$BLOCK_METADATA" == on || "$BLOCK_METADATA" == off ]] || die ".env 的 HSM_BLOCK_METADATA 只能是 on 或 off（現在是 ${BLOCK_METADATA}）"
[[ "$HOST_AUDIT" == on || "$HOST_AUDIT" == off ]] || die ".env 的 HSM_HOST_AUDIT 只能是 on 或 off（現在是 ${HOST_AUDIT}）"
[[ "$BLOCK_METADATA" == off || -x /usr/sbin/nft ]] || die "找不到 /usr/sbin/nft：雲端主機要用它擋容器連中繼資料位址，先裝 nftables；不在雲端的主機在 .env 設 HSM_BLOCK_METADATA=off"
[[ "$HOST_AUDIT" == off ]] || { [[ -d /etc/audit/rules.d ]] && command -v augenrules >/dev/null && command -v auditctl >/dev/null; } \
  || die "沒有主機稽核的工具（/etc/audit/rules.d、augenrules、auditctl）：RHEL 10 裝 audit-rules、Ubuntu 裝 auditd；主機的基準設定已經監看設定與祕密的異動時，在 .env 設 HSM_HOST_AUDIT=off"
TLS_DIR=/opt/hsm/config/tls KEYS_DIR=/opt/hsm/config/tls-keys
[[ -z "${HSM_API_DOMAIN:-}" || ! -f "$TLS_DIR/server-domain.crt" || -f "$KEYS_DIR/server-domain.key" ]] \
  || die "有 $TLS_DIR/server-domain.crt 但沒有 $KEYS_DIR/server-domain.key：把網域憑證的私鑰放進去再跑一次"

# 這幾個資料夾在主機稽核的監看範圍內：已經存在就不再建，否則每次部署都會留下 success=no 的紀錄。
# 755 不是保護用的權限，已存在時不再校正；祕密資料夾的 700 才要每次確認
for d in /opt/hsm/config "$TLS_DIR" /opt/hsm/config/gateway /opt/hsm/config/mail; do [[ -d "$d" ]] || install -d -m 755 "$d"; done
# 伺服器私鑰的資料夾（為什麼跟 tls/ 分開見 deploy/README.md「檔案放哪」）：只有閘道的群組 101 進得去，這個權限是保護用的，每次確認
[[ -d "$KEYS_DIR" ]] || install -d -m 750 -o root -g 101 "$KEYS_DIR"
[[ "$(stat -c %a:%u:%g "$KEYS_DIR")" == 750:0:101 ]] || { chown root:101 "$KEYS_DIR"; chmod 750 "$KEYS_DIR"; }
# 每日系統檢查由後端自己跑，這個資料夾只是唯讀掛進後端量資料磁碟用量，裡面不放東西
install -d -m 755 /opt/hsm/data/health
SECRETS_DIR="${HSM_SECRETS_DIR:-/opt/hsm/config/secrets}"
[[ -d "$SECRETS_DIR" ]] || install -d -m 700 "$SECRETS_DIR"
[[ "$(stat -c %a "$SECRETS_DIR")" == 700 ]] || chmod 700 "$SECRETS_DIR"
# postgres 掛在容器的 /var/lib/postgresql，資料目錄在它底下由容器建立並改成 999 擁有；掛載點本身要能穿過
install -d -m 755 /opt/hsm/data/acme /opt/hsm/data/postgres

# 日誌：本機保存 1 年；轉送到 SIEM 的範本放著，預設不啟用
install -D -m 644 "$HERE/journald-hsm.conf" /etc/systemd/journald.conf.d/hsm.conf
systemctl restart systemd-journald
install -m 644 "$HERE/rsyslog-hsm-forward.conf.example" /opt/hsm/config/rsyslog-hsm-forward.conf.example

# 祕密放記憶體時，開機就先建好空資料夾（稽核規則要監看的路徑得先存在），內容由祕密管理工具寫入；
# 硬碟上若還留著之前的祕密檔，確認每一個都已經在新的資料夾裡（原本有內容的，新的也不能是空檔）才覆寫後刪掉。
# 有缺的就整批不刪：CUSTODY_ADMIN_TOTP_KEY 這類祕密沒辦法重新產生，刪了就救不回來
if [[ "$SECRETS_DIR" == /run/* ]]; then
  printf 'd %s 0700 root root -\n' "$SECRETS_DIR" > /etc/tmpfiles.d/hsm-secrets.conf
  if [[ -d /opt/hsm/config/secrets ]]; then
    # 檢查與刪除看同一批檔案（含隱藏檔與子資料夾）：沒檢查過的不刪。
    # 硬碟上是空檔的（例如 SMTP 不認證時的 CUSTODY_MAIL_SMTP_PASSWORD）新資料夾裡有同名檔就算數，否則永遠算缺、整批刪不掉
    missing=()
    while IFS= read -r -d '' f; do
      rel="${f#/opt/hsm/config/secrets/}"
      if [[ -s "$f" ]]; then
        [[ -s "$SECRETS_DIR/$rel" ]] || missing+=("$rel")
      else
        [[ -f "$SECRETS_DIR/$rel" ]] || missing+=("$rel")
      fi
    done < <(find /opt/hsm/config/secrets -type f -print0)
    if (( ${#missing[@]} == 0 )); then
      find /opt/hsm/config/secrets -type f -exec shred -u {} +
      rm -rf /opt/hsm/config/secrets
    else
      warn "硬碟上的祕密（/opt/hsm/config/secrets）沒有刪：${SECRETS_DIR} 還缺 ${missing[*]}；祕密管理工具寫好之後再跑一次就會刪"
    fi
  fi
else
  rm -f /etc/tmpfiles.d/hsm-secrets.conf
fi

# 設定、憑證與祕密資料夾的異動留稽核紀錄（祕密資料夾依 HSM_SECRETS_DIR）；祕密資料夾連讀取也記，誰讀過 PIN 等祕密查得到
# 祕密資料夾的規則放最前面：預設它在 /opt/hsm/config 底下，稽核以第一條符合的規則分類，放後面會被記成 hsm-config。
# /opt/hsm/deploy 常是符號連結，監看連結本身抓不到裡面檔案的異動，所以改監看它指到的實際路徑。
# HSM_HOST_AUDIT=off：由主機的基準設定監看，這裡不裝；之前裝過的拿掉
if [[ "$HOST_AUDIT" == on ]]; then
  DEPLOY_REAL="$(readlink -f /opt/hsm/deploy)"
  { printf -- '-w %s -p rwa -k hsm-secrets\n' "$SECRETS_DIR"; sed "s#^-w /opt/hsm/deploy #-w ${DEPLOY_REAL} #" "$HERE/audit-hsm.rules"; } > /etc/audit/rules.d/hsm.rules
  chmod 640 /etc/audit/rules.d/hsm.rules
  # 載入失敗（例如主機稽核設定已鎖定 -e 2，要重開機才生效）不擋部署，但要警告；以實際生效的規則為準，不看 augenrules 的結束碼
  augenrules --load >/dev/null 2>&1 || true
  for key in hsm-config hsm-secrets hsm-deploy hsm-systemd; do
    if ! auditctl -l 2>/dev/null | grep -q -- "-k ${key}\$"; then
      warn "主機稽核規則 ${key} 沒有生效（已寫入 /etc/audit/rules.d/hsm.rules，主機稽核設定鎖定時要重開機）；部署繼續"
    fi
  done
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
  # 不在雲端：不擋，之前裝過的拿掉。先拿掉容器執行環境的相依再停服務，否則停服務會連帶停掉容器執行環境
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
  [[ -d /opt/hsm/config/letsencrypt ]] || install -d -m 700 -o 101 -g 101 /opt/hsm/config/letsencrypt
  chown -R 101:101 /opt/hsm/config/letsencrypt /opt/hsm/data/acme
fi

# Podman 沒有常駐的 daemon，開機後要靠 podman-restart 把 restart 政策的容器拉起來；
# podman compose 背後的 Docker Compose 透過 Podman 的 API（podman.socket）操作容器
if [[ "${HSM_CLI:-docker}" == podman ]]; then
  systemctl enable podman-restart.service >/dev/null
  systemctl enable --now podman.socket >/dev/null
fi

# SELinux（RHEL）：設定、資料與記憶體裡的祕密資料夾標成容器可用，原因見 host/hsm-signing.cil 與 deploy/README.md「SELinux」
if command -v selinuxenabled >/dev/null && selinuxenabled; then
  if semodule -i "$HERE/hsm-signing.cil"; then
    for d in /opt/hsm/config /opt/hsm/data /run/hsm; do [[ ! -d "$d" ]] || restorecon -R "$d"; done
  else
    warn "SELinux 標籤模組 host/hsm-signing.cil 沒有載入（semodule -i 失敗）：容器讀不到記憶體裡的祕密、restorecon 之後寫不進資料庫時會以權限不足失敗；部署繼續"
  fi
  if [[ "$SECRETS_DIR" == /run/* && "$SECRETS_DIR" != /run/hsm && "$SECRETS_DIR" != /run/hsm/* ]]; then
    warn "祕密資料夾 ${SECRETS_DIR} 在 /run 底下但不在 /run/hsm 底下：host/hsm-signing.cil 只標 /run/hsm，容器讀不到；改用 /run/hsm/secrets；部署繼續"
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
