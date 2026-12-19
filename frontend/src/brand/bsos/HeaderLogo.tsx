import '@fontsource-variable/outfit'
import brand from './brand.json'
import logoUrl from './logo-full.svg'

/**
 * 後台頁首左上角的品牌：跟登入頁抬頭同一張標誌圖檔與 Outfit 的「Key Manager」，等比縮小（標誌高 32px、字 13px；手機寬度 28px、12px，右側選單才不會被擠出畫面）。
 * 名稱給螢幕閱讀器讀圖檔的 alt，旁邊的字不重複唸。
 */
export function HeaderLogo() {
  return (
    <span className="flex shrink-0 items-end gap-2">
      <img src={logoUrl} alt={brand.productName} className="h-7 w-auto md:h-8" width={120} height={32} />
      {/* 圖檔的 BSOS 字母底線在整張圖高度約 79% 處，字往上抬一點對齊字母、不是圖框 */}
      <span aria-hidden="true" className="mb-[3px] font-['Outfit_Variable','Noto_Sans_TC',ui-sans-serif,system-ui,sans-serif] text-[12px] leading-none tracking-[-0.012em] whitespace-nowrap text-[#1e293b] md:mb-[4px] md:text-[13px]">
        Key Manager
      </span>
    </span>
  )
}
