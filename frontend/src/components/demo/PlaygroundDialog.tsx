import { useEffect, useMemo, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select'
import { Textarea } from '@/components/ui/textarea'
import { ResultBadge } from '@/components/shared/Badge'
import { FormField, JsonBlock } from '@/components/shared/Detail'
import { ENDPOINTS, ENDPOINT_BY_ID } from '@/mock/endpoints'
import { randomHex } from '@/mock/ids'
import { useStore } from '@/mock/store'
import { handleInstitutionRequest, type ApiResponse } from '@/mock/institution-api'
import { demoApprovals, hasDemoLockKey } from '@/mock/sign-lock'

export function PlaygroundDialog({ open, onOpenChange }: { open: boolean; onOpenChange: (o: boolean) => void }) {
  const state = useStore()
  const [institutionId, setInstitutionId] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [ip, setIp] = useState('203.0.113.10')
  const [cert, setCert] = useState('')
  const [endpointId, setEndpointId] = useState('ping')
  const [path, setPath] = useState('/v1/ping')
  const [idempotencyKey, setIdempotencyKey] = useState('')
  const [body, setBody] = useState('')
  const [busy, setBusy] = useState(false)
  const [response, setResponse] = useState<{ res: ApiResponse; ms: number } | null>(null)

  const address = useMemo(() => state.addresses.find((a) => a.institutionId === institutionId && a.status === 'active'), [state.addresses, institutionId])

  useEffect(() => {
    if (open && !institutionId && state.institutions[0]) selectInstitution(state.institutions[0].id)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open])

  function selectInstitution(id: string) {
    setInstitutionId(id)
    const t = state.institutions.find((x) => x.id === id)
    setCert(t?.clientCert?.fingerprint ?? '')
    const key = state.apiKeys.filter((k) => k.institutionId === id && k.status === 'active').sort((a, b) => b.createdAt.localeCompare(a.createdAt))[0]
      ?? state.apiKeys.find((k) => k.institutionId === id && k.status !== 'revoked')
    setApiKey(key ? state.demoSecrets[key.id] ?? '' : '')
    const first = t?.ipAllowlist[0]
    if (first) {
      const base = first.split('/')[0]
      setIp(first.includes('/') ? base.replace(/\.\d+$/, (m) => `.${Number(m.slice(1)) + 2}`) : base)
    } else setIp('198.51.100.78')
    applyEndpoint(endpointId, id)
  }

  function applyEndpoint(eid: string, iid = institutionId) {
    setEndpointId(eid)
    const def = ENDPOINT_BY_ID[eid]
    const t = state.institutions.find((x) => x.id === iid)
    const addr = state.addresses.find((a) => a.institutionId === iid && a.status === 'active')?.address ?? '0x0000000000000000000000000000000000000000'
    let p = def.samplePath ?? def.path
    if (p.includes('sr_…')) p = def.path.replace('{id}', state.signRequests.find((r) => r.institutionId === iid)?.id ?? 'sr_unknown')
    if (p.includes('key_…')) {
      const keys = state.apiKeys.filter((k) => k.institutionId === iid && k.status !== 'revoked').sort((a, b) => a.createdAt.localeCompare(b.createdAt))
      p = def.path.replace('{id}', keys[0]?.id ?? 'key_unknown')
    }
    setPath(p)
    let sample = def.sampleBody ?? ''
    if (eid === 'sign') sample = JSON.stringify({ address: addr, hash: randomHex(32), reference: `ORD-${new Date().toISOString().slice(0, 10).replace(/-/g, '')}-${String(Math.floor(Math.random() * 9999)).padStart(4, '0')}` }, null, 2)
    if (eid === 'activate') sample = JSON.stringify({ activationCode: 'ACT-XXXX-XXXX-XXXX-XXXX', taxId: t?.taxId ?? '' }, null, 2)
    setBody(sample)
    setIdempotencyKey(eid === 'sign' ? `demo-${Date.now()}` : '')
    setResponse(null)
  }

  /** all：附上每一個已登記簽核鎖的簽名（會放行）；short：少附一個（示範拒簽）。私鑰不在瀏覽器的簽核鎖無法代簽。 */
  async function attachApprovals(mode: 'all' | 'short') {
    const lock = address?.signLock
    if (!lock) return
    let parsed: Record<string, unknown>
    try {
      parsed = JSON.parse(body) as Record<string, unknown>
    } catch {
      toast.error('請求本文不是合法 JSON')
      return
    }
    if (typeof parsed.address !== 'string' || typeof parsed.hash !== 'string') {
      toast.error('請求本文需有 address 與 hash')
      return
    }
    const registered = lock.keys.map((k) => k.lockAddress)
    const signable = registered.filter(hasDemoLockKey)
    const signers = mode === 'all' ? signable : signable.slice(0, Math.max(registered.length - 1, 0))
    const approvals = await demoApprovals(signers, parsed.address, parsed.hash)
    setBody(JSON.stringify({ ...parsed, approvals }, null, 2))
    if (mode === 'all' && signable.length < registered.length) toast.warning(`已附上 ${approvals.length} 個示範簽核鎖簽名；另有 ${registered.length - signable.length} 個簽核鎖的私鑰不在這個瀏覽器，無法代簽，送出會被拒簽。`)
    else toast.success(mode === 'all' ? `已附上全部 ${approvals.length} 個示範簽核鎖簽名` : `已附上 ${approvals.length} 個示範簽核鎖簽名（少一個，送出會被拒簽）`)
  }

  async function send() {
    const def = ENDPOINT_BY_ID[endpointId]
    setBusy(true)
    const started = performance.now()
    try {
      const headers: Record<string, string> = {}
      if (apiKey.trim() && !def.public) headers['X-API-Key'] = apiKey.trim()
      if (idempotencyKey.trim()) headers['Idempotency-Key'] = idempotencyKey.trim()
      const res = await handleInstitutionRequest({ method: def.method, path: path.trim(), headers, body: def.method === 'GET' ? undefined : body, ip: ip.trim(), clientCertFingerprint: cert.trim() || undefined })
      setResponse({ res, ms: Math.round(performance.now() - started) })
      const secret = (res.body as { secret?: string } | null)?.secret
      if (res.status < 400 && typeof secret === 'string') {
        setApiKey(secret)
        toast.success('已把回應裡的新 API Key 帶入 X-API-Key 欄位')
      }
    } finally {
      setBusy(false)
    }
  }

  const def = ENDPOINT_BY_ID[endpointId]

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-h-[calc(100dvh-3rem)] overflow-y-auto sm:max-w-5xl">
        <DialogHeader>
          <DialogTitle>模擬客戶呼叫</DialogTitle>
          <DialogDescription className="sr-only">以客戶身分送出 API 請求並檢視回應</DialogDescription>
        </DialogHeader>
        <div className="grid grid-cols-1 gap-5 md:grid-cols-2">
          <div className="flex flex-col gap-3.5">
            <p className="text-xs text-[color:var(--text-secondary)]">示範用：正式系統裡客戶從自己的系統呼叫，正式後台不會有這個畫面。選客戶會自動帶入該客戶的示範 API Key 與白名單內的來源 IP；用啟用碼換取新 API Key 後也會自動帶入。</p>
            <div className="grid grid-cols-2 gap-3">
              <FormField label="示範客戶">
                <Select value={institutionId} onValueChange={selectInstitution}>
                  <SelectTrigger className="h-10 w-full rounded-md data-[size=default]:h-10"><SelectValue placeholder="選擇客戶" /></SelectTrigger>
                  <SelectContent>
                    {state.institutions.map((t) => <SelectItem key={t.id} value={t.id}>{t.name}{t.status === 'suspended' ? '（已停用）' : ''}</SelectItem>)}
                  </SelectContent>
                </Select>
              </FormField>
              <FormField label="來源 IP">
                <Input value={ip} onChange={(e) => setIp(e.target.value)} className="font-mono" />
              </FormField>
            </div>
            <FormField label="客戶端憑證指紋（模擬 mTLS）" hint="正式環境由 API 閘道驗證憑證；這裡以登記的 SHA-256 指紋模擬。清空可測 CLIENT_CERT_REQUIRED，改一碼可測 CLIENT_CERT_MISMATCH。">
              <Input value={cert} onChange={(e) => setCert(e.target.value)} className="font-mono text-[12px] md:text-[12px]" />
            </FormField>
            <FormField label="X-API-Key" hint={def.public ? '啟用不需要 API Key' : undefined}>
              <Input value={apiKey} onChange={(e) => setApiKey(e.target.value)} className="font-mono text-[13px] md:text-[13px]" placeholder="ak_live_…" disabled={!!def.public} />
            </FormField>
            <FormField label="端點">
              <Select value={endpointId} onValueChange={(v) => applyEndpoint(v)}>
                <SelectTrigger className="h-10 w-full rounded-md data-[size=default]:h-10"><SelectValue /></SelectTrigger>
                <SelectContent>
                  {ENDPOINTS.map((e) => <SelectItem key={e.id} value={e.id}><span className="font-mono text-[12.5px]">{e.name}</span><span className="text-[color:var(--text-muted)]">{e.description}</span></SelectItem>)}
                </SelectContent>
              </Select>
            </FormField>
            <FormField label="路徑（可含查詢字串）" hint={endpointId === 'api-keys-revoke' ? '預設帶入最舊的那把；要撤銷別把，請把編號換成它的 id（可用 GET /v1/api-keys 查）。' : undefined}>
              <Input value={path} onChange={(e) => setPath(e.target.value)} className="font-mono text-[13px] md:text-[13px]" />
            </FormField>
            {def.method !== 'GET' && (
              <>
                {endpointId === 'sign' && (
                  <FormField label="Idempotency-Key" hint="同一把鍵重送相同內容會拿到同一份結果；內容不同則回 409。">
                    <Input value={idempotencyKey} onChange={(e) => setIdempotencyKey(e.target.value)} className="font-mono text-[13px] md:text-[13px]" />
                  </FormField>
                )}
                <FormField label="請求本文（JSON）" hint={endpointId === 'sign' ? '示範用隨機摘要（digest）；正式由客戶自行以 keccak256 計算交易或訊息的摘要。' : endpointId === 'activate' ? '把管理員交付的啟用碼貼進 activationCode。' : undefined}>
                  <Textarea value={body} onChange={(e) => setBody(e.target.value)} rows={endpointId === 'sign' ? 6 : 5} className="font-mono text-[12.5px] md:text-[12.5px]" />
                </FormField>
              </>
            )}
            {address && endpointId === 'sign' && (
              <p className="text-xs text-[color:var(--text-muted)]">這家客戶目前的簽名地址：{address.address}</p>
            )}
            {address?.signLock?.required && endpointId === 'sign' && (
              <div className="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-md border border-dashed px-3 py-2 text-xs text-[color:var(--text-secondary)]">
                <span>此簽名地址要求簽核鎖：登記的 {address.signLock.keys.length} 個簽核鎖每一個都要簽，缺任一個會被拒簽。</span>
                <button type="button" className="underline-offset-4 hover:underline" onClick={() => void attachApprovals('all')}>附上全部簽核鎖簽名</button>
                <button type="button" className="underline-offset-4 hover:underline" onClick={() => void attachApprovals('short')}>少附一個（示範拒簽）</button>
              </div>
            )}
          </div>
          <div className="flex min-h-0 flex-col gap-3">
            <div className="flex items-center justify-between">
              <span className="text-[13px] font-medium">回應</span>
              {response && (
                <span className="flex items-center gap-2 text-xs text-[color:var(--text-secondary)]">
                  <ResultBadge ok={response.res.status < 400} status={response.res.status} />
                  {response.ms} ms
                </span>
              )}
            </div>
            {response ? (
              <>
                <JsonBlock value={Object.entries(response.res.headers).map(([k, v]) => `${k}: ${v}`).join('\n')} className="max-h-28" />
                <JsonBlock value={response.res.body} className="max-h-[420px]" />
              </>
            ) : (
              <div className="grid flex-1 place-items-center rounded-md border border-dashed py-16 text-[13px] text-[color:var(--text-muted)]">送出後在這裡看到回應；每次呼叫都會寫入呼叫紀錄。</div>
            )}
          </div>
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)}>關閉</Button>
          <Button size="lg" onClick={send} disabled={busy}>{busy ? '送出中…' : `送出 ${def.method}`}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
