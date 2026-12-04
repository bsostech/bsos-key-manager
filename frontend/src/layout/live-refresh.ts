/**
 * 自動重抓：客戶從 API 那一側做的變更（啟用、自助凍結、輪替 API Key）不經過後台，畫面要自己重抓。
 * mock 的模擬客戶呼叫直接改同一份 store，畫面本來就即時，只有 prod 用（layout/Shell.tsx）。
 *
 * - 什麼時候送：切到客戶管理或郵件通知管理時立刻送；視窗拿回焦點或頁面重新顯示時，等事件停 100 毫秒後送一次，且只在頁面看得到時送；
 *   停在客戶管理且頁面看得到時，每 60 秒送一次；登入後由 refreshAll 載入一次；管理員操作之後不送。
 * - 什麼時候套用：整份重抓的出發序號不低於畫面的序號才套用；操作的回應一律套用，並把畫面的序號往前推（api/prod/freshness.ts）。
 * - 什麼時候放棄：同一頁籤送出更新的自動重抓時；管理員離開那一頁或登出時。沒有逾時。登入後的載入與管理員的操作不會被放棄。
 * - 算不算活動：除了每 60 秒的背景重抓以外都算；只有它帶 X-Custody-Background: 1。
 *
 * 失敗不提示：登入失效由 api/prod/http.ts 帶回登入頁，其他錯誤等下一個觸發。
 */
export interface Live {
  load: (opts: { signal: AbortSignal; background: boolean }) => Promise<void>
  /** 停在這一頁、頁面看得到時多久重抓一次；沒有就不定時重抓。 */
  pollMs?: number
}

/** 「頁面重新顯示」與「視窗拿回焦點」通常一起來，但不一定同一瞬間：最後一個事件之後這麼久沒有新的，才送一次。 */
export const SETTLE_MS = 100

/** 停在一個頁籤的期間：entered 是剛切過來（要立刻送）；回傳的函式在離開這一頁或登出時呼叫。 */
export function watch(live: Live, entered: boolean): () => void {
  let inFlight: AbortController | undefined
  let settle: number | undefined
  let poll: number | undefined
  const visible = () => document.visibilityState === 'visible'
  const refetch = (background = false) => {
    inFlight?.abort()
    inFlight = new AbortController()
    live.load({ signal: inFlight.signal, background }).catch(() => {})
  }
  const wake = () => {
    window.clearTimeout(settle)
    settle = window.setTimeout(() => { if (visible()) refetch() }, SETTLE_MS)
  }
  const repoll = () => {
    window.clearInterval(poll)
    poll = live.pollMs && visible() ? window.setInterval(() => refetch(true), live.pollMs) : undefined
  }
  const onVisibility = () => { repoll(); wake() }

  if (entered) refetch()
  repoll()
  document.addEventListener('visibilitychange', onVisibility)
  window.addEventListener('focus', wake)
  return () => {
    inFlight?.abort()
    window.clearTimeout(settle)
    window.clearInterval(poll)
    document.removeEventListener('visibilitychange', onVisibility)
    window.removeEventListener('focus', wake)
  }
}
