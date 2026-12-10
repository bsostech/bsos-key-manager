#!/usr/bin/env bash
# 本機用：帶上 setup.sh 產生的設定，兩種連法都開，映像檔從原始碼建。用法同 docker compose，例如 deploy/local/compose.sh up -d postgres
# 通知信：預設疊上 local/compose.mailpit.yaml，寄到 Mailpit（http://127.0.0.1:8025）。
#   有 local/.state/mail.env 時改疊正式的 compose.mail.yaml，寄到 mail.env 填的 SMTP 伺服器（填法同正式 .env 的 HSM_MAIL_SMTP_*，
#   密碼放 .state/config/secrets/CUSTODY_MAIL_SMTP_PASSWORD）。mail.env 不會被 setup.sh 覆寫；刪掉就回到 Mailpit
# HSM_LOCAL_SOFTHSM=1 時再疊上 compose.softhsm.yaml，後端接 SoftHSM2（先跑 deploy/local/softhsm.sh）
# HSM_LOCAL_STATE 換狀態資料夾（預設 deploy/local/.state），同一台電腦起第二套用
# Podman：HSM_CLI=podman、HSM_COMPOSE="podman compose"（docker-compose 當 provider，見 deploy/README.md「1. 需要什麼」）
HERE="$(cd "$(dirname "$0")" && pwd)"
STATE="${HSM_LOCAL_STATE:-$HERE/.state}"
[[ "$STATE" == /* ]] || STATE="$PWD/$STATE"
export HSM_LOCAL_STATE="$STATE"
cd "$HERE/.." || exit 1
envs=(--env-file "$STATE/env")
files=(-f compose.yaml -f compose.domain.yaml -f compose.build.yaml)
if [[ -f "$STATE/mail.env" ]]; then
  envs+=(--env-file "$STATE/mail.env")
  files+=(-f compose.mail.yaml)
else
  files+=(-f local/compose.mailpit.yaml)
fi
if [[ "${HSM_LOCAL_SOFTHSM:-}" == 1 ]]; then
  [[ -f "$STATE/softhsm.env" ]] || { echo "先跑 deploy/local/softhsm.sh" >&2; exit 1; }
  envs+=(--env-file "$STATE/softhsm.env")
  files+=(-f local/compose.softhsm.yaml)
fi
# Podman（HSM_CLI=podman）：compose 透過 Podman 建不了映像檔，build 與 --build 改由 build.sh 用 podman build 建，其他照常
if [[ "${HSM_CLI:-docker}" == podman ]]; then
  args=(); rebuild=0
  for a in "$@"; do if [[ "$a" == --build ]]; then rebuild=1; else args+=("$a"); fi; done
  export HSM_ENV_FILE="$STATE/env"
  # build 後面只取服務名稱，--no-cache 之類的選項 podman build 這邊不適用，略過
  if [[ "${args[0]:-}" == build ]]; then
    names=(); for a in "${args[@]:1}"; do [[ "$a" == -* ]] || names+=("$a"); done
    exec ./build.sh "${names[@]}"
  fi
  [[ $rebuild == 0 ]] || ./build.sh || exit 1
  set -- "${args[@]}"
fi
exec ${HSM_COMPOSE:-docker compose} "${envs[@]}" "${files[@]}" "$@"
