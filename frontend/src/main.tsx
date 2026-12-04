import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
import { Toaster } from '@/components/ui/sonner'
// 字型檔打包進產物，不連外網（正式環境可能連不到 Google Fonts）
import '@fontsource-variable/inter'
import '@fontsource-variable/noto-sans-tc'
import './index.css'
// 品牌色票放在 index.css 之後載入，覆寫同名變數
import '@brand/theme.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
    <Toaster position="top-center" />
  </StrictMode>,
)
