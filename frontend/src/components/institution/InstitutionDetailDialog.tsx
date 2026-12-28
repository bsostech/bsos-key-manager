import { useEffect, useMemo, useState } from 'react'
import { ArrowRight, Key, Prohibit, ShieldWarning } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { ActivationBadge, Badge, InstitutionStatusBadge, KeyStatusBadge } from '@/components/shared/Badge'
import { Mono } from '@/components/shared/CopyButton'
import { EmptyState, Field, FieldGrid, Section } from '@/components/shared/Detail'
import { certExpiryNotice } from '@/lib/cert'
import { fmtDateTime, fmtRelative, recentWeekTpe, shortAddress, tpeDayStart } from '@/lib/format'
import { activationStatus, formatFingerprint, institutionDisplayStatus } from '@/api'
import { API_MODE, listEndedChanges, refreshRecentCalls, useStore, type CallsPreset } from '@/api'
import type { AdminSession, ApiKey, EndedChange, EndedChangeReason, EndedChangeStatus, PendingChange, PendingChangeKind, SignLock, SignLockKey } from '@/mock/types'
import { NO_SIGN_LOCK } from '@/lib/sign-lock'
import { AddSignLockKeyDialog, RemoveSignLockKeyDialog, SignLockSettingsDialog } from './SignLockDialogs'
import { CancelPendingChangeDialog, ChangeAddressDialog, EditInstitutionDialog, IpAllowlistDialog, RegenerateCodeDialog, ReplaceCertDialog, ResumeDialog, RevokeKeyDialog, SuspendDialog } from './InstitutionDialogs'

export function InstitutionDetailDialog({ institutionId, onClose, session, onViewCalls }: {
  institutionId: string | null
  onClose: () => void
  session: AdminSession
  onViewCalls: (preset: CallsPreset) => void
}) {
  const state = useStore()
  const institution = state.institutions.find((t) => t.id === institutionId) ?? null
  const [dialog, setDialog] = useState<'edit' | 'change' | 'cert' | 'regenerate' | 'ip' | 'suspend' | 'resume' | 'lock' | 'lock-add' | null>(null)
  const [revoking, setRevoking] = useState<ApiKey | null>(null)
  const [removingLock, setRemovingLock] = useState<SignLockKey | null>(null)
  const [showRetired, setShowRetired] = useState(false)
  // 換看另一家客戶時，歷史地址回到收合
  useEffect(() => setShowRetired(false), [institutionId])
  const [cancelling, setCancelling] = useState<PendingChange | null>(null)
  const pending = useMemo(() => state.pendingChanges.filter((c) => c.institutionId === institutionId).sort((a, b) => a.effectiveAt.localeCompare(b.effectiveAt)), [state.pendingChanges, institutionId])
  // 已結束的變更：打開彈窗時查一次；待生效的變更有增減（生效、取消、變更地址）時再查。換看另一家客戶時回到收合
  const [ended, setEnded] = useState<{ institutionId: string; list: EndedChange[] | null } | null>(null)
  const [showEnded, setShowEnded] = useState(false)
  useEffect(() => setShowEnded(false), [institutionId])
  const pendingKey = pending.map((c) => c.id).join(',')
  useEffect(() => {
    if (!institutionId) return
    let live = true
    listEndedChanges(institutionId)
      .then((list) => { if (live) setEnded({ institutionId, list }) })
      .catch(() => { if (live) setEnded({ institutionId, list: null }) })
    return () => { live = false }
  }, [institutionId, pendingKey, state.endedChanges.length])
  const endedList = ended?.institutionId === institutionId ? ended.list : undefined

  const currentAddress = useMemo(() => state.addresses.find((a) => a.institutionId === institutionId && a.status === 'active'), [state.addresses, institutionId])
  const retiredAddresses = useMemo(() => state.addresses.filter((a) => a.institutionId === institutionId && a.status === 'retired').sort((a, b) => (b.retiredAt ?? '').localeCompare(a.retiredAt ?? '')), [state.addresses, institutionId])
  const keys = useMemo(() => state.apiKeys.filter((k) => k.institutionId === institutionId).sort((a, b) => b.createdAt.localeCompare(a.createdAt)), [state.apiKeys, institutionId])
  const activation = useMemo(() => state.activationCodes.filter((c) => c.institutionId === institutionId).sort((a, b) => b.createdAt.localeCompare(a.createdAt))[0], [state.activationCodes, institutionId])
  // 近 7 天含今天（台北日界）：統計、顯示的區間與「查看 API 呼叫紀錄」預帶的篩選用同一組起訖日。
  // prod 的筆數與起訖日都由後端算（開彈窗時重抓，列表載入時的是快照），瀏覽器的時鐘不參與；mock 由 store 的呼叫紀錄現算，
  // 區間每次 render 重算，彈窗開著跨過午夜也會換成新的一天
  const mockRange = recentWeekTpe()
  useEffect(() => {
    // 重抓失敗就沿用快照，不擋彈窗
    if (institutionId && API_MODE === 'prod') refreshRecentCalls(institutionId).catch(() => {})
  }, [institutionId])
  const recent = useMemo(() => {
    if (institution?.recentCalls) return institution.recentCalls
    const since = tpeDayStart(mockRange.from)
    const list = state.callLogs.filter((l) => l.institutionId === institutionId && l.at >= since)
    return { total: list.length, failed: list.filter((l) => !l.ok).length, lastAt: list[0]?.at, ...mockRange }
  }, [institution, state.callLogs, institutionId, mockRange.from, mockRange.to])

  const actStatus = activation ? activationStatus(activation) : null
  const cert = institution?.clientCert
  const certNotice = cert ? certExpiryNotice(cert.expiresAt) : null
  const nowIso = new Date().toISOString()

  return (
    <Dialog open={!!institution} onOpenChange={(o) => { if (!o) onClose() }}>
      <DialogContent className="flex max-h-[calc(100dvh-4rem)] flex-col gap-0 p-0 sm:max-w-4xl">
        <DialogHeader className="border-b px-6 py-5">
          <DialogTitle>客戶資料</DialogTitle>
          <DialogDescription className="sr-only">檢視與操作客戶</DialogDescription>
        </DialogHeader>
        {institution && (
          <>
            <div className="flex min-h-0 flex-1 flex-col gap-4 overflow-auto p-6">
              {pending.length > 0 && (
                <Section title="待生效的變更">
                  <div className="flex flex-col gap-3">
                    <div className="-mx-3 overflow-x-auto">
                      <table className="data-table">
                        <thead>
                          <tr><th>變更內容</th><th>生效時間</th><th>申請</th><th /></tr>
                        </thead>
                        <tbody>
                          {pending.map((c) => (
                            <tr key={c.id}>
                              <td>{c.summary}<span className="block font-mono text-[11.5px] text-[color:var(--text-muted)]">{c.id}</span></td>
                              <td className="whitespace-nowrap">{fmtDateTime(c.effectiveAt)}</td>
                              <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{fmtDateTime(c.requestedAt)}・{c.requestedBy}</td>
                              <td className="text-right"><Button size="sm" variant="outline" onClick={() => setCancelling(c)}>取消</Button></td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                    <p className="text-xs leading-relaxed text-[color:var(--text-muted)]">已通知客戶，到了生效時間才生效。客戶提出的變更，客戶可以用目前的憑證（開啟簽核鎖時另附每一個簽核鎖的簽名）透過 API 提早同意；客戶說不是他們提出的，請在這裡取消。</p>
                  </div>
                </Section>
              )}
              <Section title="基本資料" actions={<Button size="sm" variant="outline" onClick={() => setDialog('edit')}>編輯</Button>}>
                <FieldGrid cols={3}>
                  <Field label="客戶編號">{institution.code}</Field>
                  <Field label="狀態">
                    <div className="flex flex-col gap-1">
                      <div className="flex items-center gap-2">
                        <InstitutionStatusBadge status={institutionDisplayStatus(institution, state.apiKeys)} />
                        {institution.status === 'suspended' && <span className="text-xs whitespace-nowrap text-[color:var(--text-muted)]">{fmtDateTime(institution.suspendedAt)}</span>}
                      </div>
                      {institution.status === 'suspended' && institution.suspendedBy === 'institution' && <span className="text-xs text-[color:var(--text-muted)]">客戶透過 API 自助凍結</span>}
                    </div>
                  </Field>
                  <Field label="建立時間">{fmtDateTime(institution.createdAt)}</Field>
                  <Field label="公司名稱" className="col-span-2">{institution.name}</Field>
                  <Field label="統一編號">{institution.taxId}</Field>
                  <Field label="聯絡人">{institution.contactName}</Field>
                  <Field label="聯絡電話">{institution.contactPhone || '—'}</Field>
                  <Field label="聯絡 Email">
                    {institution.contactEmail}
                    {(institution.previousContactEmails ?? []).filter((c) => c.notifyUntil > nowIso).map((c) => (
                      <span key={c.email + c.changedAt} className="mt-1 block text-xs text-[color:var(--text-muted)]">舊 Email {c.email} 在 {fmtDateTime(c.notifyUntil)} 前仍收安全通知</span>
                    ))}
                  </Field>
                  {institution.note && <Field label="備註" span>{institution.note}</Field>}
                  {institution.status === 'suspended' && <Field label="停用原因" span>{institution.suspendReason || '—'}</Field>}
                </FieldGrid>
              </Section>

              <Section title="客戶端憑證（mTLS）" actions={<Button size="sm" variant="outline" onClick={() => setDialog('cert')}>更換憑證</Button>}>
                {cert ? (
                  <FieldGrid cols={3}>
                    <Field label="SHA-256 指紋" className="col-span-2"><Mono value={formatFingerprint(cert.fingerprint)} short={`${formatFingerprint(cert.fingerprint).slice(0, 47)}…`} /></Field>
                    <Field label="到期日">
                      <span className="inline-flex items-center gap-2">
                        {cert.expiresAt}
                        {certNotice && <Badge tone={certNotice.tone}>{certNotice.label}</Badge>}
                      </span>
                    </Field>
                    {cert.subject && <Field label="憑證主體" className="col-span-2"><code className="font-mono text-[12px] break-all">{cert.subject}</code></Field>}
                    <Field label="登記時間">{fmtDateTime(cert.registeredAt)}</Field>
                  </FieldGrid>
                ) : (
                  <div className="flex items-start gap-2 rounded-md bg-[var(--danger-bg)] px-3 py-2.5 text-[13px] text-[color:var(--danger-text)]">
                    <ShieldWarning size={18} weight="fill" className="mt-0.5 shrink-0" />
                    <span>尚未登記客戶端憑證，這家客戶的所有 API 連線都會被拒絕。</span>
                  </div>
                )}
              </Section>

              <Section title="簽名地址" actions={<Button size="sm" variant="outline" onClick={() => setDialog('change')}>變更地址</Button>}>
                {currentAddress ? (
                  <div className="flex flex-col gap-3">
                    <FieldGrid cols={3}>
                      <Field label="區塊鏈地址" className="col-span-2"><Mono value={currentAddress.address} /></Field>
                      <Field label="登記時間">{fmtDateTime(currentAddress.createdAt)}</Field>
                      <Field label="HSM 金鑰代號" className="col-span-2"><code className="font-mono text-[12px] text-[color:var(--text-secondary)]">{currentAddress.keyId}</code></Field>
                    </FieldGrid>
                    {retiredAddresses.length > 0 && (
                      <p className="text-xs text-[color:var(--text-muted)]">另有 {retiredAddresses.length} 個已停止簽名的歷史地址，見最下方「歷史地址」。</p>
                    )}
                  </div>
                ) : (
                  <EmptyState>尚未登記簽名地址</EmptyState>
                )}
              </Section>

              <Section
                title="簽核鎖"
                actions={(
                  <div className="flex gap-2">
                    <Button size="sm" variant="outline" onClick={() => setDialog('lock-add')} disabled={!currentAddress}>新增位址</Button>
                    <Button size="sm" variant="outline" onClick={() => setDialog('lock')} disabled={!currentAddress}>設定</Button>
                  </div>
                )}
              >
                <SignLockSection lock={currentAddress?.signLock ?? NO_SIGN_LOCK} onRemove={setRemovingLock} pending={pending} />
              </Section>

              <Section title="啟用碼與 API Key" actions={<Button size="sm" variant="outline" onClick={() => setDialog('regenerate')}><Key /> 重新產生啟用碼</Button>}>
                <div className="flex flex-col gap-3">
                  <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[13px]">
                    <span className="text-[color:var(--text-muted)]">最新啟用碼</span>
                    {activation && actStatus ? (
                      <>
                        <code className="font-mono text-[12.5px]">{activation.hint}</code>
                        <ActivationBadge status={actStatus} />
                        <span className="text-xs text-[color:var(--text-muted)]">
                          {actStatus === 'pending' && (activation.usableFrom && activation.usableFrom > nowIso
                            ? `${fmtDateTime(activation.usableFrom)} 起可用（冷卻期），${fmtDateTime(activation.expiresAt)} 前有效`
                            : `${fmtDateTime(activation.expiresAt)} 前有效`)}
                          {actStatus === 'activated' && `${fmtDateTime(activation.activatedAt)}${activation.activatedIp ? ` 由 ${activation.activatedIp}` : ''} 啟用`}
                          {actStatus === 'expired' && `${fmtDateTime(activation.expiresAt)} 過期，未啟用`}
                          {actStatus === 'superseded' && '已被新的啟用碼取代'}
                        </span>
                      </>
                    ) : (
                      <span className="text-[color:var(--text-muted)]">—</span>
                    )}
                  </div>
                  {keys.length === 0 ? (
                    <EmptyState>客戶尚未以啟用碼換取 API Key</EmptyState>
                  ) : (
                    <div className="-mx-3 overflow-x-auto">
                      <table className="data-table">
                        <thead>
                          <tr><th>API Key</th><th>狀態</th><th>建立</th><th>最後使用</th><th /></tr>
                        </thead>
                        <tbody>
                          {keys.map((k) => (
                            <tr key={k.id}>
                              <td className="whitespace-nowrap"><code className="font-mono text-[12.5px]">{k.hint}</code></td>
                              <td>
                                <div className="flex items-center gap-2">
                                  <KeyStatusBadge status={k.status} />
                                  {k.status === 'grace' && k.graceUntil && <span className="text-xs whitespace-nowrap text-[color:var(--text-muted)]">至 {fmtDateTime(k.graceUntil)}</span>}
                                  {k.status === 'revoked' && k.revokedAt && <span className="text-xs whitespace-nowrap text-[color:var(--text-muted)]">{fmtDateTime(k.revokedAt)}・{k.revokedBy === 'institution' ? '客戶' : k.revokedBy === 'admin' ? '管理員' : '輪替後自動失效'}</span>}
                                </div>
                              </td>
                              <td className="whitespace-nowrap text-[color:var(--text-secondary)]" title={k.createdBy === 'activation' ? '以啟用碼換取' : '客戶透過 API 輪替'}>{fmtDateTime(k.createdAt)}</td>
                              <td className="whitespace-nowrap text-[color:var(--text-secondary)]" title={k.lastUsedAt ? fmtDateTime(k.lastUsedAt) : undefined}>{fmtRelative(k.lastUsedAt)}</td>
                              <td className="text-right">
                                {k.status !== 'revoked' && <Button size="sm" variant="outline" onClick={() => setRevoking(k)}>撤銷</Button>}
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  )}
                  <p className="text-xs text-[color:var(--text-muted)]">API Key 明文只有客戶看得到（以啟用碼自行換取、自行輪替）；這裡只能撤銷或重新產生啟用碼。</p>
                </div>
              </Section>

              <Section title="允許連入的來源 IP" actions={<Button size="sm" variant="outline" onClick={() => setDialog('ip')}>編輯</Button>}>
                {institution.ipAllowlist.length === 0 ? (
                  <div className="flex items-start gap-2 rounded-md bg-[var(--warning-bg)] px-3 py-2.5 text-[13px] text-[color:var(--warning-text)]">
                    <ShieldWarning size={18} weight="fill" className="mt-0.5 shrink-0" />
                    <span>尚未設定，任何來源 IP 都能用這家客戶的 API Key 呼叫 API。請向客戶取得對外 IP 後在此設定。</span>
                  </div>
                ) : (
                  <div className="flex flex-col gap-2">
                    <div className="flex flex-wrap gap-1.5">
                      {institution.ipAllowlist.map((ip) => <Badge key={ip} tone="neutral" className="font-mono font-normal">{ip}</Badge>)}
                    </div>
                    <span className="text-xs text-[color:var(--text-muted)]">{fmtDateTime(institution.ipAllowlistUpdatedAt)} 由管理員更新；客戶無法透過 API 變更。</span>
                  </div>
                )}
              </Section>

              <Section title="近 7 天呼叫（含今天）" actions={<Button size="sm" variant="outline" onClick={() => onViewCalls({ institutionId: institution.id, from: recent.from, to: recent.to })}>查看 API 呼叫紀錄 <ArrowRight /></Button>}>
                <FieldGrid cols={3}>
                  <Field label="呼叫次數"><span className="text-base font-semibold">{recent.total.toLocaleString()}</span></Field>
                  <Field label="失敗（回應 400 以上）"><span className={`text-base font-semibold ${recent.failed ? 'text-[color:var(--danger-text)]' : ''}`}>{recent.failed.toLocaleString()}</span></Field>
                  <Field label="最近一次">{recent.lastAt ? fmtDateTime(recent.lastAt) : '—'}</Field>
                </FieldGrid>
                <p className="mt-3 text-xs text-[color:var(--text-muted)]">統計區間 <span className="tabular-nums">{recent.from}</span> 至 <span className="tabular-nums">{recent.to}</span>（台北時間）。郵件警示的呼叫異常看兩件事：回應 500 以上（系統端錯誤）的比例，以及回應 401、403（被拒絕）的次數。</p>
              </Section>

              {endedList === null ? (
                <Section title="已結束的變更">
                  <p className="text-[13px] text-[color:var(--text-muted)]">暫時無法載入已結束的變更，請稍後重新打開客戶詳情。</p>
                </Section>
              ) : endedList && endedList.length > 0 && (
                <Section
                  title={`已結束的變更（${endedList.length}）`}
                  actions={<Button size="sm" variant="ghost" onClick={() => setShowEnded((v) => !v)} aria-expanded={showEnded}>{showEnded ? '收合' : '展開'}</Button>}
                  bodyClassName="pt-0 pb-1"
                >
                  {showEnded ? (
                    <div className="-mx-3 overflow-x-auto [&_th]:border-t-0! [&_tbody_tr:last-child_td]:border-b-0!">
                      <table className="data-table">
                        <thead>
                          <tr><th>變更種類</th><th>申請時間</th><th>結束時間</th><th>結果</th><th>原因</th></tr>
                        </thead>
                        <tbody>
                          {endedList.map((c) => (
                            <tr key={c.id}>
                              <td>
                                <span className="whitespace-nowrap">{CHANGE_KIND[c.kind]}</span>
                                <span className="block font-mono text-[11.5px] text-[color:var(--text-muted)]">{c.id}</span>
                              </td>
                              <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{fmtDateTime(c.requestedAt)}・{c.requestedBy}</td>
                              <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{fmtDateTime(c.closedAt)}</td>
                              <td className="whitespace-nowrap"><EndedStatusBadge status={c.status} /></td>
                              <td>{endedReason(c)}</td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  ) : null}
                </Section>
              )}

              {retiredAddresses.length > 0 && (
                <Section
                  title={`歷史地址（${retiredAddresses.length}）`}
                  actions={<Button size="sm" variant="ghost" onClick={() => setShowRetired((v) => !v)} aria-expanded={showRetired}>{showRetired ? '收合' : '展開'}</Button>}
                  bodyClassName="pt-0 pb-1"
                >
                  {showRetired ? (
                    // 表格直接接在標題列下：標題列已有底線，表頭的上框線與最後一列的底線拿掉，免得疊成兩條線
                    <div className="-mx-3 overflow-x-auto [&_th]:border-t-0! [&_tbody_tr:last-child_td]:border-b-0!">
                      <table className="data-table">
                        <thead>
                          <tr><th>地址</th><th>HSM 金鑰代號</th><th>登記時間</th><th>停用時間</th></tr>
                        </thead>
                        <tbody>
                          {retiredAddresses.map((a) => (
                            <tr key={a.id}>
                              <td className="whitespace-nowrap"><Mono value={a.address} short={shortAddress(a.address)} /></td>
                              <td className="whitespace-nowrap"><Mono value={a.keyId} /></td>
                              <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{fmtDateTime(a.createdAt)}</td>
                              <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{fmtDateTime(a.retiredAt)}</td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  ) : null}
                </Section>
              )}
            </div>
            <DialogFooter className="mx-0 mb-0 items-center px-6 py-4 sm:justify-between">
              {institution.status === 'active' ? (
                <Button size="lg" variant="danger" onClick={() => setDialog('suspend')}><Prohibit /> 停用客戶</Button>
              ) : (
                <Button size="lg" variant="outline" onClick={() => setDialog('resume')}>恢復客戶</Button>
              )}
              <Button size="lg" variant="outline" onClick={onClose}>關閉</Button>
            </DialogFooter>

            <EditInstitutionDialog open={dialog === 'edit'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
            <ChangeAddressDialog open={dialog === 'change'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
            <ReplaceCertDialog open={dialog === 'cert'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
            <RegenerateCodeDialog open={dialog === 'regenerate'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
            <IpAllowlistDialog open={dialog === 'ip'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
            <SuspendDialog open={dialog === 'suspend'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
            <RevokeKeyDialog
              open={!!revoking}
              onOpenChange={(o) => !o && setRevoking(null)}
              session={session}
              institution={institution}
              // 對話框開著時這把可能已被客戶撤銷或自動失效：給最新的那一份
              apiKey={revoking && (keys.find((k) => k.id === revoking.id) ?? revoking)}
              isLast={!!revoking && keys.filter((k) => k.status === 'active' && k.id !== revoking.id).length === 0}
              graceUntil={keys.find((k) => k.status === 'grace' && k.id !== revoking?.id)?.graceUntil}
            />
            <SignLockSettingsDialog open={dialog === 'lock'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
            <AddSignLockKeyDialog open={dialog === 'lock-add'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
            <RemoveSignLockKeyDialog open={!!removingLock} onOpenChange={(o) => !o && setRemovingLock(null)} session={session} institution={institution} lockKey={removingLock} />
            <CancelPendingChangeDialog open={!!cancelling} onOpenChange={(o) => !o && setCancelling(null)} session={session} institution={institution} change={cancelling} />
            <ResumeDialog open={dialog === 'resume'} onOpenChange={(o) => !o && setDialog(null)} session={session} institution={institution} />
          </>
        )}
      </DialogContent>
    </Dialog>
  )
}

const CHANGE_KIND: Record<PendingChangeKind, string> = {
  'cert-replace': '更換客戶端憑證', 'activation-reissue': '重新產生啟用碼', 'sign-lock-disable': '關閉簽核鎖', 'sign-lock-key-remove': '移除簽核鎖位址',
}

const ENDED_REASON: Record<EndedChangeReason, string> = {
  'cooldown-elapsed': '冷卻期到期',
  'institution-approved': '客戶提早同意',
  'admin-cancelled': '管理員取消',
  superseded: '被新的啟用碼取代',
  'address-changed': '簽名地址已變更',
  'cert-fingerprint-in-use': '新憑證的指紋已登記在另一家客戶',
  'activation-code-unusable': '啟用碼已作廢或已使用',
  'lock-key-already-removed': '簽核鎖位址已移除',
  'lock-key-last-required': '簽名地址要求簽核鎖，至少要留一個簽核鎖位址',
}

function EndedStatusBadge({ status }: { status: EndedChangeStatus }) {
  if (status === 'applied') return <Badge tone="success">已生效</Badge>
  if (status === 'cancelled') return <Badge tone="neutral">已取消</Badge>
  return <Badge tone="danger">失敗</Badge>
}

/** 原因：取消的寫出是哪位管理員；沒有生效的是哪個條件不成立（客戶提早同意時才失敗的也註明）。 */
function endedReason(c: EndedChange): string {
  const label = ENDED_REASON[c.reason]
  if (c.status === 'cancelled') return `${label}（${c.closedBy}）`
  if (c.status === 'failed' && c.closedBy === 'institution') return `客戶提早同意時，${label}`
  return label
}

function SignLockSection({ lock, onRemove, pending }: { lock: SignLock; onRemove: (key: SignLockKey) => void; pending: PendingChange[] }) {
  const disabling = pending.find((c) => c.kind === 'sign-lock-disable')
  const removing = new Map(pending.filter((c) => c.kind === 'sign-lock-key-remove' && c.targetId).map((c) => [c.targetId!, c]))
  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[13px]">
        {lock.required ? (
          <>
            <Badge tone="success">已開啟</Badge>
            {lock.keys.length > 0
              ? <span>每筆簽名須有下列 <span className="font-semibold tabular-nums">{lock.keys.length}</span> 個簽核鎖的簽名，缺任一個即拒簽。</span>
              : <span className="text-[color:var(--danger-text)]">尚未登記簽核鎖位址，簽名請求一律拒簽；請新增位址或關閉簽核鎖。</span>}
          </>
        ) : (
          <>
            <Badge tone="neutral">未開啟</Badge>
            <span className="text-[color:var(--text-secondary)]">簽名請求不檢查簽核鎖簽名。</span>
          </>
        )}
        {lock.updatedAt && <span className="text-xs text-[color:var(--text-muted)]">{fmtDateTime(lock.updatedAt)} 更新</span>}
        {disabling && <Badge tone="warning">{fmtDateTime(disabling.effectiveAt)} 關閉</Badge>}
      </div>
      {lock.keys.length === 0 ? (
        <EmptyState>尚未登記簽核鎖位址</EmptyState>
      ) : (
        <div className="-mx-3 overflow-x-auto">
          <table className="data-table">
            <thead>
              <tr><th>簽核鎖位址</th><th>備註</th><th>登記時間</th><th /></tr>
            </thead>
            <tbody>
              {lock.keys.map((k) => (
                <tr key={k.id}>
                  <td className="whitespace-nowrap"><Mono value={k.lockAddress} /></td>
                  <td>{k.note || '—'}</td>
                  <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{fmtDateTime(k.boundAt)}</td>
                  <td className="text-right">
                    {removing.has(k.id)
                      ? <span className="text-xs whitespace-nowrap text-[color:var(--warning-text)]">{fmtDateTime(removing.get(k.id)!.effectiveAt)} 移除</span>
                      : <Button size="sm" variant="ghost" onClick={() => onRemove(k)}>移除</Button>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <p className="text-xs leading-relaxed text-[color:var(--text-muted)]">簽核鎖由客戶的簽核人員自行保管私鑰，本服務僅登記公開位址，並於簽名前驗證簽名請求所附的簽核鎖簽名。設定僅能於本後台變更，客戶 API 無法修改。</p>
    </div>
  )
}
