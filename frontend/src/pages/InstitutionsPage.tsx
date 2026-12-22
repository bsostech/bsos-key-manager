import { useMemo, useState } from 'react'
import { Plus } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { ActivationBadge, Badge, InstitutionStatusBadge } from '@/components/shared/Badge'
import { Mono } from '@/components/shared/CopyButton'
import { EmptyState } from '@/components/shared/Detail'
import { FilterRow, FilterSearch } from '@/components/shared/FilterRow'
import { FilterSelect } from '@/components/shared/FilterSelect'
import { PageHeader } from '@/components/shared/PageHeader'
import { NewInstitutionDialog } from '@/components/institution/NewInstitutionDialog'
import { InstitutionDetailDialog } from '@/components/institution/InstitutionDetailDialog'
import { certExpiryNotice } from '@/lib/cert'
import { signLockLabel } from '@/lib/sign-lock'
import { fmtDateTime, shortAddress } from '@/lib/format'
import { activationStatus, institutionDisplayStatus } from '@/api'
import { useStore, type CallsPreset } from '@/api'
import type { AdminSession, InstitutionDisplayStatus } from '@/mock/types'

const STATUS_OPTIONS: { value: InstitutionDisplayStatus; label: string }[] = [
  { value: 'pending', label: '待啟用' }, { value: 'active', label: '啟用中' }, { value: 'self-suspended', label: '客戶凍結' }, { value: 'suspended', label: '已停用' },
]

export function InstitutionsPage({ session, onViewCalls }: { session: AdminSession; onViewCalls: (preset: CallsPreset) => void }) {
  const state = useStore()
  const [keyword, setKeyword] = useState('')
  const [status, setStatus] = useState('')
  const [selected, setSelected] = useState<string | null>(null)
  const [creating, setCreating] = useState(false)

  const rows = useMemo(() => {
    const kw = keyword.trim().toLowerCase()
    return state.institutions
      .filter((t) => !status || institutionDisplayStatus(t, state.apiKeys) === status)
      .filter((t) => !kw || t.name.toLowerCase().includes(kw) || t.taxId.includes(kw) || t.code.toLowerCase().includes(kw) || t.contactName.toLowerCase().includes(kw))
      .map((t) => {
        const keys = state.apiKeys.filter((k) => k.institutionId === t.id)
        const activation = state.activationCodes.filter((c) => c.institutionId === t.id).sort((a, b) => b.createdAt.localeCompare(a.createdAt))[0]
        return {
          institution: t,
          displayStatus: institutionDisplayStatus(t, state.apiKeys),
          address: state.addresses.find((a) => a.institutionId === t.id && a.status === 'active')?.address,
          lockLabel: signLockLabel(state.addresses.find((a) => a.institutionId === t.id && a.status === 'active')?.signLock),
          activeCount: keys.filter((k) => k.status === 'active').length,
          activation: activation ? activationStatus(activation) : null,
          certNotice: t.clientCert ? certExpiryNotice(t.clientCert.expiresAt, '憑證') : null,
          pending: state.pendingChanges.filter((c) => c.institutionId === t.id),
        }
      })
  }, [state, keyword, status])

  return (
    <div className="flex flex-col gap-4">
      <PageHeader
        title="客戶管理"
        actions={<Button size="lg" onClick={() => setCreating(true)}><Plus /> 新增客戶</Button>}
      />
      <FilterRow>
        <FilterSearch value={keyword} onChange={setKeyword} placeholder="搜尋公司名稱、統一編號、聯絡人" />
        <FilterSelect ariaLabel="狀態篩選" value={status} onChange={setStatus} allLabel="全部狀態" options={STATUS_OPTIONS} className="w-32" />
      </FilterRow>
      {rows.length === 0 ? (
        <EmptyState>沒有符合條件的客戶</EmptyState>
      ) : (
        <div className="-mx-3 overflow-auto">
          <table className="data-table">
            <thead>
              <tr>
                <th>編號</th><th>公司名稱</th><th>統一編號</th><th>聯絡人</th><th>聯絡 Email</th><th>簽名地址</th><th>API Key</th><th>來源 IP</th><th>狀態</th><th>建立時間</th>
              </tr>
            </thead>
            <tbody>
              {rows.map(({ institution: t, displayStatus, address, lockLabel, activeCount, activation, certNotice, pending }) => (
                <tr key={t.id} className="group" data-clickable="true" data-selected={selected === t.id} onClick={() => setSelected(t.id)}>
                  <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{t.code}</td>
                  <td className="font-medium whitespace-nowrap">{t.name}</td>
                  <td className="font-mono text-[12.5px]">{t.taxId}</td>
                  <td className="whitespace-nowrap">{t.contactName}</td>
                  <td className="w-full max-w-0 min-w-40 truncate text-[color:var(--text-secondary)]" title={t.contactEmail}>{t.contactEmail}</td>
                  <td>
                    {address ? (
                      <span className="inline-flex items-center gap-2 whitespace-nowrap">
                        <Mono value={address} short={shortAddress(address)} className="[&_button]:opacity-0 [&_button]:transition-opacity group-hover:[&_button]:opacity-100 focus-within:[&_button]:opacity-100" />
                        {lockLabel && <Badge tone="neutral" title="此簽名地址要求簽核鎖：每一筆簽名請求須有每一個已登記簽核鎖的簽名">{lockLabel}</Badge>}
                      </span>
                    ) : '—'}
                  </td>
                  <td>
                    {activeCount > 0 ? (
                      <span className="whitespace-nowrap">{activeCount} 把使用中</span>
                    ) : activation ? (
                      <ActivationBadge status={activation} />
                    ) : (
                      <span className="text-[color:var(--danger-text)]">無可用 API Key</span>
                    )}
                  </td>
                  <td className="text-[color:var(--text-secondary)]">{t.ipAllowlist.length ? `${t.ipAllowlist.length} 筆` : <span className="text-[color:var(--warning-text)]">未設定</span>}</td>
                  <td>
                    <span className="inline-flex items-center gap-2 whitespace-nowrap">
                      <InstitutionStatusBadge status={displayStatus} />
                      {certNotice && <Badge tone={certNotice.tone} title={`客戶端憑證到期日 ${t.clientCert?.expiresAt}`}>{certNotice.label}</Badge>}
                      {pending.length > 0 && (
                        <Badge tone="warning" className="cursor-help" title={pending.map((c) => `${c.summary}（${fmtDateTime(c.effectiveAt)} 生效）`).join('\n')}>
                          {pending.length} 筆待生效
                        </Badge>
                      )}
                    </span>
                  </td>
                  <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{fmtDateTime(t.createdAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <InstitutionDetailDialog institutionId={selected} onClose={() => setSelected(null)} session={session} onViewCalls={onViewCalls} />
      <NewInstitutionDialog open={creating} onOpenChange={setCreating} session={session} onCreated={(id) => setSelected(id)} />
    </div>
  )
}
