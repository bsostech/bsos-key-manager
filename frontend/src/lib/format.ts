import type { CallLogFilters } from '@/api/logs'

/** 時間一律以台北時間顯示（管理員可能在其他時區開啟）。 */
const TPE = 'Asia/Taipei'

const dateTimeFmt = new Intl.DateTimeFormat('zh-TW', {
  timeZone: TPE, hourCycle: 'h23',
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit',
})
const dateFmt = new Intl.DateTimeFormat('zh-TW', { timeZone: TPE, year: 'numeric', month: '2-digit', day: '2-digit' })

function parts(fmt: Intl.DateTimeFormat, iso: string) {
  const map: Record<string, string> = {}
  for (const p of fmt.formatToParts(new Date(iso))) map[p.type] = p.value
  return map
}

export function fmtDateTime(iso?: string | null): string {
  if (!iso) return '—'
  const p = parts(dateTimeFmt, iso)
  return `${p.year}-${p.month}-${p.day} ${p.hour}:${p.minute}:${p.second}`
}

export function fmtDate(iso?: string | null): string {
  if (!iso) return '—'
  const p = parts(dateFmt, iso)
  return `${p.year}-${p.month}-${p.day}`
}

/** 相對時間（「3 分鐘前」），用於最後使用時間這類提示。 */
export function fmtRelative(iso?: string | null): string {
  if (!iso) return '—'
  const diff = Date.now() - new Date(iso).getTime()
  const m = Math.round(diff / 60_000)
  if (m < 1) return '剛剛'
  if (m < 60) return `${m} 分鐘前`
  const h = Math.round(m / 60)
  if (h < 24) return `${h} 小時前`
  const d = Math.round(h / 24)
  if (d < 30) return `${d} 天前`
  return fmtDate(iso)
}

export function shortAddress(addr?: string | null, head = 6, tail = 4): string {
  if (!addr) return '—'
  if (addr.length <= head + tail + 2) return addr
  return `${addr.slice(0, head)}…${addr.slice(-tail)}`
}

/** 台北日期（YYYY-MM-DD）→ 當日 00:00 / 23:59:59.999 的 ISO，供日期區間篩選。 */
export function tpeDayStart(ymd: string): string {
  return new Date(`${ymd}T00:00:00+08:00`).toISOString()
}
export function tpeDayEnd(ymd: string): string {
  return new Date(`${ymd}T23:59:59.999+08:00`).toISOString()
}

export function todayTpe(): string {
  return fmtDate(new Date().toISOString())
}

/** 近 7 天含今天的台北日期區間，依瀏覽器的時鐘：紀錄頁的預設篩選，以及 mock 的客戶詳情（prod 的客戶詳情區間由後端回傳，見 recentCalls）。 */
export function recentWeekTpe(): Pick<CallLogFilters, 'from' | 'to'> {
  const to = todayTpe()
  return { from: fmtDate(new Date(new Date(tpeDayStart(to)).getTime() - 6 * 86_400_000).toISOString()), to }
}

/** 統一編號檢核（財政部 2023 年起之規則：加權和除以 5 餘 0；第 7 碼為 7 時放寬）。 */
export function isValidTaxId(id: string): boolean {
  if (!/^\d{8}$/.test(id)) return false
  const weights = [1, 2, 1, 2, 1, 2, 4, 1]
  let sum = 0
  for (let i = 0; i < 8; i++) {
    const p = Number(id[i]) * weights[i]
    sum += Math.floor(p / 10) + (p % 10)
  }
  if (sum % 5 === 0) return true
  return id[6] === '7' && (sum + 1) % 5 === 0
}

export function isValidEmail(s: string): boolean {
  return /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(s)
}

/** IPv4 或 IPv4 CIDR（如 203.0.113.10、198.51.100.0/28）。 */
export function isValidIpOrCidr(s: string): boolean {
  const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?:\/(\d{1,2}))?$/.exec(s.trim())
  if (!m) return false
  for (let i = 1; i <= 4; i++) if (Number(m[i]) > 255) return false
  if (m[5] !== undefined && Number(m[5]) > 32) return false
  return true
}

function ipToInt(ip: string): number {
  return ip.split('.').reduce((acc, o) => (acc << 8) + Number(o), 0) >>> 0
}

/** 來源 IP 是否在白名單內；清單為空＝不限制。 */
export function ipAllowed(ip: string, list: string[]): boolean {
  if (list.length === 0) return true
  if (!isValidIpOrCidr(ip)) return false
  const target = ipToInt(ip)
  return list.some((entry) => {
    const [base, bits] = entry.split('/')
    const prefix = bits === undefined ? 32 : Number(bits)
    if (prefix === 0) return true
    const mask = (~0 << (32 - prefix)) >>> 0
    return (ipToInt(base) & mask) === (target & mask)
  })
}

export function clampPage(n: unknown, fallback: number, max: number): number {
  const v = Number(n)
  if (!Number.isFinite(v) || v < 1) return fallback
  return Math.min(Math.floor(v), max)
}
