import { prodApi } from './prod'
import type { AdminApi } from './types'

export { API_MODE } from './mode'
export { onSessionLost, refreshAll, refreshInstitutions, refreshMail, refreshRecentCalls } from './prod'
export { logs } from './logs'
export type { AdminLogFilters, CallLogFilters, CallsPreset, MailDeliveryFilters } from './logs'
export * from './shared'
export type { ActivationIssued, AdminApi } from './types'
export { initStore, useStore } from '@/mock/store'

// mock 層只在 mock 模式動態載入（條件要直接寫 import.meta.env.MODE，建置時才會整段剔除）：prod 的建置產物不含模擬後端與示範資料
const api: AdminApi = import.meta.env.MODE === 'prod' ? prodApi : (await import('./mock-api')).mockApi

export const {
  restoreSession, login, startPasswordReset, completeLogin, finishPasswordReset, keepAlive, lockedUntil, logout, changePassword,
  rescueStatus, regenerateRescueKit, startMfaReset, finishMfaReset,
  createInstitution, updateInstitution, suspendInstitution, resumeInstitution, changeAddress, replaceClientCert, regenerateActivationCode, revokeApiKey, updateIpAllowlist, cancelPendingChange, listEndedChanges,
  addSignLockKey, removeSignLockKey, updateSignLock,
  systemHealth, updateMailNotification, restoreMailDefault, sendTestMail,
} = api
