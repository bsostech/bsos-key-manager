// 自我檢查：用本機產生的私鑰當假的 HSM，確認組交易、算摘要、把簽章組回去的流程正確（不連網路）
import assert from 'node:assert/strict'
import test from 'node:test'
import { generatePrivateKey, privateKeyToAccount } from 'viem/accounts'
import { parseSignature, parseTransaction, recoverTransactionAddress } from 'viem'
import { txDigest, typedDataDigest, signedTx, assertSigner, exampleTypedData } from './client.mjs'

const account = privateKeyToAccount(generatePrivateKey())

/** 假 HSM：直接簽摘要，回傳跟客戶 API 一樣形狀的簽章 */
async function fakeHsm(hash) {
  const p = parseSignature(await account.sign({ hash }))
  return { r: p.r, s: p.s, v: Number(p.v), yParity: p.yParity }
}

test('一般交易：簽章組回去的交易解得開，送出者是簽名地址', async () => {
  const tx = { chainId: 31337, type: 'eip1559', to: account.address, value: 1n, gas: 21000n, nonce: 3, maxFeePerGas: 2n, maxPriorityFeePerGas: 1n }
  const digest = txDigest(tx)
  const sig = await fakeHsm(digest)
  await assertSigner(digest, sig, account.address)
  const raw = signedTx(tx, sig)
  assert.equal(parseTransaction(raw).nonce, 3)
  assert.equal(await recoverTransactionAddress({ serializedTransaction: raw }), account.address)
})

test('EIP-712：簽章算回的地址等於簽名地址；換一個欄位摘要就不同', async () => {
  const typed = exampleTypedData(11155111, account.address)
  const digest = typedDataDigest(typed)
  await assertSigner(digest, await fakeHsm(digest), account.address)
  assert.notEqual(digest, typedDataDigest({ ...typed, message: { ...typed.message, amount: 1001n } }))
})

test('簽章不是簽名地址簽的就擋下', async () => {
  const digest = txDigest({ chainId: 1, type: 'eip1559', to: account.address, value: 0n, gas: 21000n, nonce: 0, maxFeePerGas: 1n, maxPriorityFeePerGas: 1n })
  const other = privateKeyToAccount(generatePrivateKey())
  await assert.rejects(assertSigner(digest, await fakeHsm(digest), other.address), /不是簽名地址/)
})
