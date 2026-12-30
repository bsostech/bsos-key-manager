/**
 * prod：呼叫紀錄與操作紀錄交給後端查詢與匯出（GET /admin/call-logs、/admin/admin-logs 與 POST …/export）。
 * CSV 由後端組（含公式防護），匯出本身也由後端寫一筆操作紀錄。
 */
import { toast } from 'sonner'
import type { AdminLog, AdminAction, CallLog, MailDelivery } from '@/mock/types'
import type { AdminLogFilters, CallLogFilters, LogsApi, MailDeliveryFilters } from '../logs'
import { ApiError, download, request } from './http'

type Json = Record<string, unknown>
const opt = (v: unknown): string | undefined => (typeof v === 'string' && v ? v : undefined)

/** 篩選下拉選的是中文名稱，後端認操作代碼；每一種操作都要有代碼，漏了編譯不過。 */
const ACTION_CODES: Record<AdminAction, string> = {
  '登入': 'LOGIN', '登入失敗': 'LOGIN_FAILED', '登出': 'LOGOUT', '變更密碼': 'PASSWORD_CHANGE', '綁定驗證器': 'MFA_ENROLL',
  '重新綁定驗證器': 'MFA_RESET', '產生救援信封': 'RESCUE_ISSUE', '重新產生救援信封': 'RESCUE_REGENERATE', '以備援碼登入': 'BACKUP_CODE_LOGIN', '以密碼重設碼重設密碼': 'PASSWORD_RESET',
  '建立管理員帳號': 'ADMIN_SEED', '停用管理員帳號': 'ADMIN_DISABLE', '新增客戶': 'CUSTOMER_CREATE', '編輯客戶資料': 'CUSTOMER_UPDATE', '停用客戶': 'CUSTOMER_SUSPEND', '恢復客戶': 'CUSTOMER_RESUME',
  '登記客戶端憑證': 'CLIENT_CERT_REGISTER', '更換客戶端憑證': 'CLIENT_CERT_REPLACE', '新增簽名地址': 'ADDRESS_ADD', '變更簽名地址': 'ADDRESS_CHANGE', '沿用既有金鑰': 'HSM_KEY_REUSE',
  '產生啟用碼': 'ACTIVATION_CODE_ISSUE', '撤銷 API Key': 'API_KEY_REVOKE', '更新 IP 白名單': 'IP_ALLOWLIST_UPDATE', '更新郵件通知': 'MAIL_NOTIFICATION_UPDATE', '寄測試信': 'MAIL_TEST_SEND',
  '新增簽核鎖位址': 'SIGN_LOCK_KEY_ADD', '移除簽核鎖位址': 'SIGN_LOCK_KEY_REMOVE', '開啟簽核鎖': 'SIGN_LOCK_ENABLE', '關閉簽核鎖': 'SIGN_LOCK_DISABLE',
  '取消待生效的變更': 'PENDING_CHANGE_CANCEL',
  '匯出呼叫紀錄': 'CALL_LOG_EXPORT', '匯出操作紀錄': 'ADMIN_LOG_EXPORT', '匯出通知信寄送紀錄': 'MAIL_DELIVERY_EXPORT',
}

function params(f: Record<string, string>): string {
  const q = new URLSearchParams()
  for (const [k, v] of Object.entries(f)) if (v) q.set(k, v)
  return q.toString()
}

function callFilter(f: CallLogFilters): Record<string, string> {
  return { keyword: f.keyword.trim(), institutionId: f.institutionId, endpoint: f.endpoint, result: f.result === 'ok' ? 'ok' : f.result === 'failed' ? 'failed' : '', errorCode: f.errorCode, from: f.from, to: f.to }
}

function adminFilter(f: AdminLogFilters): Record<string, string> {
  return { keyword: f.keyword.trim(), institutionId: f.institutionId, action: f.action ? ACTION_CODES[f.action as AdminAction] : '', from: f.from, to: f.to }
}

/** 本文在資料庫是文字；是 JSON 就解開給畫面排版，不是就原樣顯示。 */
function body(v: unknown): unknown {
  if (typeof v !== 'string') return v ?? undefined
  try {
    return JSON.parse(v)
  } catch {
    return v
  }
}

function call(j: Json): CallLog {
  return {
    id: String(j.requestId), signRequestId: opt(j.signRequestId), at: String(j.at), institutionId: opt(j.institutionId), apiKeyId: opt(j.apiKeyId),
    method: String(j.method), path: String(j.path), endpoint: String(j.endpoint), status: Number(j.status), ok: j.ok === true,
    errorCode: opt(j.errorCode), errorMessage: opt(j.errorMessage), latencyMs: Number(j.latencyMs), ip: String(j.ip),
    reference: opt(j.reference), summary: String(j.summary ?? ''),
    request: body(j.requestBody), response: body(j.responseBody),
  }
}

function admin(j: Json): AdminLog {
  const action = j.action as { code: string; label: string }
  return {
    id: String(j.seq), seq: Number(j.seq), at: String(j.at), admin: String(j.admin), adminName: String(j.adminName),
    action: action.label as AdminAction, targetId: opt(j.targetId), targetName: opt(j.targetName),
    detail: String(j.detail), ip: String(j.ip), result: j.result === 'failed' ? 'failed' : 'ok',
  }
}

function delivery(j: Json): MailDelivery {
  return {
    messageId: String(j.messageId), type: String(j.type), typeName: String(j.typeName), institutionId: opt(j.institutionId), subject: String(j.subject),
    email: String(j.email), status: j.status as MailDelivery['status'], attempts: Number(j.attempts), lastError: opt(j.lastError),
    createdAt: String(j.createdAt), nextAttemptAt: opt(j.nextAttemptAt), sentAt: opt(j.sentAt), failedAt: opt(j.failedAt),
  }
}

function deliveryFilter(f: MailDeliveryFilters): Record<string, string> {
  return { type: f.type, status: f.status, from: f.from, to: f.to }
}

async function exportCsv(path: string, filter: Record<string, string>, total: number) {
  try {
    const { blob, filename } = await download(path, filter)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = filename
    a.click()
    URL.revokeObjectURL(url)
    toast.success(`已匯出 ${total.toLocaleString()} 筆`)
  } catch (e) {
    toast.error(e instanceof ApiError ? e.message : '匯出失敗，請稍後再試')
  }
}

export const prodLogs: LogsApi = {
  queryCallLogs: async (f, page, pageSize) => {
    const r = await request<{ data: Json[]; page: { total: number; more?: boolean } }>('GET', `/admin/call-logs?${params({ ...callFilter(f), page: String(page), pageSize: String(pageSize) })}`)
    return { rows: r.data.map(call), total: r.page.total, more: r.page.more === true }
  },
  loadCallLog: async (log) => call(await request<Json>('GET', `/admin/call-logs/${encodeURIComponent(log.id)}`)),
  queryAdminLogs: async (f, page, pageSize) => {
    const r = await request<{ data: Json[]; page: { total: number; more?: boolean } }>('GET', `/admin/admin-logs?${params({ ...adminFilter(f), page: String(page), pageSize: String(pageSize) })}`)
    return { rows: r.data.map(admin), total: r.page.total, more: r.page.more === true }
  },
  errorCodes: async () => (await request<{ data: string[] }>('GET', '/admin/call-logs/error-codes')).data,
  exportCallLogs: (_session, f, total) => exportCsv('/admin/call-logs/export', callFilter(f), total),
  exportAdminLogs: (_session, f, total) => exportCsv('/admin/admin-logs/export', adminFilter(f), total),
  queryMailDeliveries: async (f, page, pageSize) => {
    const r = await request<{ data: Json[]; page: { total: number } }>('GET', `/admin/mail-deliveries?${params({ ...deliveryFilter(f), page: String(page), pageSize: String(pageSize) })}`)
    return { rows: r.data.map(delivery), total: r.page.total }
  },
  exportMailDeliveries: (_session, f, total) => exportCsv('/admin/mail-deliveries/export', deliveryFilter(f), total),
}
