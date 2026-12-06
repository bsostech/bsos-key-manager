import { useEffect, useState } from 'react'
import { DownloadSimple } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { Badge } from '@/components/shared/Badge'
import { EmptyState } from '@/components/shared/Detail'
import { FilterDateRange, FilterRow } from '@/components/shared/FilterRow'
import { FilterSelect } from '@/components/shared/FilterSelect'
import { PageHeader } from '@/components/shared/PageHeader'
import { TablePagination } from '@/components/shared/TablePagination'
import { fmtDateTime, recentWeekTpe } from '@/lib/format'
import { MAIL_SENDING_OFF, type DeliveriesPreset } from '@/lib/mail'
import { logs, useStore, type MailDeliveryFilters } from '@/api'
import type { AdminSession, MailDelivery, MailDeliveryStatus } from '@/mock/types'

const STATUS_LABEL: Record<MailDeliveryStatus, { tone: 'success' | 'warning' | 'danger' | 'neutral'; label: string }> = {
  pending: { tone: 'warning', label: '等待寄出' },
  sending: { tone: 'neutral', label: '寄送中' },
  sent: { tone: 'success', label: '已寄出' },
  failed: { tone: 'danger', label: '失敗' },
}
const STATUS_OPTIONS = [{ value: 'pending', label: '等待寄出' }, { value: 'sent', label: '已寄出' }, { value: 'failed', label: '失敗' }]
const DELIVERY_PAGE_SIZE = 20

/** 這一筆的說明：寄出時間、下次重試或失敗原因。 */
function deliveryNote(d: MailDelivery): string {
  if (d.status === 'sent') return `${fmtDateTime(d.sentAt)} 寄出`
  if (d.status === 'failed') return d.lastError ?? '寄送失敗'
  if (d.status === 'sending') return '正在寄出'
  return d.lastError ? `${d.lastError}；將於 ${fmtDateTime(d.nextAttemptAt).slice(0, 16)} 重試` : '等待寄出'
}

/** 通知信寄送紀錄：每封信的每個收件人一筆，新的在前；預設最近 7 天（紀錄會一直變多），同兩個紀錄頁。 */
export function MailDeliveriesPage({ session, preset }: { session: AdminSession; preset?: DeliveriesPreset }) {
  const { mailNotifications, mailDeliveries, mailSendingEnabled: sendingEnabled } = useStore()
  const [filters, setFilters] = useState<MailDeliveryFilters>(() => ({ type: preset?.type ?? '', status: preset?.status ?? '', ...recentWeekTpe() }))
  const [page, setPage] = useState(1)
  const [rows, setRows] = useState<MailDelivery[]>([])
  const [total, setTotal] = useState(0)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState('')

  useEffect(() => {
    let cancelled = false
    setLoading(true)
    logs.queryMailDeliveries(filters, page, DELIVERY_PAGE_SIZE)
      .then((r) => { if (!cancelled) { setRows(r.rows); setTotal(r.total); setLoadError('') } })
      .catch((e) => { if (!cancelled) setLoadError(e instanceof Error ? e.message : '查詢失敗，請稍後再試') })
      .finally(() => { if (!cancelled) setLoading(false) })
    return () => { cancelled = true }
  }, [filters, page, mailDeliveries])   // mock：寄送紀錄變了就重查（prod 不放在 store，這個值不會變）

  const set = (patch: Partial<MailDeliveryFilters>) => { setFilters((f) => ({ ...f, ...patch })); setPage(1) }

  async function exportCsv() {
    await logs.exportMailDeliveries(session, filters, total)
  }

  return (
    <div className="flex flex-col gap-4">
      <PageHeader
        title="通知信寄送紀錄"
        actions={<Button size="lg" variant="outline" onClick={exportCsv} disabled={total === 0}><DownloadSimple /> 匯出 CSV</Button>}
      />
      {!sendingEnabled && (
        <p className="text-[13px] text-[color:var(--text-secondary)]">{MAIL_SENDING_OFF}</p>
      )}
      <FilterRow>
        <FilterSelect ariaLabel="信件篩選" value={filters.type} onChange={(type) => set({ type })} allLabel="全部信件" options={mailNotifications.map((m) => ({ value: m.id, label: m.name }))} className="w-52" />
        <FilterSelect ariaLabel="狀態篩選" value={filters.status} onChange={(status) => set({ status })} allLabel="全部狀態" options={STATUS_OPTIONS} className="w-36" />
        <FilterDateRange from={filters.from} to={filters.to} onChange={set} />
      </FilterRow>
      {loadError ? (
        <EmptyState>{loadError}</EmptyState>
      ) : total === 0 ? (
        <EmptyState>{loading ? '查詢中…' : '沒有符合條件的寄送紀錄'}</EmptyState>
      ) : (
        <>
          <div className="-mx-3 overflow-auto">
            <table className="data-table">
              <thead>
                <tr><th>產生時間</th><th>信件</th><th>收件人</th><th>狀態</th><th className="text-right">嘗試次數</th><th>說明</th></tr>
              </thead>
              <tbody>
                {rows.map((d) => (
                  <tr key={`${d.messageId}:${d.email}`}>
                    <td className="whitespace-nowrap">{fmtDateTime(d.createdAt)}</td>
                    <td className="max-md:min-w-48" title={d.subject}>{d.typeName}</td>
                    <td className="font-mono text-[12px] whitespace-nowrap">{d.email}</td>
                    <td><Badge tone={STATUS_LABEL[d.status].tone}>{STATUS_LABEL[d.status].label}</Badge></td>
                    <td className="text-right tabular-nums">{d.attempts}</td>
                    <td className="max-w-[460px] min-w-64 text-[color:var(--text-secondary)]">{deliveryNote(d)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <TablePagination page={page} pageSize={DELIVERY_PAGE_SIZE} total={total} onPageChange={setPage} />
        </>
      )}
    </div>
  )
}
