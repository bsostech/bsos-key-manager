/**
 * prod：把後台 API 的資料放進畫面用的 store（mock/store.ts），畫面讀的方式和 mock 一樣。
 * 客戶、地址、API Key、啟用碼、郵件通知整份載入（客戶數量不大）；呼叫紀錄、操作紀錄與通知信寄送紀錄量大，不放進 store，
 * 由三個紀錄頁依篩選條件向後端查（api/prod/logs.ts）。
 */
import { getState, replaceState } from '@/mock/store'
import type { ActivationCode, ApiKey, EndedChange, EndedChangeReason, EndedChangeStatus, Institution, MailNotification, MailSmtpConfig, PendingChange, PendingChangeKind, SignLock, SigningAddress } from '@/mock/types'
import { freshness } from './freshness'
import { request } from './http'

type Json = Record<string, unknown>
const str = (v: unknown): string => (typeof v === 'string' ? v : '')
const opt = (v: unknown): string | undefined => (typeof v === 'string' && v ? v : undefined)

const TAIPEI_DAY = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Taipei', year: 'numeric', month: '2-digit', day: '2-digit' })

/** 後端的憑證到期是「台北當天最後一刻」的時間點；畫面和 mock 用的是台北日期（YYYY-MM-DD）。 */
export function taipeiDay(iso: string): string {
  return TAIPEI_DAY.format(new Date(iso))
}

function institution(list: Json, detail: Json): Institution {
  const display = str(list.displayStatus)
  const suspended = display === 'suspended' || display === 'self-suspended'
  const cert = detail.clientCert as Json | undefined
  return {
    id: str(list.id), code: str(list.code), name: str(list.name), taxId: str(list.taxId),
    contactName: str(list.contactName), contactEmail: str(list.contactEmail), contactPhone: opt(list.contactPhone), note: opt(list.note),
    status: suspended ? 'suspended' : 'active',
    createdAt: str(list.createdAt), updatedAt: str(list.updatedAt),
    suspendedAt: opt(list.suspendedAt), suspendReason: opt(list.suspendReason),
    suspendedBy: suspended ? (display === 'self-suspended' ? 'institution' : 'admin') : undefined,
    ipAllowlist: (detail.ipAllowlist as string[] | undefined) ?? [],
    ipAllowlistUpdatedAt: opt(detail.ipAllowlistUpdatedAt),
    clientCert: cert ? { fingerprint: str(cert.fingerprint), subject: opt(cert.subject), expiresAt: taipeiDay(str(cert.expiresAt)), registeredAt: str(cert.registeredAt) } : undefined,
    previousContactEmails: ((detail.previousContactEmails as Json[] | undefined) ?? []).map((c) => ({ email: str(c.email), changedAt: str(c.changedAt), notifyUntil: str(c.notifyUntil) })),
    changeCooldownHours: typeof detail.changeCooldownHours === 'number' ? detail.changeCooldownHours : undefined,
    recentCalls: recentCalls(detail),
  }
}

function recentCalls(detail: Json): Institution['recentCalls'] {
  const calls = detail.recentCalls as Json | undefined
  return calls ? { total: Number(calls.total), failed: Number(calls.failed), lastAt: opt(calls.lastAt), from: str(calls.from), to: str(calls.to) } : undefined
}

export function address(institutionId: string, a: Json): SigningAddress {
  return {
    id: str(a.id), institutionId, keyId: str(a.hsmKeyLabel), address: str(a.address) as SigningAddress['address'], publicKey: str(a.publicKey) as SigningAddress['publicKey'],
    status: a.status === 'retired' ? 'retired' : 'active', createdAt: str(a.createdAt), retiredAt: opt(a.retiredAt),
  }
}

function apiKey(institutionId: string, k: Json): ApiKey {
  return {
    id: str(k.id), institutionId, hint: str(k.hint), hash: '', status: k.status as ApiKey['status'], createdAt: str(k.createdAt),
    createdBy: k.createdBy === 'institution' ? 'institution' : 'activation',
    graceUntil: opt(k.graceUntil), revokedAt: opt(k.revokedAt), revokedBy: opt(k.revokedBy) as ApiKey['revokedBy'], lastUsedAt: opt(k.lastUsedAt),
  }
}

function activation(institutionId: string, a: Json): ActivationCode {
  return {
    id: str(a.id), institutionId, hint: str(a.hint), hash: '', status: a.status as ActivationCode['status'],
    createdAt: str(a.createdAt), createdBy: str(a.createdBy), expiresAt: str(a.expiresAt), activatedAt: opt(a.activatedAt),
    // 新增客戶時的啟用碼 usableFrom 等於產生時間，畫面當成沒有等待
    usableFrom: a.usableFrom && a.usableFrom !== a.createdAt ? str(a.usableFrom) : undefined,
  }
}

function pendingChange(institutionId: string, c: Json): PendingChange {
  return {
    id: str(c.id), institutionId, kind: c.kind as PendingChangeKind, summary: str(c.summary), requestedBy: str(c.requestedBy),
    requestedAt: str(c.requestedAt), effectiveAt: str(c.effectiveAt), approvalMessage: str(c.approvalMessage),
    address: typeof c.address === 'string' ? c.address : undefined, targetId: typeof c.targetId === 'string' ? c.targetId : undefined,
  }
}

export function endedChange(institutionId: string, c: Json): EndedChange {
  return {
    id: str(c.id), institutionId, kind: c.kind as PendingChangeKind, summary: str(c.summary), requestedBy: str(c.requestedBy),
    requestedAt: str(c.requestedAt), effectiveAt: str(c.effectiveAt), status: c.status as EndedChangeStatus, reason: c.reason as EndedChangeReason,
    closedAt: str(c.closedAt), closedBy: str(c.closedBy), note: typeof c.note === 'string' ? c.note : undefined,
  }
}

function mail(m: Json): MailNotification {
  return {
    id: str(m.id), name: str(m.name), trigger: str(m.trigger), description: str(m.description),
    subject: str(m.subject), body: str(m.body), placeholders: (m.placeholders as string[] | undefined) ?? [],
    enabled: m.enabled === true, security: m.security === true, toInstitutionContact: m.toInstitutionContact === true, recipients: (m.recipients as string[] | undefined) ?? [],
    lastSentAt: opt(m.lastSentAt), updatedAt: opt(m.updatedAt),
    failedLast7Days: typeof m.failedLast7Days === 'number' ? m.failedLast7Days : null,
  }
}

function smtpConfig(s: Json): MailSmtpConfig {
  return {
    host: str(s.host), port: Number(s.port), security: s.security as MailSmtpConfig['security'], username: opt(s.username), from: str(s.from),
    certificate: s.certificate as MailSmtpConfig['certificate'], lastSentAt: opt(s.lastSentAt), lastFailedAt: opt(s.lastFailedAt), lastError: opt(s.lastError),
  }
}

/** 批次詳情一次最多幾家，與後端的上限相同。 */
const MAX_BATCH = 100

/** 客戶詳情的 signLock（目前簽名地址的簽核鎖設定）。 */
function signLock(d: Json): SignLock | undefined {
  const l = d.signLock as Json | undefined
  if (!l) return undefined
  return {
    required: l.required === true, updatedAt: opt(l.updatedAt),
    keys: ((l.keys as Json[] | undefined) ?? []).map((k) => ({ id: str(k.id), lockAddress: str(k.lockAddress).toLowerCase() as SignLock['keys'][number]['lockAddress'], note: opt(k.note), boundAt: str(k.boundAt) })),
  }
}

/** 一家客戶詳情裡的地址、API Key、啟用碼，轉成 store 的形狀；簽核鎖設定掛在目前的簽名地址上。 */
function related(id: string, d: Json): { addresses: SigningAddress[]; apiKeys: ApiKey[]; activationCodes: ActivationCode[]; pendingChanges: PendingChange[] } {
  const lock = signLock(d)
  return {
    addresses: ((d.addresses as Json[] | undefined) ?? []).map((a) => address(id, a)).map((a) => (a.status === 'active' && lock ? { ...a, signLock: lock } : a)),
    apiKeys: ((d.apiKeys as Json[] | undefined) ?? []).map((k) => apiKey(id, k)),
    activationCodes: ((d.activationCodes as Json[] | undefined) ?? []).map((a) => activation(id, a)),
    pendingChanges: ((d.pendingChanges as Json[] | undefined) ?? []).map((c) => pendingChange(id, c)),
  }
}

const institutionsSeq = freshness()
const mailSeq = freshness()

/** 停在客戶管理時每 60 秒的背景重抓帶這個標頭，後端不算一次活動；只對客戶列表的兩支 GET 有效。 */
const BACKGROUND = { 'X-Custody-Background': '1' }

/**
 * 客戶列表加每家的詳情（地址、API Key、啟用碼、憑證、白名單）：列表一次，批次詳情每 100 家一次（100 家以內就是兩次）。
 * signal：自動重抓被更新的一次取代、離開這一頁或登出時中止；background：每 60 秒的背景重抓。
 */
export async function refreshInstitutions(opts: { signal?: AbortSignal; background?: boolean } = {}): Promise<void> {
  const arrive = institutionsSeq.depart()
  const req = { signal: opts.signal, headers: opts.background ? BACKGROUND : undefined }
  const { data } = await request<{ data: Json[] }>('GET', '/admin/institutions', undefined, req)
  const ids = data.map((row) => str(row.id))
  const chunks: string[][] = []
  for (let i = 0; i < ids.length; i += MAX_BATCH) chunks.push(ids.slice(i, i + MAX_BATCH))
  const batches = await Promise.all(chunks.map((chunk) =>
    request<{ data: Json[] }>('GET', `/admin/institutions/details?ids=${chunk.map(encodeURIComponent).join(',')}`, undefined, req)))
  if (!arrive()) return
  const details = new Map(batches.flatMap((b) => b.data).map((d) => [str(d.id), d]))
  const institutions: Institution[] = []
  const addresses: SigningAddress[] = []
  const apiKeys: ApiKey[] = []
  const activationCodes: ActivationCode[] = []
  const pendingChanges: PendingChange[] = []
  for (const row of data) {
    const id = str(row.id)
    const d = details.get(id)
    if (!d) continue   // 列表與批次之間剛好被刪掉
    institutions.push(institution(row, d))
    const r = related(id, d)
    addresses.push(...r.addresses)
    apiKeys.push(...r.apiKeys)
    activationCodes.push(...r.activationCodes)
    pendingChanges.push(...r.pendingChanges)
  }
  replaceState({ ...getState(), institutions, addresses, apiKeys, activationCodes, pendingChanges })
}

/**
 * 把管理員操作的回應套進畫面的資料，不再重抓：回應就是操作後的完整詳情（含列表的欄位，新增客戶也是）。
 * 這家已在畫面上就原位換掉它與它的地址、API Key、啟用碼；不在（剛新增）就排第一個，與後端的列表順序（新的在前）相同。
 */
export function applyInstitution(d: Json): Institution {
  const id = str(d.id)
  const next = institution(d, d)
  const r = related(id, d)
  institutionsSeq.wrote()
  const s = getState()
  replaceState({
    ...s,
    institutions: s.institutions.some((t) => t.id === id) ? s.institutions.map((t) => (t.id === id ? next : t)) : [next, ...s.institutions],
    addresses: [...s.addresses.filter((a) => a.institutionId !== id), ...r.addresses],
    apiKeys: [...s.apiKeys.filter((k) => k.institutionId !== id), ...r.apiKeys],
    activationCodes: [...s.activationCodes.filter((a) => a.institutionId !== id), ...r.activationCodes],
    pendingChanges: [...s.pendingChanges.filter((c) => c.institutionId !== id), ...r.pendingChanges],
  })
  return next
}

/** 開客戶詳情時重抓那一家的近 7 天呼叫：列表載入後的統計是快照，之後的新呼叫或跨過台北午夜都會讓它過時。 */
export async function refreshRecentCalls(id: string): Promise<void> {
  const d = await request<Json>('GET', `/admin/institutions/${encodeURIComponent(id)}`)
  const s = getState()
  replaceState({ ...s, institutions: s.institutions.map((t) => (t.id === id ? { ...t, recentCalls: recentCalls(d) } : t)) })
}

/** 郵件通知的設定；signal 同 refreshInstitutions。郵件通知沒有背景重抓，所以不收 background。 */
export async function refreshMail(opts: { signal?: AbortSignal } = {}): Promise<void> {
  const arrive = mailSeq.depart()
  const { data, sendingEnabled, smtp } = await request<{ data: Json[]; sendingEnabled?: boolean; smtp?: Json | null }>('GET', '/admin/mail-notifications', undefined, { signal: opts.signal })
  if (!arrive()) return
  replaceState({ ...getState(), mailNotifications: data.map(mail), mailSendingEnabled: sendingEnabled === true, mailSmtp: smtp ? smtpConfig(smtp) : undefined })
}

/** 把郵件通知操作的回應（改完的那一種信）套進畫面的資料，不再重抓。 */
export function applyMail(m: Json): MailNotification {
  const next = mail(m)
  mailSeq.wrote()
  const s = getState()
  replaceState({ ...s, mailNotifications: s.mailNotifications.map((x) => (x.id === next.id ? next : x)) })
  return next
}

export async function refreshAll(): Promise<void> {
  await Promise.all([refreshInstitutions(), refreshMail()])
}
