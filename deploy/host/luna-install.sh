#!/usr/bin/env bash
# 在主機上裝 Luna 客戶端並放好連 HSM 的設定。以 root 跑，要有終端機：安裝程式會問是否同意 Thales 的授權條款，由維運人員回答。
#
#   sudo /opt/hsm/deploy/host/luna-install.sh <資料夾>
#
# 資料夾裡放管理 HSM 的人給的、已經在 HSM 那端註冊好的檔案，維運人員用 scp 傳上來（步驟見 deploy/README.md「接 Luna HSM」）：
#   Luna 客戶端安裝檔（*Luna_Client*.tar）、Chrystoki.conf、客戶端憑證（client.pem）、HSM 的 CA 憑證（CAFile.pem）
# 連得上 HSM 之後，這個資料夾會整個刪掉（裡面有憑證與設定，不留在主機上）：給一個專門放這幾個檔的資料夾，不要給家目錄或還有別的東西的資料夾。
# 客戶端私鑰不放這裡：它是祕密 HSM_LUNA_CLIENT_KEY，跟其他祕密一樣放在 $HSM_SECRETS_DIR。
#
# 裝好後：客戶端在 /usr/safenet/lunaclient（唯讀掛進後端容器），設定在 /opt/hsm/config/luna/Chrystoki.conf
# （/etc/Chrystoki.conf 指向它），裡面的憑證與私鑰路徑改成這裡的位置。已經裝過就只更新設定。
set -euo pipefail
die() { echo "luna-install.sh: $*" >&2; exit 1; }
[[ $EUID -eq 0 ]] || die "要用 root 跑（sudo）"
SRC="${1:?用法：luna-install.sh <放安裝檔與憑證的資料夾>}"
HERE="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=deploy/host/check-env.sh
. "$HERE/check-env.sh"
ENV_FILE="$(checked_env "$(dirname "$HERE")/.env")"
set -a
# shellcheck source=/dev/null
. "$ENV_FILE"
set +a
SECRETS_DIR="${HSM_SECRETS_DIR:-/opt/hsm/config/secrets}"
LUNA=/usr/safenet/lunaclient
CONF_DIR=/opt/hsm/config/luna

for f in Chrystoki.conf client.pem CAFile.pem; do [[ -f "$SRC/$f" ]] || die "$SRC 裡缺 $f"; done
if compgen -G "$SRC/*[Kk]ey*" >/dev/null; then die "$SRC 裡有私鑰檔；客戶端私鑰當成祕密 HSM_LUNA_CLIENT_KEY 放進 ${SECRETS_DIR}，不要放在這個資料夾"; fi

vtl() { local v; for v in "$LUNA/bin/64/vtl" "$LUNA/bin/vtl"; do [[ -x "$v" ]] && { echo "$v"; return; }; done; }
if [[ -z "$(vtl)" ]]; then
  tarball="$(compgen -G "$SRC/*Luna_Client*.tar" | head -1)" || true
  [[ -n "$tarball" ]] || die "$SRC 裡找不到 Luna 客戶端安裝檔（*Luna_Client*.tar）"
  # 官方安裝程式是 RPM，Ubuntu 上靠 alien 轉成 deb
  if command -v apt-get >/dev/null; then apt-get install -y -q alien rpm rsync >/dev/null; fi
  work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
  tar -xf "$tarball" -C "$work"
  installer="$(find "$work" -maxdepth 3 -path '*/64/install.sh' | head -1)"
  [[ -n "$installer" ]] || die "安裝檔裡找不到 64/install.sh"
  # 只裝連網路型 HSM 用的客戶端與 PKCS#11 函式庫；授權條款由維運人員在終端機回答
  (cd "$(dirname "$installer")" && sh install.sh -p network -c sdk)
  [[ -d "$LUNA/lib" ]] || die "安裝沒有完成：找不到 $LUNA/lib"
fi

[[ -d "$CONF_DIR" ]] || install -d -m 755 "$CONF_DIR"   # 已存在就不再建，免得主機稽核留下 success=no
install -m 644 "$SRC/client.pem" "$CONF_DIR/client.pem"
install -m 644 "$SRC/CAFile.pem" "$CONF_DIR/CAFile.pem"
# 管理 HSM 的人給的設定照用（HSM 位址、埠、逾時），只把三個檔案路徑換成這裡的位置；私鑰在祕密資料夾（HSM_SECRETS_DIR）。
# 後端容器把私鑰掛在同一個路徑，主機的 vtl 與容器共用這份設定
sed -E \
  -e "s#^([[:space:]]*ClientPrivKeyFile[[:space:]]*=).*#\\1 $SECRETS_DIR/HSM_LUNA_CLIENT_KEY;#" \
  -e "s#^([[:space:]]*ClientCertFile[[:space:]]*=).*#\\1 $CONF_DIR/client.pem;#" \
  -e "s#^([[:space:]]*ServerCAFile[[:space:]]*=).*#\\1 $CONF_DIR/CAFile.pem;#" \
  "$SRC/Chrystoki.conf" > "$CONF_DIR/Chrystoki.conf"
chmod 644 "$CONF_DIR/Chrystoki.conf"
for k in ClientPrivKeyFile ClientCertFile ServerCAFile; do
  grep -q "^[[:space:]]*${k}[[:space:]]*=" "$CONF_DIR/Chrystoki.conf" || die "Chrystoki.conf 裡沒有 ${k}，不是 NTLS 的設定？"
done
ln -sfn "$CONF_DIR/Chrystoki.conf" /etc/Chrystoki.conf

[[ -s "$SECRETS_DIR/HSM_LUNA_CLIENT_KEY" ]] \
  || die "設定放好了，但 $SECRETS_DIR/HSM_LUNA_CLIENT_KEY 是空的：先把客戶端私鑰放進去，再跑一次這支"
"$(vtl)" verify || die "vtl verify 沒過：連不到 HSM，或憑證沒有在 HSM 那端註冊"
rm -rf "$SRC"
echo "luna-install.sh: Luna 客戶端連得上 HSM（上面列出可用的分割區與 slot 編號）"
