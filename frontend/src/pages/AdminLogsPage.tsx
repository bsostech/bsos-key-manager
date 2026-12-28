import { useEffect, useState } from 'react'
import { DownloadSimple } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Badge } from '@/components/shared/Badge'
import { EmptyState, Field, FieldGrid } from '@/components/shared/Detail'
import { FilterDateRange, FilterRow, FilterSearch } from '@/components/shared/FilterRow'
import { FilterSelect } from '@/components/shared/FilterSelect'
import { PageHeader } from '@/components/shared/PageHeader'
import { TablePagination } from '@/components/shared/TablePagination'
import { fmtDateTime, recentWeekTpe } from '@/lib/format'
import { logs, useStore } from '@/api'
import type { AdminAction, AdminLog, AdminSession } from '@/mock/types'

const ACTION_GROUPS: { label: string; actions: AdminAction[] }[] = [
  { label: '登入與帳號', actions: ['登入', '登入失敗', '登出', '變更密碼', '綁定驗證器', '重新綁定驗證器', '產生救援信封', '重新產生救援信封', '以備援碼登入', '以密碼重設碼重設密碼', '建立管理員帳號', '停用管理員帳號'] },
  { label: '客戶管理', actions: ['新增客戶', '編輯客戶資料', '停用客戶', '恢復客戶', '新增簽名地址', '變更簽名地址', '沿用既有金鑰', '更新 IP 白名單'] },
  { label: '憑證與 API Key', actions: ['登記客戶端憑證', '更換客戶端憑證', '產生啟用碼', '撤銷 API Key', '取消待生效的變更'] },
  { label: '簽核鎖', actions: ['新增簽核鎖位址', '移除簽核鎖位址', '開啟簽核鎖', '關閉簽核鎖'] },
  { label: '紀錄與設定', actions: ['更新郵件通知', '寄測試信', '匯出呼叫紀錄', '匯出操作紀錄', '匯出通知信寄送紀錄'] },
]
const ACTION_OPTIONS = ACTION_GROUPS.map((g) => ({ label: g.label, options: g.actions.map((a) => ({ value: a, label: a })) }))

interface Filters { keyword: string; institutionId: string; action: string; from: string; to: string }
// 預設只看最近 7 天（紀錄會一直變多）
const initial = (): Filters => ({ keyword: '', institutionId: '', action: '', ...recentWeekTpe() })
const PAGE_SIZE = 20
const firstLine = (detail: string) => detail.split('\n', 1)[0]

export function AdminLogsPage({ session }: { session: AdminSession }) {
  const { institutions, adminLogs } = useStore()
  const [filters, setFilters] = useState<Filters>(initial)
  const [page, setPage] = useState(1)

  const [rows, setRows] = useState<AdminLog[]>([])
  const [total, setTotal] = useState(0)
  const [more, setMore] = useState(false)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState('')
  const [opened, setOpened] = useState<AdminLog | null>(null)

  // 依條件與頁碼向資料來源查詢（mock 在瀏覽器篩，prod 由後端查）
  useEffect(() => {
    let cancelled = false
    setLoading(true)
    logs.queryAdminLogs(filters, page, PAGE_SIZE)
      .then((r) => { if (!cancelled) { setRows(r.rows); setTotal(r.total); setMore(r.more === true); setLoadError('') } })
      .catch((e) => { if (!cancelled) setLoadError(e instanceof Error ? e.message : '查詢失敗，請稍後再試') })
      .finally(() => { if (!cancelled) setLoading(false) })
    return () => { cancelled = true }
  }, [filters, page, adminLogs])   // mock：新的操作紀錄進來時重新查（prod 的紀錄不放在 store，這個值不會變）

  // 條件一改就套用，回到第 1 頁
  const set = (patch: Partial<Filters>) => { setFilters((f) => ({ ...f, ...patch })); setPage(1) }

  async function exportCsv() {
    await logs.exportAdminLogs(session, filters, total)
    // 匯出本身也會多一筆操作紀錄：回到第 1 頁、以目前的條件重查（匯出期間可能改過條件）
    setPage(1)
    setFilters((f) => ({ ...f }))
  }

  return (
    <div className="flex flex-col gap-4">
      <PageHeader
        title="管理員操作紀錄"
        actions={
          <>
            <Button size="lg" variant="outline" onClick={exportCsv} disabled={total === 0}><DownloadSimple /> 匯出 CSV</Button>
          </>
        }
      />
      <FilterRow>
        <FilterSearch value={filters.keyword} onChange={(keyword) => set({ keyword })} placeholder="搜尋對象、說明" />
        <FilterSelect ariaLabel="客戶篩選" value={filters.institutionId} onChange={(institutionId) => set({ institutionId })} allLabel="全部客戶" options={institutions.map((t) => ({ value: t.id, label: t.name }))} className="w-52" />
        <FilterSelect ariaLabel="操作篩選" value={filters.action} onChange={(action) => set({ action })} allLabel="全部操作" groups={ACTION_OPTIONS} className="w-44" />
        <FilterDateRange from={filters.from} to={filters.to} onChange={set} />
      </FilterRow>
      {loadError ? (
        <EmptyState>{loadError}</EmptyState>
      ) : total === 0 ? (
        <EmptyState>{loading ? '查詢中…' : '沒有符合條件的操作紀錄'}</EmptyState>
      ) : (
        <>
          <div className="-mx-3 overflow-auto">
            <table className="data-table">
              <thead>
                <tr><th className="text-right">序號</th><th>時間</th><th>管理員</th><th>操作</th><th>對象</th><th>說明</th><th>來源 IP</th><th>結果</th></tr>
              </thead>
              <tbody>
                {rows.map((l) => (
                  <tr key={l.id}>
                    <td className="text-right text-[color:var(--text-secondary)]">{l.seq}</td>
                    <td className="whitespace-nowrap">{fmtDateTime(l.at)}</td>
                    <td className="whitespace-nowrap">{l.admin}</td>
                    <td className="whitespace-nowrap">{l.action}</td>
                    <td className="whitespace-nowrap">{l.targetName ?? <span className="text-[color:var(--text-muted)]">—</span>}</td>
                    <td className="max-w-[460px] text-[color:var(--text-secondary)]">
                      {/* 說明有好幾行（例如通知信範本的改前改後）時，表格只放第一行，其餘點開看 */}
                      {firstLine(l.detail)}
                      {l.detail.includes('\n') && (
                        <button type="button" className="ml-2 whitespace-nowrap text-[color:var(--brand-accent)] hover:underline" onClick={() => setOpened(l)}>查看完整內容</button>
                      )}
                    </td>
                    <td className="font-mono text-[12px]">{l.ip}</td>
                    <td>{l.result === 'ok' ? <Badge tone="success">成功</Badge> : <Badge tone="danger">失敗</Badge>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <TablePagination page={page} pageSize={PAGE_SIZE} total={total} more={more} onPageChange={setPage} />
        </>
      )}
      <Dialog open={!!opened} onOpenChange={(o) => { if (!o) setOpened(null) }}>
        <DialogContent className="flex max-h-[calc(100dvh-4rem)] flex-col gap-0 p-0 sm:max-w-2xl">
          <DialogHeader className="border-b px-6 py-5">
            <DialogTitle>操作內容</DialogTitle>
            <DialogDescription className="sr-only">這筆操作紀錄的完整說明</DialogDescription>
          </DialogHeader>
          {opened && (
            <div className="flex min-h-0 flex-1 flex-col gap-4 overflow-auto p-6">
              <FieldGrid cols={2}>
                <Field label="時間">{fmtDateTime(opened.at)}</Field>
                <Field label="管理員">{opened.admin}</Field>
                <Field label="操作">{opened.action}</Field>
                <Field label="對象">{opened.targetName ?? '—'}</Field>
              </FieldGrid>
              <div className="rounded-md bg-[var(--surface-muted)] px-3.5 py-3 text-[13px] leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]">{opened.detail}</div>
            </div>
          )}
          <DialogFooter className="mx-0 mb-0 px-6 py-4">
            <Button size="lg" variant="outline" onClick={() => setOpened(null)}>關閉</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  )
}
