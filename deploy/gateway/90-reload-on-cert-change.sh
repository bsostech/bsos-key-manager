#!/bin/sh
# 閘道啟動時在背景看 tls/ 與 tls-keys/：伺服器憑證、私鑰、client-ca.pem、client-ca.crl 有任何一個換了就 reload。
# 憑證由 certbot 容器換，或維運人員換上自有 CA 發的、pki.sh push 放上新的撤銷清單；閘道不用被別的容器操作。
# 先 nginx -t 通過才 reload，reload 了才記下這一版：憑證換了私鑰還沒換、檔案壞掉時不動，閘道照舊用已載入的，下一輪再試
state() { cksum /etc/nginx/tls/* /etc/nginx/tls-keys/* 2>/dev/null; }
(
  every="${HSM_CERT_WATCH_SECONDS:-300}"
  last="$(state)"
  while sleep "$every"; do
    now="$(state)"
    [ "$now" = "$last" ] && continue
    # 私鑰與憑證是先後寫入的，等寫完再看
    sleep 2
    now="$(state)"
    if ! out="$(nginx -t 2>&1)"; then
      echo "hsm-gateway 憑證檔換了，但 nginx -t 沒過，先不 reload，${every} 秒後再試：$(echo "$out" | grep -m 1 -E 'emerg|alert|crit')" >&2
      continue
    fi
    nginx -s reload && last="$now" && echo "hsm-gateway 憑證檔換了，已 reload"
  done
) &
