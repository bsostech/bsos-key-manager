/**
 * 呼叫後台 API 的共用部分。登入狀態在 HttpOnly 的 cookie，瀏覽器自動帶；
 * 所有請求加 X-Custody-Admin 標頭（後端擋跨站請求用）。前端與後端必須同源：開發時由 Vite 代理轉給後端。
 */
export class ApiError extends Error {
  status = 0
  code = 'UNKNOWN'
  lockedUntil?: string
  retryAfter?: number
}

function apiError(status: number, code: string, message: string, extra?: { lockedUntil?: string; retryAfter?: number }): ApiError {
  const e = new ApiError(message)
  e.status = status
  e.code = code
  e.lockedUntil = extra?.lockedUntil
  e.retryAfter = extra?.retryAfter
  return e
}

type Listener = (code: string) => void
const sessionLostListeners = new Set<Listener>()

/** 登入狀態失效（逾時、被登出、鎖定）時通知畫面回到登入頁；code 是後端的錯誤代碼。 */
export function onSessionLost(fn: Listener): () => void {
  sessionLostListeners.add(fn)
  return () => { sessionLostListeners.delete(fn) }
}

/** 第幾次登入，登入完成時加一。登入失效與鎖定只算給發出請求時的那一次登入：上一次登入留在路上的請求晚到，不能把新的登入踢回登入頁。 */
let loginCount = 0

export function markLogin(): void {
  loginCount += 1
}

let lockedUntilValue: string | null = null

/** 後端回報的鎖定時間（423 ACCOUNT_LOCKED）；過了就當作沒鎖。 */
export function currentLock(): string | null {
  if (lockedUntilValue && lockedUntilValue <= new Date().toISOString()) lockedUntilValue = null
  return lockedUntilValue
}

const networkError = () => apiError(0, 'NETWORK', '無法連線到後台，請確認服務是否正常。')

async function send(method: string, path: string, body?: unknown, opts?: RequestOptions): Promise<Response> {
  try {
    return await fetch(path, {
      method,
      credentials: 'same-origin',
      headers: { 'X-Custody-Admin': '1', ...(body === undefined ? {} : { 'Content-Type': 'application/json' }), Accept: 'application/json, text/csv', ...opts?.headers },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: opts?.signal,
    })
  } catch {
    throw networkError()
  }
}

async function fail(res: Response, loginAtSend: number): Promise<never> {
  let json: { error?: { code?: string; message?: string }; lockedUntil?: string } | null = null
  try {
    json = await res.json()
  } catch {
    /* 不是 JSON（例如代理層的錯誤頁）就用狀態碼 */
  }
  // 代理自己回的 502、503、504（沒有後端的錯誤格式）當成連不上；後端自己的 503（例如 HSM 暫時無法使用）有說明，照常顯示。
  if (!json?.error?.code && res.status >= 502 && res.status <= 504) throw networkError()
  const retry = Number(res.headers.get('Retry-After'))
  const e = apiError(res.status, json?.error?.code ?? 'UNKNOWN', json?.error?.message ?? `後台回應錯誤（HTTP ${res.status}）`, {
    lockedUntil: json?.lockedUntil,
    retryAfter: Number.isFinite(retry) && retry > 0 ? retry : undefined,
  })
  if (loginAtSend === loginCount) {
    if (e.code === 'ACCOUNT_LOCKED' && e.lockedUntil) lockedUntilValue = e.lockedUntil
    if (e.code === 'UNAUTHENTICATED' || e.code === 'SESSION_EXPIRED' || e.code === 'SESSION_IP_CHANGED' || e.code === 'ACCOUNT_LOCKED') sessionLostListeners.forEach((fn) => fn(e.code))
  }
  throw e
}

/** signal：中止這個請求，不論停在送出還是讀回應，都與連不上一樣丟 NETWORK；headers：另外加的標頭。 */
export interface RequestOptions { signal?: AbortSignal; headers?: Record<string, string> }

async function sendOk(method: string, path: string, body?: unknown, opts?: RequestOptions): Promise<Response> {
  const loginAtSend = loginCount
  const res = await send(method, path, body, opts)
  return res.ok ? res : fail(res, loginAtSend)
}

export async function request<T = Record<string, unknown>>(method: string, path: string, body?: unknown, opts?: RequestOptions): Promise<T> {
  const res = await sendOk(method, path, body, opts)
  try {
    return (await res.json()) as T
  } catch (e) {
    // 讀回應讀到一半被中止：與送出時被中止相同。其他的讀取失敗照原樣丟出。
    if (opts?.signal?.aborted) throw networkError()
    throw e
  }
}

export async function download(path: string, body: unknown): Promise<{ blob: Blob; filename: string }> {
  const res = await sendOk('POST', path, body)
  const disposition = res.headers.get('Content-Disposition') ?? ''
  const match = /filename\*?=(?:UTF-8'')?"?([^";]+)"?/i.exec(disposition)
  return { blob: await res.blob(), filename: match ? decodeURIComponent(match[1]) : 'export.csv' }
}
