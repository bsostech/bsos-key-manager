/**
 * prod：客戶管理與郵件通知的操作（寄測試信沒有資料要套，只看成功與否）。每個動作的回應就是操作後的完整資料（新增客戶是新客戶的詳情，郵件通知是改完的那一種信），
 * 直接套進畫面讀的 store、不再重抓：操作後再重抓整份，列表讀取失敗或卡住時，剛完成的操作在畫面上就看不到。
 *
 * 後端的錯誤訊息本來就是寫給人看的，直接當 PasswordError 顯示。
 */
import { normalizeFingerprint, PasswordError } from '../shared'
import type { AdminApi } from '../types'
import { address, applyInstitution, applyMail, endedChange } from './data'
import { ApiError, request } from './http'

type Institutions = Pick<AdminApi, 'createInstitution' | 'updateInstitution' | 'suspendInstitution' | 'resumeInstitution' | 'changeAddress' | 'replaceClientCert'
  | 'regenerateActivationCode' | 'revokeApiKey' | 'updateIpAllowlist' | 'cancelPendingChange' | 'listEndedChanges' | 'addSignLockKey' | 'removeSignLockKey' | 'updateSignLock'
  | 'updateMailNotification' | 'restoreMailDefault' | 'sendTestMail'>

type Json = Record<string, unknown>
const path = (id: string, rest = '') => `/admin/institutions/${encodeURIComponent(id)}${rest}`

async function run<T>(action: () => Promise<T>): Promise<T> {
  try {
    return await action()
  } catch (e) {
    if (e instanceof ApiError) throw new PasswordError(e.message, e.code === 'PASSWORD_INVALID')
    throw e
  }
}

export const institutions: Institutions = {
  createInstitution: (_session, input) => run(async () => {
    const r = await request<Json>('POST', '/admin/institutions', {
      name: input.name, taxId: input.taxId, contactName: input.contactName, contactEmail: input.contactEmail,
      contactPhone: input.contactPhone, note: input.note, ipAllowlist: input.ipAllowlist,
      clientCert: { fingerprint: normalizeFingerprint(input.clientCert.fingerprint), expiresAt: input.clientCert.expiresAt, subject: input.clientCert.subject },
    })
    const institution = applyInstitution(r)
    return { institution, address: address(institution.id, r.signingAddress as Json), activationCode: String(r.activationCode), expiresAt: String(r.activationExpiresAt) }
  }),

  updateInstitution: (_session, id, patch, password) => run(async () => {
    applyInstitution(await request<Json>('PATCH', path(id), { ...patch, password }))
  }),

  suspendInstitution: (_session, id, reason, password) => run(async () => {
    applyInstitution(await request<Json>('POST', path(id, '/suspend'), { password, reason: reason.trim() || undefined }))
  }),

  resumeInstitution: (_session, id, password, reissue) => run(async () => {
    const r = await request<Json>('POST', path(id, '/resume'), { password, reissue })
    applyInstitution(r)
    return typeof r.activationCode === 'string' ? { activationCode: r.activationCode, expiresAt: String(r.activationExpiresAt), usableFrom: String(r.activationUsableFrom) } : null
  }),

  changeAddress: (_session, id, reason, password) => run(async () => {
    const r = await request<Json & { addressChange: { previous: Json; next: Json } }>('POST', path(id, '/address'), { password, reason: reason.trim() || undefined, assetsMigrated: true })
    applyInstitution(r)
    return { previous: address(id, r.addressChange.previous), next: address(id, r.addressChange.next) }
  }),

  replaceClientCert: (_session, id, cert, password) => run(async () => {
    applyInstitution(await request<Json>('POST', path(id, '/client-cert'), { password, fingerprint: normalizeFingerprint(cert.fingerprint), expiresAt: cert.expiresAt, subject: cert.subject }))
  }),

  regenerateActivationCode: (_session, id, password) => run(async () => {
    const r = await request<Json>('POST', path(id, '/activation-code'), { password })
    applyInstitution(r)
    return { activationCode: String(r.activationCode), expiresAt: String(r.activationExpiresAt), usableFrom: String(r.activationUsableFrom) }
  }),

  cancelPendingChange: (_session, id, changeId, password) => run(async () => {
    applyInstitution(await request<Json>('POST', path(id, `/pending-changes/${encodeURIComponent(changeId)}/cancel`), { password }))
  }),

  // 只讀，結果不放進 store：客戶詳情打開時查一次，取消、變更地址等操作之後再查
  listEndedChanges: async (id) => {
    const r = await request<{ data: Json[] }>('GET', path(id, '/ended-changes'))
    return r.data.map((c) => endedChange(id, c))
  },

  revokeApiKey: (_session, id, keyId, password) => run(async () => {
    applyInstitution(await request<Json>('POST', path(id, `/api-keys/${encodeURIComponent(keyId)}/revoke`), { password }))
  }),

  updateIpAllowlist: (_session, id, ips, password) => run(async () => {
    applyInstitution(await request<Json>('PUT', path(id, '/ip-allowlist'), { password, ips }))
  }),

  addSignLockKey: (_session, id, input, password) => run(async () => {
    applyInstitution(await request<Json>('POST', path(id, '/sign-lock/keys'), { password, lockAddress: input.lockAddress.trim(), note: input.note?.trim() || undefined, challenge: input.challenge, signature: input.signature.trim() }))
  }),

  removeSignLockKey: (_session, id, keyId, password) => run(async () => {
    applyInstitution(await request<Json>('POST', path(id, `/sign-lock/keys/${encodeURIComponent(keyId)}/remove`), { password }))
  }),

  updateSignLock: (_session, id, input, password) => run(async () => {
    applyInstitution(await request<Json>('PUT', path(id, '/sign-lock'), { password, required: input.required }))
  }),

  updateMailNotification: (_session, id, patch, password) => run(async () => {
    applyMail(await request<Json>('PATCH', `/admin/mail-notifications/${encodeURIComponent(id)}`, { password, ...patch }))
  }),

  restoreMailDefault: (_session, id, password) => run(async () => {
    applyMail(await request<Json>('POST', `/admin/mail-notifications/${encodeURIComponent(id)}/restore-default`, { password }))
  }),

  sendTestMail: (_session, email) => run(async () => {
    await request<Json>('POST', '/admin/mail-notifications/test', { email })
  }),
}
