#!/usr/bin/env bash
# pki.sh 的離線測試：只要 easy-rsa 3.2 以上與 openssl，不連主機、不用 ssh。
# 也測 host/check-admin-cert.sh，以及 push、revoke 用假的 ssh 時會不會在動主機之前停下。
# 真的放上主機的部分（push <主機>、revoke <名稱> <主機>）要另外在測試主機上驗，步驟見 deploy/pki/README.md「測試」。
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

# 每一種不合格的 extra/ 各做一次，做完就復原。信任自建 client-ca（預設）時略過那一個、其他照推；self-ca off 時拒絕推送
with_extra() {  # with_extra <檢查的函式> <說明> <要包含的字> <準備的指令…>
  local check="$1" name="$2" grep="$3"; shift 3
  rm -rf "$T/x.bak" "$T/out3"; cp -a "$X" "$T/x.bak"; "$@"
  "$check" "$name" "$grep"
  rm -rf "$X"; mv "$T/x.bak" "$X"
}
each_bad_extra() {
  with_extra "$1" "不是憑證的 .pem" "junk.pem 讀不出來，或不是 CA 憑證" sh -c "printf -- '-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n' > '$X/junk.pem'; cp '$X/bank.crl' '$X/junk.crl'"
  with_extra "$1" "不是 CA 的憑證" "leaf.pem 讀不出來，或不是 CA 憑證" sh -c "cp '$HSM_PKI_DIR/client-ca/issued/c1.crt' '$X/leaf.pem'; cp '$X/bank.crl' '$X/leaf.crl'"
  with_extra "$1" "撤銷清單不是這個 CA 簽的" "不是 other.pem 這張 CA 簽的" cp "$T/ext-bank/ca.crl" "$X/other.crl"
  with_extra "$1" "多出來的 .crl" "orphan.crl 沒有同名的 CA 憑證" cp "$T/ext-bank/ca.crl" "$X/orphan.crl"
  with_extra "$1" "缺 .crl" "other.pem 沒有同名的撤銷清單" rm "$X/other.crl"
  with_extra "$1" "撤銷清單過期" "old.crl 已經過期" sh -c "cp '$T/ext-old/ca.pem' '$X/old.pem'; cp '$T/ext-old/ca.crl' '$X/old.crl'"
}
# 沒有照一張配一份放，但閘道收得下：預設模式照舊放進去並警告，self-ca off 一樣拒絕
each_merged_extra() {
  with_extra "$1" "一個 .pem 放兩張" "bank.pem 要剛好一張 CA 憑證" sh -c "echo >> '$X/bank.pem'; cat '$T/ext-other/ca.pem' >> '$X/bank.pem'"
  with_extra "$1" "一個 .crl 放兩份" "bank.crl 要剛好一份撤銷清單" sh -c "echo >> '$X/bank.crl'; cat '$T/ext-bank/ca.crl' >> '$X/bank.crl'"
}
# 推出去的 CA 剛好是這些：自建的加上 extra/ 裡名稱沒有出現在原因裡的（bank、other）
skip() {
  local want="pki test client-ca"
  [[ "$2" == *bank.* ]] || want+=",bank CA"
  [[ "$2" == *other.* ]] || want+=",other CA"
  pushed "$1" "$2" "不放進信任清單" "$want"
  last_audit | grep -q " skipped=" && ok "預設模式，${1}：稽核紀錄有略過的檔名" || bad "預設模式，${1}：稽核紀錄沒有 skipped=：$(last_audit)"
}
last_audit() { tail -n 1 "$HSM_PKI_DIR/audit.log"; }
# 照舊放進去（只警告）的不算略過
not_skipped() { last_audit | grep -q " skipped=" && bad "預設模式，${1}：照舊放進去卻記成略過：$(last_audit)" || ok "預設模式，${1}：稽核紀錄沒有記成略過"; }
# pushed <說明> <原因要包含的字> <怎麼處理> <信任清單的 CA，逗號分隔> [撤銷清單份數，預設跟 CA 一樣多]
pushed() {
  local want="$4" got n
  expect "預設模式，${1}：寫出是哪一個檔" 0 "$2" "$PKI" push --out "$T/out3"
  expect "預設模式，${1}：${3}" 0 "$3" "$PKI" push --out "$T/out3"
  got="$(awk '/BEGIN/{c=""} {c=c $0 "\n"} /END/{printf "%s", c | "openssl x509 -noout -subject"; close("openssl x509 -noout -subject")}' "$T/out3/tls/client-ca.pem" | sed 's/.*CN *= *//' | paste -sd , -)"
  n="$(grep -c 'BEGIN X509 CRL' "$T/out3/tls/client-ca.crl")"
  [[ "$got" == "$want" && "$n" == "${5:-$(tr ',' '\n' <<<"$want" | wc -l | tr -d ' ')}" ]] && ok "預設模式，${1}：信任清單與撤銷清單" || bad "預設模式，${1}：信任清單「${got}」、撤銷清單 ${n} 份，預期「${want}」"
}
each_bad_extra skip
merged() {
  case "$1" in
    *.pem*) pushed "$1" "$2" "照舊放進信任清單" "pki test client-ca,bank CA,other CA,other CA" 3 ;;
    *) pushed "$1" "$2" "照舊放進信任清單" "pki test client-ca,bank CA,other CA" 4 ;;
  esac
  not_skipped "$1"
}
each_merged_extra merged
# 稽核紀錄寫的是略過的檔名
skip_named() { "$PKI" push --out "$T/out3" >/dev/null 2>&1; last_audit | grep -q " skipped=$2$" && ok "$1" || bad "${1}：$(last_audit)"; }
with_extra skip_named "稽核紀錄寫出略過的是 other.pem" "other.pem" rm "$X/other.crl"
with_extra skip_named "稽核紀錄寫出多出來的 orphan.crl" "orphan.crl" cp "$T/ext-bank/ca.crl" "$X/orphan.crl"
# 根 CA＋中繼 CA：放同一個 .pem，撤銷清單放同一個 .crl，或各放一個（其中一個沒有同名的 .pem）
ext_ca root; ext_ca sub
openssl req -new -key "$T/ext-sub/ca.key" -subj "/CN=sub CA" -out "$T/ext-sub/ca.csr" 2>/dev/null
printf 'basicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign,cRLSign\n' > "$T/ext-sub/ext"
openssl x509 -req -in "$T/ext-sub/ca.csr" -CA "$T/ext-root/ca.pem" -CAkey "$T/ext-root/ca.key" -set_serial 7 -days 300 -extfile "$T/ext-sub/ext" -out "$T/ext-sub/ca.pem" 2>/dev/null
openssl ca -batch -config "$T/ext-sub/ca.cnf" -keyfile "$T/ext-sub/ca.key" -cert "$T/ext-sub/ca.pem" -gencrl -out "$T/ext-sub/ca.crl" -crldays 30 2>/dev/null
CHAIN="cat '$T/ext-root/ca.pem' '$T/ext-sub/ca.pem' > '$X/chain.pem'"
ALL="pki test client-ca,bank CA,root CA,sub CA,other CA"
chain() { pushed "$1" "$2" "照舊放進信任清單" "$ALL" "${N:-5}"; not_skipped "$1"; }
with_extra chain "根＋中繼合併檔" "chain.pem 要剛好一張 CA 憑證" sh -c "$CHAIN; cat '$T/ext-root/ca.crl' '$T/ext-sub/ca.crl' > '$X/chain.crl'"
with_extra chain "根＋中繼合併檔、撤銷清單分開放" "chain.pem 要剛好一張 CA 憑證" sh -c "$CHAIN; cp '$T/ext-root/ca.crl' '$X/chain.crl'; cp '$T/ext-sub/ca.crl' '$X/chain-sub.crl'"
N=4 with_extra chain "合併檔缺中繼 CA 的撤銷清單" "sub CA」沒有可用的撤銷清單" sh -c "$CHAIN; cp '$T/ext-root/ca.crl' '$X/chain.crl'"
with_extra skip "合併檔一份可用的撤銷清單都沒有" "chain.pem 要剛好一張 CA 憑證" sh -c "$CHAIN"
with_extra skip "合併檔裡有讀不出來的" "chain.pem 要剛好一張 CA 憑證" sh -c "$CHAIN; cp '$T/ext-root/ca.crl' '$X/chain.crl'; printf -- '-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n' >> '$X/chain.pem'"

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

refuse() { expect "self-ca off，${1}：拒絕推送" 1 "$2" "$PKI" push --out "$T/out3"; [[ ! -e "$T/out3" ]] || bad "self-ca off，${1}：拒絕了卻有輸出"; }
each_bad_extra refuse
each_merged_extra refuse
with_extra refuse "extra/ 沒有 CA" "沒有任何 .pem" sh -c "rm '$X'/*"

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

echo "== 後台另用一張憑證（HSM_ADMIN_CERT）：不能用就中止"
CHECK="$HERE/../host/check-admin-cert.sh"
H="$T/host"; mkdir -p "$H/deploy/host" "$H/config/tls" "$H/config/tls-keys"
cp "$CHECK" "$H/deploy/host/"
# pair <名稱>：自簽一組，權限讓閘道（uid 101）讀得到
pair() {
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=$1" -days 30 \
    -keyout "$H/config/tls-keys/$1.key" -out "$H/config/tls/$1.crt" 2>/dev/null
  chmod 644 "$H/config/tls-keys/$1.key" "$H/config/tls/$1.crt"
}
for n in good other nokey locked pass mixed der expired future; do pair "$n"; done
rm "$H/config/tls-keys/nokey.key"
chmod 600 "$H/config/tls-keys/locked.key"
openssl ec -in "$H/config/tls-keys/good.key" -aes256 -passout pass:x -out "$H/config/tls-keys/pass.key" 2>/dev/null; chmod 644 "$H/config/tls-keys/pass.key"
cp "$H/config/tls-keys/other.key" "$H/config/tls-keys/mixed.key"
openssl x509 -in "$H/config/tls/good.crt" -outform DER -out "$H/config/tls/der.crt"; cp "$H/config/tls-keys/good.key" "$H/config/tls-keys/der.key"
# dated <名稱> <起> <訖>：重簽成指定的效期（openssl req 較新的版本才能指定起訖日，所以用 openssl ca）
dated() {
  local d="$T/dated-$1" key="$H/config/tls-keys/$1.key"; mkdir -p "$d"; : > "$d/index.txt"
  printf '[ca]\ndefault_ca=c\n[c]\ndatabase=%s/index.txt\nnew_certs_dir=%s\nrand_serial=yes\ndefault_md=sha256\npolicy=p\n[p]\ncommonName=supplied\n' "$d" "$d" > "$d/ca.cnf"
  openssl req -new -key "$key" -subj "/CN=$1" -out "$d/r.csr" 2>/dev/null
  openssl ca -batch -config "$d/ca.cnf" -selfsign -keyfile "$key" -in "$d/r.csr" -startdate "$2" -enddate "$3" -notext -out "$H/config/tls/$1.crt" 2>/dev/null
}
dated expired 20200101000000Z 20210101000000Z; dated future 20480101000000Z 20490101000000Z
expect "沿用 server-ip 不檢查" 0 "" "$CHECK" "$H/config" server-ip
expect "合格" 0 "" "$CHECK" "$H/config" good
for t in pkcs8 traditional; do
  pair "rsa-$t"
  openssl genrsa -out "$H/config/tls-keys/rsa-$t.key" 2048 2>/dev/null
  [[ "$t" == pkcs8 ]] || { openssl rsa -in "$H/config/tls-keys/rsa-$t.key" -traditional -out "$T/k" 2>/dev/null; cp "$T/k" "$H/config/tls-keys/rsa-$t.key"; }
  chmod 644 "$H/config/tls-keys/rsa-$t.key"
  expect "RSA（${t}）不成對" 1 "不成對" "$CHECK" "$H/config" "rsa-$t"
  openssl req -x509 -key "$H/config/tls-keys/rsa-$t.key" -subj "/CN=rsa" -days 30 -out "$H/config/tls/rsa-$t.crt" 2>/dev/null
  expect "RSA（${t}）合格" 0 "" "$CHECK" "$H/config" "rsa-$t"
done
expect "名稱打錯" 1 "找不到憑證 $H/config/tls/typo.crt" "$CHECK" "$H/config" typo
expect "私鑰沒放" 1 "找不到私鑰 $H/config/tls-keys/nokey.key" "$CHECK" "$H/config" nokey
# 名稱有怪字元：檔案在也擋（nginx 設定會壞，或閘道與後端看的不是同一個檔）
pair "a b"; pair "x;y"
for n in "a b" "x;y" "sub/x" "." ".."; do expect "名稱不合格：${n}" 1 "名稱只能用英數與 . _ -" "$CHECK" "$H/config" "$n"; done
expect "私鑰閘道讀不到" 1 "讀不到" "$CHECK" "$H/config" locked
expect "私鑰有密碼" 1 "不能有密碼" "$CHECK" "$H/config" pass
expect "憑證是 DER" 1 "要是 PEM 格式" "$CHECK" "$H/config" der
expect "不成對" 1 "不成對" "$CHECK" "$H/config" mixed
expect "已過期（結束碼 2）" 2 "已經過期" "$CHECK" "$H/config" expired
expect "還沒生效（結束碼 2）" 2 "還沒生效" "$CHECK" "$H/config" future
admin_env() { printf 'HSM_CONFIG=%s\nHSM_ADMIN_CERT=%s\n' "$H/config" "$1" > "$H/deploy/.env"; }

# 載入 .env 之前的權限檢查要 root 擁有才過，這裡不一定是 root：假的 find 讓它通過，檢查本身由 host/test-setup.sh 測
mkdir -p "$T/fake" "$T/home"
cat > "$T/fake/find" <<EOF
#!/usr/bin/env bash
[[ "\$*" == *"-maxdepth 0 -uid 0"* ]] && { echo "\$1"; exit; }
exec "$(command -v find)" "\$@"
EOF
chmod +x "$T/fake/find"
cp "$HERE/../host/check-env.sh" "$H/deploy/host/"
admin_env good; expect "不帶參數讀 .env：合格" 0 "" env PATH="$T/fake:$PATH" "$H/deploy/host/check-admin-cert.sh"
admin_env typo; expect "不帶參數讀 .env：名稱打錯" 1 "HSM_ADMIN_CERT=typo" env PATH="$T/fake:$PATH" "$H/deploy/host/check-admin-cert.sh"

# push、revoke 到主機：假的 ssh 在本機執行遠端指令、假的 sudo 直接執行、假的 scp 只留記號就失敗，看有沒有在動主機之前停下
(
  cat > "$T/fake/ssh" <<'SSH'
#!/usr/bin/env bash
while [[ "$1" == -* ]]; do [[ "$2" != exit ]] || exit 0; shift 2; done
shift; exec bash -c "$*"
SSH
  printf '#!/bin/sh\n[ "$1" = -n ] && shift\nexec "$@"\n' > "$T/fake/sudo"
  printf '#!/bin/sh\ntouch "%s"\nexit 1\n' "$T/scp-called" > "$T/fake/scp"
  chmod +x "$T/fake"/*
  # HOME 換掉：push 會在遠端的家目錄建暫放資料夾，這裡的遠端就是本機
  export HOME="$T/home" PATH="$T/fake:$PATH" HSM_DEPLOY_DIR="$H/deploy"
  untouched() { [[ ! -e "$T/scp-called" ]] && ok "${1}：主機沒有動" || bad "${1}：已經開始放檔案"; rm -f "$T/scp-called"; }
  started() { [[ -e "$T/scp-called" ]] && ok "${1}：有繼續放檔案" || bad "${1}：沒有往下做"; rm -f "$T/scp-called"; }
  # 假的 scp 讓結束碼都是 1，有沒有往下做看 started
  for m in on off; do
    "$PKI" self-ca "$m" >/dev/null 2>&1 || bad "self-ca $m"
    admin_env typo; expect "self-ca ${m}，push：名稱打錯就中止" 1 "找不到憑證" "$PKI" push fakehost; untouched "名稱打錯"
    admin_env nokey; expect "self-ca ${m}，push：私鑰沒放就中止" 1 "找不到私鑰" "$PKI" push fakehost; untouched "私鑰沒放"
    admin_env mixed; expect "self-ca ${m}，push：不成對就中止" 1 "不成對" "$PKI" push fakehost; untouched "不成對"
    for n in expired future; do
      admin_env "$n"; expect "self-ca ${m}，push：${n} 只警告" 1 "警告：後台憑證（.env 的 HSM_ADMIN_CERT=${n}）" "$PKI" push fakehost; started "$n"
    done
    admin_env good; "$PKI" push fakehost >/dev/null 2>&1
    [[ -e "$T/scp-called" ]] && ok "self-ca ${m}，push：合格就繼續放檔案" || bad "self-ca ${m}，push：合格卻沒有往下做"
    rm -f "$T/scp-called"
  done
  "$PKI" self-ca on >/dev/null 2>&1 || bad "self-ca on"
  # 後台憑證有問題、extra/ 有不合格的 CA 都不擋撤銷，只在確認畫面警告
  cp "$T/ext-old/ca.pem" "$X/old.pem"; cp "$T/ext-old/ca.crl" "$X/old.crl"
  for n in good expired typo nokey mixed 'bad;name'; do
    c="rv-${n//[^a-z]/}"; csr "$c"; "$PKI" issue-client "$T/$c.csr" "$c" >/dev/null 2>&1 || bad "issue-client $c"
    want="old.crl 已經過期"; [[ "$n" == good ]] || want="HSM_ADMIN_CERT"
    if [[ "$n" == 'bad;name' ]]; then admin_env "'$n'"; else admin_env "$n"; fi
    expect "revoke <主機>，後台憑證 ${n}：警告" 1 "$want" "$PKI" revoke "$c" fakehost; started "revoke，後台憑證 ${n}"
    grep -q "^R.*CN=$c\$" "$HSM_PKI_DIR/client-ca/index.txt" && ok "後台憑證 ${n}：有撤銷" || bad "後台憑證 ${n}：沒有撤銷"
  done
  rm "$X/old.pem" "$X/old.crl"
  exit "$fail"
) || fail=1

echo
if (( fail )); then echo "有測試沒過"; exit 1; fi
echo "全部通過"
