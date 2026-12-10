#!/usr/bin/env bash
# 本機用：讓後端接上 SoftHSM2（軟體的 PKCS#11），簽名、新增客戶、變更地址不再回 503。先跑 setup.sh。
# 做三件事，每一件都可以重跑：從原始碼建後端映像檔再疊上 SoftHSM（有快取就很快）、產生 PIN、第一次時建 token。
# 之後用 HSM_LOCAL_SOFTHSM=1 deploy/local/compose.sh ... 起服務；刪掉 .state/data/softhsm 就是清空 HSM。
# 改了後端的程式，再跑一次這支就會重建。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
STATE="${HSM_LOCAL_STATE:-$HERE/.state}"
[[ "$STATE" == /* ]] || STATE="$PWD/$STATE"
export HSM_LOCAL_STATE="$STATE"
SECRETS="$STATE/config/secrets"
TOKENS="$STATE/data/softhsm"
LABEL=local
[[ -f "$STATE/env" ]] || { echo "先跑 deploy/local/setup.sh" >&2; exit 1; }
# 映像檔標籤：環境變數優先（跟 docker compose 一樣），沒有就用 .state/env 的
VERSION="${HSM_VERSION:-$(sed -n 's/^HSM_VERSION=//p' "$STATE/env")}"
PREFIX="${HSM_IMAGE_PREFIX:-localhost/hsm-signing}"
# 普通的後端映像檔照 compose.build.yaml 從原始碼建（不帶開關，所以不會疊上 compose.softhsm.yaml）
HSM_LOCAL_SOFTHSM= HSM_VERSION="$VERSION" "$HERE/compose.sh" build backend
IMAGE="$PREFIX/backend-softhsm:$VERSION"
"${HSM_CLI:-docker}" build -q --build-arg HSM_IMAGE_PREFIX="$PREFIX" --build-arg HSM_VERSION="$VERSION" -t "$IMAGE" "$HERE/softhsm" >/dev/null

secret() { [[ -f "$SECRETS/$1" ]] || { printf '%s' "$2" > "$SECRETS/$1"; chmod 644 "$SECRETS/$1"; }; }
secret CUSTODY_HSM_PIN "$(openssl rand -hex 16)"
secret SOFTHSM_SO_PIN "$(openssl rand -hex 16)"
# 容器以 uid 10001 執行，token 資料夾要讓它寫得進去
mkdir -p "$TOKENS"
chmod 777 "$TOKENS"

util() { "${HSM_CLI:-docker}" run --rm --user 10001:10001 -v "$TOKENS:/opt/softhsm/tokens:z" --entrypoint softhsm2-util "$IMAGE" "$@"; }
slot() { util --show-slots | awk -v l="$LABEL" '/^Slot [0-9]+/ { s = $2 } $1 == "Label:" && $2 == l { print s; exit }'; }
s="$(slot)"
if [[ -z "$s" ]]; then
  util --init-token --free --label "$LABEL" --pin "$(cat "$SECRETS/CUSTODY_HSM_PIN")" --so-pin "$(cat "$SECRETS/SOFTHSM_SO_PIN")" >/dev/null
  s="$(slot)"
  echo "已建立 SoftHSM token（slot ${s}）"
else
  echo "SoftHSM token 已經有了（slot ${s}）"
fi
[[ -n "$s" ]] || { echo "建 token 後找不到 slot" >&2; exit 1; }
# SoftHSM 的 slot 編號在建 token 時決定，之後不變；compose.sh 開了 HSM_LOCAL_SOFTHSM=1 時讀這個檔
printf 'HSM_SOFTHSM_SLOT=%s\n' "$s" > "$STATE/softhsm.env"
