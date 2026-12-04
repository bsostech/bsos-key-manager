/**
 * 簽核鎖的驗簽（模擬後端）與示範用的簽核鎖私鑰。
 *
 * 正式系統的簽核鎖私鑰在簽核人員自己手上（硬體錢包、瀏覽器錢包），本服務只存位址、只驗簽。
 * 這裡為了示範「附簽核鎖簽名才放行」，把示範簽核鎖的私鑰放在瀏覽器裡，只在示範模式使用。
 */
import { generatePrivateKey, privateKeyToAccount } from 'viem/accounts'
import { recoverMessageAddress } from 'viem'
import { lockMessage, LOCK_SIGNATURE_RE } from '@/lib/sign-lock'
import type { Hex } from './types'
import brand from '@brand/brand.json'

const DEMO_KEYS_STORAGE = `${brand.storagePrefix}.demo-lock-keys`

/** 種子資料用的示範簽核鎖：Hardhat 公開的測試帳號，只能用於測試。 */
export const SEED_LOCK_KEYS: Record<string, Hex> = {
  '0x70997970c51812dc3a010c7d01b50e0d17dc79c8': '0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d',
  '0x3c44cdddb6a900fa2b585dd299e03d12fa4293bc': '0x5de4111afa1a4b94908f83103eb1f1706367c2e68ca870fc3fb9a804cdab365a',
  '0x90f79bf6eb2c4f870365e785982e1f101e93b906': '0x7c852118294e51e653712a81e05800f419141751be58f605c371e15141b007a6',
}

function storedKeys(): Record<string, Hex> {
  try {
    return JSON.parse(localStorage.getItem(DEMO_KEYS_STORAGE) ?? '{}') as Record<string, Hex>
  } catch {
    return {}
  }
}

function demoKey(lockAddress: string): Hex | undefined {
  const a = lockAddress.toLowerCase()
  return SEED_LOCK_KEYS[a] ?? storedKeys()[a]
}

/** 示範：產生一把新的簽核鎖（私鑰存在瀏覽器），回傳位址。 */
export function createDemoLockKey(): Hex {
  const pk = generatePrivateKey()
  const address = privateKeyToAccount(pk).address.toLowerCase() as Hex
  localStorage.setItem(DEMO_KEYS_STORAGE, JSON.stringify({ ...storedKeys(), [address]: pk }))
  return address
}

/** 示範：這個位址的簽核鎖私鑰在不在瀏覽器裡（可以代簽）。 */
export function hasDemoLockKey(lockAddress: string): boolean {
  return demoKey(lockAddress) !== undefined
}

/** 示範：用瀏覽器裡的示範簽核鎖簽綁定文字（EIP-191，簽文字）。 */
export async function demoSignBinding(lockAddress: string, text: string): Promise<Hex | null> {
  const pk = demoKey(lockAddress)
  return pk ? privateKeyToAccount(pk).signMessage({ message: text }) : null
}

/** 示範：用指定的示範簽核鎖對「簽名地址＋摘要」簽名（EIP-191，簽 52 bytes 位元組）；沒有私鑰的略過。 */
export async function demoApprovals(lockAddresses: string[], address: string, digest: string): Promise<Hex[]> {
  const raw = lockMessage(address, digest)
  const out: Hex[] = []
  for (const a of lockAddresses) {
    const pk = demoKey(a)
    if (pk) out.push(await privateKeyToAccount(pk).signMessage({ message: { raw } }))
  }
  return out
}

/** 從簽核鎖簽名還原簽名者（小寫位址）。格式不對丟 Error，訊息直接回給客戶。 */
export async function recoverApprovers(address: string, digest: string, approvals: string[]): Promise<Hex[]> {
  const raw = lockMessage(address, digest)
  const out: Hex[] = []
  for (const [i, sig] of approvals.entries()) {
    if (!LOCK_SIGNATURE_RE.test(sig)) throw new Error(`approvals[${i}] 需為 0x 開頭的 65 bytes 十六進位簽章`)
    try {
      out.push((await recoverMessageAddress({ message: { raw }, signature: sig as Hex })).toLowerCase() as Hex)
    } catch {
      throw new Error(`approvals[${i}] 無法還原簽名者`)
    }
  }
  return out
}

/** 驗綁定文字的簽名：還原出的簽名者（小寫）；簽章格式不對回 null。 */
export async function recoverBindingSigner(text: string, signature: string): Promise<Hex | null> {
  if (!LOCK_SIGNATURE_RE.test(signature)) return null
  try {
    return (await recoverMessageAddress({ message: text, signature: signature as Hex })).toLowerCase() as Hex
  } catch {
    return null
  }
}
