#!/usr/bin/env bash
# 本機整套跑起來後的閘道驗證：每一項比對預期的狀態碼與錯誤碼，全部通過才回 0。
# 前提：setup.sh、compose 起好、seed-test-client.sh 建好測試客戶；revoked-test 已撤銷並 reload（見 deploy/README.md）。
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/lib.sh"
cd "$STATE" || { echo "找不到 ${STATE}，先跑 deploy/local/setup.sh" >&2; exit 1; }
K="$(cat clients/test-client.apikey)"
# 埠號照 setup.sh 寫進 env 的（第二套會換）
API_PORT="$(env_value env HSM_API_PORT)" ADMIN_PORT="$(env_value env HSM_ADMIN_PORT)"
NET="$(env_value env HSM_NET_PREFIX)"; NET="${NET:-172.30}"
API=https://127.0.0.1:$API_PORT ADMIN=https://127.0.0.1:$ADMIN_PORT
D=(--resolve "sign-api.localhost:$API_PORT:127.0.0.1" --resolve "sign-admin.localhost:$API_PORT:127.0.0.1")
CERT=(--cert clients/test-client.crt --key clients/test-client.key)
fail=0
# 限速的瞬間額度要 2 秒才補滿，連續跑兩次時先等一下，免得第一項就被 429
sleep 3

# check <說明> <預期狀態碼> <回應內容要包含的字（可空）> <curl 參數…>
check() {
  local name="$1" want="$2" grep="$3"; shift 3
  local body code
  body="$(curl -s -w '\n%{http_code}' --cacert server-ca.pem "${D[@]}" "$@")"
  code="${body##*$'\n'}"; body="${body%$'\n'*}"
  if [[ "$code" == "$want" && ( -z "$grep" || "$body" == *"$grep"* ) ]]; then
    printf 'ok    %s\n' "$name"
  else
    printf 'FAIL  %s：預期 %s %s，實際 %s %s\n' "$name" "$want" "$grep" "$code" "${body:0:120}"; fail=1
  fi
}

openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout clients/rogue.key -out clients/rogue.crt -days 30 -subj /CN=rogue 2>/dev/null
OTHER="$(python3 -c 'import sys,urllib.parse;print(urllib.parse.quote(open("clients/revoked-test.crt").read(),safe=""))')"

echo "== 客戶 API（用 IP 連）"
check "有效憑證呼叫 ping"            200 '"customerCode":"IN-9001"' "${CERT[@]}" -H "X-API-Key: $K" $API/v1/ping
# 映像檔建置時跳過測試，這裡確認版本號有代入（不是 @project.version@）
check "ping 回的版本是 VERSION"       200 "\"version\":\"$(head -n 1 "$HERE/../../VERSION")\"" "${CERT[@]}" -H "X-API-Key: $K" $API/v1/ping
# 接 SoftHSM 時，金鑰存放位置是 HSM 回報的廠商、型號與韌體（後端啟動後 5 秒做第一次 HSM 檢查才有）
if [[ "${HSM_LOCAL_SOFTHSM:-}" == 1 ]]; then
  check "ping 回的金鑰存放位置是 SoftHSM" 200 '"keyStore":{"manufacturer":"SoftHSM project","model":"SoftHSM v2","firmware":"' "${CERT[@]}" -H "X-API-Key: $K" $API/v1/ping
fi
check "沒帶憑證"                    403 CLIENT_CERT_REQUIRED -H "X-API-Key: $K" $API/v1/ping
check "不在信任清單的 CA"            403 CLIENT_CERT_MISMATCH --cert clients/rogue.crt --key clients/rogue.key -H "X-API-Key: $K" $API/v1/ping
check "已撤銷的憑證"                 403 CLIENT_CERT_MISMATCH --cert clients/revoked-test.crt --key clients/revoked-test.key -H "X-API-Key: $K" $API/v1/ping
check "已過期的憑證"                 403 CLIENT_CERT_EXPIRED --cert clients/expired-test.crt --key clients/expired-test.key -H "X-API-Key: $K" $API/v1/ping
check "客戶自己塞別人的 Client-Cert"  200 '"customerCode":"IN-9001"' "${CERT[@]}" -H "X-API-Key: $K" -H "Client-Cert: $OTHER" $API/v1/ping
check "客戶自己塞指紋標頭"           200 '"customerCode":"IN-9001"' "${CERT[@]}" -H "X-API-Key: $K" -H "client_cert_sha256_fingerprint: $(printf 'AB%.0s' {1..32})" $API/v1/ping
check "打不到 /admin"               404 NOT_FOUND "${CERT[@]}" $API/admin/session
check "打不到 /actuator"            404 NOT_FOUND "${CERT[@]}" $API/actuator/health
check "打不到後台頁面"               404 NOT_FOUND "${CERT[@]}" $API/

echo "== 後台（用 IP 連）"
check "不帶憑證開後台頁面"           200 '<div id="root">' $ADMIN/
check "客戶 API 文件"               200 '' $ADMIN/docs/institution-api.html
check "後台 API（未登入）"           401 '' -H "X-Custody-Admin: 1" $ADMIN/admin/session
check "打不到 /v1"                  404 '' "${CERT[@]}" -H "X-API-Key: $K" $ADMIN/v1/ping
check "打不到 /actuator"            404 '' $ADMIN/actuator/health
check "Host 不在白名單"              421 '' -H "Host: evil.example:$ADMIN_PORT" $ADMIN/
check "不送 source map"             404 '' $ADMIN/assets/x.js.map

echo "== 用網域連"
check "sign-api 有效憑證"            200 '"customerCode":"IN-9001"' "${CERT[@]}" -H "X-API-Key: $K" https://sign-api.localhost:$API_PORT/v1/ping
check "sign-api 沒帶憑證"            403 CLIENT_CERT_REQUIRED -H "X-API-Key: $K" https://sign-api.localhost:$API_PORT/v1/ping
check "sign-admin 後台頁面"          200 '<div id="root">' https://sign-admin.localhost:$API_PORT/
check "sign-admin 打不到 /v1"        404 '' "${CERT[@]}" -H "X-API-Key: $K" https://sign-admin.localhost:$API_PORT/v1/ping
check "SNI 後台、Host 客戶 API"       421 '' -H "Host: sign-api.localhost" -H "X-API-Key: $K" https://sign-admin.localhost:$API_PORT/v1/ping
# nginx 自己會擋：SNI 選到的入口與 Host 選到的入口憑證驗證設定不同時回 421
check "SNI 後台、Host 是 IP"         421 '' -H "Host: 127.0.0.1" -H "X-API-Key: $K" https://sign-admin.localhost:$API_PORT/v1/ping
check "SNI 客戶 API、Host 後台"       421 '' "${CERT[@]}" -H "Host: sign-admin.localhost" https://sign-api.localhost:$API_PORT/

echo "== 頁面安全標頭"
hdr="$(curl -sI --cacert server-ca.pem $ADMIN/)"
for h in "X-Frame-Options: DENY" "frame-ancestors 'none'" "Cache-Control: no-cache"; do
  if grep -qi "$h" <<<"$hdr"; then echo "ok    $h"; else echo "FAIL  缺 $h"; fail=1; fi
done

echo "== 限速（客戶 API 每張憑證每秒 20 次、瞬間 40）"
codes="$(for _ in $(seq 80); do curl -s -o /dev/null -w '%{http_code}\n' --cacert server-ca.pem "${CERT[@]}" -H "X-API-Key: $K" $API/v1/ping & done; wait)"
n429="$(grep -c 429 <<<"$codes")"
if (( n429 > 0 )); then echo "ok    80 次同時呼叫有 $n429 次回 429"; else echo "FAIL  80 次同時呼叫沒有 429"; fail=1; fi

echo "== 後台來源 IP 名單（暫時換成全擋，結束後換回）"
cp config/gateway/admin-allow.conf config/gateway/admin-allow.conf.verify
echo 'deny all;' > config/gateway/admin-allow.conf
"$HERE/compose.sh" exec -T gateway nginx -s reload >/dev/null 2>&1; sleep 2
check "名單外：IP 後台"              403 '' $ADMIN/
check "名單外：網域後台"              403 '' https://sign-admin.localhost:$API_PORT/
check "名單外：網域後台 API 文件"      403 '' https://sign-admin.localhost:$API_PORT/docs/institution-api.html
check "名單外：客戶 API 不受影響"      200 '"customerCode":"IN-9001"' "${CERT[@]}" -H "X-API-Key: $K" https://sign-api.localhost:$API_PORT/v1/ping
mv config/gateway/admin-allow.conf.verify config/gateway/admin-allow.conf
"$HERE/compose.sh" exec -T gateway nginx -s reload >/dev/null 2>&1; sleep 2
check "換回名單後：網域後台"          200 '<div id="root">' https://sign-admin.localhost:$API_PORT/

echo "== 被擋的原因寫進閘道日誌"
gwlog="$("$HERE/compose.sh" logs gateway 2>/dev/null)"
for want in '"cert_verify":"FAILED:certificate revoked","cert_subject":"CN=revoked-test"' \
            '"cert_verify":"FAILED:certificate has expired","cert_subject":"CN=expired-test"' \
            '"cert_verify":"NONE"'; do
  if grep -qF "$want" <<<"$gwlog"; then echo "ok    日誌有 $want"; else echo "FAIL  日誌沒有 $want"; fail=1; fi
done

echo "== 後台登記的到期日不決定放不放行（暫時改成昨天，結束後換回）"
psql_app() {
  "$HERE/compose.sh" exec -T -e PGPASSWORD="$(cat config/secrets/CUSTODY_APP_PASSWORD)" postgres psql -h 127.0.0.1 -U custody_app -d custody -qtA -v ON_ERROR_STOP=1 -c "$1" 2>/dev/null
}
registered="$(psql_app "select cert_expires_at from custody.institution where id = 'ins_testclient'")"
if [[ -z "$registered" ]]; then
  echo "FAIL  讀不到測試客戶登記的到期日"; fail=1
elif [[ "$(psql_app "update custody.institution set cert_expires_at = now() - interval '1 day' where id = 'ins_testclient' returning id")" != ins_testclient ]]; then
  echo "FAIL  改不了測試客戶登記的到期日"; fail=1
else
  # 中途被中斷（Ctrl+C）也要換回，不把測試客戶留在「昨天到期」
  restore_registered() { psql_app "update custody.institution set cert_expires_at = '$registered' where id = 'ins_testclient' returning id"; }
  trap 'restore_registered >/dev/null' EXIT; trap 'exit 130' INT TERM
  check "登記的到期日已過、憑證仍有效"   200 '"customerCode":"IN-9001"' "${CERT[@]}" -H "X-API-Key: $K" $API/v1/ping
  [[ "$(restore_registered)" == ins_testclient ]] || { echo "FAIL  登記的到期日沒換回，原本是 $registered"; fail=1; }
  trap - EXIT INT TERM
fi

echo "== 私鑰只在 tls-keys/"
# 看閘道容器裡實際掛進去的內容；進不了容器就算失敗，不能當成「沒有私鑰」
if ! listing="$("$HERE/compose.sh" exec -T gateway ls -A /etc/nginx/tls 2>&1)"; then
  echo "FAIL  進不了閘道容器，沒辦法檢查 tls/：$listing"; fail=1
elif keys="$(grep -E '[.]key([.]bak)?$' <<<"$listing")"; then
  echo "FAIL  閘道的 tls/ 裡有私鑰：$(tr '\n' ' ' <<<"$keys")"; fail=1
else
  echo "ok    閘道的 tls/ 裡沒有私鑰"
fi

echo "== 資料庫稽核：擁有者停用觸發器再改一筆（交易最後撤銷，不動到資料）"
mark="verify-$(date +%s)"
"$HERE/compose.sh" exec -T -e PGPASSWORD="$(cat config/secrets/CUSTODY_OWNER_PASSWORD)" postgres psql -h 127.0.0.1 -U custody_owner -d custody -q \
  -c "begin" -c "alter table custody.call_log disable trigger trg_call_log_append_only" \
  -c "update custody.call_log set summary = '$mark' where seq = -1" -c "rollback" >/dev/null 2>&1
pglog="$("$HERE/compose.sh" logs postgres 2>/dev/null | grep 'user=custody_owner')"
if grep -q "disable trigger trg_call_log_append_only" <<<"$pglog" && grep -q "summary = '$mark'" <<<"$pglog"; then
  echo "ok    稽核紀錄有停用觸發器與修改兩句"
else
  echo "FAIL  稽核紀錄缺停用觸發器或修改"; fail=1
fi

echo "== 資料庫稽核：分割維護（維護模式）的每一句記成 statement:，app=call-log-maintenance"
if grep -qE "user=custody_owner db=custody client=${NET//./\\.}\\.2\\.50 app=call-log-maintenance LOG:  statement: select custody\\.call_log_ensure_partitions\\(4\\)" <<<"$pglog"; then
  echo "ok    稽核紀錄有分割維護的語句"
else
  echo "FAIL  稽核紀錄沒有分割維護的語句（call-log-maintenance 跑完第一輪了嗎？）"; fail=1
fi

exit $fail
