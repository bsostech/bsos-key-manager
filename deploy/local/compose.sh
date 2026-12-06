#!/usr/bin/env bash
# 本機用：帶上 setup.sh 產生的設定，兩種連法都開，映像檔從原始碼建。用法同 docker compose，例如 deploy/local/compose.sh up -d postgres
# 通知信：預設疊上 local/compose.mailpit.yaml，寄到 Mailpit（http://127.0.0.1:8025）。
#   有 local/.state/mail.env 時改疊正式的 compose.mail.yaml，寄到 mail.env 填的 SMTP 伺服器（填法同正式 .env 的 HSM_MAIL_SMTP_*，
#   密碼放 .state/config/secrets/CUSTODY_MAIL_SMTP_PASSWORD）。mail.env 不會被 setup.sh 覆寫；刪掉就回到 Mailpit
# HSM_LOCAL_SOFTHSM=1 時再疊上 compose.softhsm.yaml，後端接 SoftHSM2（先跑 deploy/local/softhsm.sh）
cd "$(dirname "$0")/.."
envs=(--env-file local/.state/env)
files=(-f compose.yaml -f compose.domain.yaml -f compose.build.yaml)
if [[ -f local/.state/mail.env ]]; then
  envs+=(--env-file local/.state/mail.env)
  files+=(-f compose.mail.yaml)
else
  files+=(-f local/compose.mailpit.yaml)
fi
if [[ "${HSM_LOCAL_SOFTHSM:-}" == 1 ]]; then
  [[ -f local/.state/softhsm.env ]] || { echo "先跑 deploy/local/softhsm.sh" >&2; exit 1; }
  envs+=(--env-file local/.state/softhsm.env)
  files+=(-f local/compose.softhsm.yaml)
fi
exec ${HSM_COMPOSE:-docker compose} "${envs[@]}" "${files[@]}" "$@"
