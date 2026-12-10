#!/usr/bin/env bash
# 驗證用：直接在資料庫建一個測試客戶與 API Key（沒接 HSM 時後台新增客戶會回 503）。
#   deploy/local/seed-test-client.sh [憑證]                 本機（預設用 setup.sh 發的 test-client）
#   HSM_SSH_HOST=<主機> deploy/local/seed-test-client.sh 憑證   沒接 HSM 的主機；接了 HSM 就走後台新增客戶
#   HSM_LOCAL_SOFTHSM=1 deploy/local/seed-test-client.sh     本機接 SoftHSM 時，另外給測試客戶一個使用中的地址（見檔尾）
# API Key 明文寫在憑證旁邊的 .apikey 檔
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
STATE="${HSM_LOCAL_STATE:-$HERE/.state}"
[[ "$STATE" == /* ]] || STATE="$PWD/$STATE"
export HSM_LOCAL_STATE="$STATE"
CRT="${1:-$STATE/clients/test-client.crt}"
fp="$(openssl x509 -in "$CRT" -noout -fingerprint -sha256 | cut -d= -f2 | tr -d :)"
exp="$(openssl x509 -in "$CRT" -noout -enddate | cut -d= -f2)"
psql_cmd() {
  if [[ -n "${HSM_SSH_HOST:-}" ]]; then ssh "$HSM_SSH_HOST" "cd ${HSM_DEPLOY_DIR:-/opt/hsm/deploy} && sudo sh -c 'set -a; . ./.env; set +a; exec \${HSM_COMPOSE:-docker compose} exec -T postgres psql \"\$@\"' sh" "$@"
  else "$HERE/compose.sh" exec -T postgres psql "$@"; fi
}
key="sk_live_$(openssl rand -hex 24)"
hash="$(printf '%s' "$key" | openssl dgst -sha256 -r | cut -d' ' -f1)"
psql_cmd -v ON_ERROR_STOP=1 -U postgres -d custody -q <<SQL
set search_path to custody;
insert into institution (id, code, name, tax_id, contact_name, contact_email, status, cert_fingerprint, cert_expires_at, cert_registered_at)
values ('ins_testclient', 'IN-9001', '測試客戶', '12345678', '測試聯絡人', 'test@bank.example', 'active', '$fp', '$exp', now())
on conflict (id) do update set name = excluded.name, cert_fingerprint = excluded.cert_fingerprint, cert_expires_at = excluded.cert_expires_at;
delete from api_key where institution_id = 'ins_testclient';
insert into api_key (id, institution_id, key_hash, hint, status, created_by)
values ('key_testclient', 'ins_testclient', '$hash', '${key:0:12}…${key: -4}', 'active', 'activation');
SQL
printf '%s' "$key" > "${CRT%.crt}.apikey"
echo "已建立測試客戶 IN-9001，API Key 在 ${CRT%.crt}.apikey"

# 接 SoftHSM 的本機（HSM_LOCAL_SOFTHSM=1）：給測試客戶一個使用中的地址。金鑰在 SoftHSM 裡產生，代號照後台的規則（HsmKeyLabels），
# 前綴讀後端容器的設定；地址照後端的算法；之後後台「變更地址」從序號 2 接著用。已經有使用中的地址就不動；token 裡已有這個代號的金鑰就沿用。
[[ "${HSM_LOCAL_SOFTHSM:-}" == 1 && -z "${HSM_SSH_HOST:-}" ]] || exit 0
active="$(psql_cmd -U postgres -d custody -tAq -c "select address from custody.signing_address where institution_id = 'ins_testclient' and retired_at is null")"
if [[ -n "$active" ]]; then echo "測試客戶已有使用中的地址 ${active}"; exit 0; fi
prefix="$("$HERE/compose.sh" exec -T backend printenv CUSTODY_HSM_KEYLABELPREFIX)"
label="${prefix}-IN-9001-1"
read -r pub addr < <("$HERE/compose.sh" exec -T backend sh -c '
  set -e
  p11() { pkcs11-tool --module /usr/lib/softhsm/libsofthsm2.so --slot "$CUSTODY_HSM_PKCS11_SLOT" "$@"; }
  p11 --read-object --type pubkey --label "$1" >/dev/null 2>&1 \
    || p11 --login --pin "$(cat /run/secrets/CUSTODY_HSM_PIN)" --keypairgen --key-type EC:secp256k1 --label "$1" --usage-sign >/dev/null
  p11 --read-object --type pubkey --label "$1" | python3 /usr/local/lib/softhsm-local/address.py' _ "$label")
psql_cmd -v ON_ERROR_STOP=1 -U postgres -d custody -q <<SQL
set search_path to custody;
insert into signing_address (id, institution_id, seq, hsm_key_label, address, public_key)
values ('adr_testclient', 'ins_testclient', 1, '$label', '$addr', '$pub');
update institution set address_seq_next = 2 where id = 'ins_testclient' and address_seq_next < 2;
SQL
echo "測試客戶的使用中地址 ${addr}（HSM 金鑰代號 ${label}）"
