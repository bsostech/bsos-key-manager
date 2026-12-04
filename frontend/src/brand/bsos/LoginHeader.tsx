import '@fontsource-variable/outfit'
import brand from './brand.json'
import logoUrl from './logo-full.svg'

/**
 * 登入頁抬頭：標誌高 40px、Outfit 16px、#1e293b。
 * 副標（brand.json 的 tagline）暫不顯示；標題文字保留給螢幕閱讀器。
 */
export function LoginHeader() {
  return (
    <div className="flex items-end justify-center gap-3">
      <h1 className="sr-only">{brand.consoleTitle}</h1>
      <img src={logoUrl} alt="BSOS" className="h-10 w-auto" width={150} height={40} />
      {/* 圖檔的 BSOS 字母底線在整張圖高度約 79% 處，字往上抬一點對齊字母、不是圖框 */}
      <span aria-hidden="true" className="mb-[5px] font-['Outfit_Variable','Noto_Sans_TC',ui-sans-serif,system-ui,sans-serif] text-base leading-none tracking-[-0.012em] whitespace-nowrap text-[#1e293b]">
        Key Manager
      </span>
    </div>
  )
}
