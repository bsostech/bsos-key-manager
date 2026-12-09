#!/usr/bin/env bash
# 版本號只寫在根目錄的 VERSION，其他地方跟著它。這支檢查每一處都對得上，CI 會跑；發版改版本號之後也在本機跑一次。
#   tools/check-version.sh
set -euo pipefail

cd "$(dirname "$0")/.."
VERSION="$(head -n 1 VERSION)"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$ ]] || { echo "VERSION 的內容不是版本號：'$VERSION'（要像 1.2.3 或 1.2.3-rc.1）" >&2; exit 2; }

failed=0
# expect_lines <檔案> <幾處> <說明> <grep 參數…>：檔案裡符合的行數要正好是這麼多。
# 比的都是整行或連同前一行的名稱，免得別的套件剛好同一個版本號、或 0.0.10 被當成 0.0.1。
expect_lines() {
  local file="$1" want="$2" what="$3" found
  shift 3
  found="$(grep -c "$@" "$file" 2>/dev/null || true)"
  if [ "${found:-0}" -ne "$want" ]; then
    echo "${file}：$what 應該是 ${VERSION}" >&2
    failed=1
  fi
}
# own_version_after <檔案> <幾處> <說明> <名稱那一行> <版本那一行>：名稱的下一行要是自己的版本
own_version_after() {
  local file="$1" want="$2" what="$3" name_line="$4" found
  found="$(grep -A1 -F -- "$name_line" "$file" 2>/dev/null | grep -cF -- "$5" || true)"
  if [ "${found:-0}" -ne "$want" ]; then
    echo "${file}：$what 應該是 ${VERSION}" >&2
    failed=1
  fi
}

JSON_VERSION="\"version\": \"$VERSION\","
for dir in frontend tools/example-client; do
  name="$(sed -n 's/^  "name": "\(.*\)",$/\1/p' "$dir/package.json")"
  expect_lines "$dir/package.json" 1 "version" -xF -- "  $JSON_VERSION"
  own_version_after "$dir/package-lock.json" 2 "自己的版本（改完 package.json 在那個資料夾跑 npm install --package-lock-only）" "\"name\": \"$name\"," "$JSON_VERSION"
done
own_version_after backend/pom.xml 1 "專案的 <version>" "<artifactId>hsm-signing-backend</artifactId>" "<version>$VERSION</version>"
expect_lines docs/openapi.yaml 1 "info.version" -xF -- "  version: $VERSION"
# 下面兩項比對的是文件裡的原文，改了措辭或欄位順序要一起改這裡
expect_lines docs/openapi.yaml 1 "/ping 回應範例的 version" -F -- "description: 本服務的版本, example: $VERSION }"
DOC=frontend/public/docs/institution-api.html
expect_lines "$DOC" 1 "側欄的版本" -F -- "機構 API 文件 v$VERSION<"
expect_lines "$DOC" 1 "頁首的版本" -F -- "<b>v$VERSION</b>"
expect_lines "$DOC" 2 "/v1/ping 範例回應的 version" -F -- "\"version\": \"$VERSION\", \"keyStore\""
# 版本紀錄每一版一列，最新的那一列要是現在這一版
expect_lines "$DOC" 1 "版本紀錄裡這一版的那一列" -F -- "<td>v$VERSION</td>"

[ "$failed" -eq 0 ] && echo "version：每一處都是 ${VERSION}"
exit "$failed"
