#!/usr/bin/env bash
# 從原始碼建映像檔：後端、後台頁面、migration（call-log-maintenance 用後端的映像檔，不另外建）。
#   deploy/build.sh                    三個都建
#   deploy/build.sh backend frontend   只建列出的
# 用 HSM_CLI（docker 或 podman）建，標籤是 ${HSM_IMAGE_PREFIX}/<名稱>:${HSM_VERSION}，跟 compose.yaml 用的一樣。
# 設定先看環境變數，沒有再讀 HSM_ENV_FILE（預設 deploy/.env；本機的 compose.sh 指到狀態資料夾的 env）；
# HSM_SRC 是 repo 的絕對路徑（deploy/ 用符號連結接到別處時一定要填）。
# Docker 也可以疊 compose.build.yaml 用 docker compose up --build 建；Podman 一律用這支：
# docker-compose 透過 Podman 的 API 建置時用不到 BuildKit，後端與後台頁面的 --build-context 建不起來。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ENV_FILE="${HSM_ENV_FILE:-$HERE/.env}"
conf() { local v="${!1:-}"; [[ -n "$v" || ! -f "$ENV_FILE" ]] || v="$(sed -n "s/^$1=//p" "$ENV_FILE" | tail -n 1)"; v="${v%\"}"; printf '%s' "${v#\"}"; }
CLI="$(conf HSM_CLI)"; CLI="${CLI:-docker}"
PREFIX="$(conf HSM_IMAGE_PREFIX)"; PREFIX="${PREFIX:-localhost/hsm-signing}"
VERSION="$(conf HSM_VERSION)"
[[ -n "$VERSION" ]] || { echo "設定 HSM_VERSION（映像檔標籤，例如 git commit）" >&2; exit 1; }
SRC="$(conf HSM_SRC)"; SRC="${SRC:-$HERE/..}"

build() {
  case "$1" in
    # repo 這個具名的建置範圍只用來帶入根目錄的授權檔
    backend|frontend) "$CLI" build --build-context repo="$SRC" -t "$PREFIX/$1:$VERSION" "$SRC/$1" ;;
    migrate) "$CLI" build -f "$SRC/deploy/migrate/Dockerfile" -t "$PREFIX/migrate:$VERSION" "$SRC" ;;
    *) echo "不認得的映像檔：$1（只有 backend、frontend、migrate）" >&2; exit 1 ;;
  esac
}
(( $# )) || set -- backend frontend migrate
for name in "$@"; do
  echo "== $PREFIX/$name:$VERSION（$CLI）"
  build "$name"
done
