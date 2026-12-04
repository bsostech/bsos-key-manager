import type { SystemHealth, SystemHealthItem } from '@/api/shared'
import { fmtDate, fmtDateTime } from './format'

/**
 * 後台頁首的系統檢查提示列：每一行一個非正常的項目，mock 與 prod 共用同一份文案。
 * 說明的組法與後端 SystemHealth.detail 相同（通知信的「說明」）。全部正常回空陣列，不顯示提示列。
 */
export function systemHealthLines(h: SystemHealth): { tone: 'warning' | 'critical'; text: string }[] {
  if (h.status === 'unreadable') return [{ tone: 'warning', text: '無法讀取系統檢查結果' }]
  const lines: { tone: 'warning' | 'critical'; text: string }[] = []
  if (h.status === 'stale') {
    lines.push({ tone: 'critical', text: `系統檢查已超過 2 天沒有執行（最近一次：${fmtDateTime(h.checkedAt).slice(0, 16)}）` })
  }
  for (const item of h.items) {
    if (item.level === 'ok') continue
    lines.push({ tone: item.level, text: `系統檢查：${item.name}${detail(item)}（${item.level === 'critical' ? '嚴重' : '警告'}）` })
  }
  return lines
}

const STATUS_LABEL = { ok: '正常', warning: '警告', critical: '嚴重', stale: '逾時', unreadable: '無法讀取' }

/** 頁首右上角的常駐標示：等級與檢查時間，平常也看得到；點開列出每一項。 */
export function systemHealthSummary(h: SystemHealth): { tone: 'ok' | 'warning' | 'critical'; label: string; text: string } {
  const tone = h.status === 'stale' ? 'critical' : h.status === 'unreadable' ? 'warning' : h.status
  const label = STATUS_LABEL[h.status]
  const at = h.checkedAt ? `・${fmtDateTime(h.checkedAt).slice(5, 16)}` : ''
  return { tone, label, text: `系統檢查：${label}${at}` }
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
