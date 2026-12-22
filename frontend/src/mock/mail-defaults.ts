import { CERT_WARN_DAYS } from '@/lib/cert'
import type { MailNotification } from './types'

/**
 * 改版前的預設內文：瀏覽器存的內文還是這些時換成新的預設，改過的不動（與後端的 migration 相同）。
 */
export const OUTDATED_DEFAULT_BODIES: Record<string, string[]> = {
  'cert-expiring': [`貴公司（{{客戶名稱}}）登記在本服務的客戶端憑證將於 {{到期日}} 到期（剩餘 {{剩餘天數}} 天）。
憑證指紋：{{憑證指紋}}

到期後所有 API 呼叫都會被拒絕（403 CLIENT_CERT_EXPIRED）。請及早申請換發，並由服務窗口登記新憑證；登記完成後舊憑證即不再被接受。

服務窗口`],
}

/**
 * 預設的信件種類、收件人與範本；正式環境由管理員在「郵件通知管理」調整主旨、內文與收件人。
 * 內文以 {{欄位}} 代入，可用欄位列在 placeholders。
 */
export function defaultMailNotifications(): MailNotification[] {
  return [
    {
      id: 'institution-created', name: '客戶建立通知', trigger: '建立客戶後',
      description: '通知客戶技術聯絡人已完成建立，說明啟用流程；啟用碼與 API 文件另由服務窗口透過安全管道交付，不放在信中。',
      placeholders: ['客戶名稱', '客戶編號', '聯絡人'],
      subject: '【簽名服務】服務已完成建立（{{客戶名稱}}）',
      body: `{{聯絡人}} 您好：

貴公司（{{客戶名稱}}，客戶編號 {{客戶編號}}）的簽名服務已完成建立。

服務窗口將另行以安全管道交付一次性啟用碼與 API 文件，啟用碼自產生起 72 小時內有效，請在期限內依 API 文件「快速開始」以 POST /v1/activate 換取 API Key。

若對流程有任何疑問，請與服務窗口聯繫。

服務窗口`,
      enabled: true, toInstitutionContact: true, recipients: [], lastSentAt: '2026-10-20T02:00:40.000Z',
    },
    {
      id: 'activation-done', name: '啟用完成通知', trigger: '客戶以啟用碼換取第一把 API Key 時',
      description: '告知客戶技術聯絡人啟用已完成（時間、來源 IP）。若非客戶所為，可及早發現啟用碼被他人使用。',
      placeholders: ['客戶名稱', '時間', '來源IP', 'API Key'],
      subject: '【簽名服務】API Key 已啟用（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}）已於 {{時間}} 自來源 IP {{來源IP}} 以啟用碼換取 API Key（{{API Key}}）。

若此次啟用並非貴公司所為，請立即聯繫服務窗口，我們會撤銷該 API Key 並重新產生啟用碼。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: ['ops-custody@bank.example'], lastSentAt: '2026-10-20T02:31:12.000Z',
    },
    {
      id: 'address-changed', name: '簽名地址變更', trigger: '變更客戶簽名地址時',
      description: '通知客戶技術聯絡人簽名地址已更換，舊地址不能再簽名，請更新系統設定並自行處理鏈上資產。',
      placeholders: ['客戶名稱', '舊地址', '新地址', '時間'],
      subject: '【簽名服務】簽名地址已變更（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}）的簽名地址已於 {{時間}} 變更：

舊地址：{{舊地址}}（已停止簽名）
新地址：{{新地址}}

請更新貴公司系統中的簽名地址設定，並自行安排舊地址上鏈上資產的移轉。
若貴公司未曾提出此需求，請立即與服務窗口聯繫。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: ['audit@bank.example'],
    },
    {
      id: 'cert-changed', name: '客戶端憑證更換', trigger: '更換客戶的客戶端憑證時',
      description: '通知客戶技術聯絡人已登記新的客戶端憑證，舊憑證不再被接受。',
      placeholders: ['客戶名稱', '憑證指紋', '到期日', '時間'],
      subject: '【簽名服務】客戶端憑證已更換（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}）的客戶端憑證已於 {{時間}} 更換登記：

新憑證指紋（SHA-256）：{{憑證指紋}}
到期日：{{到期日}}

自即時起，API 連線（含啟用）只接受新憑證；請更新貴公司系統的憑證設定。
若貴公司未曾提出此需求，請立即與服務窗口聯繫。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: [],
    },
    {
      id: 'sign-lock-changed', name: '簽核鎖設定變更', trigger: '新增或移除簽核鎖位址、開啟或關閉簽核鎖時',
      description: '通知客戶技術聯絡人簽核鎖設定已變更，讓設定的異動有系統外的人知道；非客戶提出的變更可及早發現。',
      placeholders: ['客戶名稱', '簽名地址', '變更內容', '時間'],
      subject: '【簽名服務】簽核鎖設定變更（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}）簽名地址 {{簽名地址}} 的簽核鎖設定已於 {{時間}} 變更：

{{變更內容}}

變更後，此地址的簽名請求依新設定檢核簽核鎖簽名。
若貴公司未曾提出此需求，請立即與服務窗口聯繫。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: [],
    },
    {
      id: 'contact-email-changed', name: '聯絡 Email 變更', trigger: '變更客戶的聯絡 Email 時',
      description: '同時寄給新、舊兩個信箱：聯絡 Email 被改掉時，原本的聯絡人仍會知道。舊信箱在冷卻期內繼續收到所有安全通知。',
      placeholders: ['客戶名稱', '舊Email', '新Email', '時間', '續收期限'],
      subject: '【簽名服務】聯絡 Email 已變更（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}）登記在本服務的聯絡 Email 已於 {{時間}} 變更：

舊 Email：{{舊Email}}
新 Email：{{新Email}}

之後的通知信寄到新 Email；舊 Email 在 {{續收期限}} 前仍會收到簽名地址、憑證、API Key、簽核鎖等安全相關的通知信。
若貴公司未曾提出此需求，請立即與服務窗口聯繫。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: [],
    },
    {
      id: 'change-pending', name: '待生效變更通知', trigger: '管理員更換憑證、重新產生啟用碼、關閉簽核鎖或移除簽核鎖位址時（冷卻期過後才生效）',
      description: '這幾種變更可能讓別人拿到客戶的簽名能力，先通知客戶、冷卻期過後才生效。客戶可以用 API 提早同意；不是客戶提出的，客戶聯繫服務窗口取消。',
      placeholders: ['客戶名稱', '客戶編號', '變更內容', '變更編號', '時間', '生效時間'],
      subject: '【簽名服務】待生效的變更：{{變更內容}}（{{客戶名稱}}）',
      body: `本服務已於 {{時間}} 為貴公司（{{客戶名稱}}，客戶編號 {{客戶編號}}）登記一筆變更，將於 {{生效時間}} 生效：

{{變更內容}}
變更編號：{{變更編號}}

若為貴公司提出的需求，可以等到生效時間，或以 API 提早同意（POST /v1/pending-changes/{{變更編號}}/approve，使用目前登記的客戶端憑證；簽名地址開啟簽核鎖時另附每一個簽核鎖的簽名），同意後立即生效。
若貴公司未曾提出此需求，請立即與服務窗口聯繫，在生效前取消這筆變更。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: [],
    },
    {
      id: 'change-not-applied', name: '變更未生效通知', trigger: '待生效的變更被取消（服務窗口取消、被新的同類變更取代），或生效時條件已不成立而沒有生效時',
      description: '寄給收到「待生效變更通知」的同一批收件人：說明那筆變更不會生效與原因，客戶不用再等或提早同意；不是客戶預期的結果時可及早發現。',
      placeholders: ['客戶名稱', '客戶編號', '變更內容', '變更編號', '結果', '原因', '時間'],
      subject: '【簽名服務】變更未生效：{{變更內容}}（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}，客戶編號 {{客戶編號}}）先前通知的待生效變更已於 {{時間}} {{結果}}，不會生效：

{{變更內容}}
變更編號：{{變更編號}}
原因：{{原因}}

這筆變更不需要再同意。仍有需要時，請與服務窗口聯繫重新辦理；若對這個結果有疑問，請立即與服務窗口聯繫。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: [],
    },
    {
      id: 'cert-expiring', name: '客戶端憑證即將到期', trigger: `到期前 ${CERT_WARN_DAYS} 天、7 天與到期當日各提醒一次，直到更換憑證`,
      description: '提醒客戶技術聯絡人與服務窗口及早換發憑證；新憑證要等冷卻期才生效，憑證過期後該客戶所有 API 呼叫都會被拒絕。',
      placeholders: ['客戶名稱', '到期日', '剩餘天數', '憑證指紋', '冷卻期'],
      subject: '【簽名服務】客戶端憑證將於 {{到期日}} 到期（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}）登記在本服務的客戶端憑證將於 {{到期日}} 到期（剩餘 {{剩餘天數}} 天）。
憑證指紋：{{憑證指紋}}

到期後所有 API 呼叫都會被拒絕（403 CLIENT_CERT_EXPIRED）。請及早申請換發，並至少在到期前預留冷卻期（{{冷卻期}}）由服務窗口登記新憑證。
新憑證登記後要等冷卻期過了才生效，這段期間舊憑證照常可用；也可以用舊憑證以 API 提早同意，做法見「待生效變更通知」。
到期後才登記的話，要等冷卻期結束才能恢復呼叫。

服務窗口`,
      enabled: true, toInstitutionContact: true, recipients: ['ops-custody@bank.example'], lastSentAt: '2026-10-16T01:00:00.000Z',
    },
    {
      id: 'key-revoked', name: 'API Key 撤銷與啟用碼重新產生', trigger: '撤銷 API Key 或重新產生啟用碼時',
      description: '通知客戶技術聯絡人哪一把 API Key 已失效、需改用新 API Key 或重新啟用。',
      placeholders: ['客戶名稱', '操作', 'API Key', '時間'],
      subject: '【簽名服務】API Key 狀態變更（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}）的 API Key {{API Key}} 已於 {{時間}} 由本服務執行「{{操作}}」，該 API Key 自即時起失效。

若為重新產生啟用碼，服務窗口將另行交付新的啟用碼，請依文件流程重新換取 API Key。
若貴公司未曾提出此需求，請立即與服務窗口聯繫。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: [], lastSentAt: '2026-09-28T02:00:30.000Z',
    },
    {
      id: 'institution-status', name: '客戶停用與恢復', trigger: '停用或恢復客戶時（含客戶透過 API 自助凍結）',
      description: '通知客戶技術聯絡人服務狀態變更與原因，並副本給稽核。',
      placeholders: ['客戶名稱', '狀態', '時間', '原因'],
      subject: '【簽名服務】服務狀態變更：{{狀態}}（{{客戶名稱}}）',
      body: `貴公司（{{客戶名稱}}）的簽名服務已於 {{時間}} {{狀態}}。
原因：{{原因}}

停用期間所有 API 呼叫將被拒絕（403 INSTITUTION_SUSPENDED），API Key 與地址均予保留。
如有疑問，請與服務窗口聯繫。

服務窗口`,
      enabled: true, security: true, toInstitutionContact: true, recipients: ['audit@bank.example'], lastSentAt: '2026-10-15T08:20:30.000Z',
    },
    {
      id: 'call-anomaly', name: '呼叫異常警示', trigger: '每小時統計一次；該小時至少 15 次呼叫且伺服器錯誤（5xx）比例超過 10%，或被拒絕（401、403，例如金鑰已撤銷、憑證不符、IP 不在白名單）超過 10 次（預設，可由部署設定調整）；停用中的客戶不統計',
      description: '給維運人員的警示，附客戶名稱、期間與錯誤碼統計。',
      placeholders: ['客戶名稱', '期間', '失敗率', '錯誤統計'],
      subject: '【簽名服務】呼叫異常：{{客戶名稱}}（{{期間}}）',
      body: `客戶：{{客戶名稱}}
期間：{{期間}}
失敗率：{{失敗率}}
錯誤統計：{{錯誤統計}}

請至管理後台「客戶 API 呼叫紀錄」查看明細，必要時聯繫客戶或停用服務。`,
      enabled: true, toInstitutionContact: false, recipients: [], lastSentAt: '2026-10-21T01:00:05.000Z',
    },
    {
      id: 'hsm-health', name: 'HSM 連線異常', trigger: '連續 3 次健康檢查失敗',
      description: '給維運與值班人員的警示。',
      placeholders: ['時間', '連續失敗次數'],
      subject: '【簽名服務】HSM 連線異常（{{時間}}）',
      body: `HSM 健康檢查自 {{時間}} 起連續失敗 {{連續失敗次數}} 次，簽名服務可能中斷。
請值班人員立即確認 HSM 與連線狀態。`,
      enabled: true, toInstitutionContact: false, recipients: [],
    },
    {
      id: 'system-health', name: '系統檢查異常', trigger: '每日系統檢查有項目從正常變警告、從警告變嚴重，或超過 2 天沒有執行；同一項目同一等級只通知一次',
      description: '給維運與值班人員的警示：憑證、撤銷清單到期或磁碟、校時異常，處理不及會讓所有客戶連不上。',
      placeholders: ['項目', '等級', '說明', '時間'],
      subject: '【簽名服務】系統檢查異常：{{項目}}（{{等級}}）',
      body: `每日系統檢查於 {{時間}} 發現異常：

項目：{{項目}}
等級：{{等級}}
說明：{{說明}}

請值班人員登入管理後台確認並處理。`,
      enabled: true, toInstitutionContact: false, recipients: [],
    },
  ]
}
