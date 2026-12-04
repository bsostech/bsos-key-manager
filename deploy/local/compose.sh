#!/usr/bin/env bash
# 本機用：帶上 setup.sh 產生的設定，兩種連法都開，映像檔從原始碼建。用法同 docker compose，例如 deploy/local/compose.sh up -d postgres
# HSM_LOCAL_SOFTHSM=1 時再疊上 compose.softhsm.yaml，後端接 SoftHSM2（先跑 deploy/local/softhsm.sh）
cd "$(dirname "$0")/.."
args=(--env-file local/.state/env -f compose.yaml -f compose.domain.yaml -f compose.build.yaml)
if [[ "${HSM_LOCAL_SOFTHSM:-}" == 1 ]]; then
  [[ -f local/.state/softhsm.env ]] || { echo "先跑 deploy/local/softhsm.sh" >&2; exit 1; }
  args=(--env-file local/.state/env --env-file local/.state/softhsm.env -f compose.yaml -f compose.domain.yaml -f compose.build.yaml -f local/compose.softhsm.yaml)
fi
exec ${HSM_COMPOSE:-docker compose} "${args[@]}" "$@"
