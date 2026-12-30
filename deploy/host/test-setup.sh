#!/usr/bin/env bash
# install.sh 處理祕密資料夾的測試，以及它、luna-install.sh、check-admin-cert.sh、pki.sh push 以 root 載入 .env 之前的權限檢查。
# 這幾支都要 root、會改主機，所以在用完就刪的容器裡跑：要 Docker 或 Podman（HSM_CLI=podman）。
# systemctl、auditctl、semodule 等換成假的指令，只驗腳本寫了什麼、停在哪裡；規則在真的主機上有沒有生效要另外驗。
# 用法：deploy/host/test-setup.sh；全部通過回 0
set -uo pipefail
if [[ "${1:-}" != --in-container ]]; then
  DEPLOY="$(cd "$(dirname "$0")/.." && pwd)"
  exec "${HSM_CLI:-docker}" run --rm --network none --security-opt label=disable -v "$DEPLOY:/src:ro" \
    docker.io/library/debian:13-slim bash /src/host/test-setup.sh --in-container
fi
[[ -e /.dockerenv || -e /run/.containerenv ]] || { echo "--in-container 只能在測試的容器裡用：它會覆寫 /opt/hsm 與 /etc" >&2; exit 1; }

fail=0
ok() { printf 'ok    %s\n' "$1"; }
bad() { printf 'FAIL  %s\n' "$1"; fail=1; }
check() { local name="$1"; shift; if "$@"; then ok "$name"; else bad "$name"; fi; }
# expect <說明> <預期結束碼> <輸出要包含的字> <指令…>；輸出留在 OUT
expect() {
  local name="$1" want="$2" text="$3" rc; shift 3
  OUT="$("$@" 2>&1)"; rc=$?
  if [[ "$rc" == "$want" && "$OUT" == *"$text"* ]]; then ok "$name"; else bad "${name}：預期結束碼 ${want}「${text}」，實際 ${rc}：${OUT}"; fi
}

# 假的主機指令：預設什麼都不做、回 0
stub() { printf '#!/bin/bash\n%s\n' "$2" > "$1"; chmod 755 "$1"; }
for c in docker systemctl journalctl logger augenrules selinuxenabled restorecon; do stub "/usr/local/bin/$c" ""; done
stub /usr/sbin/nft ""
stub /usr/local/bin/timedatectl "echo yes"
stub /usr/local/bin/auditctl "grep -- '^-w ' /etc/audit/rules.d/hsm.rules"
stub /usr/local/bin/semodule 'cp "$2" /tmp/loaded.cil'
# pki.sh push 用的：ssh 改在本機執行、scp 失敗（只測到放檔案之前）
stub /usr/local/bin/easyrsa 'echo "Version: 3.2.7"'
stub /usr/local/bin/openssl "echo subject=test"
stub /usr/local/bin/sudo '[[ "$1" != -n ]] || shift; exec "$@"'
stub /usr/local/bin/ssh 'while [[ "$1" == -o ]]; do shift 2; done; shift; exec bash -c "$*"'
stub /usr/local/bin/scp "exit 1"

D=/opt/hsm/deploy ENV=/opt/hsm/deploy/.env RULES=/etc/audit/rules.d/hsm.rules TMPFILES=/etc/tmpfiles.d/hsm-secrets.conf
# reset [.env 的內容]：回到還沒跑過 install.sh 的主機
reset() {
  rm -rf /opt/hsm /srv/hsm /run/hsm /run/other "$TMPFILES" /tmp/loaded.cil
  mkdir -p "$D" /etc/audit/rules.d /etc/tmpfiles.d /etc/systemd/system; rm -f "$RULES"
  cp -R /src/host /src/pki "$D/"
  printf '%s\n' "${1:-}" > "$ENV"; chown root:root "$ENV"; chmod 644 "$ENV"
}
install_sh() { "$D/host/install.sh"; }
first_rule() { grep -m 1 '^-w ' "$RULES"; }

echo "== 祕密資料夾：稽核規則與權限用實際路徑"
reset
expect "預設路徑" 0 "" install_sh
check "預設路徑的規則不變" test "$(first_rule)" = "-w /opt/hsm/config/secrets -p rwa -k hsm-secrets"

reset HSM_SECRETS_DIR=/opt/hsm/config/secrets
mkdir -p /opt/hsm/config /srv/hsm/secrets; chmod 755 /srv/hsm/secrets; ln -s /srv/hsm/secrets /opt/hsm/config/secrets
expect "符號連結指到硬碟上的資料夾" 0 "" install_sh
check "規則監看實際路徑" test "$(first_rule)" = "-w /srv/hsm/secrets -p rwa -k hsm-secrets"
check "規則裡沒有連結的路徑" test "$(grep -c -- '^-w /opt/hsm/config/secrets ' "$RULES")" = 0
check "實際的資料夾是 700" test "$(stat -c %a /srv/hsm/secrets)" = 700
check "連結還在" test -L /opt/hsm/config/secrets
check "硬碟上的不寫 tmpfiles.d" test ! -e "$TMPFILES"
check "SELinux 標實際路徑" grep -qF '"/srv/hsm/secrets(/.*)?"' /tmp/loaded.cil

reset HSM_SECRETS_DIR=/opt/hsm/config/secrets
mkdir -p /opt/hsm/config /run/hsm/secrets; ln -s /run/hsm/secrets /opt/hsm/config/secrets; echo pin > /run/hsm/secrets/CUSTODY_HSM_PIN
expect "符號連結指到記憶體裡的資料夾" 0 "" install_sh
check "規則監看記憶體裡的路徑" test "$(first_rule)" = "-w /run/hsm/secrets -p rwa -k hsm-secrets"
check "開機時建的是實際路徑" test "$(cat "$TMPFILES")" = "d /run/hsm/secrets 0700 root root -"
check "連結沒有被當成硬碟上的舊祕密刪掉" test -L /opt/hsm/config/secrets
check "祕密還在" test "$(cat /opt/hsm/config/secrets/CUSTODY_HSM_PIN)" = pin

reset HSM_SECRETS_DIR=/srv/hsm/link
mkdir -p /srv/hsm; ln -s /run/other/secrets /srv/hsm/link
expect "指到 /run/hsm 以外的記憶體資料夾會警告" 0 "祕密資料夾 /run/other/secrets 在 /run 底下但不在 /run/hsm 底下" install_sh
check "連結指到的資料夾還沒有時會建好" test "$(stat -c %a /run/other/secrets)" = 700

reset HSM_SECRETS_DIR=/run/hsm/secrets
mkdir -p /opt/hsm/config/secrets /run/hsm/secrets; echo a > /opt/hsm/config/secrets/A
expect "硬碟上的舊祕密，新資料夾還缺時不刪" 0 "還缺 A" install_sh
check "舊祕密還在" test -f /opt/hsm/config/secrets/A
echo a > /run/hsm/secrets/A
expect "新資料夾都有了" 0 "" install_sh
check "舊祕密刪掉了" test ! -e /opt/hsm/config/secrets

# in_memory <HSM_SECRETS_DIR>：記憶體裡已經有祕密 PIN 的主機，硬碟上的樣子由各情境自己擺
in_memory() { reset "HSM_SECRETS_DIR=$1"; mkdir -p /opt/hsm/config /srv/hsm /run/hsm/secrets; echo pin > /run/hsm/secrets/PIN; }
S=/opt/hsm/config/secrets
in_memory $S/mem
mkdir $S; ln -s /run/hsm/secrets $S/mem; echo pin > $S/PIN
expect "使用中的連結在硬碟的祕密資料夾裡" 0 "" install_sh
check "使用中的路徑還在" test "$(cat $S/mem/PIN)" = pin
check "旁邊的舊祕密刪掉了" test ! -e $S/PIN
check "指到使用中資料夾的連結不警告" test "$(grep -c 警告 <<<"$OUT")" = 0

in_memory $S/secrets
ln -s /run/hsm $S
expect "硬碟的路徑指到使用中資料夾的上層" 0 "" install_sh
check "連結與祕密都還在" test "$(cat $S/secrets/PIN)" = pin

in_memory /run/hsm/secrets
mkdir /run/hsm/secrets/sub; echo x > /run/hsm/secrets/sub/PIN; ln -s /run/hsm/secrets/sub $S
expect "硬碟的路徑指到使用中資料夾的裡面" 0 "" install_sh
check "使用中資料夾裡的檔案還在" test -f /run/hsm/secrets/sub/PIN

in_memory /run/hsm/secrets
mkdir /srv/hsm/secrets; echo pin > /srv/hsm/secrets/PIN; echo b > /srv/hsm/secrets/B; ln -s /srv/hsm/secrets $S
expect "舊祕密在連結後面，新資料夾還缺時警告" 0 "還缺 B" install_sh
check "連結後面的舊祕密還在" test -f /srv/hsm/secrets/PIN -a -f /srv/hsm/secrets/B
echo b > /run/hsm/secrets/B
expect "舊祕密在連結後面，新資料夾都有了" 0 "" install_sh
check "連結後面的舊祕密刪掉了" test ! -e /srv/hsm/secrets

in_memory /run/hsm/secrets
mkdir $S; echo pin > /srv/hsm/pin; ln -s /srv/hsm/pin $S/PIN
expect "舊祕密檔本身是連結：警告" 0 "有符號連結（$S/PIN）" install_sh
check "連結與它指到的檔案都沒有動" test -L $S/PIN -a -f /srv/hsm/pin

echo "== .env 的擁有者與權限：不符合就不載入"
CA=/tmp/pki; mkdir -p "$CA/client-ca"; echo test > "$CA/client-ca/ca.crt"; echo test > "$CA/client-ca/crl.pem"
luna() { "$D/host/luna-install.sh" /tmp/none; }    # 載入 .env 之後就因為沒有安裝檔而停
admin_cert() { "$D/host/check-admin-cert.sh"; }    # 沒設 HSM_ADMIN_CERT：載入 .env 之後沒有要檢查的，回 0
push() { HSM_PKI_DIR="$CA" HSM_PKI_YES=1 "$D/pki/pki.sh" push host; }
# env_case <說明> <ok|bad> <擁有者:群組> <權限>：.env 被載入就會留下 /tmp/sourced
env_case() {
  local name="$1" want="$2" fix="sudo chown root \"$ENV\" && sudo chmod go-w \"$ENV\""
  reset $'touch /tmp/sourced\nHSM_CONFIG=/srv/hsm/config'; chown "$3" "$ENV"; chmod "$4" "$ENV"
  rm -f /tmp/sourced
  if [[ "$want" == ok ]]; then
    expect "install.sh：${name}" 0 "" install_sh
    check "install.sh：${name}，有載入" test -e /tmp/sourced; rm -f /tmp/sourced
    expect "pki.sh push：${name}" 1 "主機的設定資料夾：/srv/hsm/config" push    # 結束碼 1 是假的 scp
    check "pki.sh push：${name}，有載入" test -e /tmp/sourced; rm -f /tmp/sourced
    expect "luna-install.sh：${name}" 1 "缺 Chrystoki.conf" luna
    check "luna-install.sh：${name}，有載入" test -e /tmp/sourced; rm -f /tmp/sourced
    expect "check-admin-cert.sh：${name}" 0 "" admin_cert
    check "check-admin-cert.sh：${name}，有載入" test -e /tmp/sourced
  else
    expect "install.sh：${name}" 1 "$fix" install_sh
    check "install.sh：${name}，沒有改主機" test ! -e "$RULES"
    expect "pki.sh push：${name}" 1 "$fix" push
    check "pki.sh push：${name}，說明是權限不對" grep -q "擁有者或權限不對" <<<"$OUT"
    expect "luna-install.sh：${name}" 1 "$fix" luna
    expect "check-admin-cert.sh：${name}" 1 "$fix" admin_cert
    check "${name}，四支都沒有載入" test ! -e /tmp/sourced
    # 照印出的指令修正之後就能用，群組不變
    chown root "$ENV" && chmod go-w "$ENV"
    expect "install.sh：${name}，修正之後" 0 "" install_sh
    check "修正不改群組" test "$(stat -c %g "$ENV")" = "${3#*:}"
  fi
}
env_case "root:root 644" ok 0:0 644
env_case "root:維運群組 640" ok 0:1000 640
env_case "擁有者不是 root" bad 1000:0 644
env_case "群組可寫" bad 0:1000 664
env_case "其他人可寫" bad 0:0 646

# dir_case <說明> <要改的資料夾> <擁有者> <權限>：.env 本身沒問題，資料夾 root 以外的人能寫
dir_case() {
  local c fix="sudo chown root \"$2\" && sudo chmod go-w \"$2\""
  chown "$3" "$2"; chmod "$4" "$2"; rm -f /tmp/sourced
  for c in install_sh luna admin_cert push; do expect "${c}：$1" 1 "$fix" "$c"; done
  check "$1，四支都沒有載入" test ! -e /tmp/sourced
  chown root "$2" && chmod go-w "$2"
  expect "install_sh：$1，修正之後" 0 "" install_sh
}
reset 'touch /tmp/sourced'; dir_case "部署資料夾的擁有者不是 root" "$D" 1000 755
reset 'touch /tmp/sourced'; dir_case "部署資料夾群組可寫" "$D" 0:1000 775
reset 'touch /tmp/sourced'; mkdir /srv/env; mv "$ENV" /srv/env/real; ln -s /srv/env/real "$ENV"
dir_case ".env 指到的資料夾其他人可寫" /srv/env 0 777
reset 'touch /tmp/sourced'; mkdir -p /opt/hsm/src; mv "$D" /opt/hsm/src/deploy; ln -s src/deploy "$D"
dir_case "部署資料夾是符號連結，實際的資料夾擁有者不是 root" /opt/hsm/src/deploy 1000 755

echo "== 後台另用一張憑證（HSM_ADMIN_CERT）不能用時，install.sh 在改主機之前停下"
# 這裡的 openssl 是假的，只測得到名稱與檔案在不在；成不成對、效期由 deploy/pki/test.sh 測 check-admin-cert.sh 本身
admin_case() {  # admin_case <說明> <.env 那一行> <輸出要包含的字>
  reset "$2"
  expect "install.sh：$1" 1 "$3" install_sh
  check "install.sh：$1，沒有改主機" test ! -e "$RULES" -a ! -e /opt/hsm/config/tls-keys
}
admin_case "名稱有空白" 'HSM_ADMIN_CERT="a b"' "名稱只能用英數與 . _ -"
admin_case "名稱是 .." "HSM_ADMIN_CERT=.." "名稱只能用英數與 . _ -"
admin_case "憑證沒放" "HSM_ADMIN_CERT=admin-bank" "找不到憑證 /opt/hsm/config/tls/admin-bank.crt"
reset HSM_ADMIN_CERT=admin-bank; mkdir -p /opt/hsm/config/tls; echo x > /opt/hsm/config/tls/admin-bank.crt
expect "install.sh：私鑰沒放" 1 "找不到私鑰 /opt/hsm/config/tls-keys/admin-bank.key" install_sh
check "install.sh：私鑰沒放，沒有改主機" test ! -e "$RULES" -a ! -e /opt/hsm/config/tls-keys

reset; mv "$ENV" /srv/real.env; ln -s /srv/real.env "$ENV"
expect "install.sh：.env 是符號連結，看它指到的檔案" 0 "" install_sh
chmod 666 /srv/real.env
expect "install.sh：連結指到的檔案誰都能寫" 1 "root:root 666" install_sh
expect "pki.sh push：連結指到的檔案誰都能寫" 1 "root:root 666" push
reset; rm "$ENV"
expect "install.sh：沒有 .env" 1 "找不到 $ENV" install_sh
reset 'HSM_CONFIG="'
expect "pki.sh push：.env 內容寫錯仍照原本的訊息" 1 "載入失敗（內容寫錯）" push

echo
if (( fail )); then echo "有測試沒過"; exit 1; fi
echo "全部通過"
