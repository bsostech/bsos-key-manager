# 從上游取來的授權全文

有些套件的發布檔（jar、npm 套件）裡沒有附授權檔。這裡放的是從各套件的上游原始碼取來的原文，`tools/notices/notices.py` 產生 `NOTICES-*.txt` 時會併進去。`shadcn-LICENSE.txt` 例外：shadcn/ui 的程式是複製進 repo 的，不是相依套件，不經過那支腳本，由前端的映像檔直接帶著。

| 檔案 | 套件 | 來源 |
|---|---|---|
| `logback-LICENSE.txt` | `ch.qos.logback:logback-classic`、`logback-core` | qos-ch/logback 的 `LICENSE.txt`（tag `v_1.5.38`）。雙授權：EPL-2.0 或 LGPL-2.1，由使用者擇一 |
| `EPL-2.0.txt` | 同上 | Eclipse Public License 2.0 全文（SPDX license-list-data 的 `text/EPL-2.0.txt`） |
| `LGPL-2.1.txt` | 同上 | GNU Lesser General Public License 2.1 全文（SPDX license-list-data 的 `text/LGPL-2.1-only.txt`） |
| `mssql-jdbc-LICENSE.txt` | `com.microsoft.sqlserver:mssql-jdbc` | microsoft/mssql-jdbc 的 `LICENSE`（tag `v13.4.0`）。上游這個檔沒有著作權行，照原樣收錄，沒有另外補 |
| `shadcn-LICENSE.txt` | `frontend/src/components/ui/`、`frontend/src/shadcn-tailwind.css`（取自 shadcn/ui） | shadcn-ui/ui 的 `LICENSE.md`，與 `frontend/src/shadcn-tailwind.css` 開頭的條文相同 |
| `react-remove-scroll-bar-LICENSE.txt` | `react-remove-scroll-bar` | theKashey/react-remove-scroll-bar 的 `LICENSE`（`master`） |

套件升版時回上游確認授權沒變，更新這裡的檔案，再重跑 `python3 tools/notices/notices.py`。
