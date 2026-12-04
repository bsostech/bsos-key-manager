import type { SystemHealth } from '../shared'
import type { AdminApi } from '../types'
import { auth } from './auth'
import { request } from './http'
import { institutions } from './institutions'

export { onSessionLost } from './http'
export { refreshAll, refreshInstitutions, refreshMail, refreshRecentCalls } from './data'

export const prodApi: AdminApi = { ...auth, ...institutions, systemHealth: () => request<SystemHealth>('GET', '/admin/system-health') }
