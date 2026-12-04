#!/bin/sh
# 閘道啟動時在背景看網域憑證：內容變了就 reload。憑證由 certbot 容器換（或維運人員換上自有 CA 發的），閘道不用被別的容器操作
f=/etc/nginx/tls/server-domain.crt
(
  last="$(cksum "$f" 2>/dev/null)"
  while sleep "${HSM_CERT_WATCH_SECONDS:-300}"; do
    now="$(cksum "$f" 2>/dev/null)"
    [ "$now" = "$last" ] && continue
    last="$now"
    # 私鑰與憑證是先後寫入的，等寫完再載入
    sleep 2
    nginx -s reload && echo "hsm-gateway 網域憑證換了，已 reload"
  done
) &
