/**
 * 簽核鎖：畫面與模擬後端共用的純函式，不碰簽章演算（驗簽在後端；mock 在 mock/sign-lock.ts）。
 */
import type { Hex, SignLock } from '@/mock/types'

export const LOCK_ADDRESS_RE = /^0x[0-9a-fA-F]{40}$/
export const LOCK_SIGNATURE_RE = /^0x[0-9a-fA-F]{130}$/
/** 一個簽名請求最多附幾個簽核鎖簽名 */
export const MAX_APPROVALS = 10
/** 一個簽名地址最多登記幾個簽核鎖位址 */
export const MAX_LOCK_KEYS = 20
/** 門檻的上限：一個簽名請求最多附 MAX_APPROVALS 個簽名，門檻再高就永遠簽不過 */
export const MAX_THRESHOLD = MAX_APPROVALS
export const LOCK_NOTE_MAX = 40

export const NO_SIGN_LOCK: SignLock = { required: false, threshold: 1, keys: [] }

/** 簽核鎖簽的內容：簽名地址 20 bytes 接上摘要 32 bytes，共 52 bytes（以 0x 十六進位表示，給 personal_sign 當位元組簽）。 */
export function lockMessage(address: string, digest: string): Hex {
  return `0x${address.slice(2).toLowerCase()}${digest.slice(2).toLowerCase()}`
}

/**
 * 新增簽核鎖位址時，持有人要簽的綁定文字（格式與後端逐字一致）。
 * 沒有期限：已綁客戶、簽名地址與簽核鎖位址，用過即作廢，送出又要後台密碼。
 */
export function bindingChallenge(input: { customerCode: string; address: string; lockAddress: string; nonce: string }): string {
  return [
    'Key Manager sign-lock binding',
    `Customer: ${input.customerCode}`,
    `Address: ${input.address.toLowerCase()}`,
    `Lock: ${input.lockAddress.toLowerCase()}`,
    `Nonce: ${input.nonce}`,
  ].join('\n')
}

export function bindingNonce(): string {
  const b = new Uint8Array(8)
  crypto.getRandomValues(b)
  return Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('')
}

/** 檢查綁定文字：五行逐字符合、欄位是這家客戶目前的值。不符回原因，符合回 null。 */
export function bindingProblem(text: string, expect: { customerCode: string; address: string; lockAddress: string }): string | null {
  const lines = text.split('\n')
  const nonce = /^Nonce: ([0-9a-f]{16})$/.exec(lines[4] ?? '')?.[1]
  if (lines.length !== 5 || !nonce) return '綁定文字格式不符'
  if (bindingChallenge({ ...expect, nonce }) !== text) return '綁定文字的客戶、簽名地址或簽核鎖位址與這次新增的不符'
  return null
}

/** 清單與詳情用的簡短說明：「簽核鎖 2／3」；沒有要求回 null。 */
export function signLockLabel(lock: SignLock | undefined): string | null {
  return lock?.required ? `簽核鎖 ${lock.threshold}／${lock.keys.length}` : null
}

export function shortAddress(a: string): string {
  return `${a.slice(0, 6)}…${a.slice(-4)}`
}
