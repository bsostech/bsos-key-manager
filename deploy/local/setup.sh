#!/usr/bin/env bash
# 本機用 Docker 跑整套：產生測試 CA、憑證與祕密，代替主機上的 /opt/hsm/config 與資料磁碟。
# 全部放在 deploy/local/.state/（不進版控）；重跑會沿用已有的，刪掉 .state 就從頭來。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
STATE="$HERE/.state"
export HSM_PKI_DIR="$STATE/pki" HSM_PKI_NOPASS=1 HSM_PKI_YES=1 HSM_PKI_CA_NAME="hsm-signing local test"
PKI="$HERE/../pki/pki.sh"
CONF="$STATE/config"
mkdir -p "$CONF/tls" "$CONF/tls-keys" "$CONF/secrets" "$CONF/gateway" "$CONF/mail" "$STATE/data/health" "$STATE/data/archive/call_log" "$STATE/clients"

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

cat > "$STATE/env" <<EOF
HSM_CONFIG=$CONF
HSM_SECRETS_DIR=$CONF/secrets
HSM_DATA=$STATE/data
HSM_LOG_DRIVER=json-file
HSM_API_PORT=10443
HSM_ADMIN_PORT=18443
HSM_ADMIN_HOST=127.0.0.1:18443
HSM_API_DOMAIN=sign-api.localhost
HSM_ADMIN_DOMAIN=sign-admin.localhost
HSM_VERSION=local
EOF
mkdir -p "$STATE/data/acme"
# 後台來源 IP 名單：本機的連線經 Docker 轉進來，來源是私有網段
printf '%s\n' 'allow 127.0.0.1;' 'allow 172.16.0.0/12;' 'allow 192.168.0.0/16;' 'deny all;' > "$CONF/gateway/admin-allow.conf"
# SELinux（RHEL、Fedora）：compose 的 secrets 是單一檔案的 bind mount，沒有標籤選項，先把資料夾標成容器可讀（同 host/install.sh）
if command -v selinuxenabled >/dev/null && selinuxenabled; then chcon -R -t container_file_t "$CONF" "$STATE/data"; fi
echo "完成：$STATE"
echo "管理員初始密碼在 $CONF/secrets/CUSTODY_ADMIN_INITIAL_PASSWORD"
