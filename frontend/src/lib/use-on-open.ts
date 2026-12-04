import { useEffect, useEffectEvent } from 'react'

/**
 * 彈窗每次打開時執行一次 reset，從當下的資料帶入欄位；開著的時候資料再換新（自動重抓）不再執行，
 * 正在輸入的內容不會被蓋掉。reset 讀到的是打開那一刻最新的 props 與 state。
 */
export function useOnOpen(open: boolean, reset: () => void): void {
  const onOpen = useEffectEvent(reset)
  useEffect(() => { if (open) onOpen() }, [open])
}
