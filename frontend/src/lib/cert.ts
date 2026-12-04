import { fmtDate, todayTpe } from '@/lib/format'

/** 客戶端憑證到期提醒：到期前這麼多天開始標示與通知。 */
export const CERT_WARN_DAYS = 30

/**
 * 列表與客戶資料的到期標示，兩處的字樣只在這裡組：列表在前面加「憑證」（prefix），客戶資料不加。
 * 天數＝到期日減今天，兩個都是台北日期：到期日當天是「今天到期」，隔天起「已過期」。還不需要提醒時回 null。
 */
export function certExpiryNotice(expiresOn: string, prefix = '', today = todayTpe()): { tone: 'warning' | 'danger'; label: string } | null {
  // 只認 YYYY-MM-DD；其他寫法（例如年份不是四位數）不標示，免得算出小數或依瀏覽器時區解析
  if (!DAY.test(expiresOn)) return null
  // YYYY-MM-DD 一律解析成 UTC 午夜，相減剛好是整數天
  const days = (Date.parse(expiresOn) - Date.parse(today)) / 86_400_000
  if (!(days <= CERT_WARN_DAYS)) return null
  if (days < 0) return { tone: 'danger', label: `${prefix}已過期` }
  if (days === 0) return { tone: 'warning', label: `${prefix}今天到期` }
  return { tone: 'warning', label: `${prefix}${prefix && ' '}${days} 天後到期` }
}

/** 台北日期的寫法：西元年四位數。 */
export const DAY = /^\d{4}-\d{2}-\d{2}$/

/** 憑證欄位讀出來的東西：整張憑證（連到期日與主體），或只有指紋。指紋是 64 碼大寫十六進位，不含冒號。 */
export type CertInput =
  | { kind: 'certificate'; fingerprint: string; /** 台北日期 YYYY-MM-DD */ expiresOn: string; subject: string }
  | { kind: 'fingerprint'; fingerprint: string }

const BEGIN = '-----BEGIN CERTIFICATE-----'
const END = '-----END CERTIFICATE-----'

/**
 * 讀管理員貼上的內容；看不懂回 null。
 * 有 PEM 區塊就當憑證：只能剛好一張，前後的文字（easy-rsa 的 .crt 開頭那段說明）不管；指紋是 DER 的 SHA-256。
 * 區塊裡不是一張讀得懂的 X.509 憑證（例如標成 CERTIFICATE 的 CSR、金鑰）一律看不懂，不拿它算指紋：
 * 那組「指紋」不屬於任何憑證，登記了客戶也連不上。
 * 沒有 PEM 區塊就當指紋：只能有十六進位、冒號與空白，去掉冒號與空白後剛好 64 碼；
 * openssl x509 -fingerprint -sha256 印的整行（開頭的「sha256 Fingerprint=」）也收。
 */
export async function readCertInput(text: string): Promise<CertInput | null> {
  if (text.includes(BEGIN) || text.includes(END)) {
    const blocks = text.split(BEGIN).slice(1)
    if (blocks.length !== 1 || text.split(END).length !== 2 || !blocks[0].includes(END)) return null
    const der = base64Bytes(blocks[0].slice(0, blocks[0].indexOf(END)))
    if (!der || !isOneSequence(der)) return null
    const fingerprint = hex(new Uint8Array(await crypto.subtle.digest('SHA-256', der)))
    try {
      const { notAfter, subject } = readX509(der)
      return { kind: 'certificate', fingerprint, expiresOn: taipeiDay(notAfter), subject }
    } catch {
      return null
    }
  }
  const trimmed = text.trim().replace(/^sha-?256\s+fingerprint\s*=\s*/i, '')
  if (!/^[0-9a-fA-F:\s]+$/.test(trimmed)) return null
  const fingerprint = trimmed.replace(/[:\s]/g, '').toUpperCase()
  return fingerprint.length === 64 ? { kind: 'fingerprint', fingerprint } : null
}

/** 9999 年的最後一刻（台北時間）。憑證寫 99991231235959Z 表示沒有到期日，換成台北時間會跨到五位數的年份。 */
const LAST_DAY = '9999-12-31'
const LAST_MOMENT = Date.UTC(9999, 11, 31, 15, 59, 59, 999)

function taipeiDay(ms: number): string {
  if (ms > LAST_MOMENT) return LAST_DAY
  const day = fmtDate(new Date(ms).toISOString())
  if (!DAY.test(day)) throw new Error('到期日超出範圍')
  return day
}

function base64Bytes(b64: string): Uint8Array<ArrayBuffer> | null {
  try {
    return Uint8Array.from(atob(b64.replace(/\s+/g, '')), (c) => c.charCodeAt(0))
  } catch {
    return null
  }
}

/** 一個 DER 元素：tag、元素開頭（pos）、內容的起訖（end 不含）。 */
interface Tlv { tag: number; pos: number; start: number; end: number }

const INTEGER = 0x02
const OID = 0x06
const SEQUENCE = 0x30
const SET = 0x31
const UTC_TIME = 0x17
const GENERALIZED_TIME = 0x18

function readTlv(der: Uint8Array, pos: number, limit: number): Tlv {
  if (pos + 2 > limit) throw new Error('DER 截斷')
  const tag = der[pos]
  if ((tag & 0x1f) === 0x1f) throw new Error('不支援多位元組的 tag')
  let length = der[pos + 1]
  let start = pos + 2
  if (length & 0x80) {
    const n = length & 0x7f
    // n 為 0 是不定長度，DER 不允許
    if (n === 0 || n > 4 || start + n > limit) throw new Error('DER 長度不合法')
    length = 0
    for (let i = 0; i < n; i++) length = length * 256 + der[start + i]
    start += n
  }
  if (start + length > limit) throw new Error('DER 截斷')
  return { tag, pos, start, end: start + length }
}

function children(der: Uint8Array, parent: Tlv): Tlv[] {
  const out: Tlv[] = []
  for (let pos = parent.start; pos < parent.end; pos = out[out.length - 1].end) out.push(readTlv(der, pos, parent.end))
  return out
}

/** 整段剛好是一個 SEQUENCE；連這個都不是的就不是憑證。 */
function isOneSequence(der: Uint8Array): boolean {
  try {
    const outer = readTlv(der, 0, der.length)
    return outer.tag === SEQUENCE && outer.end === der.length
  } catch {
    return false
  }
}

/** Certificate 的第一個欄位 tbsCertificate：[0] 版本（可省略）、序號、簽章演算法、發行者、有效期間、主體……。 */
function readX509(der: Uint8Array): { notAfter: number; subject: string } {
  const [tbs] = children(der, readTlv(der, 0, der.length))
  if (tbs?.tag !== SEQUENCE) throw new Error('不是 X.509 憑證')
  const fields = children(der, tbs)
  const [serial, signature, issuer, validity, subject] = fields.slice(fields[0]?.tag === 0xa0 ? 1 : 0)
  if (serial?.tag !== INTEGER || signature?.tag !== SEQUENCE || issuer?.tag !== SEQUENCE || validity?.tag !== SEQUENCE || subject?.tag !== SEQUENCE) {
    throw new Error('不是 X.509 憑證')
  }
  const times = children(der, validity)
  if (times.length !== 2) throw new Error('有效期間不合法')
  return { notAfter: readTime(der, times[1]), subject: readName(der, subject) }
}

/** UTCTime（YYMMDDHHMMSSZ，YY 50 以上是 19YY）或 GeneralizedTime（YYYYMMDDHHMMSSZ），回 epoch 毫秒。 */
function readTime(der: Uint8Array, t: Tlv): number {
  const s = latin1(der.subarray(t.start, t.end))
  const m = t.tag === UTC_TIME ? /^(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})Z$/.exec(s)
    : t.tag === GENERALIZED_TIME ? /^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})Z$/.exec(s)
    : null
  if (!m) throw new Error('時間格式不合法')
  const [year, month, day, hour, minute, second] = m.slice(1).map(Number)
  const fullYear = t.tag === UTC_TIME ? (year >= 50 ? 1900 : 2000) + year : year
  // Date.UTC 把 0 到 99 年當成 19xx，另外設一次；不存在的時間（2 月 30 日、13 月、24 時）會被進位，進位了就不收
  const date = new Date(Date.UTC(2000, month - 1, 1, hour, minute, second))
  date.setUTCFullYear(fullYear, month - 1, day)
  const same = date.getUTCFullYear() === fullYear && date.getUTCMonth() === month - 1 && date.getUTCDate() === day
    && date.getUTCHours() === hour && date.getUTCMinutes() === minute && date.getUTCSeconds() === second
  if (!same) throw new Error('時間不存在')
  return date.getTime()
}

/** 常見屬性的簡稱（與 openssl 相同）；表上沒有的寫點分 OID。 */
const ATTRIBUTE_NAMES: Record<string, string> = {
  '2.5.4.3': 'CN', '2.5.4.4': 'SN', '2.5.4.5': 'serialNumber', '2.5.4.6': 'C', '2.5.4.7': 'L', '2.5.4.8': 'ST', '2.5.4.9': 'street',
  '2.5.4.10': 'O', '2.5.4.11': 'OU', '2.5.4.12': 'title', '2.5.4.15': 'businessCategory', '2.5.4.17': 'postalCode', '2.5.4.42': 'GN',
  '2.5.4.43': 'initials', '2.5.4.46': 'dnQualifier', '2.5.4.65': 'pseudonym', '2.5.4.97': 'organizationIdentifier',
  '1.2.840.113549.1.9.1': 'emailAddress', '0.9.2342.19200300.100.1.25': 'DC', '0.9.2342.19200300.100.1.1': 'UID',
}

/**
 * Name 寫成 RFC 2253 的字串：最後一個 RDN 在最前面（CN=…,O=…,C=TW），同一個 RDN 的多個屬性以 + 連接。
 * 同一個 RDN 裡的屬性也倒過來排，與 openssl -nameopt RFC2253 的排法相同；常見的屬性兩邊寫法一樣，
 * 表上沒有的屬性這裡寫 OID 加十六進位，openssl 認得的會印名稱。
 */
function readName(der: Uint8Array, name: Tlv): string {
  return children(der, name).reverse().map((rdn) => {
    if (rdn.tag !== SET) throw new Error('RDN 不合法')
    return children(der, rdn).reverse().map((attr) => {
      if (attr.tag !== SEQUENCE) throw new Error('屬性不合法')
      const [type, value] = children(der, attr)
      if (type?.tag !== OID || !value) throw new Error('屬性不合法')
      const oid = readOid(der.subarray(type.start, type.end))
      const short = ATTRIBUTE_NAMES[oid]
      const text = short === undefined ? null : readString(der, value)
      // 認不得的屬性、不是字串的值，依 RFC 2253 寫成 # 加上整個元素 DER 的十六進位
      return `${short ?? oid}=${text === null ? `#${hex(der.subarray(value.pos, value.end))}` : escapeRfc2253(text)}`
    }).join('+')
  }).join(',')
}

function readOid(bytes: Uint8Array): string {
  if (bytes.length === 0 || bytes[bytes.length - 1] & 0x80) throw new Error('OID 不合法')
  const arcs: bigint[] = []
  let value = 0n
  for (const b of bytes) {
    value = (value << 7n) | BigInt(b & 0x7f)
    if (b & 0x80) continue
    // 第一個數字同時編了前兩段：40 × X + Y，X 只有 0、1、2
    if (arcs.length === 0) arcs.push(value < 80n ? value / 40n : 2n, value < 80n ? value % 40n : value - 80n)
    else arcs.push(value)
    value = 0n
  }
  return arcs.join('.')
}

/** 字串型別的值；不是字串型別回 null。 */
function readString(der: Uint8Array, t: Tlv): string | null {
  const bytes = der.subarray(t.start, t.end)
  switch (t.tag) {
    case 0x0c: // UTF8String
      return new TextDecoder('utf-8', { fatal: true }).decode(bytes)
    case 0x13: // PrintableString
    case 0x14: // TeletexString（與 openssl 一樣當 Latin-1）
    case 0x16: // IA5String
      return latin1(bytes)
    case 0x1e: // BMPString
      return new TextDecoder('utf-16be', { fatal: true }).decode(bytes)
    default:
      return null
  }
}

/** RFC 2253 的跳脫：, + " \ < > ; 前加反斜線，開頭的 # 或空白、結尾的空白也是；控制字元寫成 \XX。 */
function escapeRfc2253(s: string): string {
  return s
    .replace(/[,+"\\<>;]/g, '\\$&')
    .replace(/[\x00-\x1f\x7f]/g, (c) => `\\${c.charCodeAt(0).toString(16).toUpperCase().padStart(2, '0')}`)
    .replace(/^[ #]/, '\\$&')
    .replace(/ $/, '\\ ')
}

function latin1(bytes: Uint8Array): string {
  // 不用展開運算子：很長的值會超過引數個數上限
  return Array.from(bytes, (b) => String.fromCharCode(b)).join('')
}

function hex(bytes: Uint8Array): string {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('').toUpperCase()
}
