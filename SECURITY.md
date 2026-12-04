# Reporting security vulnerabilities

[English](#reporting-security-vulnerabilities) | [中文](#回報資安漏洞)

If you find a security vulnerability in BSOS Key Manager, report it privately. **Do not open a public issue, pull request or discussion.** This service holds signing keys, and a vulnerability made public before it is fixed puts every existing deployment at risk.

## How to report

Email contact@bsos.co with `[security]` at the start of the subject.

Include as much as you can:

- The affected part (backend, gateway configuration, admin console, deployment scripts) and the version or commit.
- How to reproduce it: steps, requests, configuration, or proof-of-concept code.
- What an attacker can do, and what access or conditions they need first.
- A suggested fix, if you have one.

Do not send real keys, API keys, activation codes, passwords or customer data. Use data from a test environment for any demonstration.

## After you report

- We confirm receipt within 3 business days.
- Within 10 business days we give an initial assessment: whether it is a vulnerability and how severe it is.
- While we work on a fix we keep you updated and agree a disclosure date with you. We aim to release a fix and an advisory within 90 days of your report.
- The advisory credits you, unless you prefer not to be named.

## Supported versions

Fixes go only to the latest release. Until the first release, they go to `main`. Please check that the problem still exists there before reporting.

## Scope

This policy covers the code in this repository. The following are not vulnerabilities in this project:

- Vulnerabilities in third-party software such as the HSM, the database or nginx. Report those to their vendors or projects.
- Demo mode (the output of `npm run dev` and `npm run build:demo`) keeps data and secrets in the browser. It exists to show the screens and is not meant for production. The build that talks to the backend (`npm run build`) contains no demo-mode code.
- Problems in an operator's own environment, such as a firewall not set up as `deploy/README.md` describes, or secret files with permissions that are too loose. If a default or the documentation makes such a mistake easy, we still want to hear about it.

---

# 回報資安漏洞

發現 BSOS Key Manager 的資安漏洞時，請私下回報，**不要開公開的 issue、pull request 或討論**。這個服務保管的是簽名金鑰，漏洞在修好之前公開，會讓已經部署的人直接暴露在風險裡。

## 怎麼回報

寄信到 contact@bsos.co，主旨開頭加上 `[security]`。

信裡盡量寫：

- 受影響的部分（後端、閘道設定、管理後台、部署腳本）與版本或 commit。
- 怎麼重現：步驟、請求內容、設定，或概念驗證的程式。
- 攻擊者能做到什麼、需要先有什麼權限或條件。
- 你建議的修法（有的話）。

請不要附上真實的金鑰、API Key、啟用碼、密碼或客戶資料；要示範就用測試環境的資料。

## 回報之後

- 3 個工作天內回信確認收到。
- 10 個工作天內給初步判斷：算不算漏洞、有多嚴重。
- 修正期間持續告訴你進度，並跟你約定公開的日期。目標是收到回報後 90 天內發布修正與公告。
- 公告裡會致謝，除非你不希望具名。

## 支援的版本

只修最新的發布版本；第一個版本發布之前修 `main`。回報前請先確認問題在那裡還存在。

## 範圍

這份政策涵蓋這個 repo 裡的程式。下面這些不算這個專案的漏洞：

- HSM、資料庫、nginx 等第三方軟體本身的漏洞，請回報給各自的廠商或專案。
- 示範模式（`npm run dev`、`npm run build:demo` 的產物）把資料與祕密存在瀏覽器，那是給人看畫面用的，不是正式環境。接後端的產物（`npm run build`）不含示範模式的程式。
- 營運單位自己的環境設定問題，例如防火牆沒照 `deploy/README.md` 開、祕密檔權限放太寬。但預設值或文件寫得容易讓人設錯的，歡迎告訴我們。
