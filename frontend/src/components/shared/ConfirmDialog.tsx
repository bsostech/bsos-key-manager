import type { ReactNode } from 'react'
import type { Icon } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
  DialogFooter,
} from '@/components/ui/dialog'
import { cn } from '@/lib/utils'

export type ConfirmTone = 'primary' | 'danger'

export function ConfirmDialog({
  open,
  onOpenChange,
  title,
  description,
  confirmLabel = '確認',
  cancelLabel = '取消',
  onConfirm,
  tone = 'primary',
  icon: BadgeIcon,
  busy = false,
}: {
  open: boolean
  onOpenChange: (open: boolean) => void
  title: string
  description?: ReactNode
  confirmLabel?: string
  cancelLabel?: string
  onConfirm: () => void
  tone?: ConfirmTone
  icon?: Icon
  busy?: boolean
}) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <div className="flex items-start gap-3">
            {BadgeIcon && (
              <span
                className={cn(
                  'grid size-9 shrink-0 place-items-center rounded-full',
                  tone === 'danger'
                    ? 'bg-[var(--danger-bg)] text-[color:var(--danger-text)]'
                    : 'bg-[var(--primary-tint)] text-[color:var(--primary)]',
                )}
              >
                <BadgeIcon size={18} weight="fill" />
              </span>
            )}
            <div className="flex min-w-0 flex-col gap-1">
              <DialogTitle className="text-[17px] font-semibold">{title}</DialogTitle>
              {description && (
                <DialogDescription className="text-[13px] leading-[1.6] text-[color:var(--text-secondary)]">
                  {description}
                </DialogDescription>
              )}
            </div>
          </div>
        </DialogHeader>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>
            {cancelLabel}
          </Button>
          <Button
            size="lg"
            onClick={onConfirm}
            disabled={busy}
            className={tone === 'danger' ? 'bg-[var(--danger)] text-white hover:bg-[var(--danger)]/90' : undefined}
          >
            {confirmLabel}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
