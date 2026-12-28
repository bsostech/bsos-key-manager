/**
 * 示範資料：五家客戶、近 30 天呼叫紀錄、管理員操作紀錄。
 * 公司名稱皆為虛構；統一編號只是通過檢核的示範值。
 */
import { ACTIVATION_HOURS, CHANGE_COOLDOWN_HOURS, formatFingerprint } from '@/api/shared'
import { fmtDateTime, shortAddress } from '@/lib/format'
import { ENDPOINT_BY_ID } from './endpoints'
import { hsm } from './hsm'
import { defaultMailNotifications } from './mail-defaults'
import { demoApprovals, SEED_LOCK_KEYS } from './sign-lock'
import { activationHint, keyHint, maskedActivationRequest, newActivationCode, newApiKeySecret, newId, randomHex, sha256Hex } from './ids'
import type { ActivationCode, AdminLog, ApiKey, CallLog, ClientCert, EndedChange, Hex, Institution, MailDelivery, SignRequest, SigningAddress, State } from './types'

function mulberry32(seed: number) {
  return () => {
    seed |= 0; seed = (seed + 0x6d2b79f5) | 0
    let t = Math.imul(seed ^ (seed >>> 15), 1 | seed)
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

const rand = mulberry32(20261024)
const pick = <T,>(arr: T[]): T => arr[Math.floor(rand() * arr.length)]
const chance = (p: number) => rand() < p
const between = (min: number, max: number) => Math.round(min + rand() * (max - min))

function iso(date: string, time = '09:00:00'): string {
  return new Date(`${date}T${time}+08:00`).toISOString()
}
const addMinutes = (isoStr: string, m: number) => new Date(new Date(isoStr).getTime() + m * 60_000).toISOString()

interface InstitutionSeed {
  code: string
  name: string
  taxId: string
  contactName: string
  contactEmail: string
  contactPhone?: string
  note?: string
  createdAt: string
  /** 是否示範「曾變更地址」（保留一筆歷史） */
  changedAddress?: boolean
  ipAllowlist: string[]
  /** 每日呼叫量（約） */
  dailyCalls: number
  suspendedAt?: string
  suspendReason?: string
  certExpires: string
  /** 示範簽核鎖：目前的簽名地址要求簽核鎖（登記 3 個，每一個都要簽） */
  signLock?: boolean
}

/** 台北今天往後 n 天的日期（YYYY-MM-DD）。示範「憑證即將到期」用相對日期，不會因為示範日期往後而變成已過期。 */
const taipeiDatePlus = (days: number) => new Date(Date.now() + 8 * 3_600_000 + days * 86_400_000).toISOString().slice(0, 10)

const INSTITUTIONS: InstitutionSeed[] = [
  { code: 'IN-0001', name: '晨欣數位資產股份有限公司', taxId: '25808527', contactName: '陳怡君', contactEmail: 'it-ops@chenxin.example', contactPhone: '02-2700-1234', note: '簽名服務串接', createdAt: iso('2026-08-12', '10:12:00'), changedAddress: true, ipAllowlist: ['203.0.113.10', '203.0.113.11'], dailyCalls: 26, certExpires: '2027-08-11', signLock: true },
  { code: 'IN-0002', name: '鼎沅支付科技股份有限公司', taxId: '29512228', contactName: '張建宏', contactEmail: 'blockchain@dingyuan.example', contactPhone: '02-2311-5678', createdAt: iso('2026-08-25', '14:30:00'), ipAllowlist: ['198.51.100.0/28'], dailyCalls: 12, certExpires: '2027-08-24' },
  { code: 'IN-0003', name: '寰禹資產管理股份有限公司', taxId: '39388764', contactName: '林雅婷', contactEmail: 'api@huanyu.example', createdAt: iso('2026-09-10', '11:05:00'), ipAllowlist: ['198.51.100.78'], dailyCalls: 8, certExpires: taipeiDatePlus(20) },
  { code: 'IN-0004', name: '青杉國際貿易股份有限公司', taxId: '43092465', contactName: '王志明', contactEmail: 'ops@qingshan.example', contactPhone: '02-8780-2468', createdAt: iso('2026-09-02', '15:40:00'), ipAllowlist: ['192.0.2.40'], dailyCalls: 5, certExpires: '2027-09-01', suspendedAt: iso('2026-10-15', '16:20:00'), suspendReason: '契約到期，待續約後恢復' },
  { code: 'IN-0005', name: '北宸能源股份有限公司', taxId: '57907269', contactName: '黃淑芬', contactEmail: 'dev@beichen.example', createdAt: iso('2026-10-20', '10:00:00'), ipAllowlist: ['203.0.113.77'], dailyCalls: 3, certExpires: '2027-10-19' },
]

/** 依端點權重挑選（簽名為主）。 */
const ENDPOINT_WEIGHTS: [string, number][] = [
  ['sign', 62], ['sign-requests', 14], ['sign-request', 6], ['addresses', 7], ['ping', 8], ['api-keys', 3],
]
function pickEndpoint(): string {
  const total = ENDPOINT_WEIGHTS.reduce((s, [, w]) => s + w, 0)
  let r = rand() * total
  for (const [id, w] of ENDPOINT_WEIGHTS) {
    if ((r -= w) <= 0) return id
  }
  return 'sign'
}

const FOREIGN_IPS = ['192.0.2.9', '192.0.2.118', '203.0.113.130']

function sampleIp(t: InstitutionSeed): string {
  const entry = pick(t.ipAllowlist)
  if (!entry.includes('/')) return entry
  const base = entry.split('/')[0].split('.').map(Number)
  base[3] = base[3] + between(1, 14)
  return base.join('.')
}

function randomTimeOfDay(day: string): string {
  // 八成在上班時段，其餘散落夜間批次。
  const hour = chance(0.8) ? between(8, 17) : pick([0, 1, 2, 22, 23])
  return iso(day, `${String(hour).padStart(2, '0')}:${String(between(0, 59)).padStart(2, '0')}:${String(between(0, 59)).padStart(2, '0')}`)
}

function dayList(fromIso: string, toIso: string): string[] {
  const days: string[] = []
  const d = new Date(fromIso)
  d.setUTCHours(0, 0, 0, 0)
  while (d.toISOString() <= toIso) {
    days.push(new Date(d.getTime() + 8 * 3_600_000).toISOString().slice(0, 10))
    d.setUTCDate(d.getUTCDate() + 1)
  }
  return days
}

type RawLog = Omit<AdminLog, 'id' | 'seq'>

export async function buildSeed(): Promise<State> {
  const nowIso = new Date().toISOString()
  const institutions: Institution[] = []
  const addresses: SigningAddress[] = []
  const activationCodes: ActivationCode[] = []
  const apiKeys: ApiKey[] = []
  const signRequests: SignRequest[] = []
  const callLogs: CallLog[] = []
  const rawLogs: RawLog[] = []
  const demoSecrets: Record<string, string> = {}

  const admin = { admin: 'admin', adminName: '系統管理員', ip: '10.20.30.5' }
  const system = { admin: 'system', adminName: '系統', ip: '-' }
  const log = (at: string, entry: Omit<RawLog, 'at' | 'admin' | 'adminName' | 'ip'>, who = admin) => rawLogs.push({ at, ...who, ...entry })

  // 已結束的變更（冷卻期）：申請與結案的操作紀錄寫法與 admin-api.ts 相同
  const endedChanges: EndedChange[] = []
  const cooldownEnd = (at: string) => new Date(Date.parse(at) + CHANGE_COOLDOWN_HOURS * 3_600_000).toISOString()
  const scheduledNote = (id: string, at: string) => `冷卻期 ${CHANGE_COOLDOWN_HOURS} 小時，${fmtDateTime(cooldownEnd(at))} 生效（變更編號 ${id}）`
  const endChange = (institutionId: string, kind: EndedChange['kind'], summary: string, requestedAt: string, end: Pick<EndedChange, 'status' | 'reason' | 'closedAt' | 'closedBy' | 'note'>, id = newId('chg')): EndedChange => {
    const c: EndedChange = { id, institutionId, kind, summary, requestedBy: admin.admin, requestedAt, effectiveAt: cooldownEnd(requestedAt), ...end }
    endedChanges.push(c)
    return c
  }

  async function makeKey(institutionId: string, createdAt: string, createdBy: ApiKey['createdBy']): Promise<ApiKey> {
    const secret = newApiKeySecret()
    const key: ApiKey = { id: newId('key'), institutionId, hint: keyHint(secret), hash: await sha256Hex(secret), status: 'active', createdAt, createdBy }
    demoSecrets[key.id] = secret
    return key
  }

  for (const seed of INSTITUTIONS) {
    const institutionId = newId('ins')
    const institution: Institution = {
      id: institutionId, code: seed.code, name: seed.name, taxId: seed.taxId,
      contactName: seed.contactName, contactEmail: seed.contactEmail, contactPhone: seed.contactPhone, note: seed.note,
      status: seed.suspendedAt ? 'suspended' : 'active',
      createdAt: seed.createdAt, updatedAt: seed.suspendedAt ?? seed.createdAt,
      suspendedAt: seed.suspendedAt, suspendReason: seed.suspendReason,
      ipAllowlist: seed.ipAllowlist, ipAllowlistUpdatedAt: seed.createdAt,
      suspendedBy: seed.suspendedAt ? 'admin' : undefined,
      clientCert: { fingerprint: randomHex(32).slice(2).toUpperCase(), subject: `CN=${seed.name}, O=${seed.name}, C=TW`, expiresAt: seed.certExpires, registeredAt: seed.createdAt } satisfies ClientCert,
    }
    institutions.push(institution)
    const target = { targetId: institutionId, targetName: institution.name }

    log(addMinutes(seed.createdAt, -6), { action: '登入', detail: '登入管理後台', result: 'ok' })
    log(seed.createdAt, { action: '新增客戶', detail: `統一編號 ${seed.taxId}，聯絡人 ${seed.contactName}`, result: 'ok', ...target })
    log(addMinutes(seed.createdAt, 1), { action: '登記客戶端憑證', detail: `指紋 ${institution.clientCert!.fingerprint.match(/.{1,2}/g)!.slice(0, 8).join(':')}…，到期 ${seed.certExpires}`, result: 'ok', ...target })

    const first = hsm.generateKeySync(`KM-SIGN-${seed.code}-1`, seed.createdAt)
    const firstAddress: SigningAddress = { id: newId('adr'), institutionId, keyId: first.keyId, address: first.address, publicKey: first.publicKey, status: 'active', createdAt: seed.createdAt }
    addresses.push(firstAddress)
    log(addMinutes(seed.createdAt, 2), { action: '新增簽名地址', detail: `${first.address}（HSM 金鑰代號 ${first.keyId}）`, result: 'ok', ...target })
    if (seed.signLock) {
      // 示範簽核鎖：客戶的簽核流程分經辦、覆核、放行三關，各持一把簽核鎖，每一筆簽名三把都要簽。
      // 設在第一個地址上；之後變更地址時設定複製到新地址（舊地址的設定保留供查詢）
      const at = iso('2026-08-20', '14:10:00')
      const lockAddresses = Object.keys(SEED_LOCK_KEYS) as Hex[]
      const notes = ['經辦', '覆核', '放行']
      firstAddress.signLock = { required: true, updatedAt: addMinutes(at, 4), keys: lockAddresses.map((lockAddress, i) => ({ id: newId('slk'), lockAddress, note: notes[i], boundAt: addMinutes(at, i + 1) })) }
      log(addMinutes(at, -3), { action: '登入', detail: '登入管理後台', result: 'ok' })
      lockAddresses.forEach((a, i) => log(addMinutes(at, i + 1), { action: '新增簽核鎖位址', detail: `${a}（${notes[i]}），簽名地址 ${shortAddress(firstAddress.address)}`, result: 'ok', ...target }))
      log(addMinutes(at, 4), { action: '開啟簽核鎖', detail: `開啟（登記 ${lockAddresses.length} 個，每一個都要簽），簽名地址 ${shortAddress(firstAddress.address)}`, result: 'ok', ...target })
      log(addMinutes(at, 9), { action: '登出', detail: '登出管理後台', result: 'ok' })
    }
    if (seed.changedAddress) {
      // 示範「變更地址」：舊地址保留為歷史，新地址接手。
      const at = iso('2026-09-05', '09:48:00')
      const next = hsm.generateKeySync(`KM-SIGN-${seed.code}-2`, at)
      firstAddress.status = 'retired'
      firstAddress.retiredAt = at
      addresses.push({ id: newId('adr'), institutionId, keyId: next.keyId, address: next.address, publicKey: next.publicKey, status: 'active', createdAt: at, signLock: firstAddress.signLock })
      if (firstAddress.signLock) {
        // 變更地址前一天申請移除「放行」：還在冷卻期，換地址時當下結案為沒有生效（不轉到新地址）
        const key = firstAddress.signLock.keys[2]
        const what = `${key.lockAddress}（${key.note}）`
        const requestedAt = iso('2026-09-04', '15:20:00')
        const c = endChange(institutionId, 'sign-lock-key-remove', `移除簽核鎖位址 ${what}`, requestedAt, { status: 'failed', reason: 'address-changed', closedAt: at, closedBy: 'system', note: '簽名地址已變更' })
        log(addMinutes(requestedAt, -4), { action: '登入', detail: '登入管理後台', result: 'ok' })
        log(requestedAt, { action: '移除簽核鎖位址', detail: `待生效（${scheduledNote(c.id, requestedAt)}）：${what}，簽名地址 ${shortAddress(firstAddress.address)}`, result: 'ok', ...target })
        log(addMinutes(requestedAt, 6), { action: '登出', detail: '登出管理後台', result: 'ok' })
        log(at, { action: '移除簽核鎖位址', detail: `待生效的變更沒有生效（變更編號 ${c.id}，簽名地址變更）：${c.summary}；原因：簽名地址已變更`, result: 'failed', ...target }, system)
      }
      log(addMinutes(at, -5), { action: '登入', detail: '登入管理後台', result: 'ok' })
      const lockNote = firstAddress.signLock ? `；簽核鎖設定（要求、${firstAddress.signLock.keys.length} 個位址）複製到新地址` : ''
      log(at, { action: '變更簽名地址', detail: `${first.address} → ${next.address}（HSM 金鑰代號 ${next.keyId}）；原因：客戶更換系統，申請重新產生地址${lockNote}`, result: 'ok', ...target })
      log(addMinutes(at, 12), { action: '登出', detail: '登出管理後台', result: 'ok' })
    }
    log(addMinutes(seed.createdAt, 2), { action: '更新 IP 白名單', detail: seed.ipAllowlist.join('、'), result: 'ok', ...target })

    // 啟用碼：管理員產生 → 客戶隔日啟用換取第一把 API Key。
    const code = newActivationCode()
    const activatedAt = addMinutes(seed.createdAt, between(60, 26 * 60))
    const activation: ActivationCode = {
      id: newId('act'), institutionId, hint: activationHint(code), hash: await sha256Hex(code), status: 'activated',
      createdAt: addMinutes(seed.createdAt, 3), createdBy: 'admin', expiresAt: addMinutes(seed.createdAt, 72 * 60 + 3),
      activatedAt, activatedIp: sampleIp(seed),
    }
    log(activation.createdAt, { action: '產生啟用碼', detail: `${activation.hint}，72 小時內有效`, result: 'ok', ...target })
    const firstKey = await makeKey(institutionId, activatedAt, 'activation')
    activation.apiKeyId = firstKey.id
    activationCodes.push(activation)
    apiKeys.push(firstKey)
    callLogs.push({ id: newId('req'), at: activatedAt, institutionId, apiKeyId: firstKey.id, method: 'POST', path: '/v1/activate', endpoint: 'POST /v1/activate', status: 200, ok: true, latencyMs: between(40, 90), ip: activation.activatedIp!, summary: `以啟用碼 ${activation.hint} 換取第一把 API Key`, request: { headers: {}, body: maskedActivationRequest({ activationCode: code, taxId: seed.taxId }) }, response: { customerCode: seed.code, apiKey: { id: firstKey.id, hint: firstKey.hint }, secret: '（僅回傳一次，不留存）' } })
    log(addMinutes(seed.createdAt, 25), { action: '登出', detail: '登出管理後台', result: 'ok' })
  }

  // 寰禹（IN-0003）於 10/22 透過 API 輪替 API Key：舊 API Key 寬限中；更早一把因懷疑外洩由管理員重新產生啟用碼時撤銷。
  const huanyu = institutions[2]
  const huanyuFirst = apiKeys.find((k) => k.institutionId === huanyu.id)!
  const rotatedAt = iso('2026-10-22', '09:30:00')
  huanyuFirst.status = 'grace'
  huanyuFirst.graceUntil = new Date(Date.now() + 20 * 3_600_000).toISOString()
  huanyuFirst.createdAt = iso('2026-09-28', '11:40:00')
  const huanyuNew = await makeKey(huanyu.id, rotatedAt, 'institution')
  apiKeys.push(huanyuNew)
  const oldSecret = newApiKeySecret()
  apiKeys.push({ id: newId('key'), institutionId: huanyu.id, hint: keyHint(oldSecret), hash: await sha256Hex(oldSecret), status: 'revoked', createdAt: iso('2026-09-11', '09:05:00'), createdBy: 'activation', revokedAt: iso('2026-09-28', '10:00:00'), revokedBy: 'admin' })
  const huanyuAct = activationCodes.find((c) => c.institutionId === huanyu.id)!
  // 重新產生啟用碼走冷卻期：第一組客戶說抄錯，幾分鐘後再重發一次（第一筆被取代）；第二組客戶用目前的憑證提早同意後啟用
  const huanyuTarget = { targetId: huanyu.id, targetName: huanyu.name }
  const firstReissueAt = iso('2026-09-28', '10:00:00')
  const secondReissueAt = iso('2026-09-28', '10:04:00')
  const approvedAt = iso('2026-09-28', '11:35:00')
  const voidCode = newActivationCode()
  const voided: ActivationCode = { id: newId('act'), institutionId: huanyu.id, hint: activationHint(voidCode), hash: await sha256Hex(voidCode), status: 'superseded', createdAt: firstReissueAt, createdBy: 'admin', usableFrom: cooldownEnd(firstReissueAt), expiresAt: addMinutes(cooldownEnd(firstReissueAt), ACTIVATION_HOURS * 60) }
  const reissueCode = newActivationCode()
  const reissue: ActivationCode = { id: newId('act'), institutionId: huanyu.id, hint: activationHint(reissueCode), hash: await sha256Hex(reissueCode), status: 'activated', createdAt: secondReissueAt, createdBy: 'admin', usableFrom: approvedAt, expiresAt: addMinutes(approvedAt, ACTIVATION_HOURS * 60), activatedAt: iso('2026-09-28', '11:40:00'), activatedIp: '198.51.100.78', apiKeyId: huanyuFirst.id }
  huanyuAct.apiKeyId = apiKeys.at(-1)!.id
  activationCodes.push(voided, reissue)
  const supersededChange = endChange(huanyu.id, 'activation-reissue', `重新產生啟用碼：新啟用碼 ${voided.hint} 開始可以使用`, firstReissueAt,
    { status: 'cancelled', reason: 'superseded', closedAt: secondReissueAt, closedBy: admin.admin, note: '被新的啟用碼取代' })
  const approvedChange = endChange(huanyu.id, 'activation-reissue', `重新產生啟用碼：新啟用碼 ${reissue.hint} 開始可以使用`, secondReissueAt,
    { status: 'applied', reason: 'institution-approved', closedAt: approvedAt, closedBy: 'institution', note: '客戶提早同意' })
  log(iso('2026-09-28', '09:58:00'), { action: '登入', detail: '登入管理後台', result: 'ok' })
  log(firstReissueAt, { action: '產生啟用碼', detail: `客戶來電表示 API Key 外洩疑慮；${voided.hint}，${fmtDateTime(voided.usableFrom)} 起 ${ACTIVATION_HOURS} 小時內有效（${scheduledNote(supersededChange.id, firstReissueAt)}）；撤銷 ${keyHint(oldSecret)}`, result: 'ok', ...huanyuTarget })
  log(secondReissueAt, { action: '取消待生效的變更', detail: `${supersededChange.summary}（變更編號 ${supersededChange.id}）；被新的啟用碼取代，自動取消`, result: 'ok', ...huanyuTarget })
  log(secondReissueAt, { action: '產生啟用碼', detail: `客戶表示第一組啟用碼抄寫有誤，重新產生；${reissue.hint}，${fmtDateTime(cooldownEnd(secondReissueAt))} 起 ${ACTIVATION_HOURS} 小時內有效（${scheduledNote(approvedChange.id, secondReissueAt)}）`, result: 'ok', ...huanyuTarget })
  log(iso('2026-09-28', '10:09:00'), { action: '登出', detail: '登出管理後台', result: 'ok' })
  log(approvedAt, { action: '產生啟用碼', detail: `待生效的變更生效（變更編號 ${approvedChange.id}，客戶提早同意）：${approvedChange.summary}`, result: 'ok', ...huanyuTarget }, system)
  const approvePath = `/v1/pending-changes/${approvedChange.id}/approve`
  callLogs.push({ id: newId('req'), at: approvedAt, institutionId: huanyu.id, method: 'POST', path: approvePath, endpoint: 'POST /v1/pending-changes/{id}/approve', status: 200, ok: true, latencyMs: 64, ip: '198.51.100.78', summary: `提早同意待生效的變更 ${approvedChange.id}，已生效`, request: { headers: {}, body: { approvals: [] } }, response: { id: approvedChange.id, kind: approvedChange.kind, summary: approvedChange.summary, status: 'applied', closedAt: approvedAt } })

  // 鼎沅（IN-0002）更換客戶端憑證三次：第一次生效時新憑證已登記在北宸（套用失敗），第二次填錯到期日由管理員取消，第三次冷卻期到期生效
  const dingyuan = institutions[1]
  const dingyuanTarget = { targetId: dingyuan.id, targetName: dingyuan.name }
  const certRequest = (at: string, fingerprint: string, expiresAt: string, c: EndedChange, from: string) =>
    log(at, { action: '更換客戶端憑證', detail: `待生效（${scheduledNote(c.id, at)}）：${formatFingerprint(from).slice(0, 23)}… → ${formatFingerprint(fingerprint).slice(0, 23)}…，到期 ${expiresAt}`, result: 'ok', ...dingyuanTarget })
  const certSummary = (fingerprint: string, expiresAt: string) => `更換客戶端憑證：新憑證指紋 ${fingerprint.slice(0, 16)}…，到期 ${expiresAt}`
  const oldCert = dingyuan.clientCert!
  const takenFp = institutions[4].clientCert!.fingerprint
  const failedAt = iso('2026-10-19', '14:20:00')
  const failed = endChange(dingyuan.id, 'cert-replace', certSummary(takenFp, '2027-10-18'), failedAt,
    { status: 'failed', reason: 'cert-fingerprint-in-use', closedAt: addMinutes(cooldownEnd(failedAt), 0.2), closedBy: 'system', note: '新憑證的指紋已登記在另一家客戶' })
  log(addMinutes(failedAt, -3), { action: '登入', detail: '登入管理後台', result: 'ok' })
  certRequest(failedAt, takenFp, '2027-10-18', failed, oldCert.fingerprint)
  log(addMinutes(failedAt, 8), { action: '登出', detail: '登出管理後台', result: 'ok' })
  log(failed.closedAt, { action: '更換客戶端憑證', detail: `待生效的變更沒有生效（變更編號 ${failed.id}，冷卻期到期）：${failed.summary}；原因：${failed.note}`, result: 'failed', ...dingyuanTarget }, system)

  const wrongFp = randomHex(32).slice(2).toUpperCase()
  const cancelledAt = iso('2026-10-28', '10:15:00')
  const cancelled = endChange(dingyuan.id, 'cert-replace', certSummary(wrongFp, '2026-11-27'), cancelledAt,
    { status: 'cancelled', reason: 'admin-cancelled', closedAt: iso('2026-10-28', '15:40:00'), closedBy: admin.admin, note: '管理員取消' })
  log(addMinutes(cancelledAt, -2), { action: '登入', detail: '登入管理後台', result: 'ok' })
  certRequest(cancelledAt, wrongFp, '2026-11-27', cancelled, oldCert.fingerprint)
  log(cancelled.closedAt, { action: '取消待生效的變更', detail: `${cancelled.summary}（變更編號 ${cancelled.id}）`, result: 'ok', ...dingyuanTarget })
  log(addMinutes(cancelled.closedAt, 5), { action: '登出', detail: '登出管理後台', result: 'ok' })

  const newFp = randomHex(32).slice(2).toUpperCase()
  const appliedAt = iso('2026-11-03', '09:30:00')
  const applied = endChange(dingyuan.id, 'cert-replace', certSummary(newFp, '2027-11-02'), appliedAt,
    { status: 'applied', reason: 'cooldown-elapsed', closedAt: addMinutes(cooldownEnd(appliedAt), 0.2), closedBy: 'system', note: '冷卻期到期' })
  log(addMinutes(appliedAt, -2), { action: '登入', detail: '登入管理後台', result: 'ok' })
  certRequest(appliedAt, newFp, '2027-11-02', applied, oldCert.fingerprint)
  log(addMinutes(appliedAt, 6), { action: '登出', detail: '登出管理後台', result: 'ok' })
  log(applied.closedAt, { action: '更換客戶端憑證', detail: `待生效的變更生效（變更編號 ${applied.id}，冷卻期到期）：${applied.summary}`, result: 'ok', ...dingyuanTarget }, system)
  dingyuan.clientCert = { ...oldCert, fingerprint: newFp, expiresAt: '2027-11-02', registeredAt: applied.closedAt }
  dingyuan.updatedAt = applied.closedAt

  // 其餘三種沒有生效的原因各放一筆，讓「已結束的變更」看得到每一種。這三個條件照後台的操作碰不到（同一把位址不能重複申請移除、
  // 要求簽核鎖時不能申請移除最後一把、重發的啟用碼冷卻期內不會被別的操作作廢），是套用時的防呆；這裡只放結案的紀錄，不改客戶目前的狀態。
  const chenxin = institutions[0]
  const chenxinTarget = { targetId: chenxin.id, targetName: chenxin.name }
  const chenxinAddress = addresses.find((a) => a.institutionId === chenxin.id && a.status === 'active')!
  const lockFailure = (requestedAt: string, what: string, reason: 'lock-key-already-removed' | 'lock-key-last-required', note: string) => {
    const c = endChange(chenxin.id, 'sign-lock-key-remove', `移除簽核鎖位址 ${what}`, requestedAt, { status: 'failed', reason, closedAt: addMinutes(cooldownEnd(requestedAt), 0.2), closedBy: 'system', note })
    log(addMinutes(requestedAt, -3), { action: '登入', detail: '登入管理後台', result: 'ok' })
    log(requestedAt, { action: '移除簽核鎖位址', detail: `待生效（${scheduledNote(c.id, requestedAt)}）：${what}，簽名地址 ${shortAddress(chenxinAddress.address)}`, result: 'ok', ...chenxinTarget })
    log(addMinutes(requestedAt, 5), { action: '登出', detail: '登出管理後台', result: 'ok' })
    log(c.closedAt, { action: '移除簽核鎖位址', detail: `待生效的變更沒有生效（變更編號 ${c.id}，冷卻期到期）：${c.summary}；原因：${note}`, result: 'failed', ...chenxinTarget }, system)
  }
  lockFailure(iso('2026-10-06', '10:20:00'), `${randomHex(20)}（臨時）`, 'lock-key-already-removed', '簽核鎖位址已移除')
  const release = chenxinAddress.signLock!.keys[2]
  lockFailure(iso('2026-10-13', '16:05:00'), `${release.lockAddress}（${release.note}）`, 'lock-key-last-required', '簽名地址要求簽核鎖，至少要留一個簽核鎖位址')

  const beichen = institutions[4]
  const voidedReissueAt = iso('2026-10-27', '11:00:00')
  const voidedReissue = endChange(beichen.id, 'activation-reissue', `重新產生啟用碼：新啟用碼 ${activationHint(newActivationCode())} 開始可以使用`, voidedReissueAt,
    { status: 'failed', reason: 'activation-code-unusable', closedAt: addMinutes(cooldownEnd(voidedReissueAt), 0.2), closedBy: 'system', note: '啟用碼已作廢或已使用' })
  log(voidedReissue.closedAt, { action: '產生啟用碼', detail: `待生效的變更沒有生效（變更編號 ${voidedReissue.id}，冷卻期到期）：${voidedReissue.summary}；原因：${voidedReissue.note}`, result: 'failed', targetId: beichen.id, targetName: beichen.name }, system)

  // 鼎沅（IN-0002）聯絡 Email 變更；青杉（IN-0004）停用；一次登入失敗；一次匯出。
  log(iso('2026-10-02', '14:05:00'), { action: '登入', detail: '登入管理後台', result: 'ok' })
  log(iso('2026-10-02', '14:11:00'), { action: '編輯客戶資料', detail: '聯絡 Email：it@dingyuan.example → blockchain@dingyuan.example', result: 'ok', targetId: institutions[1].id, targetName: institutions[1].name })
  log(iso('2026-10-15', '16:18:00'), { action: '登入', detail: '登入管理後台', result: 'ok' })
  log(INSTITUTIONS[3].suspendedAt!, { action: '停用客戶', detail: `原因：${INSTITUTIONS[3].suspendReason}`, result: 'ok', targetId: institutions[3].id, targetName: institutions[3].name })
  log(iso('2026-10-21', '08:52:00'), { action: '登入失敗', detail: '帳號或密碼錯誤', result: 'failed' }, { ...admin, adminName: '—' })
  log(iso('2026-10-21', '08:53:00'), { action: '登入', detail: '登入管理後台', result: 'ok' })
  log(iso('2026-10-21', '09:10:00'), { action: '匯出呼叫紀錄', detail: '2026-10-01～2026-10-20，全部客戶，CSV', result: 'ok' })
  for (const day of ['2026-10-22', '2026-10-23']) {
    log(iso(day, '08:45:00'), { action: '登入', detail: '登入管理後台', result: 'ok' })
    log(iso(day, '17:30:00'), { action: '登出', detail: '登出管理後台', result: 'ok' })
  }

  // 呼叫紀錄：各客戶自啟用日起（最多回溯 30 天）。
  const windowStart = new Date(Date.now() - 30 * 86_400_000).toISOString()
  for (let ti = 0; ti < institutions.length; ti++) {
    const institution = institutions[ti]
    const seed = INSTITUTIONS[ti]
    const addr = addresses.find((a) => a.institutionId === institution.id && a.status === 'active')!
    const mainKey = apiKeys.find((k) => k.institutionId === institution.id && (k.status === 'active' || k.status === 'grace'))!
    const activated = activationCodes.find((c) => c.institutionId === institution.id)!.activatedAt!
    const startIso = activated > windowStart ? activated : windowStart
    for (const day of dayList(startIso, nowIso)) {
      const isWeekend = [0, 6].includes(new Date(`${day}T12:00:00+08:00`).getDay())
      const count = Math.max(0, between(Math.round(seed.dailyCalls * (isWeekend ? 0.1 : 0.6)), Math.round(seed.dailyCalls * (isWeekend ? 0.3 : 1.4))))
      for (let i = 0; i < count; i++) {
        const at = randomTimeOfDay(day)
        if (at < activated || at > nowIso) continue
        const suspended = !!institution.suspendedAt && at > institution.suspendedAt
        if (suspended && !chance(0.25)) continue
        const endpointId = pickEndpoint()
        const def = ENDPOINT_BY_ID[endpointId]
        const key = mainKey
        let ip = sampleIp(seed)
        let status = 200
        let errorCode: string | undefined
        let errorMessage: string | undefined
        const reference = endpointId === 'sign' ? `ORD-${day.replace(/-/g, '')}-${String(between(1, 9999)).padStart(4, '0')}` : undefined

        if (suspended) {
          status = 403; errorCode = 'INSTITUTION_SUSPENDED'; errorMessage = '機構已停用，請聯繫服務窗口'
        } else if (chance(0.07)) {
          const fail = pick(endpointId === 'sign'
            ? ['INVALID_REQUEST', 'INVALID_REQUEST', 'ADDRESS_NOT_FOUND', 'IDEMPOTENCY_CONFLICT', 'HSM_UNAVAILABLE', 'FORBIDDEN_IP']
            : ['UNAUTHORIZED', 'FORBIDDEN_IP', 'RATE_LIMITED', 'INVALID_REQUEST'])
          const table: Record<string, [number, string]> = {
            INVALID_REQUEST: [400, pick(['hash 需為 32 bytes 的 0x 十六進位字串', '缺少 address', 'from 需為 YYYY-MM-DD 或 ISO 8601'])],
            ADDRESS_NOT_FOUND: [404, '地址不屬於本客戶或不存在'],
            IDEMPOTENCY_CONFLICT: [409, '相同 Idempotency-Key 但請求內容不同'],
            HSM_UNAVAILABLE: [503, 'HSM 暫時無法服務，請稍後重試'],
            FORBIDDEN_IP: [403, ''],
            UNAUTHORIZED: [401, 'API Key 無效'],
            RATE_LIMITED: [429, '超過速率限制（600 次／分鐘）'],
          }
          ;[status, errorMessage] = table[fail]
          errorCode = fail
          if (fail === 'FORBIDDEN_IP') { ip = pick(FOREIGN_IPS); errorMessage = `來源 IP ${ip} 不在本服務登記的白名單內` }
        }
        const ok = status < 400
        const latencyMs = endpointId === 'sign' ? (status === 503 ? between(3000, 5200) : between(180, 460)) : between(18, 95)
        const requestId = newId('req')
        const usedKey = key
        let summary = def.name
        let response: unknown
        let request: unknown = { headers: { 'X-API-Key': errorCode === 'UNAUTHORIZED' ? '（無效的 API Key）' : usedKey.hint } }

        if (endpointId === 'sign') {
          const digest = randomHex(32) as Hex
          const short = `${digest.slice(0, 10)}…${digest.slice(-4)}`
          // 要求簽核鎖的地址：登記的三把簽核鎖都簽（真的簽章，可用 recoverMessageAddress 驗回）
          const lock = addr.signLock?.required ? Object.keys(SEED_LOCK_KEYS) : []
          const approvals = lock.length ? await demoApprovals(lock, addr.address, digest) : []
          const approvedBy = (ok ? lock : []).map((a) => a.toLowerCase() as Hex).sort()
          summary = ok ? `簽名 ${short}${approvedBy.length ? `（簽核鎖 ${approvedBy.length} 個）` : ''}` : `簽名失敗 ${short}`
          request = { headers: { 'X-API-Key': usedKey.hint, 'Idempotency-Key': reference }, body: { address: addr.address, hash: digest, reference, ...(approvals.length ? { approvals } : {}) } }
          const sr: SignRequest = {
            id: newId('sr'), institutionId: institution.id, apiKeyId: usedKey.id, address: addr.address, hash: digest, reference, idempotencyKey: reference, approvedBy,
            status: ok ? 'signed' : 'rejected', createdAt: at, latencyMs,
            ...(ok ? { signature: { r: randomHex(32), s: randomHex(32), v: 27, yParity: 0, hex: randomHex(65) } } : { errorCode, errorMessage }),
          }
          if (!['FORBIDDEN_IP', 'INSTITUTION_SUSPENDED', 'UNAUTHORIZED'].includes(errorCode ?? '')) signRequests.push(sr)
          response = ok ? { id: sr.id, status: 'signed', address: sr.address, hash: digest, reference, signature: sr.signature, approvedBy, createdAt: at, latencyMs } : { error: { code: errorCode, message: errorMessage }, requestId }
        } else {
          const page = between(1, 3)
          const summaries: Record<string, string> = {
            ping: '確認連線', addresses: '列出簽名地址',
            'sign-requests': `查詢簽名紀錄 第 ${page} 頁`, 'sign-request': '查詢簽名紀錄 sr_…', 'api-keys': '列出 API Key',
          }
          summary = ok ? summaries[endpointId] ?? def.name : `${def.name} 失敗：${errorMessage}`
          response = ok ? { ok: true } : { error: { code: errorCode, message: errorMessage }, requestId }
        }

        callLogs.push({
          id: requestId, at, institutionId: errorCode === 'UNAUTHORIZED' ? undefined : institution.id, apiKeyId: errorCode === 'UNAUTHORIZED' ? undefined : usedKey.id,
          method: def.method, path: def.samplePath ?? def.path, endpoint: def.name, status, ok, errorCode, errorMessage, latencyMs, ip, reference, summary, request, response,
        })
      }
    }
  }
  for (const key of apiKeys) {
    const last = callLogs.filter((l) => l.apiKeyId === key.id).map((l) => l.at).sort().at(-1)
    if (last) key.lastUsedAt = last
  }

  // 寰禹的輪替本身也是一次 API 呼叫。
  callLogs.push({ id: newId('req'), at: rotatedAt, institutionId: huanyu.id, apiKeyId: huanyuFirst.id, method: 'POST', path: '/v1/api-keys/rotate', endpoint: 'POST /v1/api-keys/rotate', status: 200, ok: true, latencyMs: 41, ip: '198.51.100.78', summary: '輪替 API Key（寬限 48 小時）', request: { headers: { 'X-API-Key': huanyuFirst.hint }, body: { graceHours: 48 } }, response: { apiKey: { id: huanyuNew.id, hint: huanyuNew.hint }, secret: '（僅回傳一次，不留存）', previous: { id: huanyuFirst.id, status: 'grace' } } })

  // 操作紀錄：依時間排序後給流水號。
  rawLogs.sort((a, b) => a.at.localeCompare(b.at))
  const adminLogs: AdminLog[] = rawLogs.map((raw, i) => ({ id: newId('adm'), seq: i + 1, ...raw }))

  callLogs.sort((a, b) => b.at.localeCompare(a.at))
  signRequests.sort((a, b) => b.createdAt.localeCompare(a.createdAt))
  adminLogs.sort((a, b) => b.seq - a.seq)

  const mailDeliveries = seedMailDeliveries(Date.parse(nowIso), institutions)

  // 「最近產生」與寄送紀錄對得上：有較新的示範寄送紀錄就用它的時間
  const mailNotifications = defaultMailNotifications().map((m) => {
    const latest = mailDeliveries.filter((d) => d.type === m.id).map((d) => d.createdAt).sort().at(-1)
    return latest && (!m.lastSentAt || latest > m.lastSentAt) ? { ...m, lastSentAt: latest } : m
  })

  return {
    version: 20, seededAt: nowIso, institutions, addresses, activationCodes, pendingChanges: [], endedChanges, apiKeys, signRequests, callLogs, adminLogs,
    mailNotifications, mailSendingEnabled: true, mailDeliveries, demoSecrets,
    mailSmtp: { host: 'mail-relay.bank.example', port: 587, security: 'starttls', username: 'custody-notify', from: '簽名服務 <noreply@bank.example>', certificate: 'system' },
  }
}

/**
 * 示範的寄送紀錄（示範模式的寄信功能是開的）：最近幾天幾封信，大多寄出；呼叫異常有一個收件人被伺服器拒收（5xx，不重試），
 * 所以「郵件通知管理」看得到 7 天內的失敗數。都超過 24 小時，頁首不出現寄送的提示。
 */
function seedMailDeliveries(nowMs: number, institutions: Institution[]): MailDelivery[] {
  const at = (hoursAgo: number, plusSeconds = 0) => new Date(nowMs - hoursAgo * 3_600_000 + plusSeconds * 1000).toISOString()
  const contact = institutions[0]
  const second = institutions[1] ?? institutions[0]
  const out: MailDelivery[] = []
  const sent = (messageId: string, type: string, typeName: string, subject: string, email: string, hoursAgo: number, institutionId?: string) =>
    out.push({ messageId, type, typeName, subject, email, institutionId, status: 'sent', attempts: 1, createdAt: at(hoursAgo), sentAt: at(hoursAgo, 4) })

  // 台北時間的日期與整點（主旨裡的欄位）
  const tpe = (iso: string) => new Date(Date.parse(iso) + 8 * 3_600_000).toISOString()
  const certSubject = `【簽名服務】客戶端憑證將於 ${tpe(at(30 - 30 * 24)).slice(0, 10)} 到期（${contact.name}）`
  const hour = tpe(at(75)).slice(0, 13).replace('T', ' ')
  const anomalySubject = `【簽名服務】呼叫異常：${second.name}（${hour}:00～${String((Number(hour.slice(-2)) + 1) % 24).padStart(2, '0')}:00）`
  // 安全通知的主旨前面有系統加的事件標籤（後端 MailService）
  const addressSubject = `[簽名地址變更] 【簽名服務】簽名地址已變更（${second.name}）`

  const certMsg = newId('mail')
  sent(certMsg, 'cert-expiring', '客戶端憑證即將到期', certSubject, contact.contactEmail, 30, contact.id)
  sent(certMsg, 'cert-expiring', '客戶端憑證即將到期', certSubject, 'ops-custody@bank.example', 30, contact.id)
  const addrMsg = newId('mail')
  sent(addrMsg, 'address-changed', '簽名地址變更', addressSubject, second.contactEmail, 52, second.id)
  sent(addrMsg, 'address-changed', '簽名地址變更', addressSubject, 'audit@bank.example', 52, second.id)
  const anomalyMsg = newId('mail')
  sent(anomalyMsg, 'call-anomaly', '呼叫異常警示', anomalySubject, 'ops-custody@bank.example', 75, second.id)
  out.push({
    messageId: anomalyMsg, type: 'call-anomaly', typeName: '呼叫異常警示', subject: anomalySubject, email: 'old-ops@bank.example',
    institutionId: second.id, status: 'failed', attempts: 1, createdAt: at(75), failedAt: at(75, 3),
    lastError: 'SMTP 伺服器拒絕：550 5.1.1 <old-ops@bank.example>: Recipient address rejected: User unknown',
  })
  return out.sort((a, b) => b.createdAt.localeCompare(a.createdAt))
}
