# shellcheck shell=bash
# install.sh、luna-install.sh 與 check-admin-cert.sh 共用（用 source 載入，die 由它們定義）：以 root 載入 .env 之前的檢查。
# 載入等於以 root 執行 .env 的內容，所以部署資料夾、.env 實際所在的資料夾與 .env 本身，擁有者都要是 root、群組與其他人不能寫：
# 只看 .env 不夠，能寫資料夾的人可以在檢查之後把它換掉。群組是誰不限，不能寫就好；再上層的資料夾不檢查。
# pki.sh 的 denv 是同一個檢查（在遠端跑，不能共用這個檔），要一起改。
# checked_env <.env 的路徑>：通過就印出實際路徑（載入這個路徑，不再經過符號連結），不通過就中止並印出修正的指令
checked_env() {
  local real p bad="" now=""
  [[ -f "$1" ]] || die "找不到 ${1}：先照 deploy/README.md「5. 填 .env」建好"
  real="$(readlink -f "$1")"
  for p in "$(readlink -f "$(dirname "$1")")" "$(dirname "$real")" "$real"; do
    [[ -z "$(find "$p" -maxdepth 0 -uid 0 ! -perm /022)" && "$bad" != *" \"$p\""* ]] || continue
    bad+=" \"$p\"" now+=" $(stat -c '%n（%U:%G %a）' "$p")"
  done
  [[ -z "$bad" ]] || die ".env 與它所在的資料夾，擁有者要是 root、群組與其他人不能寫，沒有載入。不符合的：${now}。先確認內容沒有被別人改過，再執行：sudo chown root${bad} && sudo chmod go-w${bad}"
  echo "$real"
}
