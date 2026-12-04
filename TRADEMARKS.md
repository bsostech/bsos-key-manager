# Trademarks

[English](#trademarks) | [中文](#商標)

The code in this repository is licensed under the [Apache License 2.0](LICENSE). The license covers the code, not the names and logos: section 6 of the license does not grant permission to use the trade names, trademarks, service marks or product names of the Licensor, except as required for reasonable and customary use in describing the origin of the Work and reproducing the content of the `NOTICE` file.

"BSOS", "BSOS Key Manager" and the BSOS logo (including the image files in `frontend/src/brand/bsos/` and `docs/assets/bsos-logo-*.svg`) are trademarks of BSOS.

## What you can do

- Use the names to refer to this project, for example "based on BSOS Key Manager" or "a fork of BSOS Key Manager".
- Run and distribute unmodified versions with the names and logos unchanged, and modify the code for your own use.
- Use the names in articles, talks and documents that describe this project accurately.

## What needs permission first

- Distributing modified versions, or offering a service based on this project, under the BSOS name or logo. To publish a fork or a modified build, create your own brand folder following `frontend/src/brand/bsos/` with your own name and logo (set `VITE_BRAND=<brand>` when building). Three places outside the brand folder also contain the name or its path and must be changed with it: the service name shown in authenticator apps (`TOTP_ISSUER` in the backend's `admin/Brand.java` and `MFA_ISSUER` in the frontend's `api/shared.ts`, which must match), and the `@brand/*` path in `frontend/tsconfig.json` and `tsconfig.app.json` (used for type checking).
- Any use that suggests BSOS endorses, sponsors or supports your product or service.
- Using the names or logo in your own product name, company name or domain name.

You do not need to remove the names where they appear in code, file names, command names or the `NOTICE` file; that is not using the trademarks to identify your product.

For permission or questions, email contact@bsos.co.

---

# 商標

這個 repo 的程式以 [Apache License 2.0](LICENSE) 授權。授權涵蓋的是程式，不包含名稱與標誌：依授權條款第 6 條，本授權不授予使用授權人的商號、商標、服務標章或產品名稱的權利，但為說明作品來源與重製 `NOTICE` 檔內容所需的合理、慣常使用不在此限。

「BSOS」「BSOS Key Manager」與 BSOS 的標誌（包含 `frontend/src/brand/bsos/` 裡的圖檔與 `docs/assets/bsos-logo-*.svg`）是 BSOS 的商標。

## 可以做的事

- 用名稱指稱這個專案，例如「以 BSOS Key Manager 為基礎」「BSOS Key Manager 的分支」。
- 執行與散布未修改的版本，名稱與標誌保持原樣；為自己的用途修改程式。
- 在如實介紹這個專案的文章、演講與文件裡使用名稱。

## 需要先取得同意的事

- 以 BSOS 的名稱或標誌散布修改過的版本，或提供以它為基礎的服務。要發布分支或修改過的建置，請照 `frontend/src/brand/bsos/` 另建一個品牌資料夾，換成自己的名稱與標誌（建置時設 `VITE_BRAND=<品牌>`）。品牌資料夾以外還有三處寫著名稱或路徑，要一起換：驗證器 App 顯示的服務名稱（後端 `admin/Brand.java` 的 `TOTP_ISSUER`、前端 `api/shared.ts` 的 `MFA_ISSUER`，兩邊要相同），以及 `frontend/tsconfig.json`、`tsconfig.app.json` 裡 `@brand/*` 的路徑（型別檢查用）。
- 讓人以為 BSOS 為你的產品或服務背書、贊助或提供支援的用法。
- 把名稱或標誌用在自己的產品名、公司名或網域名稱。

程式、檔名、指令名稱與 `NOTICE` 檔裡出現的名稱不必移除，那不是用商標來標示你的產品。

需要同意或有疑問，請寫信到 contact@bsos.co。
