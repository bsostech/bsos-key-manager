import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { defineConfig, loadEnv, type Plugin } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'

// 版本號從 package.json 讀，頁尾顯示用；不在原始碼寫死。
const { version } = JSON.parse(readFileSync(path.resolve(__dirname, 'package.json'), 'utf8')) as { version: string }

// prod 的建置產物不得含模擬後端與示範畫面（示範模式會拿到金鑰明文、能清空資料）：發現就讓建置失敗，不靠人記得 grep。
// store、endpoints、types 放在 src/mock/ 但兩邊共用，除外；通知信的預設內容（mail-defaults）在 prod 以後端為準，不得打包進去。
const SHARED_IN_MOCK = /\/src\/mock\/(store|endpoints|types)\.ts$/
const DEMO_TEXT = /重設示範資料|模擬客戶呼叫|示範環境/
function noDemoInProd(): Plugin {
  return {
    name: 'no-demo-in-prod',
    apply: (_, env) => env.mode === 'prod',
    generateBundle(_, bundle) {
      for (const chunk of Object.values(bundle)) {
        if (chunk.type !== 'chunk') continue
        const leaked = Object.keys(chunk.modules).filter((id) => (id.includes('/src/mock/') && !SHARED_IN_MOCK.test(id)) || id.includes('/src/components/demo/'))
        if (leaked.length || DEMO_TEXT.test(chunk.code)) this.error(`prod 產物含示範內容：${leaked.join('、') || '示範字樣'}`)
      }
    },
  }
}

// 後台頁面的 CSP：只在 prod 建置時加進 index.html（開發伺服器要內嵌腳本做熱更新，加了會壞）。
// meta 不支援 frame-ancestors，防嵌入由提供頁面的後端加 X-Frame-Options 與 CSP 標頭（backend 的 web/ConsolePages）。
// 樣式放行 inline：元件的 style 屬性（彈出層定位等）與通知元件（sonner）執行期插入的 <style> 都需要；腳本仍只准本站。字型放行 data:：建置時把小的字型檔內嵌成 data URL。
const CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; connect-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'"
function cspInProd(): Plugin {
  return {
    name: 'csp-in-prod',
    apply: (_, env) => env.command === 'build' && env.mode === 'prod',
    transformIndexHtml: () => [{ tag: 'meta', attrs: { 'http-equiv': 'Content-Security-Policy', content: CSP }, injectTo: 'head-prepend' }],
  }
}

// 品牌：名稱、標誌、品牌色與瀏覽器儲存名稱都放在 src/brand/<品牌>/，建置時才選：預設 bsos（BSOS Key Manager），
// VITE_BRAND=<品牌> 換成自己的品牌資料夾。程式裡沒有任何檔案隨品牌不同，改某個品牌資料夾不會影響另一個品牌的產物。
function resolveBrand(mode: string): string {
  const id = loadEnv(mode, __dirname, 'VITE_').VITE_BRAND || 'bsos'
  if (!existsSync(path.resolve(__dirname, 'src/brand', id, 'brand.json'))) throw new Error(`找不到品牌設定 src/brand/${id}/`)
  return id
}
// index.html 的標題與客戶 API 文件的品牌檔（docs/brand.css、docs/brand-logo.svg）依品牌帶入。
// 客戶 API 文件的名稱（側欄、頁首與分頁標題）用 brand.json 的 apiDocName，沒設就是「簽名服務」：文件放在 public/ 原樣複製，
// 開發時由這裡改寫後送出，建置完再改寫產物裡那一份；產物裡還留有 %BRAND_…% 佔位字就讓建置失敗。
const API_DOC = 'docs/institution-api.html'
function brandAssets(dir: string): Plugin {
  const { consoleTitle, apiDocName = '簽名服務' } = JSON.parse(readFileSync(path.join(dir, 'brand.json'), 'utf8')) as { consoleTitle: string; apiDocName?: string }
  const fillApiDoc = (html: string) => html.replaceAll('%BRAND_API_DOC_NAME%', apiDocName)
  const files: Record<string, { src: string; type: string }> = {
    'docs/brand.css': { src: 'api-doc.css', type: 'text/css' },
    'docs/brand-logo.svg': { src: 'api-doc-logo.svg', type: 'image/svg+xml' },
  }
  let builtApiDoc = ''
  return {
    name: 'brand-assets',
    configResolved(config) {
      if (config.command === 'build') builtApiDoc = path.resolve(config.root, config.build.outDir, API_DOC)
    },
    transformIndexHtml: (html) => html.replace('%BRAND_CONSOLE_TITLE%', consoleTitle),
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const key = (req.url ?? '').split('?')[0].replace(/^\/+/, '')
        if (key === API_DOC) {
          res.setHeader('Content-Type', 'text/html; charset=utf-8')
          res.end(fillApiDoc(readFileSync(path.resolve(server.config.publicDir, API_DOC), 'utf8')))
          return
        }
        const file = files[key]
        if (!file) return next()
        res.setHeader('Content-Type', file.type)
        res.end(readFileSync(path.join(dir, file.src)))
      })
    },
    generateBundle() {
      for (const [fileName, file] of Object.entries(files)) this.emitFile({ type: 'asset', fileName, source: readFileSync(path.join(dir, file.src)) })
    },
    writeBundle() {
      if (!builtApiDoc) return
      if (!existsSync(builtApiDoc)) throw new Error(`產物缺少客戶 API 文件 ${API_DOC}，無法帶入品牌名稱`)
      const html = fillApiDoc(readFileSync(builtApiDoc, 'utf8'))
      const left = html.match(/%BRAND_[A-Z_]+%/g)
      if (left) throw new Error(`客戶 API 文件還有沒換掉的佔位字：${[...new Set(left)].join('、')}`)
      writeFileSync(builtApiDoc, html)
    },
  }
}

// base './'：打包後可放在任意網址路徑下直接開 index.html。
// prod 模式開發時，後台 API 同源：把 /admin 代理到後端。changeOrigin 要維持 false：後端會比對 Origin 與 Host 是否相同，
// 換掉 Host 會被當成跨站請求擋下（403 CSRF_REJECTED）。
export default defineConfig(({ mode }) => {
  const backend = loadEnv(mode, __dirname, 'VITE_').VITE_BACKEND_URL ?? 'http://localhost:18080'
  const brandDir = path.resolve(__dirname, 'src/brand', resolveBrand(mode))
  return {
    base: './',
    plugins: [react(), tailwindcss(), noDemoInProd(), cspInProd(), brandAssets(brandDir)],
    resolve: {
      alias: { '@brand': brandDir, '@': path.resolve(__dirname, './src') },
    },
    define: {
      __APP_VERSION__: JSON.stringify(version),
    },
    server: {
      proxy: { '/admin': { target: backend, changeOrigin: false } },
    },
  }
})
