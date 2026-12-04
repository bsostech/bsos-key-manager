import { useState, type FocusEvent } from 'react'
import { useOnOpen } from './use-on-open'

/**
 * 表單的錯誤什麼時候可以顯示。錯誤訊息不存，每次都從目前的值算；這裡只記哪些欄位「可以顯示錯誤」：
 * 離開過的欄位，或按過送出之後的全部欄位。之後值一改對，錯誤就跟著消失。彈窗每次打開時歸零。
 * 回到一個沒有錯誤的欄位重新打字時不算離開過：打到一半不提示，等再離開時才看（送出之後例外，全部欄位一直顯示）。
 */
export interface Reveal<K extends string> {
  shown(field: K): boolean
  /** 給欄位的 onBlur */
  leave(field: K): (event: FocusEvent) => void
  /** 給欄位的 onFocus；problem 是這個欄位目前的錯誤（沒有就 undefined） */
  enter(field: K, problem: string | undefined): () => void
  /** 送出時呼叫：全部欄位都顯示 */
  all(): void
}

export function useReveal<K extends string>(open: boolean): Reveal<K> {
  const [revealed, setRevealed] = useState<ReadonlySet<K> | 'all'>(() => new Set())
  useOnOpen(open, () => setRevealed(new Set()))
  return {
    shown: (field) => revealed === 'all' || revealed.has(field),
    leave: (field) => (event) => {
      // 彈窗關閉中（淡出時焦點被移走）不算離開；切到別的視窗、分頁或開發者工具時整頁失去焦點，也不算
      if (!open || !document.hasFocus() || event.target === document.activeElement) return
      setRevealed((r) => (r === 'all' || r.has(field) ? r : new Set(r).add(field)))
    },
    enter: (field, problem) => () => {
      if (problem) return
      setRevealed((r) => {
        if (r === 'all' || !r.has(field)) return r
        const next = new Set(r)
        next.delete(field)
        return next
      })
    },
    all: () => setRevealed('all'),
  }
}

/** 送出沒過時，把焦點移到 root 裡第一個標示錯誤（aria-invalid）的欄位；等這次的錯誤畫上去之後再找。 */
export function focusFirstInvalid(root: HTMLElement | null): void {
  requestAnimationFrame(() => root?.querySelector<HTMLElement>('[aria-invalid="true"]')?.focus())
}
