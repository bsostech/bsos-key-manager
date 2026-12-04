#!/usr/bin/env node
// 扮演客戶的範例程式：照客戶 API 文件走一遍，啟用換 API Key → 拿簽名地址 → 自己組交易、算摘要（digest）
// → 呼叫簽名 → 用回傳的簽章組成交易，在測試鏈廣播。設定都走環境變數，見 README.md。API Key 只存檔、不印出。
import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import http from 'node:http'
import { pathToFileURL } from 'node:url'
import {
  createPublicClient, createWalletClient, http as rpc, keccak256, serializeTransaction, hashTypedData,
  recoverAddress, parseEther, formatEther, defineChain,
} from 'viem'
import { privateKeyToAccount } from 'viem/accounts'

const env = process.env
const BASE = (env.CLIENT_BASE_URL ?? '').replace(/\/$/, '')
const CERT = env.CLIENT_CERT ?? ''
const API_KEY_FILE = env.CLIENT_API_KEY_FILE ?? CERT.replace(/\.crt$/, '') + '.apikey'
const MIN_BALANCE = parseEther('0.001')

// ---- 純函式：組交易、算摘要、把簽章組回去（自我檢查也用這幾支）----

/** 一般交易（EIP-1559）的摘要：未簽名交易序列化後取 keccak256 */
export function txDigest(tx) {
  return keccak256(serializeTransaction(tx))
}

/** EIP-712 結構化資料的摘要：跟一般交易只差在摘要怎麼算 */
export function typedDataDigest(typed) {
  return hashTypedData(typed)
}

/** 客戶 API 回傳的簽章（r、s、v、yParity）→ viem 的簽章物件 */
export function toSignature(sig) {
  return { r: sig.r, s: sig.s, v: BigInt(sig.v), yParity: sig.yParity }
}

/** 簽章算回的地址要等於簽名地址 */
export async function assertSigner(digest, sig, address) {
  const got = await recoverAddress({ hash: digest, signature: toSignature(sig) })
  if (got.toLowerCase() !== address.toLowerCase()) throw new Error(`簽章算回 ${got}，不是簽名地址 ${address}`)
  return got
}

/** 已簽名的交易（可直接廣播的 raw transaction） */
export function signedTx(tx, sig) {
  return serializeTransaction(tx, toSignature(sig))
}

/** EIP-712 範例：一筆轉帳指示，domain 帶 chainId */
export function exampleTypedData(chainId, to) {
  return {
    domain: { name: '範例程式', version: '1', chainId },
    types: { Transfer: [{ name: 'to', type: 'address' }, { name: 'amount', type: 'uint256' }, { name: 'reference', type: 'string' }] },
    primaryType: 'Transfer',
    message: { to, amount: 1000n, reference: 'EXAMPLE-EIP712' },
  }
}

// ---- 客戶 API ----

function tlsOptions() {
  const opt = { cert: fs.readFileSync(CERT), key: fs.readFileSync(env.CLIENT_KEY ?? CERT.replace(/\.crt$/, '.key')) }
  if (env.CLIENT_CA) opt.ca = fs.readFileSync(env.CLIENT_CA)
  return opt
}

/** 呼叫客戶 API；回 { status, body }。API Key 只放在標頭，不進任何輸出 */
function api(method, path, body, headers = {}) {
  const url = new URL(BASE + path)
  const h = { Accept: 'application/json', ...headers }
  if (fs.existsSync(API_KEY_FILE) && path !== '/activate') h['X-API-Key'] = fs.readFileSync(API_KEY_FILE, 'utf8').trim()
  // 直連本機後端（不經閘道）時，自己帶閘道會轉的指紋標頭；後端只在來源是 trusted-sources 時採信
  if (env.CLIENT_GATEWAY_BYPASS === '1') h.client_cert_sha256_fingerprint = new crypto.X509Certificate(fs.readFileSync(CERT)).fingerprint256.replaceAll(':', '')
  const data = body === undefined ? undefined : JSON.stringify(body, (_, v) => (typeof v === 'bigint' ? v.toString() : v))
  if (data) h['Content-Type'] = 'application/json'
  const lib = url.protocol === 'https:' ? https : http
  return new Promise((resolve, reject) => {
    const req = lib.request(url, { method, headers: h, ...(url.protocol === 'https:' ? tlsOptions() : {}) }, (res) => {
      let s = ''
      res.on('data', (c) => (s += c))
      res.on('end', () => {
        // 閘道擋下時（421、429 之類）本文不一定是 JSON，只回狀態碼
        try {
          resolve({ status: res.statusCode, body: s ? JSON.parse(s) : null })
        } catch {
          reject(new Error(`${method} ${path}：HTTP ${res.statusCode}，回應不是 JSON`))
        }
      })
    })
    req.on('error', reject)
    if (data) req.write(data)
    req.end()
  })
}

function ok(res, what) {
  if (res.status >= 300) throw new Error(`${what}：HTTP ${res.status} ${res.body?.error?.code ?? ''} ${res.body?.error?.message ?? ''}`.trim())
  return res.body
}

async function activeAddress() {
  const { data } = await ok(await api('GET', '/addresses'), '查詢簽名地址')
  const a = data.find((x) => x.status === 'active')
  if (!a) throw new Error('這家沒有 active 的簽名地址')
  return { address: a.address, retired: data.filter((x) => x.status === 'retired').map((x) => x.address) }
}

function sign(address, hash, idempotencyKey, reference) {
  return api('POST', '/sign', { address, hash, reference }, idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : {})
}

// ---- 測試鏈 ----

function chainClient() {
  if (!env.CLIENT_RPC_URL) throw new Error('要設定 CLIENT_RPC_URL（測試鏈的 RPC 網址）')
  return createPublicClient({ transport: rpc(env.CLIENT_RPC_URL) })
}

/** 簽名地址要有一點餘額付手續費：anvil 直接設；有 CLIENT_FUNDER_KEY（例如 Besu QBFT 創世區塊預存幣的帳號）就轉一點；否則請人去水龍頭 */
async function ensureFunded(client, chainId, address) {
  const balance = await client.getBalance({ address })
  if (balance >= MIN_BALANCE) return
  if (chainId === 31337) {
    await client.request({ method: 'anvil_setBalance', params: [address, '0xde0b6b3a7640000'] })
  } else if (env.CLIENT_FUNDER_KEY) {
    const funder = privateKeyToAccount(env.CLIENT_FUNDER_KEY)
    const chain = defineChain({ id: chainId, name: 'testchain', nativeCurrency: { name: 'ETH', symbol: 'ETH', decimals: 18 }, rpcUrls: { default: { http: [env.CLIENT_RPC_URL] } } })
    const wallet = createWalletClient({ account: funder, chain, transport: rpc(env.CLIENT_RPC_URL) })
    const hash = await wallet.sendTransaction({ to: address, value: parseEther('0.1') })
    await client.waitForTransactionReceipt({ hash })
  } else {
    console.error(`簽名地址 ${address} 餘額 ${formatEther(balance)} ETH，不夠付手續費；請先用水龍頭打一點測試幣再重跑`)
    process.exit(2)
  }
  console.log(`  已補測試幣給 ${address}`)
}

// ---- 各步驟 ----

async function cmdActivate(code, taxId) {
  if (!code || !taxId) throw new Error('用法：client.mjs activate <啟用碼> <統一編號>')
  if (fs.existsSync(API_KEY_FILE)) throw new Error(`${API_KEY_FILE} 已存在；要重新啟用先自己刪掉`)
  const r = await ok(await api('POST', '/activate', { activationCode: code, taxId }), '啟用')
  if (typeof r?.secret !== 'string' || !r.secret) throw new Error('啟用的回應裡沒有 API Key')
  fs.writeFileSync(API_KEY_FILE, r.secret, { mode: 0o600 })
  console.log(`已啟用 ${r.customerCode}，API Key（${r.apiKey.hint}）存在 ${API_KEY_FILE}`)
}

async function cmdTx(address) {
  const client = chainClient()
  const chainId = await client.getChainId()
  await ensureFunded(client, chainId, address)
  const fees = await client.estimateFeesPerGas()
  const tx = {
    chainId, type: 'eip1559', to: address, value: 1n, gas: 21000n,
    nonce: await client.getTransactionCount({ address, blockTag: 'pending' }),
    maxFeePerGas: fees.maxFeePerGas, maxPriorityFeePerGas: fees.maxPriorityFeePerGas,
  }
  const digest = txDigest(tx)
  const res = await ok(await sign(address, digest, `example-tx-${crypto.randomUUID()}`, 'EXAMPLE-TX'), '簽一般交易')
  await assertSigner(digest, res.signature, address)
  const hash = await client.sendRawTransaction({ serializedTransaction: signedTx(tx, res.signature) })
  const receipt = await client.waitForTransactionReceipt({ hash })
  if (receipt.status !== 'success') throw new Error(`交易 ${hash} 上鏈但執行失敗`)
  const link = chainId === 11155111 ? `https://sepolia.etherscan.io/tx/${hash}` : `區塊 ${receipt.blockNumber}`
  console.log(`通過 一般交易：簽章算回的地址等於簽名地址，已廣播 ${hash}（${link}）`)
  return chainId
}

async function cmdEip712(address, chainId) {
  const digest = typedDataDigest(exampleTypedData(chainId, address))
  const res = await ok(await sign(address, digest, undefined, 'EXAMPLE-EIP712'), '簽 EIP-712')
  await assertSigner(digest, res.signature, address)
  console.log(`通過 EIP-712：簽章算回的地址等於簽名地址（摘要 ${digest}）`)
}

async function cmdIdempotency(address) {
  const key = `example-idem-${crypto.randomUUID()}`
  const digest = keccak256(crypto.randomBytes(32))
  const first = await ok(await sign(address, digest, key, 'EXAMPLE-IDEM'), '第一次簽')
  const again = await ok(await sign(address, digest, key, 'EXAMPLE-IDEM'), '同一個 Idempotency-Key 重送')
  if (!again.replayed || again.id !== first.id || again.signature.hex !== first.signature.hex) {
    throw new Error(`重送沒有回原本的結果（${first.id} → ${again.id}，replayed=${again.replayed}）`)
  }
  const conflict = await sign(address, keccak256(crypto.randomBytes(32)), key, 'EXAMPLE-IDEM')
  if (conflict.status !== 409 || conflict.body?.error?.code !== 'IDEMPOTENCY_CONFLICT') {
    throw new Error(`同一個鍵換內容應回 409 IDEMPOTENCY_CONFLICT，收到 ${conflict.status} ${conflict.body?.error?.code ?? ''}`)
  }
  console.log(`通過 Idempotency-Key：重送回原本的結果（${first.id}，replayed=true）；同鍵換內容回 409 IDEMPOTENCY_CONFLICT`)
}

async function cmdRetired(retired) {
  const old = env.CLIENT_RETIRED_ADDRESS ?? retired[0]
  if (!old) {
    console.log('未驗 已變更的舊地址：這家沒有 retired 的地址，先在後台「變更地址」再跑；這項未驗')
    return false
  }
  const res = await sign(old, keccak256(crypto.randomBytes(32)), undefined, 'EXAMPLE-RETIRED')
  if (res.status !== 410 || res.body?.error?.code !== 'ADDRESS_RETIRED') {
    throw new Error(`用舊地址簽應回 410 ADDRESS_RETIRED，收到 ${res.status} ${res.body?.error?.code ?? ''}`)
  }
  console.log(`通過 舊地址 ${old}：回 410 ADDRESS_RETIRED`)
  return true
}

async function main() {
  const [cmd, ...args] = process.argv.slice(2)
  if (!['activate', 'addresses', 'run'].includes(cmd)) throw new Error('用法：client.mjs activate <啟用碼> <統一編號> | addresses | run [<啟用碼> <統一編號>]')
  if (!BASE) throw new Error('要設定 CLIENT_BASE_URL（客戶 API 網址，例如 https://<主機 IP>/v1）')
  if (!fs.existsSync(CERT)) throw new Error('要設定 CLIENT_CERT（客戶端憑證檔）')
  // 啟用碼只能用一次：run 先確認測試鏈設好，才去啟用
  if (cmd === 'run' && !env.CLIENT_RPC_URL) throw new Error('要設定 CLIENT_RPC_URL（測試鏈的 RPC 網址）')
  if (cmd === 'activate') return cmdActivate(...args)
  // run 帶啟用碼與統一編號時先啟用，從換 API Key 到廣播一條指令跑完；已經有 API Key 檔就由 cmdActivate 報錯，不默默略過
  if (cmd === 'run' && args.length) await cmdActivate(...args)
  if (!fs.existsSync(API_KEY_FILE)) throw new Error(`找不到 API Key 檔 ${API_KEY_FILE}；先跑 activate`)
  const { address, retired } = await activeAddress()
  if (cmd === 'addresses') return console.log(`active：${address}\nretired：${retired.join('、') || '（無）'}`)
  console.log(`簽名地址 ${address}`)
  const chainId = await cmdTx(address)
  await cmdEip712(address, chainId)
  await cmdIdempotency(address)
  if (!(await cmdRetired(retired))) {
    console.log('其他項目通過，舊地址那項未驗')
    process.exit(3)
  }
  console.log('全部通過')
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch((e) => {
    console.error(`失敗 ${e.message}`)
    process.exit(1)
  })
}
