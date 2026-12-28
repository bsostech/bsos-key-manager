/**
 * 畫面用的資料：整份狀態放在記憶體，畫面以 useSyncExternalStore 訂閱。
 * mock 模式：由種子資料建立，變更後寫入 localStorage（正式系統由後端資料庫取代）。
 * prod 模式：一開始是空的，登入後由 api/prod/data.ts 從後台 API 載入，不寫 localStorage、沒有種子資料。
 */
import { useSyncExternalStore } from 'react'
import type { State } from './types'
import { expireGraceKey } from '@/api/shared'
import brand from '@brand/brand.json'

const STORAGE_KEY = `${brand.storagePrefix}.state.v20`
const LEGACY_KEYS = Array.from({ length: 19 }, (_, i) => `${brand.storagePrefix}.state.v${i + 1}`)

let state: State | null = null
const listeners = new Set<() => void>()

function persist() {
  if (!state || import.meta.env.MODE === 'prod') return
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(state))
  } catch {
    /* 容量不足時略過，不影響畫面 */
  }
}

function notify() {
  for (const l of listeners) l()
}

export function getState(): State {
  if (!state) throw new Error('store 尚未初始化')
  return state
}

/** prod：從後台載入的資料直接取代整份狀態。 */
export function replaceState(next: State) {
  state = next
  notify()
}

export function emptyState(): State {
  return {
    version: 20, seededAt: new Date().toISOString(), institutions: [], addresses: [], activationCodes: [], pendingChanges: [], endedChanges: [], apiKeys: [],
    signRequests: [], callLogs: [], adminLogs: [], mailNotifications: [], mailSendingEnabled: false, mailDeliveries: [], demoSecrets: {},
  }
}

export function setState(updater: (prev: State) => State) {
  state = updater(getState())
  persist()
  notify()
}

export function subscribe(listener: () => void) {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}

// 畫面讀到的是換算過的狀態：寬限期已過的舊 API Key 直接當成已撤銷（資料本身不動）。同一份狀態只換算一次，快照才穩定。
// 限制：頁面開著不動、時間剛好走過寬限到期時，畫面要等下一次操作或重新載入才會變。
let shown: { from: State; to: State } | null = null
function getShown(): State {
  const from = getState()
  if (shown?.from !== from) {
    const nowMs = Date.now()
    shown = { from, to: from.apiKeys.some((k) => expireGraceKey(k, nowMs) !== k) ? { ...from, apiKeys: from.apiKeys.map((k) => expireGraceKey(k, nowMs)) } : from }
  }
  return shown.to
}

export function useStore(): State {
  return useSyncExternalStore(subscribe, getShown, getShown)
}

export async function initStore(): Promise<void> {
  if (state) return
  if (import.meta.env.MODE === 'prod') {
    state = emptyState()
    notify()
    return
  }
  for (const k of LEGACY_KEYS) localStorage.removeItem(k)
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    if (raw) {
      const parsed = JSON.parse(raw) as State
      if (parsed.version === 20) {
        // 信件名稱、時機、說明不可編輯，一律以程式預設為準。預設內容只在 mock 載入，prod 的產物不含它
        const { defaultMailNotifications, OUTDATED_DEFAULT_BODIES } = await import('./mail-defaults')
        const defaults = defaultMailNotifications()
        if (!parsed.mailNotifications) parsed.mailNotifications = defaults
        // 依程式預設的順序重建；新加入的信件種類直接補上。
        const saved = parsed.mailNotifications
        parsed.mailNotifications = defaults.map((d) => {
          const m = saved.find((x) => x.id === d.id)
          if (!m) return d
          const security = d.security ? { security: true, enabled: true, toInstitutionContact: true } : { security: false }
          return { ...m, name: d.name, trigger: d.trigger, description: d.description, placeholders: d.placeholders, subject: m.subject ?? d.subject, body: m.body == null || OUTDATED_DEFAULT_BODIES[d.id]?.includes(m.body) ? d.body : m.body, ...security }
        })
        state = parsed
        notify()
        return
      }
    }
  } catch {
    /* 損毀則重建 */
  }
  state = await (await import('./seed')).buildSeed()
  persist()
  notify()
}

/** 清除模擬資料並重建種子（示範用）。 */
export async function resetStore(): Promise<void> {
  localStorage.removeItem(STORAGE_KEY)
  localStorage.removeItem(`${brand.storagePrefix}.mock-hsm`)
  state = await (await import('./seed')).buildSeed()
  persist()
  notify()
}
