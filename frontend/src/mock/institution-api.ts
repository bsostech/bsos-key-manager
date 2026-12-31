/**
 * 機構 API（模擬後端）。
 * 所有請求不論成功與否都寫入呼叫紀錄；認證順序：API Key → 機構狀態 → 客戶端憑證 → 來源 IP。
 */
import { expireGraceKey } from '@/api/shared'
import { clampPage, ipAllowed, todayTpe, tpeDayEnd, tpeDayStart } from '@/lib/format'
import { ENDPOINTS, type EndpointDef } from './endpoints'
import { DIGEST_RE, hsm, HsmError } from './hsm'
import { keyHint, LOG_MASKED, maskChangeSummary, maskedActivationRequest, maskSecrets, newApiKeySecret, newId, normalizeActivationCode, sha256Hex } from './ids'
import { recoverApprovers, recoverBindingSigner } from './sign-lock'
import { getState, setState } from './store'
import { applyDueChanges, applyPendingChange } from './admin-api'
import type { ApiKey, CallLog, Hex, Institution, SignRequest, SigningAddress } from './types'
import { LOCK_SIGNATURE_RE, MAX_APPROVALS } from '@/lib/sign-lock'

export interface ApiRequest {
  method: string
  /** 含查詢字串，如 /v1/sign-requests?page=1 */
  path: string
  headers: Record<string, string>
  body?: string
  ip: string
  /** 模擬 mTLS：API 閘道驗證過客戶端憑證後轉交的 SHA-256 指紋；沒有＝TLS 握手就失敗 */
  clientCertFingerprint?: string
}

export interface ApiResponse {
  status: number
  headers: Record<string, string>
  body: unknown
}

/** 錯誤碼一覽（API 文件同步引用）。 */
export const ERROR_CODES: Record<string, { status: number; description: string }> = {
  UNAUTHORIZED: { status: 401, description: '缺少或無效的 API Key' },
  KEY_EXPIRED: { status: 401, description: 'API Key 寬限期已過' },
  KEY_REVOKED: { status: 401, description: 'API Key 已撤銷' },
  INSTITUTION_SUSPENDED: { status: 403, description: '機構已停用，請聯繫服務窗口' },
  FORBIDDEN_IP: { status: 403, description: '來源 IP 不在本服務登記的白名單內' },
  CLIENT_CERT_REQUIRED: { status: 403, description: '未提供客戶端憑證（mTLS），連線被拒' },
  CLIENT_CERT_MISMATCH: { status: 403, description: '客戶端憑證與本服務登記的不符' },
  CLIENT_CERT_EXPIRED: { status: 403, description: '客戶端憑證已過期，請洽服務窗口換發' },
  NOT_FOUND: { status: 404, description: '路徑不存在' },
  ADDRESS_NOT_FOUND: { status: 404, description: '地址不屬於本機構或不存在' },
  ADDRESS_RETIRED: { status: 410, description: '地址已變更，請改用目前的簽名地址（GET /v1/addresses）' },
  SIGN_REQUEST_NOT_FOUND: { status: 404, description: '簽名紀錄不存在' },
  KEY_NOT_FOUND: { status: 404, description: 'API Key 不存在或不屬於本機構' },
  INVALID_JSON: { status: 400, description: '請求本文不是合法 JSON' },
  INVALID_REQUEST: { status: 400, description: '欄位缺漏或格式錯誤（message 說明細節）' },
  INVALID_ACTIVATION_CODE: { status: 400, description: '啟用碼無效、已作廢，或統一編號不符' },
  ACTIVATION_CODE_USED: { status: 409, description: '啟用碼已被使用；若非貴公司所為請立即聯繫服務窗口' },
  ACTIVATION_CODE_EXPIRED: { status: 409, description: '啟用碼已過期，請洽服務窗口重新產生' },
  ACTIVATION_CODE_NOT_YET_VALID: { status: 409, description: '重新產生的啟用碼還在冷卻期，生效時間之後才能用；貴公司提出的可以先提早同意變更' },
  CHANGE_NOT_FOUND: { status: 404, description: '待生效的變更不存在或不屬於本機構' },
  CHANGE_NOT_PENDING: { status: 409, description: '這筆變更已經生效或取消' },
  IDEMPOTENCY_CONFLICT: { status: 409, description: '相同 Idempotency-Key 但請求內容不同' },
  INVALID_LOCK_SIGNATURE: { status: 400, description: '簽核鎖簽名格式不正確，或無法還原簽名者' },
  LOCK_APPROVAL_INSUFFICIENT: { status: 403, description: '這個簽名地址要求簽核鎖，登記的簽核鎖沒有每一個都簽' },
  KEY_NOT_ACTIVE: { status: 409, description: '只有使用中的 API Key 能輪替' },
  LAST_KEY_CANNOT_REVOKE: { status: 409, description: '不能撤銷唯一可用的 API Key；另一把還在寬限期內時也不能撤銷使用中的那把' },
  KEY_ALREADY_REVOKED: { status: 409, description: 'API Key 已是撤銷狀態' },
  RATE_LIMITED: { status: 429, description: '超過速率限制' },
  CONCURRENT_OPERATION: { status: 503, description: '同一個客戶的另一個操作，或同一個 Idempotency-Key 的另一個簽名請求，正在處理，請稍後重試' },
  HSM_UNAVAILABLE: { status: 503, description: 'HSM 暫時無法服務，請稍後重試' },
  INTERNAL_ERROR: { status: 500, description: '系統內部錯誤' },
}

// 示範模式不模擬限速：標頭的上限照後端，剩餘次數固定，不會回 429 RATE_LIMITED
const RATE_LIMIT = 600

class ApiError extends Error {
  code: keyof typeof ERROR_CODES
  constructor(code: keyof typeof ERROR_CODES, message?: string) {
    super(message ?? ERROR_CODES[code].description)
    this.code = code
  }
  get status() {
    return ERROR_CODES[this.code].status
  }
}

interface Ctx {
  institution: Institution
  apiKey: ApiKey
  params: Record<string, string>
  query: Record<string, string>
  body: Record<string, unknown>
  /** 請求本文的原文：JSON.parse 之後分不出 24 與 24.0，要看原文才知道 */
  rawBody: string
  headers: Record<string, string>
  ip: string
  requestId: string
  /** handler 填入，顯示於呼叫紀錄 */
  summary: string
  reference?: string
}

const ADDRESS_RE = /^0x[0-9a-fA-F]{40}$/
/** 會讀請求本文的端點；其他端點不解析本文，本文壞掉也照常處理。 */
const ROUTES_WITH_BODY = new Set(['sign', 'api-keys-rotate', 'suspend'])

function now() {
  return new Date().toISOString()
}

function header(headers: Record<string, string>, name: string): string | undefined {
  const key = Object.keys(headers).find((k) => k.toLowerCase() === name.toLowerCase())
  return key ? headers[key] : undefined
}

function matchRoute(method: string, pathname: string): { def: EndpointDef; params: Record<string, string> } | null {
  for (const def of ENDPOINTS) {
    if (def.method !== method.toUpperCase()) continue
    const names: string[] = []
    const re = new RegExp(`^${def.path.replace(/\{(\w+)\}/g, (_, n: string) => { names.push(n); return '([^/]+)' })}$`)
    const m = re.exec(pathname)
    if (m) return { def, params: Object.fromEntries(names.map((n, i) => [n, decodeURIComponent(m[i + 1])])) }
  }
  return null
}

function dateRange(query: Record<string, string>): { from?: string; to?: string } {
  const norm = (v: string | undefined, end: boolean) => {
    if (!v) return undefined
    if (/^\d{4}-\d{2}-\d{2}$/.test(v)) return end ? tpeDayEnd(v) : tpeDayStart(v)
    // 時間戳要帶時區（Z 或 ±hh:mm），跟後端一致；沒帶的不收，不讓瀏覽器當成本地時間
    const d = /(Z|[+-]\d{2}:\d{2})$/.test(v) ? new Date(v) : new Date(NaN)
    if (Number.isNaN(d.getTime())) throw new ApiError('INVALID_REQUEST', `${end ? 'to' : 'from'} 需為 YYYY-MM-DD 或 ISO 8601`)
    return d.toISOString()
  }
  return { from: norm(query.from, false), to: norm(query.to, true) }
}

function paginate<T>(items: T[], query: Record<string, string>) {
  const page = clampPage(query.page, 1, 100_000)
  const pageSize = clampPage(query.pageSize, 20, 100)
  return { data: items.slice((page - 1) * pageSize, page * pageSize), page: { page, pageSize, total: items.length } }
}

function str(v: unknown, name: string, max: number, required: boolean): string | undefined {
  if (v === undefined || v === null || v === '') {
    if (required) throw new ApiError('INVALID_REQUEST', `缺少 ${name}`)
    return undefined
  }
  if (typeof v !== 'string') throw new ApiError('INVALID_REQUEST', `${name} 需為字串`)
  if (v.length > max) throw new ApiError('INVALID_REQUEST', `${name} 長度不可超過 ${max}`)
  rejectNul(v, name)
  return v
}

/** 後端的資料庫存不了 NUL 字元，有就拒絕。 */
function rejectNul(v: string | undefined, name: string) {
  if (v?.includes('\0')) throw new ApiError('INVALID_REQUEST', `${name} 不可含 NUL 字元`)
}

/** 寬限期已過的 Key 顯示為已撤銷，撤銷時間是寬限到期的時間（跟後端相同）。 */
function publicKey(k: ApiKey, currentId?: string) {
  const expired = k.status === 'grace' && !!k.graceUntil && new Date(k.graceUntil).getTime() < Date.now()
  return { id: k.id, hint: k.hint, status: expired ? 'revoked' : k.status, createdAt: k.createdAt, createdBy: k.createdBy, graceUntil: expired ? null : k.graceUntil ?? null, revokedAt: expired ? k.graceUntil! : k.revokedAt ?? null, lastUsedAt: k.lastUsedAt ?? null, current: k.id === currentId }
}

function publicSignRequest(r: SignRequest) {
  const { institutionId: _i, apiKeyId: _k, approvalKey: _a, ...rest } = r
  return { ...rest, reference: r.reference ?? null, idempotencyKey: r.idempotencyKey ?? null, errorCode: r.errorCode ?? null, errorMessage: r.errorMessage ?? null, approvedBy: r.approvedBy ?? [] }
}

/** 地址的簽核鎖狀態（唯讀）：給客戶的系統顯示「已開啟」或「支援但未開啟」。 */
function publicSignLock(a: SigningAddress) {
  const lock = a.signLock
  return lock?.required ? { required: true, lockAddresses: lock.keys.map((k) => k.lockAddress) } : { required: false }
}

/** approvals 欄位：沒有回空陣列；格式不對丟 INVALID_LOCK_SIGNATURE。 */
function approvalsOf(body: Record<string, unknown>): string[] {
  const v = body.approvals
  if (v === undefined || v === null) return []
  if (!Array.isArray(v) || v.some((x) => typeof x !== 'string')) throw new ApiError('INVALID_LOCK_SIGNATURE', 'approvals 需為簽章字串的陣列')
  if (v.length > MAX_APPROVALS) throw new ApiError('INVALID_LOCK_SIGNATURE', `approvals 最多 ${MAX_APPROVALS} 個`)
  const bad = (v as string[]).findIndex((x) => !LOCK_SIGNATURE_RE.test(x))
  if (bad >= 0) throw new ApiError('INVALID_LOCK_SIGNATURE', `approvals[${bad}] 需為 0x 開頭的 65 bytes 十六進位簽章`)
  return v as string[]
}

async function newKey(institutionId: string, createdBy: ApiKey['createdBy']): Promise<{ key: ApiKey; secret: string }> {
  const secret = newApiKeySecret()
  const key: ApiKey = { id: newId('key'), institutionId, hint: keyHint(secret), hash: await sha256Hex(secret), status: 'active', createdAt: now(), createdBy }
  return { key, secret }
}

const handlers: Record<string, (ctx: Ctx) => Promise<unknown>> = {
  async ping(ctx) {
    ctx.summary = '確認連線'
    return { ok: true, customerCode: ctx.institution.code, apiKeyId: ctx.apiKey.id, serverTime: now(), version: __APP_VERSION__, keyStore: { manufacturer: 'SoftHSM project', model: 'SoftHSM v2', firmware: '2.6' } }
  },

  async addresses(ctx) {
    const list = getState().addresses.filter((a) => a.institutionId === ctx.institution.id).sort((a, b) => (a.status === b.status ? b.createdAt.localeCompare(a.createdAt) : a.status === 'active' ? -1 : 1))
    ctx.summary = '列出簽名地址'
    return { data: list.map((a) => ({ id: a.id, address: a.address, publicKey: a.publicKey, status: a.status, createdAt: a.createdAt, retiredAt: a.retiredAt ?? null, signLock: publicSignLock(a) })) }
  },

  async sign(ctx) {
    const addressStr = str(ctx.body.address, 'address', 42, true)!
    const hash = str(ctx.body.hash, 'hash', 66, true)!
    const reference = str(ctx.body.reference, 'reference', 64, false)
    const givenKey = header(ctx.headers, 'Idempotency-Key')
    if (givenKey !== undefined && givenKey.length > 128) throw new ApiError('INVALID_REQUEST', 'Idempotency-Key 長度不可超過 128')
    rejectNul(givenKey, 'Idempotency-Key')
    // 只有空白的 Idempotency-Key 當成沒帶
    const idempotencyKey = givenKey !== undefined && givenKey.trim() ? givenKey : undefined
    ctx.reference = reference
    if (!ADDRESS_RE.test(addressStr)) throw new ApiError('INVALID_REQUEST', 'address 需為 0x 開頭、40 位十六進位的地址')
    const addr = getState().addresses.find((x) => x.institutionId === ctx.institution.id && x.address.toLowerCase() === addressStr.toLowerCase())
    if (!addr) throw new ApiError('ADDRESS_NOT_FOUND')
    if (addr.status === 'retired') throw new ApiError('ADDRESS_RETIRED')
    if (!DIGEST_RE.test(hash)) throw new ApiError('INVALID_REQUEST', 'hash 需為 32 bytes 的 0x 十六進位字串')

    const digest = hash.toLowerCase() as `0x${string}`
    // 格式一律檢查；還原簽名者只在這個地址要求簽核鎖時做（不要求時 approvals 不驗證、不記錄）
    const approvals = approvalsOf(ctx.body)
    const approvalKey = [...approvals].map((x) => x.toLowerCase()).sort().join(',')
    if (idempotencyKey) {
      // 只認簽成功的那筆：HSM 失敗時冪等鍵會釋放，同一個鍵重送可以再簽
      const prior = getState().signRequests.find((r) => r.institutionId === ctx.institution.id && r.idempotencyKey === idempotencyKey && r.status === 'signed')
      if (prior) {
        if (prior.hash !== digest || prior.address.toLowerCase() !== addr.address.toLowerCase() || (prior.approvalKey ?? '') !== approvalKey) throw new ApiError('IDEMPOTENCY_CONFLICT')
        ctx.summary = `冪等重送 ${prior.id}`
        return { ...publicSignRequest(prior), replayed: true }
      }
    }

    // 簽核鎖：這個地址要求時，登記的每一個簽核鎖都要簽，缺一個就拒簽（不送 HSM）；未登記者的簽名不計、也不因此拒簽。
    // 要求卻沒有登記任何簽核鎖時一律拒簽（fail closed）。
    const lock = addr.signLock
    let approvedBy: Hex[] = []
    if (lock?.required) {
      let signers: Hex[] = []
      try {
        signers = await recoverApprovers(addr.address, digest, approvals)
      } catch (e) {
        throw new ApiError('INVALID_LOCK_SIGNATURE', e instanceof Error ? e.message : undefined)
      }
      const registered = new Set(lock.keys.map((k) => k.lockAddress))
      approvedBy = [...new Set(signers.filter((x) => registered.has(x)))].sort()
      const need = registered.size
      if (need === 0) {
        ctx.summary = '要求簽核鎖，但沒有登記簽核鎖位址'
        throw new ApiError('LOCK_APPROVAL_INSUFFICIENT', '這個簽名地址要求簽核鎖，但沒有登記簽核鎖位址')
      }
      if (approvedBy.length < need) {
        ctx.summary = `簽核鎖未簽齊（登記 ${need} 個，有效 ${approvedBy.length} 個）`
        throw new ApiError('LOCK_APPROVAL_INSUFFICIENT', `這個簽名地址要求簽核鎖：登記的 ${need} 個簽核鎖都要簽名，有效 ${approvedBy.length} 個`)
      }
    }

    const started = performance.now()
    const base = { id: newId('sr'), institutionId: ctx.institution.id, apiKeyId: ctx.apiKey.id, address: addr.address, hash: digest, reference, idempotencyKey, approvalKey, approvedBy, createdAt: now() }
    const short = `${digest.slice(0, 10)}…${digest.slice(-4)}`
    try {
      const signature = await hsm.sign(addr.keyId, digest)
      const record: SignRequest = { ...base, status: 'signed', signature, latencyMs: Math.round(performance.now() - started) }
      setState((s) => ({ ...s, signRequests: [record, ...s.signRequests] }))
      ctx.summary = `簽名 ${short}${approvedBy.length ? `（簽核鎖 ${approvedBy.length} 個）` : ''}`
      return publicSignRequest(record)
    } catch (e) {
      const code = e instanceof HsmError ? (e.code === 'INVALID_DIGEST' ? 'INVALID_REQUEST' : e.code === 'HSM_UNAVAILABLE' ? 'HSM_UNAVAILABLE' : 'INTERNAL_ERROR') : 'INTERNAL_ERROR'
      const message = e instanceof Error ? e.message : '簽名失敗'
      const record: SignRequest = { ...base, status: 'rejected', errorCode: code, errorMessage: message, latencyMs: Math.round(performance.now() - started) }
      setState((s) => ({ ...s, signRequests: [record, ...s.signRequests] }))
      ctx.summary = `簽名失敗 ${short}`
      throw new ApiError(code, message)
    }
  },

  async 'sign-requests'(ctx) {
    const { from, to } = dateRange(ctx.query)
    const status = ctx.query.status
    if (status && status !== 'signed' && status !== 'rejected') throw new ApiError('INVALID_REQUEST', 'status 需為 signed 或 rejected')
    rejectNul(ctx.query.address, 'address')
    rejectNul(ctx.query.reference, 'reference')
    let list = getState().signRequests.filter((r) => r.institutionId === ctx.institution.id)
    if (from) list = list.filter((r) => r.createdAt >= from)
    if (to) list = list.filter((r) => r.createdAt <= to)
    if (ctx.query.address) list = list.filter((r) => r.address.toLowerCase() === ctx.query.address.toLowerCase())
    if (status) list = list.filter((r) => r.status === status)
    if (ctx.query.reference) list = list.filter((r) => r.reference === ctx.query.reference)
    const result = paginate(list, ctx.query)
    ctx.summary = `查詢簽名紀錄 第 ${result.page.page} 頁（共 ${result.page.total} 筆）`
    return { data: result.data.map((r) => ({ id: r.id, address: r.address, hash: r.hash, status: r.status, reference: r.reference ?? null, errorCode: r.errorCode ?? null, approvedBy: r.approvedBy ?? [], createdAt: r.createdAt })), page: result.page }
  },

  async 'sign-request'(ctx) {
    const r = getState().signRequests.find((x) => x.institutionId === ctx.institution.id && x.id === ctx.params.id)
    if (!r) throw new ApiError('SIGN_REQUEST_NOT_FOUND')
    ctx.summary = `查詢簽名紀錄 ${r.id}`
    return publicSignRequest(r)
  },

  async 'api-keys'(ctx) {
    // 與後端一致：寬限期過了的舊 Key，讀取時就回已撤銷（資料本身不動）
    const nowMs = Date.now()
    const list = getState().apiKeys.filter((k) => k.institutionId === ctx.institution.id).map((k) => expireGraceKey(k, nowMs))
    ctx.summary = `列出 API Key（${list.length} 把）`
    return { data: list.map((k) => publicKey(k, ctx.apiKey.id)) }
  },

  async 'api-keys-rotate'(ctx) {
    const raw = ctx.body.graceHours
    const graceHours = raw === undefined || raw === null ? 24 : raw
    // 整數要寫成整數：24.0、2.4e1 這類寫法解析後也是 24，所以另外看原文
    const writtenAsInteger = raw === undefined || raw === null || /"graceHours"\s*:\s*-?\d+\s*[,}]/.test(ctx.rawBody)
    if (typeof graceHours !== 'number' || !Number.isInteger(graceHours) || !writtenAsInteger || graceHours < 0 || graceHours > 168) throw new ApiError('INVALID_REQUEST', 'graceHours 需為 0～168 的整數')
    if (ctx.apiKey.status !== 'active') throw new ApiError('KEY_NOT_ACTIVE', '只有使用中的 API Key 能輪替')
    const ts = now()
    const { key: fresh, secret } = await newKey(ctx.institution.id, 'institution')
    const graceUntil = new Date(Date.now() + graceHours * 3_600_000).toISOString()
    let previous: ApiKey | undefined
    setState((s) => ({
      ...s,
      apiKeys: [
        ...s.apiKeys.map((k) => {
          // 已撤銷與寬限期已結束的不動：後者的撤銷時間維持寬限到期那一刻
          if (k.institutionId !== ctx.institution.id || expireGraceKey(k, Date.now()).status === 'revoked') return k
          if (k.id === ctx.apiKey.id) {
            previous = graceHours === 0
              ? { ...k, status: 'revoked', revokedAt: ts, revokedBy: 'institution', graceUntil: undefined }
              : { ...k, status: 'grace', graceUntil }
            return previous
          }
          // 同一時間只保留一把寬限中的舊 API Key：更早的一律撤銷。
          return { ...k, status: 'revoked' as const, revokedAt: ts, revokedBy: 'system' as const, graceUntil: undefined }
        }),
        fresh,
      ],
    }))
    ctx.summary = `輪替 API Key（寬限 ${graceHours} 小時）`
    return { apiKey: publicKey(fresh), secret, previous: previous ? publicKey(previous) : null }
  },

  /** 自助凍結：整戶立即停用，之後以有效金鑰送出的呼叫回 403 INSTITUTION_SUSPENDED（金鑰已撤銷或過期的照舊回 401）；須經服務窗口核身後才能恢復。 */
  async suspend(ctx) {
    const reason = str(ctx.body.reason, 'reason', 200, false)?.trim() || undefined
    const ts = now()
    setState((s) => ({ ...s, institutions: s.institutions.map((t) => (t.id === ctx.institution.id ? { ...t, status: 'suspended', suspendedAt: ts, suspendReason: reason ? `客戶自助凍結：${reason}` : '客戶自助凍結', suspendedBy: 'institution', updatedAt: ts } : t)) }))
    ctx.summary = `自助凍結${reason ? '（有填原因）' : ''}`
    return { customerCode: ctx.institution.code, status: 'suspended', suspendedAt: ts, message: '已凍結，所有 API 呼叫將被拒絕；請聯繫服務窗口核身後恢復' }
  },

  async 'api-keys-revoke'(ctx) {
    const k = getState().apiKeys.find((x) => x.institutionId === ctx.institution.id && x.id === ctx.params.id)
    if (!k) throw new ApiError('KEY_NOT_FOUND')
    if (expireGraceKey(k, Date.now()).status === 'revoked') throw new ApiError('KEY_ALREADY_REVOKED')   // 寬限期已結束的也算已撤銷
    const others = getState().apiKeys.filter((x) => x.institutionId === ctx.institution.id && x.id !== k.id && x.status === 'active')
    if (others.length === 0) {
      // 另一把還在寬限期內時客戶手上有兩把能用的，「唯一可用」說不通：說明寬限中的不算，並指出下一步
      const otherInGrace = k.status === 'active' && getState().apiKeys.some((x) => x.institutionId === ctx.institution.id && x.id !== k.id && expireGraceKey(x, Date.now()).status === 'grace')
      throw new ApiError('LAST_KEY_CANNOT_REVOKE', otherInGrace ? '不能撤銷唯一使用中的 API Key；寬限中的不算，請先輪替再撤銷' : undefined)
    }
    const ts = now()
    setState((s) => ({ ...s, apiKeys: s.apiKeys.map((x) => (x.id === k.id ? { ...x, status: 'revoked', revokedAt: ts, revokedBy: 'institution', graceUntil: undefined } : x)) }))
    ctx.summary = `撤銷 API Key ${k.hint}`
    return { id: k.id, hint: k.hint, status: 'revoked', revokedAt: ts }
  },

}

/** 不需 API Key 的端點（啟用、待生效的變更）：以客戶端憑證找出客戶，客戶狀態、憑證、來源 IP 照樣檢查。 */
function identifyByCertificate(req: ApiRequest): Institution {
  const given = presentedFingerprint(req)
  if (!given) throw new ApiError('CLIENT_CERT_REQUIRED')
  const institution = getState().institutions.find((t) => t.clientCert?.fingerprint === given)
  if (!institution) throw new ApiError('CLIENT_CERT_MISMATCH')
  if (institution.status === 'suspended') throw new ApiError('INSTITUTION_SUSPENDED')
  checkClientCert(req, institution)
  if (!ipAllowed(req.ip, institution.ipAllowlist)) throw new ApiError('FORBIDDEN_IP', `來源 IP ${req.ip} 不在本服務登記的白名單內`)
  return institution
}

/** 還在等生效的變更，附提早同意時簽核鎖要簽的文字與位址（與後端 ChangeApprovalService 相同）。 */
function listPendingChanges(req: ApiRequest): { institution: Institution; response: unknown; logged: unknown; summary: string } {
  const institution = identifyByCertificate(req)
  const addr = getState().addresses.find((a) => a.institutionId === institution.id && a.status === 'active')
  const required = !!addr?.signLock?.required
  const data = getState().pendingChanges.filter((c) => c.institutionId === institution.id).sort((a, b) => a.effectiveAt.localeCompare(b.effectiveAt)).map((c) => ({
    id: c.id, kind: c.kind, summary: c.summary, requestedAt: c.requestedAt, effectiveAt: c.effectiveAt,
    approval: { message: c.approvalMessage, signLockRequired: required, lockAddresses: required ? addr!.signLock!.keys.map((k) => k.lockAddress) : [] },
  }))
  const logged = { data: data.map((d) => ({ ...d, summary: maskChangeSummary(d.kind, d.summary) })) }
  return { institution, response: { data }, logged, summary: `查詢待生效的變更（${data.length} 筆）` }
}

/** 提早同意：目前的憑證，加上（開啟簽核鎖時）每一個簽核鎖對這筆變更的簽名。同意後立即生效。 */
async function approvePendingChange(req: ApiRequest, changeId: string, body: Record<string, unknown>): Promise<{ institution: Institution; response: unknown; logged: unknown; summary: string }> {
  const institution = identifyByCertificate(req)
  const approvals = approvalsOf(body)
  const c = getState().pendingChanges.find((x) => x.id === changeId)
  if (!c || c.institutionId !== institution.id) {
    // 示範模式只留還在等的變更：生效或取消過的找不到，跟後端的 CHANGE_NOT_PENDING 分不出來，一律回找不到
    throw new ApiError('CHANGE_NOT_FOUND')
  }
  const addr = getState().addresses.find((a) => a.institutionId === institution.id && a.status === 'active')
  const lock = addr?.signLock
  if (lock?.required) {
    const signers = new Set<string>()
    for (const [i, sig] of approvals.entries()) {
      const who = await recoverBindingSigner(c.approvalMessage, sig)
      if (!who) throw new ApiError('INVALID_LOCK_SIGNATURE', `approvals[${i}] 無法還原簽名者`)
      signers.add(who)
    }
    const missing = lock.keys.filter((k) => !signers.has(k.lockAddress))
    if (missing.length || lock.keys.length === 0) {
      throw new ApiError('LOCK_APPROVAL_INSUFFICIENT', `簽名地址要求簽核鎖：登記的 ${lock.keys.length} 個簽核鎖每一個都要對這筆變更簽名，缺 ${missing.length} 個`)
    }
  }
  const status = applyPendingChange(c, 'institution')
  const summary = `提早同意待生效的變更 ${c.id}${status === 'applied' ? '，已生效' : '，條件已不成立、沒有生效'}`
  const response = { id: c.id, kind: c.kind, summary: c.summary, status, closedAt: now() }
  return { institution, response, logged: { ...response, summary: maskChangeSummary(c.kind, c.summary) }, summary }
}

/** 以一次性啟用碼換取第一把 API Key（不需認證；成功後啟用碼即作廢）。 */
async function activate(req: ApiRequest, body: Record<string, unknown>): Promise<{ institution: Institution; apiKey: ApiKey; response: unknown; summary: string }> {
  const institution = identifyByCertificate(req)
  const codeRaw = str(body.activationCode, 'activationCode', 40, true)!
  const taxId = str(body.taxId, 'taxId', 8, true)!
  if (institution.taxId !== taxId.trim()) throw new ApiError('INVALID_ACTIVATION_CODE')
  const hash = await sha256Hex(normalizeActivationCode(codeRaw))
  const code = getState().activationCodes.find((c) => c.institutionId === institution.id && c.hash === hash)
  if (!code) throw new ApiError('INVALID_ACTIVATION_CODE')
  if (code.status === 'activated') throw new ApiError('ACTIVATION_CODE_USED')
  if (code.status === 'superseded') throw new ApiError('INVALID_ACTIVATION_CODE', '啟用碼已作廢，請使用最新產生的啟用碼')
  if (code.usableFrom && code.usableFrom > now()) {
    throw new ApiError('ACTIVATION_CODE_NOT_YET_VALID', `啟用碼於 ${new Date(code.usableFrom).toLocaleString('zh-TW', { timeZone: 'Asia/Taipei', hour12: false })}（台北時間）起才能使用；若是貴公司提出的重發，可以先以 POST /v1/pending-changes/{id}/approve 同意變更`)
  }
  if (code.status === 'expired' || code.expiresAt < now()) {
    setState((s) => ({ ...s, activationCodes: s.activationCodes.map((c) => (c.id === code.id ? { ...c, status: 'expired' } : c)) }))
    throw new ApiError('ACTIVATION_CODE_EXPIRED')
  }
  const { key, secret } = await newKey(institution.id, 'activation')
  const ts = now()
  setState((s) => ({
    ...s,
    apiKeys: [...s.apiKeys, key],
    activationCodes: s.activationCodes.map((c) => (c.id === code.id ? { ...c, status: 'activated', activatedAt: ts, activatedIp: req.ip, apiKeyId: key.id } : c)),
  }))
  return { institution, apiKey: key, response: { customerCode: institution.code, apiKey: publicKey(key), secret }, summary: `以啟用碼 ${code.hint} 換取第一把 API Key` }
}

/**
 * mTLS 綁定：閘道已驗過憑證由自有 CA 核發；這裡比對指紋是否屬於這家客戶、是否過期。
 * 模擬沒有真的憑證，登記的到期日就代表憑證本身的效期：到期日（台北日期）當天整天都還能用，隔天起拒絕，與後台的「今天到期」「已過期」一致。
 */
function presentedFingerprint(req: ApiRequest): string {
  return (req.clientCertFingerprint ?? '').replace(/[^0-9a-fA-F]/g, '').toUpperCase()
}

function checkClientCert(req: ApiRequest, institution: Institution) {
  const given = presentedFingerprint(req)
  if (!given) throw new ApiError('CLIENT_CERT_REQUIRED')
  const cert = institution.clientCert
  if (!cert || cert.fingerprint !== given) throw new ApiError('CLIENT_CERT_MISMATCH')
  // 示範模式沒有真的憑證，只能用後台登記的到期日代替；後端看的是憑證本身的效期
  if (cert.expiresAt < todayTpe()) throw new ApiError('CLIENT_CERT_EXPIRED')
}

async function authenticate(req: ApiRequest): Promise<{ institution: Institution; apiKey: ApiKey }> {
  const secret = header(req.headers, 'X-API-Key')
  if (!secret) throw new ApiError('UNAUTHORIZED', '缺少 X-API-Key 標頭')
  const hash = await sha256Hex(secret.trim())
  const key = getState().apiKeys.find((k) => k.hash === hash)
  if (!key) throw new ApiError('UNAUTHORIZED', 'API Key 無效')
  if (key.status === 'revoked') throw new ApiError('KEY_REVOKED')
  const expired = expireGraceKey(key, Date.now())
  if (expired !== key) {
    setState((s) => ({ ...s, apiKeys: s.apiKeys.map((k) => (k.id === key.id ? expired : k)) }))
    throw new ApiError('KEY_EXPIRED')
  }
  const institution = getState().institutions.find((t) => t.id === key.institutionId)
  if (!institution) throw new ApiError('UNAUTHORIZED', 'API Key 無效')
  if (institution.status === 'suspended') throw new ApiError('INSTITUTION_SUSPENDED')
  checkClientCert(req, institution)
  if (!ipAllowed(req.ip, institution.ipAllowlist)) throw new ApiError('FORBIDDEN_IP', `來源 IP ${req.ip} 不在本服務登記的白名單內`)
  return { institution, apiKey: key }
}

function parseBody(req: ApiRequest): Record<string, unknown> {
  if (req.method.toUpperCase() === 'GET' || !req.body || !req.body.trim()) return {}
  if (new TextEncoder().encode(req.body).length > 64 * 1024) throw new ApiError('INVALID_REQUEST', '請求本文過大')
  let parsed: unknown
  try {
    parsed = JSON.parse(req.body)
  } catch {
    throw new ApiError('INVALID_JSON')
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new ApiError('INVALID_REQUEST', '請求本文需為 JSON 物件')
  return parsed as Record<string, unknown>
}

/** 各端點寫進呼叫紀錄的請求欄位與格式，與後端 ClientApiController 相同：只留列出的欄位，格式不對的換成「…」。 */
const LOGGED_FIELDS: Record<string, string[]> = {
  sign: ['address', 'hash', 'reference', 'approvals'], 'api-keys-rotate': ['graceHours'], suspend: ['reason'], 'pending-changes-approve': ['approvals'],
}
const matching = (v: unknown, format: RegExp) => (typeof v === 'string' && format.test(v) ? v : '…')

function loggedValue(field: string, v: unknown): unknown {
  switch (field) {
    case 'address': return matching(v, ADDRESS_RE)
    case 'hash': return matching(v, DIGEST_RE)
    case 'graceHours': return Number.isInteger(v) && (v as number) >= 0 && (v as number) <= 168 ? v : '…'
    case 'approvals': return Array.isArray(v) ? [...v.slice(0, MAX_APPROVALS).map((x) => matching(x, LOCK_SIGNATURE_RE)), ...(v.length > MAX_APPROVALS ? ['…'] : [])] : '…'
    case 'reference': return typeof v === 'string' ? maskSecrets(v).slice(0, 500) : '…'
    // 凍結原因是自由文字，只記有沒有填
    case 'reason': return typeof v === 'string' && !v.trim() ? '' : LOG_MASKED
    default: return '…'
  }
}

function loggedBody(routeId: string, body: Record<string, unknown>): Record<string, unknown> | null {
  const fields = LOGGED_FIELDS[routeId]
  return fields ? Object.fromEntries(fields.filter((f) => f in body).map((f) => [f, body[f] === null ? null : loggedValue(f, body[f])])) : null
}

export async function handleInstitutionRequest(req: ApiRequest): Promise<ApiResponse> {
  const started = performance.now()
  const requestId = newId('req')
  const [pathname, search = ''] = req.path.split('?')
  const query = Object.fromEntries(new URLSearchParams(search))
  const route = matchRoute(req.method, pathname)
  const apiKeyHeader = header(req.headers, 'X-API-Key')

  let institution: Institution | undefined
  let apiKey: ApiKey | undefined
  let authenticated = false
  let status = 200
  let body: unknown
  let errorCode: string | undefined
  let errorMessage: string | undefined
  let summary = ''
  let reference: string | undefined
  let parsedBody: unknown = null
  let logged: unknown

  try {
    // 示範模式沒有排程：先套用冷卻期已到的變更
    applyDueChanges()
    if (route?.def.id === 'activate') {
      const json = parseBody(req)
      parsedBody = maskedActivationRequest(json)
      const r = await activate(req, json)
      institution = r.institution
      apiKey = r.apiKey
      body = r.response
      summary = r.summary
    } else if (route?.def.public) {
      const json = parseBody(req)
      parsedBody = loggedBody(route.def.id, json)
      const r = route.def.id === 'pending-changes' ? listPendingChanges(req) : await approvePendingChange(req, route.params.id, json)
      institution = r.institution
      body = r.response
      logged = r.logged
      summary = r.summary
    } else {
      const auth = await authenticate(req)
      authenticated = true
      institution = auth.institution
      apiKey = auth.apiKey
      if (!route) throw new ApiError('NOT_FOUND', `找不到 ${req.method.toUpperCase()} ${pathname}`)
      const json = ROUTES_WITH_BODY.has(route.def.id) ? parseBody(req) : {}
      parsedBody = loggedBody(route.def.id, json)
      const ctx: Ctx = { institution, apiKey, params: route.params, query, body: json, rawBody: req.body ?? '', headers: req.headers, ip: req.ip, requestId, summary: route.def.name }
      body = await handlers[route.def.id](ctx)
      summary = ctx.summary
      reference = ctx.reference
    }
  } catch (e) {
    if (e instanceof ApiError) {
      status = e.status
      errorCode = e.code
      errorMessage = e.message
    } else {
      status = 500
      errorCode = 'INTERNAL_ERROR'
      errorMessage = e instanceof Error ? e.message : '系統內部錯誤'
    }
    summary = summary || `${route ? `${route.def.name} 失敗` : '未知路徑'}：${errorMessage}`
    body = { error: { code: errorCode, message: errorMessage }, requestId }
  }

  const latencyMs = Math.round(performance.now() - started)
  // 速率限制在認證全部通過後才計算：認證沒過的回應不帶標頭；啟用與自助凍結不帶（後端只有凍結被拒到額度用完的 429 才帶，示範模式不模擬限速）。
  const uncounted = !!route?.def.public || route?.def.id === 'suspend'
  const headers: Record<string, string> = { 'Content-Type': 'application/json', 'X-Request-Id': requestId }
  if (authenticated && !uncounted) {
    headers['X-RateLimit-Limit'] = String(RATE_LIMIT)
    headers['X-RateLimit-Remaining'] = String(RATE_LIMIT - 1)
  }
  // 回應裡的 API Key 明文不落日誌。
  const loggedResponse = body && typeof body === 'object' && 'secret' in (body as Record<string, unknown>) ? { ...(body as Record<string, unknown>), secret: '（僅回傳一次，不留存）' } : status < 400 && logged ? logged : body
  const entry: CallLog = {
    id: requestId, at: now(), institutionId: institution?.id, apiKeyId: apiKey?.id,
    method: req.method.toUpperCase(), path: req.path, endpoint: route?.def.name ?? `${req.method.toUpperCase()} ${pathname}`,
    status, ok: status < 400, errorCode, errorMessage, latencyMs, ip: req.ip, reference, summary,
    request: {
      headers: {
        ...(route?.def.public ? {} : { 'X-API-Key': apiKeyHeader ? (apiKey ? apiKey.hint : '（無效的 API Key）') : '（未提供）' }),
        ...(route?.def.name === 'POST /v1/sign' && header(req.headers, 'Idempotency-Key') ? { 'Idempotency-Key': maskSecrets(header(req.headers, 'Idempotency-Key')!) } : {}),
      },
      body: parsedBody ?? null,
    },
    response: loggedResponse,
  }
  const log = JSON.parse(maskSecrets(JSON.stringify(entry))) as CallLog
  setState((s) => ({
    ...s,
    callLogs: [log, ...s.callLogs],
    apiKeys: apiKey && !route?.def.public ? s.apiKeys.map((k) => (k.id === apiKey!.id ? { ...k, lastUsedAt: log.at } : k)) : s.apiKeys,
  }))
  return { status, headers, body }
}
