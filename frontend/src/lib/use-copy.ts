import { useState } from 'react'

/** 複製到剪貼簿，成功後 `copied` 亮 1.5 秒；剪貼簿不可用（非 HTTPS、被瀏覽器擋）時什麼都不做。 */
export function useCopy(): { copied: boolean; copy: (text: string) => void } {
  const [copied, setCopied] = useState(false)
  const copy = (text: string) => {
    navigator.clipboard?.writeText(text).then(
      () => {
        setCopied(true)
        window.setTimeout(() => setCopied(false), 1500)
      },
      () => {},
    )
  }
  return { copied, copy }
}
