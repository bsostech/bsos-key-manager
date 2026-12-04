import type { ReactNode } from 'react'
import { cn } from '@/lib/utils'
import type { ActivationStatus, ApiKeyStatus, InstitutionDisplayStatus } from '@/mock/types'

export type Tone = 'success' | 'warning' | 'danger' | 'neutral'

const TONE: Record<Tone, string> = {
  success: 'bg-[var(--success-bg)] text-[color:var(--success-text)]',
  warning: 'bg-[var(--warning-bg)] text-[color:var(--warning-text)]',
  danger: 'bg-[var(--danger-bg)] text-[color:var(--danger-text)]',
  neutral: 'bg-[var(--neutral-bg)] text-[color:var(--neutral-text)]',
}

export function Badge({ tone = 'neutral', children, className, title }: { tone?: Tone; children: ReactNode; className?: string; title?: string }) {
  return (
    <span title={title} className={cn('inline-flex h-[22px] items-center gap-1 rounded-[6px] px-2 text-[12px] leading-none font-medium whitespace-nowrap', TONE[tone], className)}>
      {children}
    </span>
  )
}

export function InstitutionStatusBadge({ status }: { status: InstitutionDisplayStatus }) {
  if (status === 'pending') return <Badge tone="warning" className="cursor-help" title="客戶尚未以啟用碼換取第一把 API Key">待啟用</Badge>
  if (status === 'active') return <Badge tone="success">啟用中</Badge>
  if (status === 'self-suspended') return <Badge tone="danger" className="cursor-help" title="客戶透過 API 自助凍結，只能由管理員恢復">客戶凍結</Badge>
  return <Badge tone="danger">已停用</Badge>
}

export function KeyStatusBadge({ status }: { status: ApiKeyStatus }) {
  if (status === 'active') return <Badge tone="success">使用中</Badge>
  if (status === 'grace') return <Badge tone="warning" className="cursor-help" title="客戶已輪替 API Key，這把舊 API Key 在寬限期內仍可用，到期自動失效；客戶或管理員都可提前撤銷">輪替後寬限中</Badge>
  return <Badge tone="neutral" className="cursor-help" title="客戶或管理員撤銷，或輪替後自動失效">已撤銷</Badge>
}

export function ActivationBadge({ status }: { status: ActivationStatus }) {
  if (status === 'pending') return <Badge tone="warning">待啟用</Badge>
  if (status === 'activated') return <Badge tone="success">已啟用</Badge>
  if (status === 'expired') return <Badge tone="danger">已過期</Badge>
  return <Badge tone="neutral">已作廢</Badge>
}

export function ResultBadge({ ok, status }: { ok: boolean; status?: number }) {
  return (
    <Badge tone={ok ? 'success' : 'danger'}>
      {ok ? '成功' : '失敗'}
      {status !== undefined && <span className="font-mono font-normal opacity-80">{status}</span>}
    </Badge>
  )
}
