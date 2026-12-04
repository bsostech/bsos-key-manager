import { useEffect, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { FormField } from '@/components/shared/Detail'
import { changePassword, PASSWORD_RULES, passwordProblems, PasswordError } from '@/api'
import type { AdminSession } from '@/mock/types'

export function ChangePasswordDialog({ open, onOpenChange, session }: { open: boolean; onOpenChange: (o: boolean) => void; session: AdminSession }) {
  const [current, setCurrent] = useState('')
  const [next, setNext] = useState('')
  const [confirm, setConfirm] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setCurrent(''); setNext(''); setConfirm(''); setError(''); setBusy(false) } }, [open])

  const problems = next ? passwordProblems(next, current) : []
  const mismatch = confirm.length > 0 && confirm !== next
  const canSubmit = current && next && confirm && problems.length === 0 && !mismatch && !busy

  async function submit() {
    setBusy(true)
    setError('')
    try {
      await changePassword(session, current, next)
      toast.success('已變更密碼，下次登入請用新密碼')
      onOpenChange(false)
    } catch (e) {
      setError(e instanceof PasswordError ? e.message : '變更失敗，請稍後再試')
      setCurrent('')
    } finally {
      setBusy(false)
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>變更密碼</DialogTitle>
          <DialogDescription className="sr-only">變更管理員登入密碼</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <FormField label="目前密碼" required error={error || undefined}>
            <Input type="password" value={current} onChange={(e) => setCurrent(e.target.value)} autoComplete="off" />
          </FormField>
          <FormField label="新密碼" required>
            <Input type="password" value={next} onChange={(e) => setNext(e.target.value)} autoComplete="new-password" />
          </FormField>
          <ul className="-mt-2 flex flex-col gap-0.5 text-xs">
            {PASSWORD_RULES.map((r) => {
              const ok = next.length > 0 && !problems.includes(r)
              return <li key={r} className={ok ? 'text-[color:var(--success-text)]' : 'text-[color:var(--text-muted)]'}>{ok ? '✓' : '•'} {r}</li>
            })}
          </ul>
          <FormField label="再輸入一次新密碼" required error={mismatch ? '兩次輸入的新密碼不一致' : undefined}>
            <Input type="password" value={confirm} onChange={(e) => setConfirm(e.target.value)} autoComplete="new-password" onKeyDown={(e) => { if (e.key === 'Enter' && canSubmit) void submit() }} />
          </FormField>
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" onClick={submit} disabled={!canSubmit}>{busy ? '變更中…' : '變更密碼'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
