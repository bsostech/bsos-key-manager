#!/bin/sh
# Let's Encrypt 憑證的申請與續期（有網域時）：常駐，每 12 小時看一次，快到期才真的換。
# 不拿容器執行環境的 socket：HTTP-01 驗證檔寫進閘道唯讀掛載的資料夾；換新之後把內容寫進閘道的固定檔名，閘道自己發現並 reload。
# 兩個固定檔名（主機上的 tls/server-domain.crt、tls-keys/server-domain.key）要先存在且這個容器的使用者（101，跟閘道相同）可寫：只覆寫內容，不需要資料夾的寫入權限
set -u
trap 'exit 0' TERM INT
email="--register-unsafely-without-email"
[ -n "${HSM_ACME_EMAIL:-}" ] && email="--email $HSM_ACME_EMAIL"
live=/etc/letsencrypt/live/hsm
while :; do
  # shellcheck disable=SC2086  # email 與 HSM_ACME_SERVER 要拆成多個參數
  certbot certonly --webroot -w /var/www/acme -d "$HSM_API_DOMAIN" -d "$HSM_ADMIN_DOMAIN" --cert-name hsm \
    --config-dir /etc/letsencrypt --work-dir /tmp/work --logs-dir /tmp/logs \
    --agree-tos --non-interactive --keep-until-expiring $email \
    ${HSM_ACME_SERVER:+--server "$HSM_ACME_SERVER"} ${HSM_ACME_EXTRA_ARGS:-} \
    || echo "hsm-certbot 這次沒有拿到憑證（DNS 還沒生效、80 埠連不到？），下次再試" >&2
  if [ -f "$live/fullchain.pem" ] && ! cmp -s "$live/fullchain.pem" /tls/server-domain.crt; then
    # 先寫私鑰再寫憑證：閘道看的是憑證有沒有變
    cat "$live/privkey.pem" > /tls/server-domain.key && cat "$live/fullchain.pem" > /tls/server-domain.crt \
      && echo "hsm-certbot 已換上新的網域憑證，到期 $(openssl x509 -in /tls/server-domain.crt -noout -enddate | cut -d= -f2)"
  fi
  sleep "${HSM_CERTBOT_INTERVAL:-43200}" & wait $!
done
