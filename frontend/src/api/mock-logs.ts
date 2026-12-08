import { toast } from 'sonner'
import { fmtDateTime, tpeDayEnd, tpeDayStart } from '@/lib/format'
import { logExport } from '@/mock/admin-api'
import { getState } from '@/mock/store'
import { KEYWORD_RANGE_DAYS, LOG_COUNT_CAP, isRequestId } from './shared'
import type { AdminLog, CallLog, MailDelivery } from '@/mock/types'
import type { AdminLogFilters, CallLogFilters, LogsApi, MailDeliveryFilters } from './logs'

// 以 = + - @ 或 Tab／換行開頭的值前面加單引號，避免試算表把客戶送來的字串當公式執行。
const esc = (v: unknown) => { const t = String(v ?? ''); return `"${(/^[=+\-@\t\r]/.test(t) ? `'${t}` : t).replace(/"/g, '""')}"` }

function save(filename: string, header: string[], lines: string[]) {
  const blob = new Blob([`﻿${header.join(',')}\n${lines.join('\n')}`], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  URL.revokeObjectURL(url)
}

/** 與後端相同：關鍵字（不是完整請求編號）要指定客戶，或日期區間在 31 天內。 */
function checkKeywordRange(f: CallLogFilters) {
  if (!f.keyword.trim() || isRequestId(f.keyword) || f.institutionId) return
  const to = f.to ? new Date(tpeDayEnd(f.to)).getTime() : Date.now()
  if (!f.from || to - new Date(tpeDayStart(f.from)).getTime() > KEYWORD_RANGE_DAYS * 86_400_000) {
    throw new Error(`用關鍵字搜尋時，請把日期範圍縮小到 ${KEYWORD_RANGE_DAYS} 天內，或指定一家客戶。`)
  }
}

/**
 * CSV 的簽名紀錄編號：mock 的簽名紀錄不記請求編號，從簽出那次的回應取；冪等重送（replayed）留空，與後端相同。
 * 被 HSM 拒絕的呼叫在 mock 也留空（後端有值）。
 */
function signRequestId(l: CallLog): string {
  if (!l.ok || l.endpoint !== 'POST /v1/sign') return ''
  const r = l.response as { id?: unknown; replayed?: unknown } | null | undefined
  return r && typeof r.id === 'string' && r.replayed !== true ? r.id : ''
}

function callRows(f: CallLogFilters): CallLog[] {
  checkKeywordRange(f)
  const kw = f.keyword.trim().toLowerCase()
  const exactId = isRequestId(f.keyword)
  const from = f.from ? tpeDayStart(f.from) : ''
  const to = f.to ? tpeDayEnd(f.to) : ''
  return getState().callLogs.filter((l) =>
    (!f.institutionId || l.institutionId === f.institutionId)
    && (!f.endpoint || l.endpoint === f.endpoint)
    && (!f.errorCode || l.errorCode === f.errorCode)
    && (!f.result || (f.result === 'ok') === l.ok)
    && (!from || l.at >= from)
    && (!to || l.at <= to)
    && (!kw || (exactId ? l.id.toLowerCase() === kw
      : l.id.toLowerCase().includes(kw) || (l.reference ?? '').toLowerCase().includes(kw) || l.summary.toLowerCase().includes(kw) || (l.errorCode ?? '').toLowerCase().includes(kw) || l.ip.includes(kw))),
  )
}

function adminRows(f: AdminLogFilters): AdminLog[] {
  const kw = f.keyword.trim().toLowerCase()
  const from = f.from ? tpeDayStart(f.from) : ''
  const to = f.to ? tpeDayEnd(f.to) : ''
  return getState().adminLogs.filter((l) =>
    (!f.institutionId || l.targetId === f.institutionId)
    && (!f.action || l.action === f.action)
    && (!from || l.at >= from)
    && (!to || l.at <= to)
    && (!kw || (l.targetName ?? '').toLowerCase().includes(kw) || l.detail.toLowerCase().includes(kw) || l.admin.toLowerCase().includes(kw)),
  )
}

/** 與後端相同：日期是產生時間的台北日期，sending 算在 pending。 */
function deliveryRows(f: MailDeliveryFilters): MailDelivery[] {
  const from = f.from ? tpeDayStart(f.from) : ''
  const to = f.to ? tpeDayEnd(f.to) : ''
  return getState().mailDeliveries.filter((d) =>
    (!f.type || d.type === f.type)
    && (!f.status || (f.status === 'pending' ? d.status === 'pending' || d.status === 'sending' : d.status === f.status))
    && (!from || d.createdAt >= from)
    && (!to || d.createdAt <= to),
  )
}

export const mockLogs: LogsApi = {
  queryMailDeliveries: async (f, page, pageSize) => {
    const rows = deliveryRows(f)
    return { rows: rows.slice((page - 1) * pageSize, page * pageSize), total: rows.length }
  },
  exportMailDeliveries: async (session, f) => {
    const rows = deliveryRows(f)
    const names = Object.fromEntries(getState().institutions.map((t) => [t.id, t.name]))
    const label = { pending: '等待寄出', sending: '寄送中', sent: '已寄出', failed: '失敗' }
    save(`mail-deliveries-${f.from || 'all'}-${f.to || 'all'}.csv`,
      ['產生時間', '信件', '客戶', '主旨', '收件人', '狀態', '嘗試次數', '寄出時間', '失敗時間', '下次嘗試', '最後錯誤'],
      rows.map((d) => [fmtDateTime(d.createdAt), d.typeName, d.institutionId ? names[d.institutionId] ?? d.institutionId : '', d.subject, d.email, label[d.status], d.attempts,
        d.sentAt ? fmtDateTime(d.sentAt) : '', d.failedAt ? fmtDateTime(d.failedAt) : '', d.nextAttemptAt ? fmtDateTime(d.nextAttemptAt) : '', d.lastError ?? ''].map(esc).join(',')))
    const typeName = getState().mailNotifications.find((m) => m.id === f.type)?.name
    const state = f.status ? label[f.status as keyof typeof label] : '全部狀態'
    const scope = [f.from || f.to ? `${f.from || '…'}～${f.to || '…'}` : '全部期間', typeName ?? '全部信件', state].join('，')
    logExport(session, '匯出通知信寄送紀錄', `${scope}，共 ${rows.length} 筆，CSV`)
    toast.success(`已匯出 ${rows.length} 筆`)
  },
  queryCallLogs: async (f, page, pageSize) => {
    const rows = callRows(f)
    return { rows: rows.slice((page - 1) * pageSize, page * pageSize), total: Math.min(rows.length, LOG_COUNT_CAP), more: rows.length > LOG_COUNT_CAP }
  },
  loadCallLog: async (log) => log,
  queryAdminLogs: async (f, page, pageSize) => {
    const rows = adminRows(f)
    return { rows: rows.slice((page - 1) * pageSize, page * pageSize), total: Math.min(rows.length, LOG_COUNT_CAP), more: rows.length > LOG_COUNT_CAP }
  },
  // mock 沒有後端，用示範資料裡出現過的錯誤碼
  errorCodes: async () => [...new Set(getState().callLogs.flatMap((l) => (l.errorCode ? [l.errorCode] : [])))].sort(),
  exportCallLogs: async (session, f) => {
    let rows: CallLog[]
    try {
      rows = callRows(f)
    } catch (e) {
      toast.error(e instanceof Error ? e.message : '匯出失敗')
      return
    }
    const names = Object.fromEntries(getState().institutions.map((t) => [t.id, t.name]))
    save(`call-logs-${f.from || 'all'}-${f.to || 'all'}.csv`,
      ['時間', '客戶', 'API', '說明', '結果', 'HTTP 狀態', '錯誤碼', '耗時(ms)', '來源 IP', '請求編號', '簽名紀錄編號', '客戶單號'],
      rows.map((l) => [fmtDateTime(l.at), l.institutionId ? names[l.institutionId] ?? l.institutionId : '（未識別）', l.endpoint, l.summary, l.ok ? '成功' : '失敗', l.status, l.errorCode ?? '', l.latencyMs, l.ip, l.id, signRequestId(l), l.reference ?? ''].map(esc).join(',')))
    const scope = [f.from || f.to ? `${f.from || '…'}～${f.to || '…'}` : '全部期間', f.institutionId ? names[f.institutionId] : '全部客戶', f.endpoint || '全部 API'].join('，')
    logExport(session, '匯出呼叫紀錄', `${scope}，共 ${rows.length} 筆，CSV`)
    toast.success(`已匯出 ${rows.length} 筆`)
  },
  exportAdminLogs: async (session, f) => {
    const rows = adminRows(f)
    save(`admin-logs-${f.from || 'all'}-${f.to || 'all'}.csv`,
      ['序號', '時間', '管理員', '操作', '對象', '說明', '來源 IP', '結果'],
      rows.map((l) => [l.seq, fmtDateTime(l.at), l.admin, l.action, l.targetName ?? '', l.detail, l.ip, l.result === 'ok' ? '成功' : '失敗'].map(esc).join(',')))
    const institutionName = getState().institutions.find((i) => i.id === f.institutionId)?.name
    const scope = [f.from || f.to ? `${f.from || '…'}～${f.to || '…'}` : '全部期間', institutionName ?? '全部客戶', f.action || '全部操作'].join('，')
    logExport(session, '匯出操作紀錄', `${scope}，共 ${rows.length} 筆，CSV`)
    toast.success(`已匯出 ${rows.length} 筆`)
  },
}

