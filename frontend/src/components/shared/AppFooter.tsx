import { cn } from '@/lib/utils'
import brand from '@brand/brand.json'

export function AppFooter({ className }: { className?: string }) {
  return (
    <footer className={cn('mt-auto shrink-0 pt-2 text-center text-[11px] text-[color:var(--text-secondary)]', className)}>
      {brand.consoleTitle}・v{__APP_VERSION__}{import.meta.env.MODE === 'prod' ? '' : '・示範環境'}
    </footer>
  )
}
