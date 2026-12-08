import type { MailDeliveryHealth, SystemHealth, SystemHealthItem } from '@/api/shared'
import { fmtDate, fmtDateTime } from './format'

/**
 * 後台頁首的系統檢查提示列：每一行一個非正常的項目，mock 與 prod 共用同一份文案。
 * 說明的組法與後端 SystemHealth.detail 相同（通知信的「說明」）。全部正常回空陣列，不顯示提示列。
 */
export function systemHealthLines(h: SystemHealth): { tone: 'warning' | 'critical'; text: string }[] {
  const lines: { tone: 'warning' | 'critical'; text: string }[] = []
  if (h.status === 'stale') {
    lines.push({ tone: 'critical', text: h.checkedAt ? `系統檢查已超過 2 天沒有執行（最近一次：${fmtDateTime(h.checkedAt).slice(0, 16)}）` : '系統檢查未執行' })
  }
  for (const item of h.items) {
    if (item.level === 'ok') continue
    lines.push({ tone: item.level, text: `系統檢查：${item.name}${detail(item)}（${item.level === 'critical' ? '嚴重' : '警告'}）` })
  }
  return lines
}

/**
 * 頁首右上角的常駐標示，平常也看得到；點開列出每一項。text 是頁首的字，label 是點開後最上面那一行：
 * 有問題時寫幾項要處理（顏色看最嚴重的一項），不寫等級名稱。
 */
export function systemHealthSummary(h: SystemHealth): { tone: 'ok' | 'warning' | 'critical'; label: string; text: string } {
  const at = h.checkedAt ? `・${fmtDateTime(h.checkedAt).slice(5, 16)}` : ''
  if (h.status === 'stale') return h.checkedAt
    ? { tone: 'critical', label: '逾時', text: `系統檢查逾時${at}` }
    : { tone: 'critical', label: '未執行', text: '系統檢查未執行' }
  if (h.status === 'ok') return { tone: 'ok', label: '正常', text: `系統正常${at}` }
  const critical = h.items.filter((i) => i.level === 'critical').length
  const warning = h.items.filter((i) => i.level === 'warning').length
  const label = [critical && `${critical} 項嚴重`, warning && `${warning} 項警告`].filter(Boolean).join('、')
  return { tone: h.status, label, text: `${critical + warning} 項需要處理${at}` }
}

/** 點開後每一項的數值：到期日（剩餘天數）、用量、時間偏差或錯誤訊息。 */
export function systemHealthItemValue(item: SystemHealthItem): string {
  if (item.message) return item.message
  if (item.daysLeft != null && item.expiresAt) return `${fmtDate(item.expiresAt)}（${item.daysLeft < 0 ? '已到期' : `${item.daysLeft} 天`}）`
  if (item.usedPercent != null) return `${item.usedPercent}%`
  if (item.offsetSeconds != null) return `${item.offsetSeconds.toFixed(3)} 秒`
  return ''
}

/** 異常項目排前面：嚴重、警告、正常，同等級維持原順序。 */
export function systemHealthItemsBySeverity(items: SystemHealthItem[]): SystemHealthItem[] {
  const rank = { critical: 0, warning: 1, ok: 2 }
  return [...items].sort((a, b) => rank[a.level] - rank[b.level])
}

function detail(item: SystemHealthItem): string {
  if (item.message) return `：${item.message}`
  if (item.daysLeft != null && item.expiresAt) {
    const day = fmtDate(item.expiresAt)
    return item.daysLeft < 0 ? `已於 ${day} 到期` : `將於 ${day} 到期，剩 ${item.daysLeft} 天`
  }
  if (item.usedPercent != null) return `用量 ${item.usedPercent}%`
  if (item.offsetSeconds != null) return `時間偏差 ${Number(item.offsetSeconds.toFixed(3))} 秒`
  return ''
}

/**
 * 頁首提示列的通知信寄送那一行（跟系統檢查分開，連到「通知信寄送紀錄」）；正常或寄信功能關閉時回 null。
 * 等級與「卡著」（overdue）都由後端算，這裡只組文字：嚴重是有信超過 1 小時沒寄出，警告是超過 5 分鐘或 24 小時內有失敗。
 * preset 是「查看寄送紀錄」要預帶的狀態：有信卡著就看等待寄出，否則看失敗。
 */
export function mailDeliveryLine(m: MailDeliveryHealth | null | undefined): { tone: 'warning' | 'critical'; text: string; preset: 'pending' | 'failed' } | null {
  if (!m || m.level === 'ok') return null
  const parts: string[] = []
  if (m.overdue) {
    parts.push(`${m.pending} 封等待寄出，最舊的一封 ${fmtDateTime(m.oldestPendingAt).slice(0, 16)} 產生，已超過 ${m.level === 'critical' ? '1 小時' : '5 分鐘'}`)
  }
  if (m.failedLast24h > 0) parts.push(`最近 24 小時有 ${m.failedLast24h} 封寄送失敗`)
  if (!parts.length) parts.push('有信沒有順利寄出')
  return { tone: m.level, text: `通知信寄送：${parts.join('；')}（${m.level === 'critical' ? '嚴重' : '警告'}）`, preset: m.overdue ? 'pending' : 'failed' }
}
