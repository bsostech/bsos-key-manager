#!/usr/bin/env bash
# 本機用 Docker 跑整套：產生測試 CA、憑證與祕密，代替主機上的 /opt/hsm/config 與資料磁碟。
# 全部放在 deploy/local/.state/（不進版控）；重跑會沿用已有的，刪掉 .state 就從頭來。
# 同一台電腦起第二套：換狀態資料夾、網段、埠號與 compose 專案名稱（見 deploy/README.md「同一台電腦起第二套」）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/lib.sh"
export HSM_PKI_DIR="$STATE/pki" HSM_PKI_NOPASS=1 HSM_PKI_YES=1 HSM_PKI_CA_NAME="hsm-signing local test"
PKI="$HERE/../pki/pki.sh"
CONF="$STATE/config"
mkdir -p "$CONF/tls" "$CONF/tls-keys" "$CONF/secrets" "$CONF/gateway" "$CONF/mail" "$STATE/data/health" "$STATE/clients"

"$PKI" init
[[ -f "$HSM_PKI_DIR/server-ca/issued/server-ip.crt" ]] || "$PKI" issue-server-ip 127.0.0.1

# 用網域連的那一套：主機上用 Let's Encrypt，本機改用 server-ca 發給 *.localhost
if [[ ! -f "$HSM_PKI_DIR/server-ca/issued/server-domain.crt" ]]; then
  easyrsa --batch --pki="$HSM_PKI_DIR/server-ca" --vars="$HERE/../pki/server-ca/vars" --nopass \
    --req-cn=sign-api.localhost --san=DNS:sign-api.localhost --san=DNS:sign-admin.localhost build-server-full server-domain
fi

# 測試用的客戶端：自己產生私鑰與 CSR（客戶的做法），再由 client-ca 發證
client() {
  local name="$1"
  [[ -f "$STATE/clients/$name.crt" ]] && return
  openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=$name" \
    -keyout "$STATE/clients/$name.key" -out "$STATE/clients/$name.csr" 2>/dev/null
  "$PKI" issue-client "$STATE/clients/$name.csr" "$name" >/dev/null
  cp "$HSM_PKI_DIR/client-ca/issued/$name.crt" "$STATE/clients/$name.crt"
}
client test-client
client revoked-test
# 已過期的憑證（驗證閘道擋過期）：用 easy-rsa 指定過去的效期
if [[ ! -f "$STATE/clients/expired-test.crt" ]]; then
  openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj /CN=expired-test \
    -keyout "$STATE/clients/expired-test.key" -out "$STATE/clients/expired-test.csr" 2>/dev/null
  E=(easyrsa --batch --pki="$HSM_PKI_DIR/client-ca" --vars="$HERE/../pki/client-ca/vars")
  "${E[@]}" import-req "$STATE/clients/expired-test.csr" expired-test
  "${E[@]}" --startdate=20240101000000Z --enddate=20250101000000Z sign-req client expired-test
  cp "$HSM_PKI_DIR/client-ca/issued/expired-test.crt" "$STATE/clients/expired-test.crt"
fi

"$PKI" push --out "$CONF" >/dev/null
cp "$HSM_PKI_DIR/server-ca/issued/server-domain.crt" "$CONF/tls/server-domain.crt"
cp "$HSM_PKI_DIR/server-ca/private/server-domain.key" "$CONF/tls-keys/server-domain.key"
cp "$HSM_PKI_DIR/server-ca/ca.crt" "$STATE/server-ca.pem"

# 祕密：一個祕密一個檔。本機測試才用隨機值自動產生；主機上由維運人員或祕密管理工具放
secret() { [[ -f "$CONF/secrets/$1" ]] || printf '%s' "$2" > "$CONF/secrets/$1"; }
rand() { openssl rand -hex 24; }
secret POSTGRES_PASSWORD "$(rand)"
secret CUSTODY_OWNER_PASSWORD "$(rand)"
secret CUSTODY_APP_PASSWORD "$(rand)"
secret CUSTODY_READONLY_PASSWORD "$(rand)"
secret CUSTODY_ADMIN_TOTP_KEY "$(openssl rand -base64 32)"
secret CUSTODY_ADMIN_INITIAL_PASSWORD "$(rand)"
secret CUSTODY_GATEWAY_SHARED_SECRET "$(rand)"
printf 'proxy_set_header X-Gateway-Secret "%s";\n' "$(cat "$CONF/secrets/CUSTODY_GATEWAY_SHARED_SECRET")" > "$CONF/secrets/gateway_secret.conf"
# 容器以非 root 執行，本機測試讓檔案可讀；主機上依 deploy/README.md 設擁有者與權限
chmod 644 "$CONF/secrets"/* "$CONF/tls"/* "$CONF/tls-keys"/*

# 網段、埠號、專案名稱與映像檔標籤：環境變數優先，其次沿用上次寫進 env 的，都沒有就用預設（重跑時不必再帶一次）
setting() { local v="${!1:-}"; [[ -n "$v" ]] || v="$(env_value "$STATE/env" "$1")"; printf '%s' "${v:-$2}"; }
API_PORT="$(setting HSM_API_PORT 10443)"
ADMIN_PORT="$(setting HSM_ADMIN_PORT 18443)"
NET="$(setting HSM_NET_PREFIX 172.30)"
ACME_PORT="$(setting HSM_ACME_PORT '')"
MAILPIT_PORT="$(setting HSM_MAILPIT_PORT '')"
PROJECT="$(setting COMPOSE_PROJECT_NAME '')"
VERSION="$(setting HSM_VERSION local)"
[[ "$NET" =~ ^[0-9]{1,3}\.[0-9]{1,3}$ ]] || { echo "HSM_NET_PREFIX 填網段的前兩段，例如 172.31（現在是 ${NET}）" >&2; exit 1; }

# 日誌：Docker Desktop、OrbStack 沒有 journald，本機用 json-file。compose.yaml 有設 tag，Podman 只在 journald 時接受 tag，
# 用 json-file 建不了容器，所以用 Podman（HSM_CLI=podman）時跟正式環境一樣用 journald
LOG_DRIVER=json-file
[[ "${HSM_CLI:-docker}" != podman ]] || LOG_DRIVER=journald

cat > "$STATE/env" <<EOF
HSM_CONFIG=$CONF
HSM_SECRETS_DIR=$CONF/secrets
HSM_DATA=$STATE/data
HSM_LOG_DRIVER=$LOG_DRIVER
HSM_API_PORT=$API_PORT
HSM_ADMIN_PORT=$ADMIN_PORT
HSM_ADMIN_HOST=127.0.0.1:$ADMIN_PORT
HSM_API_DOMAIN=sign-api.localhost
HSM_ADMIN_DOMAIN=sign-admin.localhost
HSM_VERSION=$VERSION
EOF
# 跟預設不同的才寫，沒設時 env 跟以前一樣
[[ -z "$PROJECT" ]] || echo "COMPOSE_PROJECT_NAME=$PROJECT" >> "$STATE/env"
[[ -z "$ACME_PORT" ]] || echo "HSM_ACME_PORT=$ACME_PORT" >> "$STATE/env"
[[ -z "$MAILPIT_PORT" ]] || echo "HSM_MAILPIT_PORT=$MAILPIT_PORT" >> "$STATE/env"
if [[ "$NET" != 172.30 ]]; then
  # 資料庫的允許來源跟著網段換：從 postgres/pg_hba.conf 產生，仍只准那兩個容器的 IP
  mkdir -p "$CONF/postgres"
  sed "s/172\.30\./$NET./g" "$HERE/../postgres/pg_hba.conf" > "$CONF/postgres/pg_hba.conf"
  chmod 644 "$CONF/postgres/pg_hba.conf"
  printf 'HSM_NET_PREFIX=%s\nHSM_PG_HBA=%s\n' "$NET" "$CONF/postgres/pg_hba.conf" >> "$STATE/env"
fi
mkdir -p "$STATE/data/acme"
# 後台來源 IP 名單：本機的連線經 Docker 轉進來，來源是私有網段；網段換了就連那個網段一起放行
allow=('allow 127.0.0.1;' 'allow 172.16.0.0/12;' 'allow 192.168.0.0/16;')
[[ "$NET" == 172.30 ]] || allow+=("allow $NET.0.0/16;")
printf '%s\n' "${allow[@]}" 'deny all;' > "$CONF/gateway/admin-allow.conf"
# SELinux（RHEL、Fedora）：compose 的 secrets 是單一檔案的 bind mount，沒有標籤選項，先把資料夾標成容器可讀（同 host/install.sh）
if command -v selinuxenabled >/dev/null && selinuxenabled; then chcon -R -t container_file_t "$CONF" "$STATE/data"; fi
echo "完成：$STATE"
echo "管理員初始密碼在 $CONF/secrets/CUSTODY_ADMIN_INITIAL_PASSWORD"
