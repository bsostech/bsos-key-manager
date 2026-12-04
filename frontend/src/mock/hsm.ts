/**
 * 模擬 HSM 連線層。
 *
 * 正式系統由後端透過 PKCS#11 操作地端 HSM，私鑰永不離開 HSM。這裡以 viem 在瀏覽器內模擬同一組操作，
 * 讓地址與簽章都是真實演算、可被驗證；私鑰暫存於 localStorage，僅供示範。
 *
 * 用到的 HSM 操作：
 *   產生 secp256k1 私鑰 → keyId、publicKey（每個機構各自獨立，不共用）
 *   查詢私鑰
 *   以私鑰對 32 bytes 摘要簽名
 *   健康狀態
 */
import { generatePrivateKey, privateKeyToAccount } from 'viem/accounts'
import { parseSignature } from 'viem'
import { sleep } from './ids'
import type { Hex, SignatureParts } from './types'
import brand from '@brand/brand.json'

const STORAGE_KEY = `${brand.storagePrefix}.mock-hsm`

interface StoredKey {
  keyId: string
  privateKey: Hex
  createdAt: string
}

export interface HsmKeyInfo {
  keyId: string
  address: Hex
  publicKey: Hex
  createdAt: string
}

export class HsmError extends Error {
  code: 'KEY_NOT_FOUND' | 'INVALID_DIGEST' | 'HSM_UNAVAILABLE'
  constructor(code: 'KEY_NOT_FOUND' | 'INVALID_DIGEST' | 'HSM_UNAVAILABLE', message: string) {
    super(message)
    this.code = code
  }
}

function load(): Record<string, StoredKey> {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    return raw ? (JSON.parse(raw) as Record<string, StoredKey>) : {}
  } catch {
    return {}
  }
}

function save(keys: Record<string, StoredKey>) {
  localStorage.setItem(STORAGE_KEY, JSON.stringify(keys))
}

function toInfo(k: StoredKey): HsmKeyInfo {
  const account = privateKeyToAccount(k.privateKey)
  // 後端回的地址一律小寫，示範模式照做（viem 的 account.address 是大小寫混合的檢查碼格式）
  return { keyId: k.keyId, address: account.address.toLowerCase() as Hex, publicKey: account.publicKey, createdAt: k.createdAt }
}

/** 模擬 HSM 往返延遲（同機房 ms 級）。 */
const latency = (min: number, max: number) => sleep(min + Math.random() * (max - min))

export const DIGEST_RE = /^0x[0-9a-fA-F]{64}$/

export const hsm = {
  async health(): Promise<{ status: 'ok'; model: string; slot: string }> {
    await latency(20, 60)
    return { status: 'ok', model: 'HSM（模擬）', slot: 'partition-sign-01' }
  },

  /** 產生私鑰並回傳地址；正式環境此步驟在 HSM 內完成、私鑰不可匯出。 */
  async generateKey(label: string): Promise<HsmKeyInfo> {
    await latency(250, 600)
    return this.generateKeySync(label, new Date().toISOString())
  },

  /** 種子資料用：同步產生，不模擬延遲。 */
  generateKeySync(label: string, createdAt: string): HsmKeyInfo {
    const keys = load()
    // keyId 直接用 HSM 金鑰代號（KM-SIGN-…），與後端一致：prod 畫面顯示的 keyId 就是後端的 hsmKeyLabel
    const stored: StoredKey = { keyId: label, privateKey: generatePrivateKey(), createdAt }
    keys[stored.keyId] = stored
    save(keys)
    return toInfo(stored)
  },

  async getKey(keyId: string): Promise<HsmKeyInfo> {
    await latency(10, 30)
    const k = load()[keyId]
    if (!k) throw new HsmError('KEY_NOT_FOUND', `HSM 找不到私鑰 ${keyId}`)
    return toInfo(k)
  },

  /** 對 32 bytes 摘要做 secp256k1 簽名；不加任何前綴，內容由機構端決定。 */
  async sign(keyId: string, digest: string): Promise<SignatureParts> {
    await latency(120, 380)
    const k = load()[keyId]
    if (!k) throw new HsmError('KEY_NOT_FOUND', `HSM 找不到私鑰 ${keyId}`)
    if (!DIGEST_RE.test(digest)) throw new HsmError('INVALID_DIGEST', 'hash 需為 32 bytes 的 0x 十六進位字串')
    const account = privateKeyToAccount(k.privateKey)
    const hex = await account.sign({ hash: digest as Hex })
    const s = parseSignature(hex)
    const yParity = Number(s.yParity ?? ((Number(s.v) - 27) & 1))
    return { r: s.r, s: s.s, v: Number(s.v ?? yParity + 27), yParity, hex }
  },
}
