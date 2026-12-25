#!/usr/bin/env bash
# pki.sh 的離線測試：只要 easy-rsa 3.2 以上與 openssl，不連主機、不用 ssh。
# 放上主機的部分（push <主機>、revoke <名稱> <主機>）要另外在測試主機上驗，步驟見 deploy/pki/README.md「測試」。
# 用法：deploy/pki/test.sh；全部通過回 0。暫存資料夾結束時刪掉（子 shell 裡的失敗靠 exit "$fail" 帶出來）
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
PKI="$HERE/pki.sh"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
export HSM_PKI_NOPASS=1 HSM_PKI_YES=1 HSM_PKI_CA_NAME="pki test"
unset HSM_PKI_CLIENT_CA_DAYS HSM_PKI_CLIENT_CERT_DAYS HSM_PKI_CLIENT_CRL_DAYS HSM_PKI_SERVER_CA_DAYS HSM_PKI_SERVER_CERT_DAYS
fail=0
ok() { printf 'ok    %s\n' "$1"; }
bad() { printf 'FAIL  %s\n' "$1"; fail=1; }
# expect <說明> <預期結束碼> <輸出要包含的字（可空）> <指令…>
expect() {
  local name="$1" want="$2" grep="$3" out rc; shift 3
  out="$("$@" 2>&1)"; rc=$?
  if [[ "$rc" == "$want" && ( -z "$grep" || "$out" == *"$grep"* ) ]]; then ok "$name"; else bad "${name}：預期結束碼 ${want}「${grep}」，實際 ${rc}：$(tail -n 2 <<<"$out" | tr '\n' ' ')"; fi
}
# 憑證或撤銷清單的效期（天，四捨五入）
cert_days() { echo $(( ( $(to_epoch "$(openssl x509 -in "$1" -noout -enddate | cut -d= -f2)") - $(to_epoch "$(openssl x509 -in "$1" -noout -startdate | cut -d= -f2)") + 43200 ) / 86400 )); }
crl_days() { echo $(( ( $(to_epoch "$(openssl crl -in "$1" -noout -nextupdate | cut -d= -f2)") - $(to_epoch "$(openssl crl -in "$1" -noout -lastupdate | cut -d= -f2)") + 43200 ) / 86400 )); }
to_epoch() { date -u -d "$1" +%s 2>/dev/null || date -u -j -f '%b %e %T %Y %Z' "$1" +%s; }
serial() { openssl x509 -in "$1" -noout -serial | cut -d= -f2; }
csr() { openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=$1" -keyout "$T/$1.key" -out "$T/$1.csr" 2>/dev/null; }
# 外部 CA（客戶或行內的）：自簽 CA 與它的撤銷清單，下次更新可以指定在過去
ext_ca() {
  local d="$T/ext-$1"; mkdir -p "$d"; : > "$d/index.txt"
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=$1 CA" -days 365 \
    -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign,cRLSign \
    -keyout "$d/ca.key" -out "$d/ca.pem" 2>/dev/null
  printf '[ca]\ndefault_ca=c\n[c]\ndatabase=%s/index.txt\ndefault_md=sha256\n' "$d" > "$d/ca.cnf"
  openssl ca -batch -config "$d/ca.cnf" -keyfile "$d/ca.key" -cert "$d/ca.pem" -gencrl -out "$d/ca.crl" \
    ${2:+-crl_lastupdate 20200101000000Z -crl_nextupdate "$2"} ${2:-"-crldays" "30"} 2>/dev/null
}

echo "== 效期：不設時用預設，設了各 CA 照自己的"
export HSM_PKI_DIR="$T/default"
"$PKI" init >/dev/null 2>&1 || bad "init"
csr c1; "$PKI" issue-client "$T/c1.csr" c1 >/dev/null 2>&1 || bad "issue-client"
"$PKI" issue-server-ip 127.0.0.1 >/dev/null 2>&1 || bad "issue-server-ip"
got="$(cert_days "$HSM_PKI_DIR/client-ca/ca.crt") $(cert_days "$HSM_PKI_DIR/client-ca/issued/c1.crt") $(crl_days "$HSM_PKI_DIR/client-ca/crl.pem") $(cert_days "$HSM_PKI_DIR/server-ca/ca.crt") $(cert_days "$HSM_PKI_DIR/server-ca/issued/server-ip.crt")"
[[ "$got" == "1825 365 365 1825 730" ]] && ok "預設 1825 365 365 1825 730" || bad "預設效期：$got"
(
  export HSM_PKI_DIR="$T/days" HSM_PKI_CLIENT_CA_DAYS=900 HSM_PKI_CLIENT_CERT_DAYS=30 HSM_PKI_CLIENT_CRL_DAYS=7 HSM_PKI_SERVER_CA_DAYS=800 HSM_PKI_SERVER_CERT_DAYS=60
  "$PKI" init >/dev/null 2>&1; csr c2; "$PKI" issue-client "$T/c2.csr" c2 >/dev/null 2>&1; "$PKI" issue-server-ip 127.0.0.1 >/dev/null 2>&1
  got="$(cert_days "$HSM_PKI_DIR/client-ca/ca.crt") $(cert_days "$HSM_PKI_DIR/client-ca/issued/c2.crt") $(crl_days "$HSM_PKI_DIR/client-ca/crl.pem") $(cert_days "$HSM_PKI_DIR/server-ca/ca.crt") $(cert_days "$HSM_PKI_DIR/server-ca/issued/server-ip.crt")"
  [[ "$got" == "900 30 7 800 60" ]] && ok "設定 900 30 7 800 60" || bad "設定的效期：$got"
  expect "用法說明照設定顯示" 1 "客戶端憑證（30 天）" "$PKI" no-such-command
  exit "$fail"
) || fail=1
for v in 0 abc -5 1.5 9999999; do expect "效期 ${v} 拒絕" 1 "要填正整數的天數" env HSM_PKI_CLIENT_CERT_DAYS="$v" "$PKI" status; done

echo "== issue-server-ip：多個位址、位址檢查、沒發成時留著原本的"
"$PKI" issue-server-ip 203.0.113.10 10.0.0.5 hsm.bank.internal 2001:db8::1 >/dev/null 2>&1 || bad "多個位址發證"
san="$(openssl x509 -in "$HSM_PKI_DIR/server-ca/issued/server-ip.crt" -noout -ext subjectAltName | tail -n 1 | tr -d ' ')"
[[ "$san" == "IPAddress:203.0.113.10,IPAddress:10.0.0.5,DNS:hsm.bank.internal,IPAddress:2001:DB8:0:0:0:0:0:1" ]] && ok "SAN 有四個位址" || bad "SAN：$san"
openssl x509 -in "$HSM_PKI_DIR/server-ca/issued/server-ip.crt" -noout -subject | grep -q 'CN *= *203.0.113.10' && ok "第一個位址當 CN" || bad "CN"
for h in 203.0.113.10 10.0.0.5 hsm.bank.internal 2001:db8::1; do
  if [[ "$h" == *:* ]]; then o=(-checkip "$h"); elif [[ "$h" =~ ^[0-9.]+$ ]]; then o=(-checkip "$h"); else o=(-checkhost "$h"); fi
  openssl x509 -in "$HSM_PKI_DIR/server-ca/issued/server-ip.crt" -noout "${o[@]}" | grep -q 'does match' && ok "${h} 對得上憑證" || bad "${h} 對不上憑證"
done
before="$(serial "$HSM_PKI_DIR/server-ca/issued/server-ip.crt")"
for a in 999.1.1.1 10.0.0 1.2.3.04 256.0.0.1 2001:db8:::1 1:2:3:4:5:6:7:8:9 12345 bad_name -x.example; do
  expect "位址 ${a} 拒絕" 1 "" "$PKI" issue-server-ip "$a"
done
[[ "$(serial "$HSM_PKI_DIR/server-ca/issued/server-ip.crt")" == "$before" ]] && ok "位址不合時原本的 server-ip 沒有動" || bad "位址不合卻換掉了 server-ip"
for a in ::1 fe80::1:2 1:2:3:4:5:6:7:: ::2:3:4:5:6:7:8; do
  expect "IPv6 ${a} 收下" 0 "IP:${a}" "$PKI" issue-server-ip "$a"
done
expect "IPv6 的網址加方括號" 0 "https://[2001:db8::1]" "$PKI" issue-server-ip 2001:db8::1
# CA 私鑰密碼錯了發不出來：換一個有密碼的 server-ca
(
  export HSM_PKI_DIR="$T/pass" HSM_PKI_NOPASS=0
  ers=(easyrsa --batch --pki="$HSM_PKI_DIR/server-ca" --vars="$HERE/server-ca/vars")
  mkdir -p "$HSM_PKI_DIR"; "${ers[@]}" init-pki >/dev/null 2>&1
  "${ers[@]}" --passin=pass:right-pass --passout=pass:right-pass --req-cn=pass-test build-ca >"$T/build-ca.log" 2>&1 || bad "建有密碼的 server-ca：$(tail -n 3 "$T/build-ca.log")"
  EASYRSA_PASSIN=pass:right-pass "$PKI" issue-server-ip 10.0.0.1 >/dev/null 2>&1 || bad "有密碼的 server-ca 發證"
  old="$(serial "$HSM_PKI_DIR/server-ca/issued/server-ip.crt")"; oldkey="$(openssl dgst -sha256 -r "$HSM_PKI_DIR/server-ca/private/server-ip.key")"
  expect "密碼錯了沒有發證" 1 "原本的 server-ip 沒有動" env EASYRSA_PASSIN=pass:wrong-pass "$PKI" issue-server-ip 10.0.0.2
  [[ "$(serial "$HSM_PKI_DIR/server-ca/issued/server-ip.crt")" == "$old" && "$(openssl dgst -sha256 -r "$HSM_PKI_DIR/server-ca/private/server-ip.key")" == "$oldkey" ]] \
    && ok "原本的 server-ip 憑證與私鑰還在" || bad "原本的 server-ip 不見了或被換掉"
  [[ ! -d "$HSM_PKI_DIR/server-ca/expired" ]] && ok "沒有搬進 expired" || bad "沒發成卻搬進 expired"
  compgen -G "$HSM_PKI_DIR/server-ca/reissue.*" >/dev/null && bad "暫放舊檔的資料夾沒有刪掉" || ok "暫放舊檔的資料夾已刪掉"
  EASYRSA_PASSIN=pass:right-pass "$PKI" issue-server-ip 10.0.0.3 >/dev/null 2>&1 || bad "密碼對了再發一次"
  [[ -f "$HSM_PKI_DIR/server-ca/expired/server-ip-$old.crt" ]] && ok "發成之後舊的才搬進 expired" || bad "舊憑證沒有搬進 expired"
  exit "$fail"
) || fail=1

echo "== 推送的信任清單：extra/ 的檔案最後沒有換行也接得起來"
ext_ca bank; ext_ca other; ext_ca old 20200201000000Z
X="$HSM_PKI_DIR/extra"; mkdir -p "$X"
printf '%s' "$(cat "$T/ext-bank/ca.pem")" > "$X/bank.pem"; printf '%s' "$(cat "$T/ext-bank/ca.crl")" > "$X/bank.crl"
cp "$T/ext-other/ca.pem" "$X/other.pem"; cp "$T/ext-other/ca.crl" "$X/other.crl"
expect "push --out（信任自建 client-ca）" 0 "" "$PKI" push --out "$T/out"
n="$(openssl storeutl -noout -certs "$T/out/tls/client-ca.pem" 2>/dev/null | sed -n 's/^Total found: //p')"
m="$(openssl storeutl -noout -crls "$T/out/tls/client-ca.crl" 2>/dev/null | sed -n 's/^Total found: //p')"
[[ "$n" == 3 && "$m" == 3 ]] && ok "信任清單 3 張 CA、撤銷清單 3 份" || bad "信任清單 ${n} 張、撤銷清單 ${m} 份"

echo "== self-ca off：只信任 extra/ 的 CA"
expect "self-ca off" 0 "已設定不信任自建 client-ca" "$PKI" self-ca off
expect "issue-client 拒絕" 1 "self-ca off" "$PKI" issue-client "$T/c1.csr" c9
expect "revoke 拒絕" 1 "self-ca off" "$PKI" revoke c1
expect "crl 拒絕" 1 "self-ca off" "$PKI" crl
grep -q '^V' "$HSM_PKI_DIR/client-ca/index.txt" && ! grep -q '^R' "$HSM_PKI_DIR/client-ca/index.txt" && ok "client-ca 沒有被撤銷任何憑證" || bad "client-ca 被改了"
expect "status 標示只信任 extra/" 0 "只有 extra/ 的 CA" "$PKI" status
expect "push --out" 0 "" "$PKI" push --out "$T/out2"
subj="$(awk '/BEGIN/{c=""} {c=c $0 "\n"} /END/{printf "%s", c | "openssl x509 -noout -subject"; close("openssl x509 -noout -subject")}' "$T/out2/tls/client-ca.pem" | tr '\n' ' ')"
[[ "$subj" == *"bank CA"* && "$subj" == *"other CA"* && "$subj" != *"client-ca"* ]] && ok "信任清單只有 extra/ 的兩個 CA" || bad "信任清單：$subj"
cmp -s "$T/out2/tls/client-ca.crl" <(cat "$X/bank.crl"; echo; cat "$X/other.crl") && ok "撤銷清單只有 extra/ 的" || bad "撤銷清單內容不對"

# 每一種不合格的 extra/ 都要拒絕推送；每個案例做完就復原
refuse() {  # refuse <說明> <要包含的字> <準備的指令…>
  local name="$1" grep="$2"; shift 2
  rm -rf "$T/x.bak"; cp -a "$X" "$T/x.bak"; "$@"
  expect "$name" 1 "$grep" "$PKI" push --out "$T/out3"
  rm -rf "$X"; mv "$T/x.bak" "$X"
}
refuse "不是憑證的 .pem" "讀不出來，或不是 CA 憑證" sh -c "printf -- '-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n' > '$X/junk.pem'; cp '$X/bank.crl' '$X/junk.crl'"
refuse "不是 CA 的憑證" "不是 CA 憑證" sh -c "cp '$HSM_PKI_DIR/client-ca/issued/c1.crt' '$X/leaf.pem'; cp '$X/bank.crl' '$X/leaf.crl'"
refuse "撤銷清單不是這個 CA 簽的" "不是 other.pem 這張 CA 簽的" cp "$T/ext-bank/ca.crl" "$X/other.crl"
refuse "多出來的 .crl" "沒有同名的 CA 憑證" cp "$T/ext-bank/ca.crl" "$X/orphan.crl"
refuse "缺 .crl" "沒有同名的撤銷清單" rm "$X/other.crl"
refuse "撤銷清單過期" "已經過期" sh -c "cp '$T/ext-old/ca.pem' '$X/old.pem'; cp '$T/ext-old/ca.crl' '$X/old.crl'"
refuse "一個 .pem 放兩張" "要剛好一張 CA 憑證" sh -c "cat '$T/ext-other/ca.pem' >> '$X/bank.pem'"
refuse "一個 .crl 放兩份" "要剛好一份撤銷清單" sh -c "echo >> '$X/bank.crl'; cat '$T/ext-bank/ca.crl' >> '$X/bank.crl'"
refuse "extra/ 沒有 CA" "沒有任何 .pem" sh -c "rm '$X'/*"

expect "self-ca on" 0 "已改回信任自建 client-ca" "$PKI" self-ca on
expect "self-ca on 之後 crl 可以用" 0 "" "$PKI" crl
expect "push --out 又放回自建 client-ca" 0 "" "$PKI" push --out "$T/out4"
grep -c BEGIN "$T/out4/tls/client-ca.pem" | grep -qx 3 && ok "信任清單又是 3 張" || bad "self-ca on 之後的信任清單"

echo "== revoke：撤銷清單重產失敗（例如密碼打錯）時停下，不能當作撤銷完成"
(
  export HSM_PKI_DIR="$T/revoke"
  "$PKI" init >/dev/null 2>&1 || bad "init"
  for n in r1 r2; do csr "$n"; "$PKI" issue-client "$T/$n.csr" "$n" >/dev/null 2>&1 || bad "issue-client $n"; done
  s1="$(serial "$HSM_PKI_DIR/client-ca/issued/r1.crt")"; s2="$(serial "$HSM_PKI_DIR/client-ca/issued/r2.crt")"
  in_crl() { openssl crl -in "$HSM_PKI_DIR/client-ca/crl.pem" -noout -text | grep -q "Serial Number: $1"; }
  expect "revoke" 0 "撤銷清單已重產" "$PKI" revoke r1
  in_crl "$s1" && ok "撤銷清單有 r1" || bad "撤銷清單沒有 r1"
  # 假的 easyrsa：gen-crl 失敗，其他交給真的 easyrsa
  mkdir -p "$T/bin"
  cat > "$T/bin/easyrsa" <<EOF
#!/bin/sh
for a; do [ "\$a" = gen-crl ] && { echo "simulated gen-crl failure" >&2; exit 1; }; done
exec "$(command -v easyrsa)" "\$@"
EOF
  chmod +x "$T/bin/easyrsa"
  expect "gen-crl 失敗時 revoke 回非 0" 1 "跑 pki.sh crl" env PATH="$T/bin:$PATH" "$PKI" revoke r2
  grep -q $'\trevoke r2$' "$HSM_PKI_DIR/audit.log" && ok "已撤銷的有記進稽核" || bad "稽核沒有 revoke r2"
  in_crl "$s2" && bad "撤銷清單不該已經有 r2" || ok "撤銷清單還沒有 r2"
  expect "crl 補重產" 0 "" "$PKI" crl
  in_crl "$s2" && ok "crl 之後撤銷清單有 r2" || bad "crl 之後撤銷清單還是沒有 r2"
  exit "$fail"
) || fail=1

echo
if (( fail )); then echo "有測試沒過"; exit 1; fi
echo "全部通過"
