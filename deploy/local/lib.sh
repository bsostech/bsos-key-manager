# shellcheck shell=bash
# deploy/local/ 的腳本共用：由各腳本在設好 HERE（這個資料夾）之後 source。
# 狀態資料夾：HSM_LOCAL_STATE，預設 deploy/local/.state；相對路徑照執行的位置換成絕對路徑，
# 匯出給這支腳本再叫的其他腳本（例如 verify.sh 叫 compose.sh）用同一個資料夾
STATE="${HSM_LOCAL_STATE:-$HERE/.state}"
[[ "$STATE" == /* ]] || STATE="$PWD/$STATE"
export HSM_LOCAL_STATE="$STATE"

# env_value <檔案> <名稱>：env 檔裡這個設定的值（同名的取最後一個）；檔案不在或沒有這個設定就是空字串
env_value() { [[ ! -f "$1" ]] || sed -n "s/^$2=//p" "$1" | tail -n 1; }
