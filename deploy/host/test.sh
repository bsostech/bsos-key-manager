#!/usr/bin/env bash
# install.sh 雲端判斷的測試：HSM_BLOCK_METADATA=off 時，連得到中繼資料位址就照樣擋，連不到照設定值，而且不會卡住。
# 要有 Docker。在沒有對外網路的容器裡跑，中繼資料服務用本機的假伺服器代替，所以在雲端主機上跑結果也一樣。
# 不會真的安裝：映像檔沒有 nft，要擋就停在「找不到 /usr/sbin/nft」；不擋就停在下一個檢查（HSM_CONFIG 故意填相對路徑）。
# 用法：deploy/host/test.sh；全部通過回 0
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
if [[ "${1:-}" != --inside ]]; then
  image="$(docker build -q - <<<$'FROM ubuntu:24.04\nRUN apt-get update -qq && apt-get install -y -qq --no-install-recommends iproute2 >/dev/null')"
  exec docker run --rm --network none --cap-add NET_ADMIN -v "$HERE:/src:ro" "$image" bash /src/test.sh --inside
fi

mkdir -p /t/host /t/bin
cp /src/install.sh /src/check-env.sh /t/host/
printf '#!/bin/sh\n' > /t/bin/logger    # 容器裡沒有 journald
chmod +x /t/bin/logger
export PATH="/t/bin:$PATH"
fail=0
BLOCKED="找不到 /usr/sbin/nft" SKIPPED="HSM_CONFIG 要是絕對路徑" REASON="連得到雲端的中繼資料位址"
# check <說明> <on 或 off> <最多幾秒> <輸出要包含的字> <要不要印出判斷的原因：yes 或 no>
check() {
  local out start=$SECONDS took reason=no
  printf 'HSM_CLI=true HSM_COMPOSE=true HSM_HOST_AUDIT=off HSM_CONFIG=stop-here HSM_BLOCK_METADATA=%s\n' "$2" > /t/.env
  out="$(bash /t/host/install.sh 2>&1)" || true
  took=$(( SECONDS - start ))
  [[ "$out" != *"$REASON"* ]] || reason=yes
  if [[ "$out" == *"$4"* && "$reason" == "$5" ]] && (( took <= $3 )); then
    printf 'ok    %s（%s 秒）\n' "$1" "$took"
  else
    printf 'FAIL  %s（%s 秒）：%s\n' "$1" "$took" "$out"; fail=1
  fi
}
# serve <回應的第一行；空的就接了連線不回應> <要求一定要有的標頭（可空），沒有就不回應>
serve() {
  perl -MIO::Socket::INET -e '
    my ($status, $need) = @ARGV;
    my $s = IO::Socket::INET->new(LocalAddr => "169.254.169.254", LocalPort => 80, Listen => 5, ReuseAddr => 1) or die "listen: $!";
    open(my $f, ">", "/t/ready"); close $f;
    while (my $c = $s->accept) {
      my $req = "";
      while (my $l = <$c>) { $req .= $l; last if $l eq "\r\n" }
      if ($status eq "" || ($need ne "" && $req !~ /^\Q$need\E\r$/m)) { sleep 60 }
      print $c "$status\r\nContent-Length: 0\r\n\r\n"; close $c;
    }' "$1" "${2:-}" &
  server=$!
  until [[ -e /t/ready ]]; do kill -0 "$server"; sleep 0.1; done
}
stop() { kill "$server"; wait "$server" 2>/dev/null || true; rm -f /t/ready; }

check "沒有網路：照 off，馬上有結果" off 1 "$SKIPPED" no
ip route add 169.254.169.254 dev lo    # 送得出去但沒有人回：等同封包被防火牆丟掉
check "封包被丟掉：照 off，不會卡住" off 4 "$SKIPPED" no
check "設 on：不判斷，直接擋" on 1 "$BLOCKED" no
ip route del 169.254.169.254 dev lo
ip addr add 169.254.169.254/32 dev lo
check "連線被拒絕：照 off" off 1 "$SKIPPED" no
serve "HTTP/1.1 200 OK" "Metadata-Flavor: Google"
check "GCP（要帶 Metadata-Flavor）：照樣擋" off 1 "$BLOCKED" yes
http_proxy=http://127.0.0.1:9 check "設了 http_proxy：不走代理，照樣擋" off 1 "$BLOCKED" yes
stop
serve "HTTP/1.1 400 Bad Request" "Metadata: true"
check "Azure（要帶 Metadata）：照樣擋" off 1 "$BLOCKED" yes
stop
serve "HTTP/1.1 401 Unauthorized"
check "AWS 只開 IMDSv2（回 401）：照樣擋" off 1 "$BLOCKED" yes
stop
serve ""
check "接了連線但不回應：照 off，不會卡住" off 4 "$SKIPPED" no
stop
exit "$fail"
