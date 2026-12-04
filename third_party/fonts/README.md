# 字型授權

管理後台用到的字型都以 SIL Open Font License 1.1 授權。授權全文放在這裡，跟著原始碼一起散布；哪個字型用在哪裡列在根目錄的 `NOTICE`。

| 檔案 | 字型 | 來源 |
|---|---|---|
| `OFL-Inter.txt` | Inter | `@fontsource-variable/inter` 套件附的 `LICENSE` |
| `OFL-Noto-Sans-TC.txt` | Noto Sans TC | 上游 google/fonts 的 `ofl/notosanstc/OFL.txt`。`@fontsource-variable/noto-sans-tc` 附的 `LICENSE` 開頭是通用字樣，不是這個字型的著作權行 |
| `OFL-Outfit.txt` | Outfit | `@fontsource-variable/outfit` 套件附的 `LICENSE` |

字型檔本身不在 repo 裡，建置時由 npm 套件打包進產物。照 `frontend/Dockerfile` 建的映像檔已經把這個資料夾與 `NOTICE` 放在 `/licenses/`；只散布建置產物（`dist/`）時，請連同這個資料夾與 `NOTICE` 一起提供。
