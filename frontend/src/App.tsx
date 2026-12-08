import { lazy, Suspense, useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'
import { ChangePasswordDialog } from '@/components/shared/ChangePasswordDialog'
import { MfaResetDialog } from '@/components/shared/MfaResetDialog'
import { RescueKitDialog } from '@/components/shared/RescueKitDialog'
import { Shell, type TabKey } from '@/layout/Shell'
import { AdminLogsPage } from '@/pages/AdminLogsPage'
import { CallLogsPage } from '@/pages/CallLogsPage'
import { InstitutionsPage } from '@/pages/InstitutionsPage'
import { LoginPage } from '@/pages/LoginPage'
import { MailDeliveriesPage } from '@/pages/MailDeliveriesPage'
import type { DeliveriesPreset } from '@/lib/mail'
import { MailNotificationsPage } from '@/pages/MailNotificationsPage'
import { API_MODE, IDLE_TIMEOUT_MINUTES, initStore, keepAlive, lockedUntil, logout, onSessionLost, refreshAll, restoreSession, type CallsPreset } from '@/api'
import type { AdminSession } from '@/mock/types'

// 示範工具只在 mock 模式載入：prod 的建置產物不含 mock 層與示範字樣
const DemoTools = import.meta.env.MODE === 'prod' ? null : lazy(() => import('@/components/demo/DemoTools'))

/** 使用中每隔多久讓後端知道還在用（後端閒置 15 分鐘會登出）。 */
const KEEP_ALIVE_MS = 5 * 60_000

export default function App() {
  const [ready, setReady] = useState(false)
  const [session, setSessionState] = useState<AdminSession | null>(null)
  // 後端說登入失效時要看「現在有沒有登入」：登入頁上的失敗（例如連錯被鎖）和自己剛登出的回應都不該再跳提示
  const sessionRef = useRef<AdminSession | null>(null)
  const entering = useRef(false)
  // 進後台失敗時換掉登入頁的 key，讓它重新掛載回到第一步：失敗時已經登出，停在原步驟（例如救援信封頁）只會一直失敗
  const [loginAttempt, setLoginAttempt] = useState(0)
  const setSession = (s: AdminSession | null) => { sessionRef.current = s; setSessionState(s) }
  const [tab, setTab] = useState<TabKey>('institutions')
  const [callsPreset, setCallsPreset] = useState<CallsPreset | undefined>()
  const [deliveriesPreset, setDeliveriesPreset] = useState<DeliveriesPreset | undefined>()
  const [playground, setPlayground] = useState(false)
  const [resetting, setResetting] = useState(false)
  const [changingPassword, setChangingPassword] = useState(false)
  const [resettingMfa, setResettingMfa] = useState(false)
  const [regeneratingRescue, setRegeneratingRescue] = useState(false)

  // 啟動：先建好 store，再還原登入狀態（重新整理頁面不用重新登入）；prod 還要把資料載進來。
  useEffect(() => {
    void (async () => {
      await initStore()
      try {
        const restored = await restoreSession()
        if (restored && API_MODE === 'prod') await refreshAll()
        setSession(restored)
      } catch {
        // 後端沒回應或資料載不進來：回到登入頁，不要整頁空白
        toast.error('無法連線到後台，請稍後再試')
      }
      setReady(true)
    })()
  }, [])

  // 後端說登入已失效（閒置逾時、被鎖定、在別處登出）：回到登入頁。
  useEffect(() => {
    return onSessionLost((code) => {
      if (!sessionRef.current) return
      setSession(null)
      setTab('institutions')
      if (code === 'ACCOUNT_LOCKED') toast.error('驗證失敗次數過多，已鎖定並登出')
      else if (code === 'SESSION_EXPIRED') toast.info(`閒置超過 ${IDLE_TIMEOUT_MINUTES} 分鐘，已自動登出`)
      else if (code === 'SESSION_IP_CHANGED') toast.info('連線的 IP 與登入時不同，已自動登出')
    })
  }, [])

  // 閒置逾時：一段時間沒有任何操作就自動登出（prod 模式由後端 session 一併控制）。
  useEffect(() => {
    if (!session) return
    let last = Date.now()
    let lastBeat = Date.now()
    const bump = () => { last = Date.now() }
    const events: (keyof WindowEventMap)[] = ['mousemove', 'mousedown', 'keydown', 'scroll', 'touchstart']
    events.forEach((e) => window.addEventListener(e, bump, { passive: true }))
    const timer = window.setInterval(() => {
      // 登入後的密碼再驗證或第二道驗證連續失敗達上限：鎖定並強制登出。
      if (lockedUntil()) {
        void logout(session, '連續驗證失敗鎖定')
        setSession(null)
        setTab('institutions')
        toast.error('驗證失敗次數過多，已鎖定並登出')
        return
      }
      if (Date.now() - last >= IDLE_TIMEOUT_MINUTES * 60_000) {
        void logout(session, '閒置逾時')
        setSession(null)
        setTab('institutions')
        toast.info(`閒置超過 ${IDLE_TIMEOUT_MINUTES} 分鐘，已自動登出`)
        return
      }
      // 使用者還在操作（只是沒有打 API，例如在看畫面）：定期告訴後端，免得被當成閒置
      if (Date.now() - lastBeat >= KEEP_ALIVE_MS && Date.now() - last < KEEP_ALIVE_MS) {
        lastBeat = Date.now()
        void keepAlive().catch(() => {})
      }
    }, 15_000)
    return () => {
      events.forEach((e) => window.removeEventListener(e, bump))
      window.clearInterval(timer)
    }
  }, [session])

  if (!ready) return <div className="min-h-dvh bg-[var(--bg-page)]" />
  if (!session) {
    // prod：登入完成之後先把資料載進來再進後台
    const enter = async (s: AdminSession) => {
      if (entering.current) return
      entering.current = true
      try {
        if (API_MODE === 'prod') await refreshAll()
        setSession(s)
      } catch {
        void logout(s)
        setLoginAttempt((n) => n + 1)
        toast.error('登入成功，但資料載入失敗，請稍後再登入一次')
      } finally {
        entering.current = false
      }
    }
    return <LoginPage key={loginAttempt} onLogin={enter} />
  }

  const changeTab = (t: TabKey) => { setCallsPreset(undefined); setDeliveriesPreset(undefined); setTab(t) }
  const viewDeliveries = (preset?: DeliveriesPreset) => { setCallsPreset(undefined); setDeliveriesPreset(preset); setTab('deliveries') }

  return (
    <>
      <Shell
        tab={tab}
        onTabChange={changeTab}
        onOpenMailDeliveries={viewDeliveries}
        session={session}
        onLogout={() => { void logout(session); setSession(null); setTab('institutions') }}
        demoMenu={import.meta.env.MODE === 'prod' ? undefined : [
          { label: '模擬客戶呼叫（示範）', onSelect: () => setPlayground(true) },
          { label: '重設示範資料', onSelect: () => setResetting(true) },
        ]}
        onChangePassword={() => setChangingPassword(true)}
        onResetMfa={() => setResettingMfa(true)}
        onRegenerateRescue={() => setRegeneratingRescue(true)}
      >
        {tab === 'institutions' && <InstitutionsPage session={session} onViewCalls={(preset) => { setCallsPreset(preset); setTab('calls') }} />}
        {tab === 'calls' && <CallLogsPage key={callsPreset ? JSON.stringify(callsPreset) : 'all'} session={session} preset={callsPreset} />}
        {tab === 'audit' && <AdminLogsPage session={session} />}
        {tab === 'mail' && <MailNotificationsPage session={session} onViewDeliveries={viewDeliveries} />}
        {tab === 'deliveries' && <MailDeliveriesPage key={deliveriesPreset ? JSON.stringify(deliveriesPreset) : 'all'} session={session} preset={deliveriesPreset} />}
      </Shell>
      {DemoTools && <Suspense fallback={null}><DemoTools playground={playground} onPlaygroundChange={setPlayground} resetting={resetting} onResettingChange={setResetting} /></Suspense>}
      <ChangePasswordDialog open={changingPassword} onOpenChange={setChangingPassword} session={session} />
      <MfaResetDialog open={resettingMfa} onOpenChange={setResettingMfa} session={session} />
      <RescueKitDialog open={regeneratingRescue} onOpenChange={setRegeneratingRescue} session={session} />
    </>
  )
}
