import { useEffect, useMemo, useState } from 'react'
import { DownloadSimple } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { ResultBadge } from '@/components/shared/Badge'
import { EmptyState, Field, FieldGrid, JsonBlock, Section } from '@/components/shared/Detail'
import { FilterDateRange, FilterRow, FilterSearch } from '@/components/shared/FilterRow'
import { FilterSelect } from '@/components/shared/FilterSelect'
import { Mono } from '@/components/shared/CopyButton'
import { PageHeader } from '@/components/shared/PageHeader'
import { TablePagination } from '@/components/shared/TablePagination'
import { fmtDateTime, recentWeekTpe } from '@/lib/format'
import { logs, useStore, type CallsPreset } from '@/api'
import { ENDPOINTS } from '@/mock/endpoints'
import type { AdminSession, CallLog } from '@/mock/types'

interface Filters {
  keyword: string
  institutionId: string
  endpoint: string
  result: string
  errorCode: string
  from: string
  to: string
}

const PAGE_SIZE = 20

export function CallLogsPage({ session, preset }: { session: AdminSession; preset?: CallsPreset }) {
  const state = useStore()
  // 預設只看最近 7 天（紀錄會一直變多）；從客戶詳情跳過來時用帶過來的客戶與區間
  const initial: Filters = { keyword: '', endpoint: '', result: '', errorCode: '', institutionId: '', ...recentWeekTpe(), ...preset }
  const [filters, setFilters] = useState<Filters>(initial)
  const [page, setPage] = useState(1)
  // 點開的那一筆。列表沒有請求與回應本文，點開才載入；載入中、載入失敗要說出來，不能顯示成 null（看起來像這筆沒有本文）
  const [opened, setOpened] = useState<Opened | null>(null)

  const institutionName = useMemo(() => Object.fromEntries(state.institutions.map((t) => [t.id, t.name])), [state.institutions])

  const [rows, setRows] = useState<CallLog[]>([])
  const [total, setTotal] = useState(0)
  const [more, setMore] = useState(false)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState('')
  const [errorCodes, setErrorCodes] = useState<string[]>([])

  useEffect(() => { logs.errorCodes().then(setErrorCodes, () => {}) }, [])

  // 依條件與頁碼向資料來源查詢（mock 在瀏覽器篩，prod 由後端查）
  useEffect(() => {
    let cancelled = false
    setLoading(true)
    logs.queryCallLogs(filters, page, PAGE_SIZE)
      .then((r) => { if (!cancelled) { setRows(r.rows); setTotal(r.total); setMore(r.more === true); setLoadError('') } })
      .catch((e) => { if (!cancelled) setLoadError(e instanceof Error ? e.message : '查詢失敗，請稍後再試') })
      .finally(() => { if (!cancelled) setLoading(false) })
    return () => { cancelled = true }
  }, [filters, page, state.callLogs])   // mock：新的呼叫進來時重新查（prod 的紀錄不放在 store，這個值不會變）

  // 條件一改就套用，回到第 1 頁
  const set = (patch: Partial<Filters>) => { setFilters((f) => ({ ...f, ...patch })); setPage(1) }

  // 點開一筆才取完整內容（prod 的列表沒有請求與回應本文）
  function open(l: CallLog) {
    const opening: Opened = { log: l, bodies: 'loading' }
    setOpened(opening)
    // 結果晚到時，畫面可能已經關掉或換成別筆（包括重新點開同一筆）：只更新還是這一次打開的
    void logs.loadCallLog(l)
      .then((full) => setOpened((cur) => (cur === opening ? { log: full, bodies: 'loaded' } : cur)))
      .catch(() => setOpened((cur) => (cur === opening ? { ...opening, bodies: 'failed' } : cur)))
  }

  function exportCsv() {
    void logs.exportCallLogs(session, filters, total)
  }

  return (
    <div className="flex flex-col gap-4">
      <PageHeader
        title="客戶 API 呼叫紀錄"
        actions={<Button size="lg" variant="outline" onClick={exportCsv} disabled={total === 0}><DownloadSimple /> 匯出 CSV</Button>}
      />
      <FilterRow>
        <FilterSearch value={filters.keyword} onChange={(keyword) => set({ keyword })} placeholder="搜尋請求編號、客戶單號、說明、錯誤碼" className="sm:w-64" />
        <FilterSelect ariaLabel="客戶篩選" value={filters.institutionId} onChange={(institutionId) => set({ institutionId })} allLabel="全部客戶" options={state.institutions.map((t) => ({ value: t.id, label: t.name }))} className="w-52" />
        <FilterSelect ariaLabel="API 篩選" value={filters.endpoint} onChange={(endpoint) => set({ endpoint })} allLabel="全部 API" options={ENDPOINTS.map((e) => ({ value: e.name, label: e.name }))} className="w-52" />
        <FilterSelect ariaLabel="結果篩選" value={filters.result} onChange={(result) => set({ result })} allLabel="全部結果" options={[{ value: 'ok', label: '成功' }, { value: 'failed', label: '失敗' }]} className="w-24" />
        <FilterSelect ariaLabel="錯誤碼篩選" value={filters.errorCode} onChange={(errorCode) => set({ errorCode })} allLabel="全部錯誤碼" options={errorCodes.map((c) => ({ value: c, label: c }))} className="w-60" />
        <FilterDateRange from={filters.from} to={filters.to} onChange={set} />
      </FilterRow>
      {loadError ? (
        <EmptyState>{loadError}</EmptyState>
      ) : total === 0 ? (
        <EmptyState>{loading ? '查詢中…' : '沒有符合條件的呼叫紀錄'}</EmptyState>
      ) : (
        <>
          <div className="-mx-3 overflow-auto">
            <table className="data-table">
              <thead>
                <tr><th>時間</th><th>客戶</th><th>API</th><th>說明</th><th>結果</th><th className="text-right">耗時</th><th>來源 IP</th><th>請求編號</th></tr>
              </thead>
              <tbody>
                {rows.map((l) => (
                  <tr key={l.id} data-clickable="true" data-selected={opened?.log.id === l.id} onClick={() => open(l)}>
                    <td className="whitespace-nowrap">{fmtDateTime(l.at)}</td>
                    <td className="whitespace-nowrap">{l.institutionId ? institutionName[l.institutionId] ?? l.institutionId : <span className="text-[color:var(--text-muted)]">（未識別）</span>}</td>
                    <td className="font-mono text-[12px] whitespace-nowrap">{l.endpoint}</td>
                    <td className="text-[color:var(--text-secondary)]">
                      <div className="max-w-[240px] truncate" title={l.ok ? l.summary : `${l.errorCode} ${l.errorMessage ?? ''}`}>
                        {l.ok ? l.summary : <><span className="font-mono text-[12px] text-[color:var(--danger-text)]">{l.errorCode}</span> {l.errorMessage}</>}
                      </div>
                    </td>
                    <td><ResultBadge ok={l.ok} status={l.status} /></td>
                    <td className="text-right whitespace-nowrap text-[color:var(--text-secondary)]">{l.latencyMs} ms</td>
                    <td className="font-mono text-[12px]">{l.ip}</td>
                    <td className="font-mono text-[12px] text-[color:var(--text-secondary)]">{l.id}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <TablePagination page={page} pageSize={PAGE_SIZE} total={total} more={more} onPageChange={setPage} />
        </>
      )}
      <CallLogDetailDialog log={opened?.log ?? null} bodies={opened?.bodies} institutionName={opened?.log.institutionId ? institutionName[opened.log.institutionId] : undefined} onClose={() => setOpened(null)} />
    </div>
  )
}

interface SignResponse {
  id: string
  address: string
  hash: string
  signature: { r: string; s: string; v: number; yParity: number; hex: string }
  approvedBy?: string[]
}

function signResult(log: CallLog | null): SignResponse | null {
  if (!log || !log.ok || log.endpoint !== 'POST /v1/sign') return null
  const r = log.response as Partial<SignResponse> | null
  return r && typeof r.id === 'string' && r.signature && typeof r.signature.hex === 'string' ? (r as SignResponse) : null
}

type BodiesState = 'loading' | 'loaded' | 'failed'
type Opened = { log: CallLog; bodies: BodiesState }

function CallLogDetailDialog({ log, bodies, institutionName, onClose }: { log: CallLog | null; bodies?: BodiesState; institutionName?: string; onClose: () => void }) {
  const sig = signResult(log)
  const state = useStore()
  // 放行的簽核鎖附上後台備註（以這家客戶各地址登記過的簽核鎖對照）
  const lockNotes = new Map(state.addresses.filter((a) => a.institutionId === log?.institutionId).flatMap((a) => a.signLock?.keys ?? []).map((k) => [k.lockAddress.toLowerCase(), k.note]))
  return (
    <Dialog open={!!log} onOpenChange={(o) => { if (!o) onClose() }}>
      <DialogContent className="flex max-h-[calc(100dvh-4rem)] flex-col gap-0 p-0 sm:max-w-2xl">
        <DialogHeader className="border-b px-6 py-5">
          <DialogTitle>呼叫詳情</DialogTitle>
          <DialogDescription className="sr-only">單次 API 呼叫的請求與回應</DialogDescription>
        </DialogHeader>
        {log && (
          <div className="flex min-h-0 flex-1 flex-col gap-4 overflow-auto p-6">
            <Section title="概要">
              <FieldGrid cols={2}>
                <Field label="時間">{fmtDateTime(log.at)}</Field>
                <Field label="客戶">{institutionName ?? <span className="text-[color:var(--text-muted)]">（未識別）</span>}</Field>
                <Field label="API"><code className="font-mono text-[12.5px]">{log.endpoint}</code></Field>
                <Field label="結果"><ResultBadge ok={log.ok} status={log.status} /></Field>
                {!log.ok && (
                  <Field label="錯誤" span>
                    <code className="font-mono text-[12.5px] text-[color:var(--danger-text)]">{log.errorCode}</code>
                    <span className="ml-2">{log.errorMessage}</span>
                  </Field>
                )}
                <Field label="說明" span>{log.summary}</Field>
                <Field label="耗時">{log.latencyMs} ms</Field>
                <Field label="來源 IP"><code className="font-mono text-[12.5px]">{log.ip}</code></Field>
                <Field label="請求編號（X-Request-Id）"><Mono value={log.id} /></Field>
                {/* 簽出的在「簽名結果」裡已有；被 HSM 拒絕的也有簽名紀錄，在這裡顯示 */}
                {!sig && log.signRequestId && <Field label="簽名紀錄編號"><Mono value={log.signRequestId} /></Field>}
                {`${log.method} ${log.path}` !== log.endpoint && <Field label="實際路徑"><code className="font-mono text-[12px] break-all">{log.method} {log.path}</code></Field>}
                {log.reference && <Field label="客戶單號（reference）"><Mono value={log.reference} /></Field>}
              </FieldGrid>
            </Section>
            {sig && (
              <Section title="簽名結果">
                <FieldGrid cols={1}>
                  <Field label="簽名紀錄編號"><Mono value={sig.id} /></Field>
                  <Field label="簽名地址"><Mono value={sig.address} /></Field>
                  <Field label="摘要（digest）"><Mono value={sig.hash} /></Field>
                  <Field label="r"><Mono value={sig.signature.r} /></Field>
                  <Field label="s"><Mono value={sig.signature.s} /></Field>
                  <Field label="v／yParity">{sig.signature.v}／{sig.signature.yParity}</Field>
                  <Field label="完整簽章（65 bytes）"><Mono value={sig.signature.hex} /></Field>
                  {!!sig.approvedBy?.length && (
                    <Field label={`放行的簽核鎖（${sig.approvedBy.length} 個）`}>
                      <div className="flex flex-col gap-1">
                        {sig.approvedBy.map((a) => (
                          <span key={a} className="inline-flex items-center gap-2">
                            <Mono value={a} />
                            {lockNotes.get(a.toLowerCase()) && <span className="text-xs text-[color:var(--text-muted)]">{lockNotes.get(a.toLowerCase())}</span>}
                          </span>
                        ))}
                      </div>
                    </Field>
                  )}
                </FieldGrid>
              </Section>
            )}
            <Section title="請求內容"><Body state={bodies} value={log.request} /></Section>
            <Section title="回應內容"><Body state={bodies} value={log.response} /></Section>
          </div>
        )}
        <DialogFooter className="mx-0 mb-0 px-6 py-4">
          <Button size="lg" variant="outline" onClick={onClose}>關閉</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

/** 請求或回應本文：載入中與載入失敗另外說明，載入完才顯示內容。 */
function Body({ state, value }: { state?: BodiesState; value: unknown }) {
  if (state === 'loading') return <EmptyState>載入中…</EmptyState>
  if (state === 'failed') return <EmptyState>內容載入失敗，請關閉後重新點開這一筆</EmptyState>
  return <JsonBlock value={value ?? null} />
}
