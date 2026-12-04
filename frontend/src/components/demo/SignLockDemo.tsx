import { useState } from 'react'
import { toast } from 'sonner'
import { createDemoLockKey, demoSignBinding, hasDemoLockKey } from '@/mock/sign-lock'

export default function SignLockDemo({ lockAddress, challenge, onAddress, onSignature }: {
  lockAddress: string
  challenge: string
  onAddress: (address: string) => void
  onSignature: (signature: string) => void
}) {
  const [busy, setBusy] = useState(false)
  const canSign = !!challenge && hasDemoLockKey(lockAddress)

  async function sign() {
    setBusy(true)
    try {
      const sig = await demoSignBinding(lockAddress, challenge)
      if (sig) onSignature(sig)
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-md border border-dashed px-3 py-2 text-xs text-[color:var(--text-secondary)]">
      <span className="text-[color:var(--text-muted)]">示範用</span>
      <button type="button" className="underline-offset-4 hover:underline" onClick={() => { onAddress(createDemoLockKey()); toast.success('已產生示範簽核鎖，私鑰只存在這台瀏覽器') }}>產生示範簽核鎖</button>
      <button type="button" className="underline-offset-4 hover:underline disabled:cursor-not-allowed disabled:opacity-40" disabled={!canSign || busy} onClick={() => void sign()}>以示範簽核鎖簽署綁定文字</button>
    </div>
  )
}
