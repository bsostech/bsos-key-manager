export type Hex = `0x${string}`

export type InstitutionStatus = 'active' | 'suspended'

/**
 * 後台顯示用的客戶狀態，從現有資料推、不另存欄位（見 api/shared.ts 的 institutionDisplayStatus）：
 * pending＝尚未以啟用碼換取第一把 API Key；self-suspended＝客戶透過 API 自助凍結；suspended＝管理員停用。
 */
export type InstitutionDisplayStatus = 'pending' | 'active' | 'self-suspended' | 'suspended'

/** 客戶。 */
export interface Institution {
  /** 對外識別（API 回應用）：ins_… */
  id: string
  /** 後台顯示用編號：IN-0001 */
  code: string
  name: string
  taxId: string
  contactName: string
  contactEmail: string
  contactPhone?: string
  note?: string
  status: InstitutionStatus
  createdAt: string
  updatedAt: string
  suspendedAt?: string
  suspendReason?: string
  /** admin＝管理員停用；institution＝客戶透過 API 自助凍結 */
  suspendedBy?: 'admin' | 'institution'
  /** 允許連入的來源 IP（IPv4 或 CIDR），只有管理員能設定；空陣列＝不限制。 */
  ipAllowlist: string[]
  ipAllowlistUpdatedAt?: string
  /** 客戶端憑證（mTLS）：由本服務 PKI 核發，指紋登記在此；API 閘道驗證憑證後，應用層比對指紋。 */
  clientCert?: ClientCert
  /** 聯絡 Email 改掉後，在冷卻期內仍會收到安全通知的舊信箱（過期的不列）。 */
  previousContactEmails?: PreviousContactEmail[]
  /** 部署設定的冷卻期（整數小時）：prod 由後端的客戶詳情回傳；mock 沒有這個欄位（用 CHANGE_COOLDOWN_HOURS），不存進 localStorage */
  changeCooldownHours?: number
  /** 近 7 天呼叫（含今天，台北日界；prod 由後端的客戶詳情算好；mock 沒有這個欄位，畫面由 store 的呼叫紀錄現算） */
  recentCalls?: RecentCalls
}

export interface PreviousContactEmail {
  email: string
  changedAt: string
  /** 這個時間之前，安全相關的通知信也寄給它 */
  notifyUntil: string
}

export interface RecentCalls {
  total: number
  /** HTTP 400 以上，與呼叫紀錄的「失敗」篩選相同 */
  failed: number
  lastAt?: string
  /** 統計區間的台北日期（YYYY-MM-DD），今天含前 6 天；畫面顯示與「查看 API 呼叫紀錄」預帶的篩選都用這兩個值。
   *  prod 由後端回傳，mock 開詳情時現算；都不存進 localStorage，加欄位不用升 STORAGE_KEY */
  from: string
  to: string
}

export interface ClientCert {
  /** SHA-256 指紋（大寫十六進位，不含冒號） */
  fingerprint: string
  subject?: string
  expiresAt: string
  registeredAt: string
}

/** 簽名地址：每個客戶同一時間只有一個使用中的地址；變更後舊地址保留為歷史（retired），不能再簽名。 */
export interface SigningAddress {
  id: string
  institutionId: string
  /** HSM 內的私鑰識別；每個客戶的私鑰各自獨立產生，不共用。 */
  keyId: string
  address: Hex
  publicKey: Hex
  status: 'active' | 'retired'
  createdAt: string
  retiredAt?: string
  /** 簽核鎖設定（一個簽名地址一套）；沒有設定過＝不要求 */
  signLock?: SignLock
}

/** 簽核鎖：要求時，這個簽名地址的每一筆簽名請求須有每一個已登記簽核鎖的簽名才放行。設定只在後台人工操作。 */
export interface SignLock {
  required: boolean
  /** 未移除的簽核鎖位址，依登記時間排序；要求簽核鎖時每一個都要簽 */
  keys: SignLockKey[]
  updatedAt?: string
}

export interface SignLockKey {
  id: string
  /** 簽核鎖位址（小寫）：本服務只存公開識別，不管是誰持有 */
  lockAddress: Hex
  /** 管理員填的備註，例如「經辦」「覆核」 */
  note?: string
  boundAt: string
}

/**
 * 一次性啟用碼：管理員產生後交付客戶，客戶以 POST /v1/activate 換取第一把 API Key，
 * 營運單位從頭到尾不會看到 API Key 明文。
 */
export type ActivationStatus = 'pending' | 'activated' | 'expired' | 'superseded'

export interface ActivationCode {
  id: string
  institutionId: string
  /** 遮罩顯示：ACT-7K3M-…-5BNV */
  hint: string
  hash: string
  status: ActivationStatus
  createdAt: string
  createdBy: string
  expiresAt: string
  /** 重發的啟用碼要等冷卻期過了（或客戶提早同意）才能用；沒有＝產生當下就能用。expiresAt 從這個時間起算 72 小時。 */
  usableFrom?: string
  activatedAt?: string
  activatedIp?: string
  apiKeyId?: string
}

export type ApiKeyStatus = 'active' | 'grace' | 'revoked'

/** API Key 不分權限：一把 API Key 可呼叫全部 API；同一時間最多兩把可用（使用中＋輪替後寬限中）。 */
export interface ApiKey {
  id: string
  institutionId: string
  /** 遮罩顯示：ak_live_3f9a…c2d1 */
  hint: string
  /** SHA-256(明文)；平台不保存明文 */
  hash: string
  status: ApiKeyStatus
  createdAt: string
  /** activation＝以啟用碼換取；institution＝客戶透過 API 建立或輪替 */
  createdBy: 'activation' | 'institution'
  graceUntil?: string
  revokedAt?: string
  revokedBy?: 'admin' | 'institution' | 'system'
  lastUsedAt?: string
}

export interface SignatureParts {
  r: Hex
  s: Hex
  v: number
  yParity: number
  hex: Hex
}

/** 簽名紀錄：平台只收到 32 bytes 摘要，不知道內容。 */
export interface SignRequest {
  id: string
  institutionId: string
  apiKeyId: string
  address: Hex
  hash: Hex
  reference?: string
  idempotencyKey?: string
  status: 'signed' | 'rejected'
  signature?: SignatureParts
  /** 放行這筆簽名的簽核鎖位址（小寫、排序）；沒有要求簽核鎖時為空陣列 */
  approvedBy?: Hex[]
  /** 模擬後端內部用：請求帶的 approvals（排序後串起來），判斷同一個冪等代號的內容是否相同；不對外 */
  approvalKey?: string
  errorCode?: string
  errorMessage?: string
  createdAt: string
  latencyMs: number
}

export interface CallLog {
  /** 即 X-Request-Id：req_… */
  id: string
  /** 這次呼叫寫下的簽名紀錄 sr_…（簽出或被 HSM 拒絕）；冪等重送沒有。只有 prod 由後端帶，mock 不存。 */
  signRequestId?: string
  at: string
  institutionId?: string
  apiKeyId?: string
  method: string
  path: string
  /** 路由名稱，如「POST /v1/sign」 */
  endpoint: string
  status: number
  ok: boolean
  errorCode?: string
  errorMessage?: string
  latencyMs: number
  ip: string
  reference?: string
  summary: string
  request?: unknown
  response?: unknown
}

export type AdminAction =
  | '登入' | '登入失敗' | '登出' | '變更密碼' | '建立管理員帳號' | '停用管理員帳號'
  | '新增客戶' | '編輯客戶資料' | '停用客戶' | '恢復客戶'
  | '新增簽名地址' | '變更簽名地址' | '沿用既有金鑰'
  | '登記客戶端憑證' | '更換客戶端憑證'
  | '綁定驗證器' | '重新綁定驗證器' | '產生救援信封' | '重新產生救援信封' | '以備援碼登入' | '以密碼重設碼重設密碼'
  | '產生啟用碼' | '撤銷 API Key'
  | '更新 IP 白名單' | '更新郵件通知' | '寄測試信'
  | '匯出呼叫紀錄' | '匯出操作紀錄' | '匯出通知信寄送紀錄'
  | '新增簽核鎖位址' | '移除簽核鎖位址' | '開啟簽核鎖' | '關閉簽核鎖'
  | '取消待生效的變更'

/**
 * 管理員操作紀錄：只能新增，不能修改或刪除（append-only，由資料層保證：
 * 應用程式帳號只有 INSERT 權限）。seq 為不可重排的流水號。
 */
export interface AdminLog {
  id: string
  seq: number
  at: string
  admin: string
  adminName: string
  action: AdminAction
  targetId?: string
  targetName?: string
  detail: string
  ip: string
  result: 'ok' | 'failed'
}

/** 郵件通知：每一種信件寄給誰。 */
export interface MailNotification {
  id: string
  name: string
  trigger: string
  /** 用途說明（固定） */
  description: string
  /** 主旨與內文可由管理員編輯；以 {{欄位}} 代入 */
  subject: string
  body: string
  placeholders: string[]
  enabled: boolean
  /** 安全相關的信：不能停用、一定寄給客戶技術聯絡人（後端 MailType.security()）。 */
  security?: boolean
  /** 寄給該事件相關客戶的技術聯絡人 */
  toInstitutionContact: boolean
  /** 其他指定收件人 */
  recipients: string[]
  /** 最近一次產生的時間（畫面寫「最近產生」）。 */
  lastSentAt?: string
  updatedAt?: string
  /** 最近 7 天寄送失敗的收件人數；prod 由後端算（寄信功能關閉時是 null），mock 沒有這個欄位，由寄送紀錄算。 */
  failedLast7Days?: number | null
}

/**
 * 目前生效的寄信設定（部署時由維運人員設定，後台只能看、不能改）。密碼不給前端，只看有沒有帳號。
 * certificate：system＝只信任系統內建的 CA；ca-file＝另外信任一張 CA 檔；skip-verify＝不驗證（應急）；none＝不加密，沒有憑證。
 */
export interface MailSmtpConfig {
  host: string
  port: number
  security: 'starttls' | 'tls' | 'none'
  username?: string
  from: string
  certificate: 'system' | 'ca-file' | 'skip-verify' | 'none'
  /** 最近一次寄出、最近一次失敗（時間與錯誤）。prod 由後端從寄送紀錄查；mock 不存，畫面由寄送紀錄算。 */
  lastSentAt?: string
  lastFailedAt?: string
  lastError?: string
}

/** 寄送狀態：sending 是正在寄、還沒寫回結果（後端算出來的，資料庫裡仍是 pending）。 */
export type MailDeliveryStatus = 'pending' | 'sending' | 'sent' | 'failed'

/** 內建寄送通知信的寄送紀錄：每封信的每個收件人一筆。 */
export interface MailDelivery {
  messageId: string
  /** 通知信的 id（例如 call-anomaly）與名稱 */
  type: string
  typeName: string
  institutionId?: string
  subject: string
  email: string
  status: MailDeliveryStatus
  attempts: number
  lastError?: string
  createdAt: string
  /** 還沒寄出時的下次嘗試時間 */
  nextAttemptAt?: string
  sentAt?: string
  failedAt?: string
}

/** 冷卻期內、還沒生效的變更（後端 pending_change）：換憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址。 */
export type PendingChangeKind = 'cert-replace' | 'activation-reissue' | 'sign-lock-disable' | 'sign-lock-key-remove'

export interface PendingChange {
  id: string
  institutionId: string
  kind: PendingChangeKind
  /** 變更內容（給人看的一句話） */
  summary: string
  requestedBy: string
  requestedAt: string
  /** 冷卻期結束、生效的時間 */
  effectiveAt: string
  /** 客戶提早同意時，簽核鎖要簽的文字（EIP-191） */
  approvalMessage: string
  /** 簽核鎖變更的簽名地址（其他種類沒有）。畫面用它和 targetId 標出哪一把簽核鎖位址在等移除 */
  address?: string
  /** 移除簽核鎖位址：那一把的編號；重發啟用碼：啟用碼的編號 */
  targetId?: string
  /** mock 套用時要的內容；prod 由後端保存，畫面不需要 */
  cert?: { fingerprint: string; expiresAt: string; subject?: string }
}

/** 已結束的變更怎麼結束：已生效、已取消、沒有生效。 */
export type EndedChangeStatus = 'applied' | 'cancelled' | 'failed'
/**
 * 結束的原因（後端結案時寫進 pending_change.close_reason 的代碼）。生效：冷卻期到期、客戶提早同意；取消：管理員取消、被新的啟用碼取代；
 * 沒有生效（套用時不成立的條件）：簽名地址已變更、新憑證的指紋已登記在另一家客戶、啟用碼已作廢或已使用、簽核鎖位址已移除、
 * 簽名地址要求簽核鎖時移除最後一個簽核鎖位址。
 */
export type EndedChangeReason =
  | 'cooldown-elapsed' | 'institution-approved'
  | 'admin-cancelled' | 'superseded'
  | 'address-changed' | 'cert-fingerprint-in-use' | 'activation-code-unusable' | 'lock-key-already-removed' | 'lock-key-last-required'

/** 已結束的變更（後端 pending_change 裡 status 不是 pending 的）：後台客戶詳情的「已結束的變更」。 */
export interface EndedChange {
  id: string
  institutionId: string
  kind: PendingChangeKind
  summary: string
  requestedBy: string
  requestedAt: string
  /** 原定的生效時間 */
  effectiveAt: string
  status: EndedChangeStatus
  reason: EndedChangeReason
  closedAt: string
  /** system（冷卻期到了、變更地址時結案）、institution（客戶提早同意）或取消的管理員帳號 */
  closedBy: string
  /** 結案時記下的說明（畫面用 reason 顯示原因） */
  note?: string
}

export interface AdminSession {
  username: string
  displayName: string
  loginAt: string
  ip: string
  /** 這次登入用了救援信封的哪一封；一般登入沒有這個欄位。 */
  loginMethod?: 'backup-code' | 'reset-code'
}

export interface State {
  version: 20
  seededAt: string
  institutions: Institution[]
  addresses: SigningAddress[]
  activationCodes: ActivationCode[]
  /** 只放還在等生效的；生效、取消、失敗後移到 endedChanges（經過也留在操作紀錄）。 */
  pendingChanges: PendingChange[]
  /** mock：已結束的變更（生效、取消、失敗）。prod 不放在 store，客戶詳情打開時向後端查。 */
  endedChanges: EndedChange[]
  apiKeys: ApiKey[]
  signRequests: SignRequest[]
  callLogs: CallLog[]
  adminLogs: AdminLog[]
  mailNotifications: MailNotification[]
  /** 寄信功能是否開啟（後端 CUSTODY_MAIL_SMTP_ENABLED）。 */
  mailSendingEnabled: boolean
  /** 寄信功能開啟時的設定；關閉時沒有。 */
  mailSmtp?: MailSmtpConfig
  /** mock：寄送紀錄。prod 不放在 store，「寄送紀錄」分頁依篩選向後端查。 */
  mailDeliveries: MailDelivery[]
  /** 示範用：種子客戶的 API Key 明文（正式系統不存在此欄位）。 */
  demoSecrets: Record<string, string>
}
