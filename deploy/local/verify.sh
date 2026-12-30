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

# 安全標頭：後端每個回應都帶，閘道自己回的（錯誤、轉址）由閘道補；每個都要剛好一份，兩邊都加會出現兩份
SEC_HEADERS=(X-Content-Type-Options X-Frame-Options Strict-Transport-Security Referrer-Policy Content-Security-Policy)
# check_headers <說明> <預期狀態碼> <curl -D 印出的回應標頭>
check_headers() {
  local name="$1" want="$2" hdr="$3" code miss="" h
  code="$(head -n 1 <<<"$hdr" | awk '{print $2}')"
  for h in "${SEC_HEADERS[@]}"; do
    [[ "$(grep -ci "^$h:" <<<"$hdr")" == 1 ]] || miss+=" $h"
  done
  if [[ "$code" == "$want" && -z "$miss" ]]; then
    printf 'ok    %s\n' "$name"
  else
    printf 'FAIL  %s：預期 %s、5 個標頭各一份，實際 %s，缺或重複：%s\n' "$name" "$want" "$code" "${miss:- 無}"; fail=1
  fi
}
# headers <說明> <預期狀態碼> <curl 參數…>
headers() {
  local name="$1" want="$2"; shift 2
  check_headers "$name" "$want" "$(curl -s -o /dev/null -D - --cacert server-ca.pem "${D[@]}" "$@")"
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
# 帶 ; 再用 %2f 跳回 /v1/：閘道正規化成 /v1/x 而轉給後端，後端看到的卻是 ; 前面的路徑
check "帶 ;%2f 打不到後台 API"        404 NOT_FOUND --path-as-is "${CERT[@]}" -H "X-Custody-Admin: 1" "$API/admin/session;%2f..%2f..%2fv1%2fx"
check "帶 ;%2f 打不到 /actuator"      404 NOT_FOUND --path-as-is "${CERT[@]}" "$API/actuator/health;%2f..%2f..%2fv1%2fx"
check "帶編碼的 %3B 也不轉後端"        404 NOT_FOUND --path-as-is "${CERT[@]}" "$API/admin/session%3b%2f..%2f..%2fv1%2fx"

echo "== 後台（用 IP 連）"
check "不帶憑證開後台頁面"           200 '<div id="root">' $ADMIN/
check "客戶 API 文件"               200 '' $ADMIN/docs/institution-api.html
# 後端送的頁面只防嵌入，頁面自己的 CSP 在 index.html；換成 API 的 default-src 'none' 整頁會壞
if curl -s -o /dev/null -D - --cacert server-ca.pem "${D[@]}" $ADMIN/ | grep -qi "^content-security-policy: frame-ancestors 'none'"; then
  echo "ok    後台頁面的 CSP"; else echo "FAIL  後台頁面的 CSP 不是 frame-ancestors 'none'"; fail=1; fi
check "後台 API（未登入）"           401 '' -H "X-Custody-Admin: 1" $ADMIN/admin/session
check "打不到 /v1"                  404 '' "${CERT[@]}" -H "X-API-Key: $K" $ADMIN/v1/ping
check "打不到 /actuator"            404 '' $ADMIN/actuator/health
# 帶 ; 的路徑：nginx 不認、後端會忽略 ; 之後的部分，不能因此繞過上面的 404 與 /admin/ 的限速
check "打不到 /actuator（帶 ;）"     404 '' $ADMIN/actuator\;x/health
check "打不到 /v1（帶 ;）"           404 '' $ADMIN/v1\;x/ping
check "後台 API 帶 ; 不轉後端"       404 '' -H "X-Custody-Admin: 1" $ADMIN/admin\;x/session
# 帶 ; 再用 %2f 跳回靜態路徑：閘道正規化成 /docs/x，後端看到的卻是 ; 前面的路徑
check "帶 ;%2f 打不到 /actuator"     404 '' --path-as-is "$ADMIN/actuator/health;%2f..%2f..%2fdocs%2fx"
check "帶 ;%2f 不繞過後台限速"       404 '' --path-as-is -H "X-Custody-Admin: 1" "$ADMIN/admin/session;%2f..%2f..%2fassets%2fx"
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

echo "== 閘道自己回的錯誤也帶安全標頭（轉給後端的回應不重複）"
headers "客戶 API 轉給後端"            200 "${CERT[@]}" -H "X-API-Key: $K" $API/v1/ping
headers "後台頁面轉給後端"             200 $ADMIN/
headers "客戶 API 沒開放的路徑"         404 "${CERT[@]}" $API/nope
headers "客戶 API 帶 ; 的路徑"          404 --path-as-is "${CERT[@]}" "$API/v1/ping;x"
headers "客戶 API 沒帶憑證"             403 $API/v1/ping
headers "後台沒開放的路徑"              404 $ADMIN/nope
headers "後台 Host 不在白名單"          421 -H "Host: evil.example:$ADMIN_PORT" $ADMIN/
headers "網域 SNI 與 Host 不一致"       421 -H "Host: sign-admin.localhost:$API_PORT" "${CERT[@]}" https://sign-api.localhost:$API_PORT/v1/ping

echo "== 限速（客戶 API 每張憑證每秒 20 次、瞬間 40）"
hdrs="$(mktemp -d)"
codes="$(for i in $(seq 80); do curl -s -o /dev/null -D "$hdrs/$i" -w '%{http_code}\n' --cacert server-ca.pem "${CERT[@]}" -H "X-API-Key: $K" $API/v1/ping & done; wait)"
n429="$(grep -c 429 <<<"$codes")"
if (( n429 > 0 )); then echo "ok    80 次同時呼叫有 $n429 次回 429"; else echo "FAIL  80 次同時呼叫沒有 429"; fail=1; fi
first429="$(grep -l '^HTTP/[0-9.]* 429' "$hdrs"/* | head -n 1)"
check_headers "限速的 429 也帶安全標頭" 429 "$(cat "${first429:-/dev/null}")"
rm -rf "$hdrs"

echo "== 後台來源 IP 名單（暫時換成全擋，結束後換回）"
cp config/gateway/admin-allow.conf config/gateway/admin-allow.conf.verify
echo 'deny all;' > config/gateway/admin-allow.conf
"$HERE/compose.sh" exec -T gateway nginx -s reload >/dev/null 2>&1; sleep 2
check "名單外：IP 後台"              403 '' $ADMIN/
headers "名單外的 403 也帶安全標頭"     403 $ADMIN/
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

echo "== 資料庫與後端、migrate 共用的密碼靠群組 999（本機的祕密檔是 644，這裡只驗 group_add 的前提，不驗檔案權限）"
# 資料庫的程序（PID 1，映像檔以 root 啟動後用 gosu 換成 postgres）
# 只收 stdout：podman compose 會在 stderr 印一行提示，收進來就比對不到
pgid="$("$HERE/compose.sh" exec -T postgres stat -c %u:%g /proc/1 2>/dev/null)"
if [[ "$pgid" == 999:999 ]]; then echo "ok    資料庫以 uid 999、gid 999 執行"; else echo "FAIL  資料庫不是以 999:999 執行：${pgid:-compose exec 沒有輸出}"; fail=1; fi
bgroups="$("$HERE/compose.sh" exec -T backend id -G 2>/dev/null)"
if [[ " $bgroups " == *" 999 "* ]]; then echo "ok    後端的群組有 999（${bgroups}）"; else echo "FAIL  後端的群組沒有 999：${bgroups:-compose exec 沒有輸出}"; fail=1; fi
# migrate 跑完就結束了，另起一個同設定的容器看群組（compose run 的進度訊息在 stderr，不收）
mgroups="$("$HERE/compose.sh" run --rm --no-deps -T --entrypoint id migrate -G 2>/dev/null)"
if [[ " $mgroups " == *" 999 "* ]]; then echo "ok    migrate 的群組有 999（${mgroups}）"; else echo "FAIL  migrate 的群組沒有 999：${mgroups:-compose run 沒有輸出}"; fail=1; fi

echo "== migration 由 migrate 容器用後端的映像檔跑，後端拿不到擁有者密碼"
mstate="$("$HERE/compose.sh" ps -a --format '{{.State}} {{.ExitCode}}' migrate 2>/dev/null)"
if [[ "$mstate" == "exited 0" ]]; then echo "ok    migrate 跑完以 0 結束"; else echo "FAIL  migrate 的狀態：${mstate:-compose ps 沒有輸出}"; fail=1; fi
# SoftHSM 模式的後端是 backend-softhsm（普通的後端映像檔再疊 SoftHSM），migrate 不連 HSM，照樣用普通的 backend
mimage="$("$HERE/compose.sh" config --format json 2>/dev/null | python3 -c 'import json,sys; s=json.load(sys.stdin)["services"]; print(s["migrate"]["image"] == s["backend"]["image"].replace("/backend-softhsm:", "/backend:"), s["migrate"].get("command"))')"
if [[ "$mimage" == "True ['migrate']" ]]; then echo "ok    migrate 用後端的映像檔，指令是 migrate"; else echo "FAIL  migrate 的映像檔或指令不對：${mimage:-compose config 沒有輸出}"; fail=1; fi
# 同時列出應用程式帳號的密碼檔，確定真的看到了後端的祕密資料夾（exec 失敗時輸出是空的，不能算通過）
bnames="$("$HERE/compose.sh" exec -T backend sh -c 'ls /run/secrets; env | cut -d= -f1' 2>/dev/null)"
if [[ "$bnames" != *CUSTODY_APP_PASSWORD* ]]; then echo "FAIL  看不到後端的祕密檔：${bnames:-compose exec 沒有輸出}"; fail=1
elif [[ "$bnames" == *CUSTODY_OWNER* ]]; then echo "FAIL  後端拿得到擁有者帳號的設定：$(grep CUSTODY_OWNER <<<"$bnames" | tr '\n' ' ')"; fail=1
else echo "ok    後端的祕密檔與環境變數都沒有擁有者帳號"; fi

echo "== 資料庫稽核：擁有者停用觸發器再改一筆（交易最後撤銷，不動到資料）"
mark="verify-$(date +%s)"
"$HERE/compose.sh" exec -T -e PGPASSWORD="$(cat config/secrets/CUSTODY_OWNER_PASSWORD)" postgres psql -h 127.0.0.1 -U custody_owner -d custody -q \
  -c "begin" -c "alter table custody.call_log disable trigger trg_call_log_no_update" \
  -c "update custody.call_log set summary = '$mark' where seq = -1" -c "rollback" >/dev/null 2>&1
# 日誌先整段存起來再找：pipefail 下接 grep -q 時，grep 找到就結束，日誌長的話 compose logs 會被 SIGPIPE 中斷，整條算失敗
pglog="$("$HERE/compose.sh" logs postgres 2>/dev/null)"
if grep -q "user=custody_owner .*disable trigger trg_call_log_no_update" <<<"$pglog" && grep -q "user=custody_owner .*summary = '$mark'" <<<"$pglog"; then
  echo "ok    稽核紀錄有停用觸發器與修改兩句"
else
  echo "FAIL  稽核紀錄缺停用觸發器或修改"; fail=1
fi

echo "== 呼叫紀錄的清理：程式帳號只能呼叫擁有者的 call_log_purge()，不能直接刪"
# 後端啟動 5 分鐘後才第一次清理，這裡直接用程式帳號呼叫一次（沒有過期的資料，刪 0 筆），看權限、清理紀錄與資料庫日誌
purged="$(psql_app "select format('%s,%s', deleted, more) from custody.call_log_purge()")"
if [[ "$purged" =~ ^[0-9]+,(t|f)$ ]]; then echo "ok    程式帳號執行 call_log_purge()：$purged"; else echo "FAIL  程式帳號執行不了 call_log_purge()：$purged"; fail=1; fi
if [[ "$(psql_app "select caller from custody.call_log_purge_log order by seq desc limit 1")" == custody_app ]]; then
  echo "ok    清理紀錄有這一次，呼叫者是 custody_app"
else
  echo "FAIL  清理紀錄沒有這一次"; fail=1
fi
pglog="$("$HERE/compose.sh" logs postgres 2>/dev/null)"
if grep -q 'user=custody_app .*LOG:  call_log_purge: deleted' <<<"$pglog"; then
  echo "ok    資料庫日誌有清理的那一行"
else
  echo "FAIL  資料庫日誌沒有清理的那一行"; fail=1
fi
# 要是權限不足被拒：連不上資料庫之類的失敗不算數
denied="$("$HERE/compose.sh" exec -T -e PGPASSWORD="$(cat config/secrets/CUSTODY_APP_PASSWORD)" postgres psql -h 127.0.0.1 -U custody_app -d custody -qtA -v ON_ERROR_STOP=1 -c "delete from custody.call_log where seq = -1" 2>&1)"
if [[ $? -ne 0 && "$denied" == *"permission denied for table call_log"* ]]; then
  echo "ok    程式帳號不能直接刪呼叫紀錄（權限不足）"
else
  echo "FAIL  程式帳號直接刪呼叫紀錄沒有因為權限不足被拒：${denied:0:120}"; fail=1
fi
months="$(psql_app "select max(months) from custody.call_log_retention")"
if [[ "$months" =~ ^[0-9]+$ ]]; then echo "ok    保存期限 $months 個月"; else echo "FAIL  讀不到保存期限：$months"; fail=1; fi

exit $fail
