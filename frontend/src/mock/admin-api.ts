/**
 * 管理員操作（模擬後端）。每個操作都寫一筆操作紀錄；紀錄只能新增，不能修改或刪除。
 * 登入：密碼＋驗證器（TOTP）；連續失敗鎖定；高風險操作執行前再驗一次密碼。
 * 救援信封：備援碼代替驗證器、密碼重設碼代替密碼，兩封分開保管；用掉任何一封都留紀錄。
 */
import { hsm } from './hsm'
import { activationHint, newActivationCode, newBackupCode, newId, newResetCode, normalizeRescueCode, sha256Hex, sleep } from './ids'
import { defaultMailNotifications } from './mail-defaults'
import { getState, resetStore, setState } from './store'
import { generateSecret, otpauthUri, verifyTotp } from './totp'
import { recoverBindingSigner } from './sign-lock'
import { bindingProblem, LOCK_ADDRESS_RE, LOCK_NOTE_MAX, MAX_LOCK_KEYS, NO_SIGN_LOCK, shortAddress } from '@/lib/sign-lock'
import { ACTIVATION_HOURS, CHANGE_COOLDOWN_HOURS, IDLE_TIMEOUT_MINUTES, LOCK_POLICY, expireGraceKey, PasswordError, RESCUE_BACKUP_COUNT, formatFingerprint, nextInstitutionCode, normalizeFingerprint, passwordProblems } from '@/api/shared'
import type { CompleteLoginResult, LoginFailure, LoginResult, NewInstitutionInput, RescueKit, RescueStatus, SecondFactor, SystemHealth } from '@/api/shared'
import type { ActivationIssued } from '@/api/types'
import { fmtDateTime, isValidEmail, todayTpe } from '@/lib/format'
import { cleanProfile, profileProblems, type Profile } from '@/lib/institution-profile'
import type { ActivationCode, AdminAction, AdminLog, AdminSession, ClientCert, EndedChange, EndedChangeReason, Hex, Institution, MailNotification, PendingChange, PendingChangeKind, SignLock, SigningAddress } from './types'
import brand from '@brand/brand.json'

/** 示範帳號。只有一個管理員。 */
export const ADMIN_ACCOUNTS: Record<string, { password: string; displayName: string }> = {
  admin: { password: 'Sign-Demo-2026', displayName: '系統管理員' },
}

/** 示範用：固定的後台來源 IP。 */
export const ADMIN_IP = '10.20.30.5'
/** 驗證器 App 顯示的服務名稱；品牌資料夾沒寫 mfaIssuer 時用產品名。正式模式由後端設定決定。 */
const MFA_ISSUER: string = (brand as { mfaIssuer?: string }).mfaIssuer || brand.productName
const SESSION_KEY = `${brand.storagePrefix}.session`
const PASSWORD_KEY = `${brand.storagePrefix}.admin-passwords`
const MFA_KEY = `${brand.storagePrefix}.admin-mfa`
const LOCK_KEY = `${brand.storagePrefix}.login-lock`
const LOCKED_SUFFIX = `；已連續失敗 ${LOCK_POLICY.maxFailures} 次，鎖定 ${LOCK_POLICY.lockMinutes} 分鐘`
const LOCKED_MESSAGE = '驗證失敗次數過多，帳號已鎖定並登出，請稍後重新登入。'
const RESCUE_KEY = `${brand.storagePrefix}.admin-rescue`

function now() {
  return new Date().toISOString()
}

function readJson<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key)
    return raw ? (JSON.parse(raw) as T) : fallback
  } catch {
    return fallback
  }
}
function writeJson(key: string, value: unknown) {
  localStorage.setItem(key, JSON.stringify(value))
}

/** 只能新增：流水號接在最後一筆之後，沒有任何修改或刪除的入口。 */
function appendAdminLog(entry: Omit<AdminLog, 'id' | 'at' | 'seq'>) {
  setState((s) => {
    const maxSeq = s.adminLogs.reduce((m, l) => Math.max(m, l.seq), 0)
    return { ...s, adminLogs: [{ id: newId('adm'), seq: maxSeq + 1, at: now(), ...entry }, ...s.adminLogs] }
  })
}

function log(session: AdminSession, action: AdminAction, detail: string, target?: { id: string; name: string }, result: 'ok' | 'failed' = 'ok') {
  appendAdminLog({ admin: session.username, adminName: session.displayName, action, detail, ip: session.ip, result, targetId: target?.id, targetName: target?.name })
}

/** 示範用：變更後的密碼存在瀏覽器。 */
function currentPassword(username: string): string | undefined {
  return readJson<Record<string, string>>(PASSWORD_KEY, {})[username] ?? ADMIN_ACCOUNTS[username]?.password
}

export function verifyAdminPassword(username: string, password: string): boolean {
  const current = currentPassword(username)
  return current !== undefined && current === password
}

/** 高風險操作的統一閘門：密碼不對就記一筆失敗、不執行；失敗次數與登入共用同一套鎖定額度，鎖定後整個工作階段會被登出。 */
async function requirePassword(session: AdminSession, password: string, action: AdminAction, target?: { id: string; name: string }) {
  await sleep(250)
  if (lockedUntil()) throw new PasswordError(LOCKED_MESSAGE)
  if (!verifyAdminPassword(session.username, password)) {
    const locked = countFailure()
    log(session, action, locked ? `管理員密碼驗證失敗，未執行${LOCKED_SUFFIX}並登出` : '管理員密碼驗證失敗，未執行', target, 'failed')
    throw new PasswordError(locked ? LOCKED_MESSAGE : '密碼錯誤，未執行。這次嘗試已記入操作紀錄。', !locked)
  }
  clearFailures()
}

export async function changePassword(session: AdminSession, current: string, next: string): Promise<void> {
  await sleep(300)
  if (!verifyAdminPassword(session.username, current)) {
    log(session, '變更密碼', '目前密碼驗證失敗，未變更', undefined, 'failed')
    throw new PasswordError('目前密碼錯誤', true)
  }
  const problems = passwordProblems(next, current)
  if (problems.length) throw new PasswordError(`新密碼不符合規則：${problems.join('、')}`)
  const map = readJson<Record<string, string>>(PASSWORD_KEY, {})
  map[session.username] = next
  writeJson(PASSWORD_KEY, map)
  log(session, '變更密碼', '已變更登入密碼')
}

interface LockState { failures: string[]; lockedUntil?: string }

function lockState(): LockState {
  return readJson<LockState>(LOCK_KEY, { failures: [] })
}

export function lockedUntil(): string | null {
  const s = lockState()
  return s.lockedUntil && s.lockedUntil > now() ? s.lockedUntil : null
}

/** 累計一次失敗（登入、登入後的密碼再驗證與第二道驗證共用同一套額度）；達上限就鎖定，回傳解鎖時間。 */
function countFailure(): string | null {
  const s = lockState()
  const windowStart = Date.now() - LOCK_POLICY.windowMinutes * 60_000
  const failures = [...s.failures.filter((t) => new Date(t).getTime() > windowStart), now()]
  if (failures.length >= LOCK_POLICY.maxFailures) {
    const locked = new Date(Date.now() + LOCK_POLICY.lockMinutes * 60_000).toISOString()
    writeJson(LOCK_KEY, { failures: [], lockedUntil: locked })
    return locked
  }
  writeJson(LOCK_KEY, { failures })
  return null
}

function recordFailure(username: string, detail: string): string | null {
  const locked = countFailure()
  // 不洩露帳號是否存在：失敗紀錄只記輸入的帳號字串。
  appendAdminLog({ admin: username || '（空白）', adminName: '—', action: '登入失敗', detail: locked ? `${detail}${LOCKED_SUFFIX}` : detail, ip: ADMIN_IP, result: 'failed' })
  return locked
}

function clearFailures() {
  localStorage.removeItem(LOCK_KEY)
}

export function mfaSecret(username: string): string | undefined {
  return readJson<Record<string, string>>(MFA_KEY, {})[username]
}
function saveMfaSecret(username: string, secret: string) {
  const map = readJson<Record<string, string>>(MFA_KEY, {})
  map[username] = secret
  writeJson(MFA_KEY, map)
}

interface RescueCode { hash: string; usedAt?: string }
interface RescueRecord { backupCodes: RescueCode[]; resetCode: RescueCode; issuedAt: string }
function rescueRecord(username: string): RescueRecord | undefined {
  return readJson<Record<string, RescueRecord>>(RESCUE_KEY, {})[username]
}
function saveRescueRecord(username: string, record: RescueRecord) {
  const map = readJson<Record<string, RescueRecord>>(RESCUE_KEY, {})
  map[username] = record
  writeJson(RESCUE_KEY, map)
}

export function rescueStatus(username: string): RescueStatus {
  const r = rescueRecord(username)
  if (!r) return { issued: false, remainingBackup: 0, resetAvailable: false }
  return { issued: true, issuedAt: r.issuedAt, remainingBackup: r.backupCodes.filter((c) => !c.usedAt).length, resetAvailable: !r.resetCode.usedAt }
}

/** 產生新的一套並作廢舊的；只存雜湊。 */
async function issueRescueKit(username: string): Promise<RescueKit> {
  const backupCodes = Array.from({ length: RESCUE_BACKUP_COUNT }, () => newBackupCode())
  const resetCode = newResetCode()
  const issuedAt = now()
  saveRescueRecord(username, {
    backupCodes: await Promise.all(backupCodes.map(async (c) => ({ hash: await sha256Hex(normalizeRescueCode(c)) }))),
    resetCode: { hash: await sha256Hex(normalizeRescueCode(resetCode)) },
    issuedAt,
  })
  return { backupCodes, resetCode, issuedAt }
}

/** 找出尚未使用且相符的備援碼（回傳索引），沒有就回 null；標記使用另外做，讓密碼重設流程走完才算用掉。 */
async function findBackupCode(username: string, input: string): Promise<number | null> {
  const r = rescueRecord(username)
  if (!r) return null
  const hash = await sha256Hex(normalizeRescueCode(input))
  const idx = r.backupCodes.findIndex((c) => !c.usedAt && c.hash === hash)
  return idx < 0 ? null : idx
}
/** 標記備援碼已使用，回傳剩餘組數。 */
function markBackupUsed(username: string, idx: number): number {
  const r = rescueRecord(username)
  if (!r) return 0
  r.backupCodes[idx] = { ...r.backupCodes[idx], usedAt: now() }
  saveRescueRecord(username, r)
  return r.backupCodes.filter((c) => !c.usedAt).length
}
async function matchResetCode(username: string, input: string): Promise<boolean> {
  const r = rescueRecord(username)
  if (!r || r.resetCode.usedAt) return false
  return r.resetCode.hash === (await sha256Hex(normalizeRescueCode(input)))
}
function markResetUsed(username: string) {
  const r = rescueRecord(username)
  if (r) saveRescueRecord(username, { ...r, resetCode: { ...r.resetCode, usedAt: now() } })
}

let pending: { username: string; enrollSecret?: string; passwordReset?: boolean; verified?: boolean; backupIdx?: number } | null = null

/** 失敗一律計入鎖定；鎖定就回解鎖時間。 */
function failAttempt(username: string, detail: string): LoginFailure {
  const locked = recordFailure(username, detail)
  return locked ? { ok: false, reason: 'locked', lockedUntil: locked } : { ok: false, reason: 'invalid' }
}

function openSession(username: string, loginMethod?: AdminSession['loginMethod']): AdminSession {
  const session: AdminSession = { username, displayName: ADMIN_ACCOUNTS[username].displayName, loginAt: now(), ip: ADMIN_IP, ...(loginMethod ? { loginMethod } : {}) }
  sessionStorage.setItem(SESSION_KEY, JSON.stringify(session))
  clearFailures()
  pending = null
  return session
}

/** 第一步：帳號密碼。通過後進入驗證器（已綁定→輸入驗證碼；未綁定→先綁定）。 */
export async function login(username: string, password: string): Promise<LoginResult> {
  await sleep(300)
  const until = lockedUntil()
  if (until) return { ok: false, reason: 'locked', lockedUntil: until }
  const account = ADMIN_ACCOUNTS[username]
  if (!account || !verifyAdminPassword(username, password)) return failAttempt(username, '帳號或密碼錯誤')
  const secret = mfaSecret(username)
  if (secret) {
    pending = { username }
    return { ok: true, next: 'verify' }
  }
  const enrollSecret = generateSecret()
  pending = { username, enrollSecret }
  return { ok: true, next: 'enroll', secret: enrollSecret, otpauth: otpauthUri(MFA_ISSUER, username, enrollSecret) }
}

/** 忘記密碼：拆密碼重設碼信封，以密碼重設碼代替密碼；接著仍要第二道驗證，最後才設新密碼。重設碼要等新密碼設好才算用掉。 */
export async function startPasswordReset(username: string, resetCode: string): Promise<LoginFailure | { ok: true; next: 'verify' }> {
  await sleep(300)
  const until = lockedUntil()
  if (until) return { ok: false, reason: 'locked', lockedUntil: until }
  if (!ADMIN_ACCOUNTS[username] || !(await matchResetCode(username, resetCode))) return failAttempt(username, '密碼重設碼錯誤')
  pending = { username, passwordReset: true }
  return { ok: true, next: 'verify' }
}

/**
 * 第二步：驗證器 6 位數，或備援碼（綁定當下只能用新祕密的驗證碼）。
 * 一般登入在這裡完成；密碼重設流程則進入設定新密碼。
 */
export async function completeLogin(code: string, factor: SecondFactor = 'totp'): Promise<CompleteLoginResult> {
  await sleep(250)
  if (!pending) return { ok: false, reason: 'invalid' }
  const until = lockedUntil()
  if (until) return { ok: false, reason: 'locked', lockedUntil: until }
  const { username, enrollSecret, passwordReset } = pending
  let backupIdx: number | null = null
  if (factor === 'backup-code' && !enrollSecret) {
    backupIdx = await findBackupCode(username, code)
    if (backupIdx === null) return failAttempt(username, '備援碼錯誤')
  } else {
    const secret = enrollSecret ?? mfaSecret(username)
    if (!secret || !(await verifyTotp(secret, code))) return failAttempt(username, '驗證器驗證碼錯誤')
  }
  if (passwordReset) {
    pending = { username, passwordReset: true, verified: true, backupIdx: backupIdx ?? undefined }
    return { ok: true, next: 'new-password' }
  }
  const session = openSession(username, backupIdx === null ? undefined : 'backup-code')
  let rescueKit: RescueKit | undefined
  if (enrollSecret) {
    saveMfaSecret(username, enrollSecret)
    log(session, '綁定驗證器', '首次登入完成驗證器綁定')
    rescueKit = await issueRescueKit(username)
    log(session, '產生救援信封', `隨首次綁定驗證器產生：備援碼 ${RESCUE_BACKUP_COUNT} 組、密碼重設碼 1 組`)
  }
  if (backupIdx === null) {
    log(session, '登入', '登入管理後台（密碼＋驗證器）')
  } else {
    const remaining = markBackupUsed(username, backupIdx)
    log(session, '以備援碼登入', `登入管理後台（密碼＋備援碼），剩餘 ${remaining} 組備援碼`)
  }
  return { ok: true, session, rescueKit }
}

/** 密碼重設最後一步：設定新密碼、作廢重設碼（與用到的備援碼），直接登入。 */
export async function finishPasswordReset(next: string): Promise<AdminSession> {
  await sleep(300)
  if (!pending?.passwordReset || !pending.verified) throw new PasswordError('流程已中斷，請從「忘記密碼」重新開始')
  const { username, backupIdx } = pending
  const problems = passwordProblems(next, currentPassword(username) ?? '')
  if (problems.length) throw new PasswordError(`新密碼不符合規則：${problems.join('、')}`)
  const map = readJson<Record<string, string>>(PASSWORD_KEY, {})
  map[username] = next
  writeJson(PASSWORD_KEY, map)
  markResetUsed(username)
  const remaining = backupIdx === undefined ? null : markBackupUsed(username, backupIdx)
  const session = openSession(username, 'reset-code')
  log(session, '以密碼重設碼重設密碼', remaining === null
    ? '以密碼重設碼＋驗證器設定新密碼並登入；重設碼已作廢'
    : `以密碼重設碼＋備援碼設定新密碼並登入；重設碼已作廢，剩餘 ${remaining} 組備援碼`)
  return session
}

/**
 * 會改變登入要件的操作（換驗證器、換救援信封）：密碼之外還要目前驗證器的 6 位數或備援碼，
 * 避免有人趁登入中的工作階段把 2FA 換到自己的手機。失敗記操作紀錄並計入同一套鎖定額度，鎖定即登出。
 */
async function requireSecondFactor(session: AdminSession, code: string, factor: SecondFactor, action: AdminAction): Promise<string> {
  if (lockedUntil()) throw new PasswordError(LOCKED_MESSAGE)
  const fail = (detail: string, message: string): PasswordError => {
    const locked = countFailure()
    log(session, action, locked ? `${detail}${LOCKED_SUFFIX}並登出` : detail, undefined, 'failed')
    return new PasswordError(locked ? LOCKED_MESSAGE : message)
  }
  if (factor === 'backup-code') {
    const idx = await findBackupCode(session.username, code)
    if (idx === null) throw fail('備援碼驗證失敗，未執行', '備援碼不正確或已用過，未執行。這次嘗試已記入操作紀錄。')
    const remaining = markBackupUsed(session.username, idx)
    clearFailures()
    return `備援碼（剩餘 ${remaining} 組）`
  }
  const secret = mfaSecret(session.username)
  if (!secret || !(await verifyTotp(secret, code))) throw fail('驗證器驗證碼錯誤，未執行', '驗證碼錯誤，未執行。這次嘗試已記入操作紀錄。')
  clearFailures()
  return '驗證器'
}

/** 重新產生救援信封：用掉任何一封、紙本遺失或保管人異動時使用；舊的全部作廢。要密碼＋目前的第二道驗證。 */
export async function regenerateRescueKit(session: AdminSession, password: string, code: string, factor: SecondFactor): Promise<RescueKit> {
  await requirePassword(session, password, '重新產生救援信封')
  const via = await requireSecondFactor(session, code, factor, '重新產生救援信封')
  const kit = await issueRescueKit(session.username)
  log(session, '重新產生救援信封', `備援碼 ${RESCUE_BACKUP_COUNT} 組與密碼重設碼已換新，舊信封全部作廢（密碼＋${via}再驗證）`)
  return kit
}

/** 重新綁定驗證器（換手機）：密碼＋目前的第二道驗證通過後才給新 QR Code，再以新祕密驗一次驗證碼；備援碼對應驗證器，所以救援信封一併換新。 */
export async function startMfaReset(session: AdminSession, password: string, code: string, factor: SecondFactor): Promise<{ secret: string; otpauth: string; via: string }> {
  await requirePassword(session, password, '重新綁定驗證器')
  const via = await requireSecondFactor(session, code, factor, '重新綁定驗證器')
  const secret = generateSecret()
  return { secret, otpauth: otpauthUri(MFA_ISSUER, session.username, secret), via }
}
export async function finishMfaReset(session: AdminSession, secret: string, code: string, via: string): Promise<RescueKit> {
  await sleep(250)
  if (!(await verifyTotp(secret, code))) throw new PasswordError('驗證碼錯誤，請確認驗證器已掃描新的 QR Code')
  saveMfaSecret(session.username, secret)
  log(session, '重新綁定驗證器', `重新綁定驗證器（密碼＋${via}再驗證）`)
  const kit = await issueRescueKit(session.username)
  log(session, '重新產生救援信封', `隨重新綁定驗證器換新：備援碼 ${RESCUE_BACKUP_COUNT} 組、密碼重設碼 1 組，舊信封全部作廢`)
  return kit
}

export function loadSession(): AdminSession | null {
  try {
    const raw = sessionStorage.getItem(SESSION_KEY)
    return raw ? (JSON.parse(raw) as AdminSession) : null
  } catch {
    return null
  }
}

export function logout(session: AdminSession, reason: '使用者登出' | '閒置逾時' | '連續驗證失敗鎖定' = '使用者登出') {
  log(session, '登出', reason === '閒置逾時' ? `閒置超過 ${IDLE_TIMEOUT_MINUTES} 分鐘，自動登出`
    : reason === '連續驗證失敗鎖定' ? `登入後連續驗證失敗 ${LOCK_POLICY.maxFailures} 次，已鎖定並強制登出`
    : '登出管理後台')
  sessionStorage.removeItem(SESSION_KEY)
}

/** 與後端相同的檢查（欄位格式回 400；統一編號已有另一家客戶回 409 TAX_ID_IN_USE），丟出第一個原因；institutionId 是正在編輯的那家，新增時為 null。回傳去掉前後空白的資料。 */
function validProfile(input: Partial<Profile>, institutionId: string | null): Profile {
  const profile = cleanProfile(input)
  const taken = getState().institutions.filter((t) => t.id !== institutionId).map((t) => t.taxId)
  const problem = Object.values(profileProblems(profile, taken))[0]
  if (problem) throw new PasswordError(problem)
  return profile
}

/** 與後端相同：憑證到期日不可早於今天（台北日期）。 */
function refuseExpiredCert(expiresAt: string) {
  if (expiresAt < todayTpe()) throw new PasswordError('憑證到期日不可早於今天。')
}

/** 與後端相同（400 INVALID_REQUEST）：文字不可含 NUL 字元；在密碼閘門之前檢查。 */
function refuseNul(value: string | undefined, label: string) {
  if (value?.includes('\0')) throw new PasswordError(`${label}不可含 NUL 字元`)
}

/** 與後端相同（409 CERT_FINGERPRINT_IN_USE）：一張憑證只能登記在一家客戶；institutionId 是要登記的那家，新增時為 null。 */
function refuseCertInUse(fingerprint: string, institutionId: string | null) {
  const fp = normalizeFingerprint(fingerprint)
  const taken = getState().institutions.some((t) => t.id !== institutionId && t.clientCert && normalizeFingerprint(t.clientCert.fingerprint) === fp)
  if (taken) throw new PasswordError('這張憑證指紋已登記在另一家客戶。')
}

async function issueActivation(institutionId: string, session: AdminSession): Promise<{ record: ActivationCode; code: string }> {
  const code = newActivationCode()
  const ts = now()
  const record: ActivationCode = {
    id: newId('act'), institutionId, hint: activationHint(code), hash: await sha256Hex(code), status: 'pending',
    createdAt: ts, createdBy: session.username, expiresAt: new Date(Date.now() + ACTIVATION_HOURS * 3_600_000).toISOString(),
  }
  return { record, code }
}

/**
 * 建立客戶：向 HSM 產生簽名私鑰、登記憑證與地址，產生一次性啟用碼（客戶自行換取 API Key，本服務不經手 API Key 明文）。
 * 向 HSM 產生私鑰與建立客戶是同一次操作：HSM 沒有回應就丟出錯誤，什麼都不會建立。
 */
export async function createInstitution(session: AdminSession, input: NewInstitutionInput): Promise<{ institution: Institution; address: SigningAddress; activationCode: string; expiresAt: string }> {
  const profile = validProfile(input, null)
  refuseExpiredCert(input.clientCert.expiresAt)
  refuseNul(input.clientCert.subject, '憑證主體')
  refuseCertInUse(input.clientCert.fingerprint, null)
  await sleep(400)
  const code = nextInstitutionCode(getState().institutions)
  const key = await hsm.generateKey(`KM-SIGN-${code}-1`)
  const ts = now()
  const clientCert: ClientCert = { fingerprint: normalizeFingerprint(input.clientCert.fingerprint), expiresAt: input.clientCert.expiresAt, subject: input.clientCert.subject?.trim() || undefined, registeredAt: ts }
  const institution: Institution = {
    id: newId('ins'), code,
    name: profile.name, taxId: profile.taxId,
    contactName: profile.contactName, contactEmail: profile.contactEmail, contactPhone: profile.contactPhone || undefined,
    note: profile.note || undefined,
    status: 'active', createdAt: ts, updatedAt: ts,
    ipAllowlist: input.ipAllowlist, ipAllowlistUpdatedAt: input.ipAllowlist.length ? ts : undefined,
    clientCert,
  }
  const address: SigningAddress = { id: newId('adr'), institutionId: institution.id, keyId: key.keyId, address: key.address, publicKey: key.publicKey, status: 'active', createdAt: ts }
  const { record, code: activationCode } = await issueActivation(institution.id, session)
  setState((s) => ({ ...s, institutions: [institution, ...s.institutions], addresses: [...s.addresses, address], activationCodes: [record, ...s.activationCodes] }))
  const target = { id: institution.id, name: institution.name }
  log(session, '新增客戶', `統一編號 ${institution.taxId}，聯絡人 ${institution.contactName}`, target)
  log(session, '登記客戶端憑證', `指紋 ${formatFingerprint(clientCert.fingerprint).slice(0, 23)}…，到期 ${clientCert.expiresAt}`, target)
  log(session, '新增簽名地址', `${address.address}（HSM 金鑰代號 ${address.keyId}）`, target)
  log(session, '更新 IP 白名單', institution.ipAllowlist.length ? institution.ipAllowlist.join('、') : '未設定（不檢查來源 IP）', target)
  log(session, '產生啟用碼', `${record.hint}，${ACTIVATION_HOURS} 小時內有效`, target)
  return { institution, address, activationCode, expiresAt: record.expiresAt }
}

/**
 * 與後端相同：改聯絡 Email 要再驗密碼；改了之後舊信箱在冷卻期（CHANGE_COOLDOWN_HOURS）內繼續收安全通知，
 * 新舊信箱都會收到「聯絡 Email 變更」（示範模式不產生信）。其他欄位不驗密碼。
 */
export async function updateInstitution(session: AdminSession, id: string, input: Pick<Institution, 'name' | 'taxId' | 'contactName' | 'contactEmail' | 'contactPhone' | 'note'>, password?: string) {
  const patch = validProfile(input, id)
  const before = getState().institutions.find((t) => t.id === id)
  if (!before) return
  const emailChanged = before.contactEmail !== patch.contactEmail
  if (emailChanged) {
    if (!password) throw new PasswordError('改聯絡 Email 要再輸入一次管理員密碼。')
    await requirePassword(session, password, '編輯客戶資料', { id, name: before.name })
  }
  const changed: string[] = []
  const labels: Record<keyof typeof patch, string> = { name: '公司名稱', taxId: '統一編號', contactName: '聯絡人', contactEmail: '聯絡 Email', contactPhone: '聯絡電話', note: '備註' }
  for (const k of Object.keys(patch) as (keyof typeof patch)[]) {
    if ((before[k] ?? '') !== (patch[k] ?? '')) changed.push(`${labels[k]}：${before[k] || '—'} → ${patch[k] || '—'}`)
  }
  const at = now()
  const until = new Date(Date.parse(at) + CHANGE_COOLDOWN_HOURS * 3_600_000).toISOString()
  const previous = (before.previousContactEmails ?? []).filter((c) => c.notifyUntil > at)
  if (emailChanged) changed.push(`舊 Email 在 ${fmtDateTime(until)} 前續收安全通知`)
  setState((s) => ({
    ...s,
    institutions: s.institutions.map((t) => (t.id === id ? {
      ...t, ...patch, contactPhone: patch.contactPhone || undefined, note: patch.note || undefined, updatedAt: at,
      previousContactEmails: emailChanged ? [...previous, { email: before.contactEmail, changedAt: at, notifyUntil: until }] : previous,
    } : t)),
  }))
  log(session, '編輯客戶資料', changed.length ? changed.join('；') : '未變更欄位', { id, name: patch.name })
}

export async function suspendInstitution(session: AdminSession, id: string, reason: string, password: string) {
  const t = getState().institutions.find((x) => x.id === id)
  if (!t) return
  refuseNul(reason, '原因')
  await requirePassword(session, password, '停用客戶', { id, name: t.name })
  setState((s) => ({ ...s, institutions: s.institutions.map((x) => (x.id === id ? { ...x, status: 'suspended', suspendedAt: now(), suspendReason: reason.trim() || undefined, suspendedBy: 'admin', updatedAt: now() } : x)) }))
  log(session, '停用客戶', reason.trim() ? `原因：${reason.trim()}` : '未填寫原因', { id, name: t.name })
}

/**
 * 恢復客戶：高風險，再驗密碼。客戶因懷疑外洩而自助凍結時，原有 API Key 不應再用，
 * 預設一併撤銷全部 API Key 並重發啟用碼（reissue），讓客戶以新啟用碼重新開始。
 */
export async function resumeInstitution(session: AdminSession, id: string, password: string, reissue: boolean): Promise<ActivationIssued | null> {
  const t = getState().institutions.find((x) => x.id === id)
  if (!t) throw new Error('客戶不存在')
  const target = { id, name: t.name }
  await requirePassword(session, password, '恢復客戶', target)
  setState((s) => ({ ...s, institutions: s.institutions.map((x) => (x.id === id ? { ...x, status: 'active', suspendedAt: undefined, suspendReason: undefined, suspendedBy: undefined, updatedAt: now() } : x)) }))
  const base = t.suspendedBy === 'institution' ? '客戶自助凍結後，核身完成恢復 API 服務' : '恢復 API 服務'
  log(session, '恢復客戶', reissue ? `${base}；一併撤銷全部 API Key 並重發啟用碼` : base, target)
  return reissue ? reissueActivation(session, id, target) : null
}

/**
 * 變更簽名地址：重新向 HSM 產生一把私鑰取代目前的地址。
 * 高風險——執行前必須再次驗證管理員密碼；舊地址保留為歷史、不能再簽名。
 */
export async function changeAddress(session: AdminSession, institutionId: string, reason: string, password: string): Promise<{ previous: SigningAddress; next: SigningAddress }> {
  const t = getState().institutions.find((x) => x.id === institutionId)
  if (!t) throw new Error('客戶不存在')
  const target = { id: institutionId, name: t.name }
  refuseNul(reason, '原因')
  await requirePassword(session, password, '變更簽名地址', target)
  const previous = getState().addresses.find((a) => a.institutionId === institutionId && a.status === 'active')
  if (!previous) throw new Error('找不到目前的簽名地址')
  const seq = getState().addresses.filter((a) => a.institutionId === institutionId).length + 1
  const info = await hsm.generateKey(`KM-SIGN-${t.code}-${seq}`)
  const ts = now()
  const next: SigningAddress = { id: newId('adr'), institutionId, keyId: info.keyId, address: info.address, publicKey: info.publicKey, status: 'active', createdAt: ts, signLock: previous.signLock }
  setState((s) => ({ ...s, addresses: [...s.addresses.map((a) => (a.id === previous.id ? { ...a, status: 'retired' as const, retiredAt: ts } : a)), next] }))
  log(session, '變更簽名地址', `${previous.address} → ${next.address}（HSM 金鑰代號 ${next.keyId}）；原因：${reason.trim() || '未填寫'}${previous.signLock?.keys.length || previous.signLock?.required ? `；簽核鎖設定（${previous.signLock.required ? '要求' : '不要求'}、${previous.signLock.keys.length} 個位址）複製到新地址` : ''}`, target)
  // 與後端相同：舊地址上還在等的簽核鎖變更不會生效，也不轉到新地址，當下結案（不留到冷卻期結束）
  for (const c of pendingOf(institutionId).filter((x) => (x.kind === 'sign-lock-disable' || x.kind === 'sign-lock-key-remove') && x.address === previous.address)) {
    endChange(c, { status: 'failed', reason: 'address-changed', closedBy: 'system', note: FAILURE_NOTE['address-changed'] }, ts)
    appendAdminLog({
      admin: 'system', adminName: '系統', action: PENDING_ACTION[c.kind], ip: '-', result: 'failed', targetId: t.id, targetName: t.name,
      detail: `待生效的變更沒有生效（變更編號 ${c.id}，簽名地址變更）：${c.summary}；原因：簽名地址已變更`,
    })
  }
  return { previous, next }
}

/**
 * 更換客戶端憑證（換發、到期、外洩）：高風險，再驗密碼。與後端相同：不當下生效，登記待生效的變更，
 * 冷卻期過了（或客戶用目前的憑證提早同意）才換。同一家客戶同時只能有一筆待生效的憑證更換。
 */
export async function replaceClientCert(session: AdminSession, institutionId: string, cert: { fingerprint: string; expiresAt: string; subject?: string }, password: string) {
  applyDueChanges()
  const t = getState().institutions.find((x) => x.id === institutionId)
  if (!t) throw new Error('客戶不存在')
  const target = { id: institutionId, name: t.name }
  refuseExpiredCert(cert.expiresAt)
  refuseNul(cert.subject, '憑證主體')
  await requirePassword(session, password, '更換客戶端憑證', target)
  refuseCertInUse(cert.fingerprint, institutionId)
  const fingerprint = normalizeFingerprint(cert.fingerprint)
  if (t.clientCert?.fingerprint === fingerprint) throw new PasswordError('這張憑證就是目前登記的憑證。')
  if (pendingOf(institutionId).some((c) => c.kind === 'cert-replace')) throw new PasswordError('已經有一筆待生效的憑證更換；要改內容請先取消那一筆。')
  const c = scheduleChange(session, t, 'cert-replace', `更換客戶端憑證：新憑證指紋 ${fingerprint.slice(0, 16)}…，到期 ${cert.expiresAt}`,
    APPROVAL_DETAILS.cert(fingerprint), { cert: { fingerprint, expiresAt: cert.expiresAt, subject: cert.subject?.trim() || undefined } })
  log(session, '更換客戶端憑證', `待生效（${scheduledNote(c)}）：${t.clientCert ? formatFingerprint(t.clientCert.fingerprint).slice(0, 23) : '—'}… → ${formatFingerprint(fingerprint).slice(0, 23)}…，到期 ${cert.expiresAt}`, target)
}

/**
 * 重新產生啟用碼：客戶遺失 API Key、啟用碼過期或懷疑外洩時使用。
 * 會撤銷客戶所有仍可用的 API Key、作廢未使用的啟用碼，另發一組新碼。高風險，再驗密碼。
 */
export async function regenerateActivationCode(session: AdminSession, institutionId: string, password: string): Promise<ActivationIssued> {
  applyDueChanges()
  const t = getState().institutions.find((x) => x.id === institutionId)
  if (!t) throw new Error('客戶不存在')
  const target = { id: institutionId, name: t.name }
  await requirePassword(session, password, '產生啟用碼', target)
  return reissueActivation(session, institutionId, target)
}

/**
 * 撤銷客戶所有仍可用的 API Key、作廢未使用的啟用碼（當下生效），另發一組新碼；呼叫端已通過密碼閘門。
 * 與後端相同：新啟用碼冷卻期過了（或客戶提早同意）才能用，72 小時從那時起算；還在等的上一次重發一併結案。
 */
async function reissueActivation(session: AdminSession, institutionId: string, target: { id: string; name: string }): Promise<ActivationIssued> {
  const ts = now()
  const usableFrom = new Date(Date.parse(ts) + CHANGE_COOLDOWN_HOURS * 3_600_000).toISOString()
  const issued = await issueActivation(institutionId, session)
  const record: ActivationCode = { ...issued.record, usableFrom, expiresAt: new Date(Date.parse(usableFrom) + ACTIVATION_HOURS * 3_600_000).toISOString() }
  const revoked: string[] = []
  // 還在等的上一次重發被這次取代：與後端相同，自動取消並記一筆「取消待生效的變更」
  const superseded = pendingOf(institutionId).filter((c) => c.kind === 'activation-reissue')
  setState((s) => ({
    ...s,
    apiKeys: s.apiKeys.map((k) => {
      // 寬限期已結束的本來就已失效，不算成這次由管理員撤銷
      if (k.institutionId !== institutionId || expireGraceKey(k, Date.now()).status === 'revoked') return k
      revoked.push(k.hint)
      return { ...k, status: 'revoked' as const, revokedAt: ts, revokedBy: 'admin' as const, graceUntil: undefined }
    }),
    activationCodes: [record, ...s.activationCodes.map((c) => (c.institutionId === institutionId && c.status === 'pending' ? { ...c, status: 'superseded' as const } : c))],
  }))
  for (const old of superseded) endChange(old, { status: 'cancelled', reason: 'superseded', closedBy: session.username, note: '被新的啟用碼取代' }, ts)
  for (const old of superseded) log(session, '取消待生效的變更', `${old.summary}（變更編號 ${old.id}）；被新的啟用碼取代，自動取消`, target)
  const t = getState().institutions.find((x) => x.id === institutionId)!
  const c = scheduleChange(session, t, 'activation-reissue', `重新產生啟用碼：新啟用碼 ${record.hint} 開始可以使用`, APPROVAL_DETAILS.activation(issued.code.slice(-4)), { targetId: record.id })
  log(session, '產生啟用碼', `${record.hint}，${fmtDateTime(usableFrom)} 起 ${ACTIVATION_HOURS} 小時內有效（${scheduledNote(c)}）${revoked.length ? `；撤銷 ${revoked.join('、')}` : ''}`, target)
  return { activationCode: issued.code, expiresAt: record.expiresAt, usableFrom }
}

export async function revokeApiKey(session: AdminSession, institutionId: string, keyId: string, password: string) {
  const t = getState().institutions.find((x) => x.id === institutionId)
  const k = getState().apiKeys.find((x) => x.id === keyId)
  if (!t || !k) return
  await requirePassword(session, password, '撤銷 API Key', { id: institutionId, name: t.name })
  if (expireGraceKey(k, Date.now()).status === 'revoked') throw new Error('API Key 已是撤銷狀態。')
  setState((s) => ({ ...s, apiKeys: s.apiKeys.map((x) => (x.id === keyId ? { ...x, status: 'revoked', revokedAt: now(), revokedBy: 'admin', graceUntil: undefined } : x)) }))
  log(session, '撤銷 API Key', `撤銷 ${k.hint}`, { id: institutionId, name: t.name })
}

export async function updateIpAllowlist(session: AdminSession, institutionId: string, ips: string[], password: string) {
  const t = getState().institutions.find((x) => x.id === institutionId)
  if (!t) return
  await requirePassword(session, password, '更新 IP 白名單', { id: institutionId, name: t.name })
  setState((s) => ({ ...s, institutions: s.institutions.map((x) => (x.id === institutionId ? { ...x, ipAllowlist: ips, ipAllowlistUpdatedAt: now(), updatedAt: now() } : x)) }))
  log(session, '更新 IP 白名單', ips.length ? ips.join('、') : '清空（不限制來源 IP）', { id: institutionId, name: t.name })
}

/** 簽核鎖設定掛在客戶目前的簽名地址上。 */
function activeAddressOf(institutionId: string): SigningAddress {
  const a = getState().addresses.find((x) => x.institutionId === institutionId && x.status === 'active')
  if (!a) throw new PasswordError('找不到這家客戶目前的簽名地址')
  return a
}

function saveSignLock(addressId: string, lock: SignLock) {
  setState((s) => ({ ...s, addresses: s.addresses.map((a) => (a.id === addressId ? { ...a, signLock: lock } : a)) }))
}

function targetOf(institutionId: string): { t: Institution; target: { id: string; name: string } } {
  const t = getState().institutions.find((x) => x.id === institutionId)
  if (!t) throw new PasswordError('客戶不存在')
  return { t, target: { id: institutionId, name: t.name } }
}

/** 新增簽核鎖位址：須附持有人對綁定文字的簽名（證明位址正確、確實有人持有）。高風險，再驗密碼。 */
export async function addSignLockKey(session: AdminSession, institutionId: string, input: { lockAddress: string; note?: string; challenge: string; signature: string }, password: string) {
  const { t, target } = targetOf(institutionId)
  const lockAddress = input.lockAddress.trim().toLowerCase() as Hex
  const note = input.note?.trim() || undefined
  if (!LOCK_ADDRESS_RE.test(lockAddress)) throw new PasswordError('簽核鎖位址需為 0x 加 40 碼十六進位')
  if (note && note.length > LOCK_NOTE_MAX) throw new PasswordError(`備註最多 ${LOCK_NOTE_MAX} 字`)
  refuseNul(note, '備註')
  // 綁定文字與持有證明在密碼閘門之前驗（與後端相同）：驗不過不計入密碼鎖定
  const problem = bindingProblem(input.challenge, { customerCode: t.code, address: activeAddressOf(institutionId).address, lockAddress })
  if (problem) throw new PasswordError(problem)
  const signer = await recoverBindingSigner(input.challenge, input.signature.trim())
  if (signer !== lockAddress) throw new PasswordError('持有證明不符：簽名不是由這個簽核鎖位址簽出的')
  await requirePassword(session, password, '新增簽核鎖位址', target)
  const addr = activeAddressOf(institutionId)
  const lock = addr.signLock ?? NO_SIGN_LOCK
  if (lock.keys.some((k) => k.lockAddress === lockAddress)) throw new PasswordError('這個簽核鎖位址已登記在這個簽名地址底下')
  if (lock.keys.length >= MAX_LOCK_KEYS) throw new PasswordError(`一個簽名地址最多登記 ${MAX_LOCK_KEYS} 個簽核鎖位址。`)
  const ts = now()
  saveSignLock(addr.id, { ...lock, keys: [...lock.keys, { id: newId('slk'), lockAddress, note, boundAt: ts }], updatedAt: ts })
  log(session, '新增簽核鎖位址', `${lockAddress}${note ? `（${note}）` : ''}，簽名地址 ${shortAddress(addr.address)}`, target)
}

/**
 * 移除簽核鎖位址：與後端相同，走冷卻期，過了才移除。要求簽核鎖時至少要留一個（在等移除的也算拿掉了；要全部移除先關閉簽核鎖）。
 * 高風險，再驗密碼。
 */
export async function removeSignLockKey(session: AdminSession, institutionId: string, keyId: string, password: string) {
  applyDueChanges()
  const { t, target } = targetOf(institutionId)
  await requirePassword(session, password, '移除簽核鎖位址', target)
  const addr = activeAddressOf(institutionId)
  const lock = addr.signLock ?? NO_SIGN_LOCK
  const key = lock.keys.find((k) => k.id === keyId)
  if (!key) throw new PasswordError('簽核鎖位址不存在或已移除')
  const removing = pendingOf(institutionId).filter((c) => c.kind === 'sign-lock-key-remove' && c.address === addr.address)
  if (removing.some((c) => c.targetId === keyId)) throw new PasswordError('這個簽核鎖位址已經在等移除。')
  if (lock.required && lock.keys.length - removing.length <= 1) throw new PasswordError('這個簽名地址要求簽核鎖，至少要留一個簽核鎖位址；要全部移除請先關閉簽核鎖。')
  const what = `${key.lockAddress}${key.note ? `（${key.note}）` : ''}`
  const c = scheduleChange(session, t, 'sign-lock-key-remove', `移除簽核鎖位址 ${what}`, APPROVAL_DETAILS.keyRemove(addr.address, key.lockAddress), { address: addr.address, targetId: keyId })
  log(session, '移除簽核鎖位址', `待生效（${scheduledNote(c)}）：${what}，簽名地址 ${shortAddress(addr.address)}`, target)
}

/** 開啟或關閉簽核鎖：開啟立即生效（登記的每一個簽核鎖都要簽）；關閉與後端相同走冷卻期。高風險，再驗密碼；記一筆。 */
export async function updateSignLock(session: AdminSession, institutionId: string, input: { required: boolean }, password: string) {
  applyDueChanges()
  const { t, target } = targetOf(institutionId)
  await requirePassword(session, password, input.required ? '開啟簽核鎖' : '關閉簽核鎖', target)
  const addr = activeAddressOf(institutionId)
  const lock = addr.signLock ?? NO_SIGN_LOCK
  if (lock.required === input.required) throw new PasswordError('簽核鎖設定沒有變更。')
  if (input.required && lock.keys.length === 0) throw new PasswordError('還沒有登記簽核鎖位址，不能開啟。')
  const where = `簽名地址 ${shortAddress(addr.address)}`
  if (!input.required) {
    if (pendingOf(institutionId).some((c) => c.kind === 'sign-lock-disable')) throw new PasswordError('已經有一筆待生效的關閉簽核鎖。')
    const c = scheduleChange(session, t, 'sign-lock-disable', `關閉簽核鎖（${where}）`, APPROVAL_DETAILS.lockDisable(addr.address), { address: addr.address })
    log(session, '關閉簽核鎖', `待生效（${scheduledNote(c)}）：關閉，${where}`, target)
    return
  }
  const ts = now()
  saveSignLock(addr.id, { ...lock, required: true, updatedAt: ts })
  log(session, '開啟簽核鎖', `開啟（登記 ${lock.keys.length} 個，每一個都要簽），${where}`, target)
}

function pendingOf(institutionId: string): PendingChange[] {
  return getState().pendingChanges.filter((c) => c.institutionId === institutionId)
}

/**
 * 客戶提早同意時，簽核鎖要簽的文字（與後端 PendingChangeService.approvalMessage 相同）：標頭、客戶編號、變更編號，
 * 接著是變更內容（details，各種變更的寫法見 APPROVAL_DETAILS）。登記時算好存在變更裡，驗簽比對那一份。
 */
export function approvalMessage(customerCode: string, changeId: string, details: string[]): string {
  return [`Key Manager change approval`, `Customer: ${customerCode}`, `Change: ${changeId}`, ...details].join('\n')
}

/** 同意文字裡描述變更內容的幾行，與後端相同。 */
const APPROVAL_DETAILS = {
  cert: (fingerprint: string) => ['Action: replace client certificate', `New certificate SHA-256: ${fingerprint}`],
  activation: (codeLast4: string) => ['Action: reissue activation code', `New activation code ends with: ${codeLast4}`],
  lockDisable: (address: string) => ['Action: turn off sign lock', `Signing address: ${address}`],
  keyRemove: (address: string, lockAddress: string) => ['Action: remove sign lock address', `Signing address: ${address}`, `Sign lock address: ${lockAddress}`],
}

function scheduleChange(session: AdminSession, t: Institution, kind: PendingChangeKind, summary: string, details: string[], extra: Pick<PendingChange, 'address' | 'targetId' | 'cert'>): PendingChange {
  const ts = now()
  const id = newId('chg')
  const c: PendingChange = {
    id, institutionId: t.id, kind, summary, requestedBy: session.username, requestedAt: ts,
    effectiveAt: new Date(Date.parse(ts) + CHANGE_COOLDOWN_HOURS * 3_600_000).toISOString(), approvalMessage: approvalMessage(t.code, id, details), ...extra,
  }
  setState((s) => ({ ...s, pendingChanges: [...s.pendingChanges, c] }))
  return c
}

function scheduledNote(c: PendingChange): string {
  return `冷卻期 ${CHANGE_COOLDOWN_HOURS} 小時，${fmtDateTime(c.effectiveAt)} 生效（變更編號 ${c.id}）`
}

const PENDING_ACTION: Record<PendingChangeKind, AdminAction> = {
  'cert-replace': '更換客戶端憑證', 'activation-reissue': '產生啟用碼', 'sign-lock-disable': '關閉簽核鎖', 'sign-lock-key-remove': '移除簽核鎖位址',
}

/** 套用時不成立的條件：代碼（結案的 reason）與說明（note、操作紀錄），與後端 PendingChangeService.Failure 相同。 */
type FailureReason = Extract<EndedChangeReason, 'address-changed' | 'cert-fingerprint-in-use' | 'activation-code-unusable' | 'lock-key-already-removed' | 'lock-key-last-required'>
const FAILURE_NOTE: Record<FailureReason, string> = {
  'address-changed': '簽名地址已變更',
  'cert-fingerprint-in-use': '新憑證的指紋已登記在另一家客戶',
  'activation-code-unusable': '啟用碼已作廢或已使用',
  'lock-key-already-removed': '簽核鎖位址已移除',
  'lock-key-last-required': '簽名地址要求簽核鎖，至少要留一個簽核鎖位址',
}

/**
 * 套用一筆待生效的變更（時間到了，或客戶提早同意）。與後端相同：條件不成立（簽名地址已變更、位址已移除…）就不套用，
 * 記一筆失敗的操作紀錄。回傳 applied 或 failed。
 */
export function applyPendingChange(c: PendingChange, by: 'system' | 'institution'): 'applied' | 'failed' {
  const ts = now()
  const why = by === 'system' ? '冷卻期到期' : '客戶提早同意'
  const t = getState().institutions.find((x) => x.id === c.institutionId)
  if (!t) throw new Error('客戶不存在')
  let failure: FailureReason | undefined
  const addr = getState().addresses.find((a) => a.institutionId === c.institutionId && a.status === 'active')
  if (c.kind === 'cert-replace' && c.cert) {
    if (getState().institutions.some((x) => x.id !== t.id && x.clientCert?.fingerprint === c.cert!.fingerprint)) failure = 'cert-fingerprint-in-use'
    else setState((s) => ({ ...s, institutions: s.institutions.map((x) => (x.id === t.id ? { ...x, clientCert: { ...c.cert!, registeredAt: ts }, updatedAt: ts } : x)) }))
  } else if (c.kind === 'activation-reissue') {
    const code = getState().activationCodes.find((a) => a.id === c.targetId)
    if (!code || code.status !== 'pending') failure = 'activation-code-unusable'
    else if (!code.usableFrom || code.usableFrom > ts) {
      const expiresAt = new Date(Date.parse(ts) + ACTIVATION_HOURS * 3_600_000).toISOString()
      setState((s) => ({ ...s, activationCodes: s.activationCodes.map((a) => (a.id === code.id ? { ...a, usableFrom: ts, expiresAt } : a)) }))
    }
  } else if (!addr || addr.address !== c.address) failure = 'address-changed'
  else {
    const lock = addr.signLock ?? NO_SIGN_LOCK
    if (c.kind === 'sign-lock-disable') saveSignLock(addr.id, { ...lock, required: false, updatedAt: ts })
    else if (!lock.keys.some((k) => k.id === c.targetId)) failure = 'lock-key-already-removed'
    else if (lock.required && lock.keys.length <= 1) failure = 'lock-key-last-required'
    else saveSignLock(addr.id, { ...lock, keys: lock.keys.filter((k) => k.id !== c.targetId), updatedAt: ts })
  }
  endChange(c, failure
    ? { status: 'failed', reason: failure, closedBy: by, note: FAILURE_NOTE[failure] }
    : { status: 'applied', reason: by === 'system' ? 'cooldown-elapsed' : 'institution-approved', closedBy: by, note: why }, ts)
  appendAdminLog({
    admin: 'system', adminName: '系統', action: PENDING_ACTION[c.kind], ip: '-', result: failure ? 'failed' : 'ok', targetId: t.id, targetName: t.name,
    detail: failure ? `待生效的變更沒有生效（變更編號 ${c.id}，${why}）：${c.summary}；原因：${FAILURE_NOTE[failure]}` : `待生效的變更生效（變更編號 ${c.id}，${why}）：${c.summary}`,
  })
  return failure ? 'failed' : 'applied'
}

/** 結案：從待生效的清單移到已結束的變更（與後端 pending_change 的結案相同，原因的代碼見 EndedChangeReason）。 */
function endChange(c: PendingChange, end: Pick<EndedChange, 'status' | 'reason' | 'closedBy' | 'note'>, closedAt: string) {
  const ended: EndedChange = {
    id: c.id, institutionId: c.institutionId, kind: c.kind, summary: c.summary, requestedBy: c.requestedBy, requestedAt: c.requestedAt,
    effectiveAt: c.effectiveAt, closedAt, ...end,
  }
  setState((s) => ({ ...s, pendingChanges: s.pendingChanges.filter((x) => x.id !== c.id), endedChanges: [...s.endedChanges, ended] }))
}

/** 已結束的變更，結束時間新的在前（同時結束的，後結案的在前）。 */
export function listEndedChanges(institutionId: string): EndedChange[] {
  applyDueChanges()
  return getState().endedChanges.map((c, i) => ({ c, i })).filter(({ c }) => c.institutionId === institutionId)
    .sort((a, b) => b.c.closedAt.localeCompare(a.c.closedAt) || b.i - a.i).map(({ c }) => c)
}

/** 示範模式沒有排程：每次操作與客戶 API 呼叫前，先套用冷卻期已到的變更。 */
export function applyDueChanges() {
  const ts = now()
  for (const c of getState().pendingChanges.filter((x) => x.effectiveAt <= ts)) applyPendingChange(c, 'system')
}

/** 取消一筆待生效的變更（再驗密碼）。重發啟用碼的取消會作廢那組啟用碼；已撤銷的 API Key 不會恢復。 */
export async function cancelPendingChange(session: AdminSession, institutionId: string, changeId: string, password: string) {
  applyDueChanges()
  const { target } = targetOf(institutionId)
  const c = getState().pendingChanges.find((x) => x.id === changeId && x.institutionId === institutionId)
  if (!c) throw new PasswordError('這筆變更已經生效或取消，不能取消。')
  await requirePassword(session, password, '取消待生效的變更', target)
  endChange(c, { status: 'cancelled', reason: 'admin-cancelled', closedBy: session.username, note: '管理員取消' }, now())
  setState((s) => ({
    ...s,
    activationCodes: c.kind === 'activation-reissue' ? s.activationCodes.map((a) => (a.id === c.targetId && a.status === 'pending' ? { ...a, status: 'superseded' as const } : a)) : s.activationCodes,
  }))
  log(session, '取消待生效的變更', `${c.summary}（變更編號 ${c.id}）${c.kind === 'activation-reissue' ? '；啟用碼作廢，已撤銷的 API Key 不會恢復' : ''}`, target)
}

/**
 * 每日系統檢查的示範結果：今天稍早檢查過，全部正常（示範資料不放警告，頁首不出現提示列）。
 * prod 模式是後端自己檢查的結果（GET /admin/system-health）。
 */
export function systemHealth(): SystemHealth {
  const now = Date.now()
  const today8 = new Date(new Date(now + 8 * 3600_000).toISOString().slice(0, 10) + 'T00:00:00Z').getTime()   // 台北今天 08:00 = UTC 00:00
  const checked = today8 <= now ? today8 : today8 - 86_400_000
  const day = 86_400_000
  const expiry = (days: number) => ({ expiresAt: new Date(checked + days * day).toISOString(), daysLeft: days })
  return {
    mailDelivery: mailDeliveryHealth(now),
    status: 'ok',
    checkedAt: new Date(checked).toISOString(),
    items: [
      { key: 'client-ca-crl', name: '撤銷清單', level: 'ok', ...expiry(364) },
      { key: 'client-ca', name: '客戶端憑證的 CA 憑證', level: 'ok', ...expiry(1824) },
      { key: 'server-ip', name: '伺服器憑證（用 IP 連）', level: 'ok', ...expiry(729) },
      { key: 'data-disk', name: '資料磁碟', level: 'ok', usedPercent: 41 },
      { key: 'time-sync', name: '校時', level: 'ok', offsetSeconds: 0.000012 },
      { key: 'call-log-retention', name: '呼叫紀錄的保存期限', level: 'ok', message: '保存 24 個月，最舊資料 5 個月' },
    ],
  }
}

/** 與後端相同：改任何一項都要再驗一次密碼（密碼錯記一筆失敗、計入鎖定）；內容沒變也要驗。 */
export async function updateMailNotification(session: AdminSession, id: string, patch: Partial<Pick<MailNotification, 'enabled' | 'toInstitutionContact' | 'recipients' | 'subject' | 'body'>>, password: string) {
  const before = getState().mailNotifications.find((m) => m.id === id)
  if (!before) throw new Error('找不到這種通知信')
  // 與後端相同：先擋下，不驗密碼
  if (before.security && (patch.enabled === false || patch.toInstitutionContact === false)) {
    throw new PasswordError(`「${before.name}」是安全相關的通知信，不能停用，也不能移除客戶技術聯絡人。`)
  }
  await requirePassword(session, password, '更新郵件通知', { id, name: before.name })
  saveMailNotification(session, before, patch)
}

function saveMailNotification(session: AdminSession, before: MailNotification, patch: Partial<Pick<MailNotification, 'enabled' | 'toInstitutionContact' | 'recipients' | 'subject' | 'body'>>, note?: string) {
  const id = before.id
  const changes: string[] = []
  const diffs: string[] = []
  if (patch.enabled !== undefined && before.enabled !== patch.enabled) changes.push(patch.enabled ? '啟用' : '停用')
  if (patch.toInstitutionContact !== undefined && before.toInstitutionContact !== patch.toInstitutionContact) changes.push(patch.toInstitutionContact ? '加入客戶技術聯絡人' : '移除客戶技術聯絡人')
  if (patch.recipients && [...before.recipients].sort().join(',') !== [...patch.recipients].sort().join(',')) {
    changes.push('修改收件人')
    diffs.push(inlineDiff('收件人', recipientsText(before.recipients), recipientsText(patch.recipients)))
  }
  if (patch.subject !== undefined && before.subject !== patch.subject) {
    changes.push('修改主旨')
    diffs.push(inlineDiff('主旨', before.subject, patch.subject))
  }
  if (patch.body !== undefined && before.body !== patch.body) {
    changes.push('修改內文')
    diffs.push(`【內文】\n改前：\n${indent(before.body)}\n改後：\n${indent(patch.body)}`)
  }
  // 與後端相同：內容和現有的一樣就不存、不記
  if (!changes.length) return
  setState((s) => ({ ...s, mailNotifications: s.mailNotifications.map((m) => (m.id === id ? { ...m, ...patch, updatedAt: now() } : m)) }))
  const summary = (note ? [note, ...changes] : changes).join('；')
  log(session, '更新郵件通知', diffs.length ? `${summary}\n\n${diffs.join('\n\n')}` : summary, { id, name: before.name })
}

// 與後端 MailTemplateService.detail 相同：第一行是改了什麼，之後每一項空一行列出改前與改後；內文每一行縮排兩個空白
const inlineDiff = (label: string, before: string, after: string) => `【${label}】\n改前：${before}\n改後：${after}`
const recipientsText = (r: string[]) => (r.length ? r.join('、') : '（無）')
// 同 Java 的 String.lines()：以 \n、\r\n、\r 分行，最後的換行不多算一行
const indent = (text: string) => text.split(/\r\n|\r|\n/).filter((l, i, all) => i < all.length - 1 || l !== '').map((l) => `  ${l}`).join('\n')

/** 與後端相同：只還原主旨與內文，操作紀錄記「還原預設範本」；本來就是預設內容時不存、不記。 */
export async function restoreMailDefault(session: AdminSession, id: string, password: string) {
  const d = defaultMailNotifications().find((m) => m.id === id)
  const before = getState().mailNotifications.find((m) => m.id === id)
  if (!d || !before) throw new Error('找不到這種通知信')
  await requirePassword(session, password, '更新郵件通知', { id, name: before.name })
  saveMailNotification(session, before, { subject: d.subject, body: d.body }, '還原預設範本')
}

/**
 * 寄測試信：示範模式不真的寄，只照後端的規則檢查、寫操作紀錄。寄信功能關閉時不能寄；每分鐘最多 5 封。
 */
const testMailTimes = new Map<string, number[]>()
export async function sendTestMail(session: AdminSession, raw: string) {
  await sleep(400)
  if (!getState().mailSendingEnabled) throw new PasswordError('寄信功能未開啟，無法寄測試信。')
  const email = raw.trim()
  if (!email) throw new PasswordError('請輸入收件信箱。')
  if (email.length > 254 || !isValidEmail(email) || /[^\x00-\x7f]/.test(email)) throw new PasswordError(`收件信箱格式不正確：${email}`)
  // 與後端相同：每位管理員各算
  const nowMs = Date.now()
  const times = (testMailTimes.get(session.username) ?? []).filter((t) => t > nowMs - 60_000)
  if (times.length >= 5) throw new PasswordError('測試信每分鐘最多寄 5 封，請稍後再試。')
  testMailTimes.set(session.username, [...times, nowMs])
  log(session, '寄測試信', email)
}

/** 示範的寄送狀態：照後端的規則由寄送紀錄算；寄信功能關閉時是 null。 */
function mailDeliveryHealth(nowMs: number): SystemHealth['mailDelivery'] {
  const s = getState()
  if (!s.mailSendingEnabled) return null
  const pending = s.mailDeliveries.filter((d) => d.status === 'pending' || d.status === 'sending')
  const oldest = pending.map((d) => d.createdAt).sort()[0] ?? null
  const failedLast24h = s.mailDeliveries.filter((d) => d.status === 'failed' && d.failedAt && Date.parse(d.failedAt) >= nowMs - 86_400_000).length
  const age = oldest ? nowMs - Date.parse(oldest) : 0
  const overdue = age > 300_000
  const level = age > 3_600_000 ? 'critical' : overdue || failedLast24h > 0 ? 'warning' : 'ok'
  return { level, pending: pending.length, oldestPendingAt: oldest, failedLast24h, overdue }
}

export function logExport(session: AdminSession, action: '匯出呼叫紀錄' | '匯出操作紀錄' | '匯出通知信寄送紀錄', detail: string) {
  log(session, action, detail)
}

/** 示範用：重建種子資料。prod 模式沒有這個功能，所以不列入操作類別、也不寫操作紀錄。 */
export async function resetDemoData() {
  localStorage.removeItem(PASSWORD_KEY)
  localStorage.removeItem(MFA_KEY)
  localStorage.removeItem(RESCUE_KEY)
  localStorage.removeItem(LOCK_KEY)
  await resetStore()
}

