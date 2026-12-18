/** 郵件通知的預覽：把範本裡的 {{欄位}} 換成示範值。mock 與 prod 共用，不含預設範本（預設內容只在後端與 mock）。 */

const SAMPLE_VALUES: Record<string, string> = {
  客戶名稱: '範例股份有限公司',
  客戶編號: 'IN-0001',
  聯絡人: '王小明',
  時間: '2026-10-24 10:31:12',
  來源IP: '203.0.113.10',
  'API Key': 'ak_live_2cgv…jyt5',
  舊地址: '0x8c00acdc857a56a6a317ad15001dd4e33c658cab',
  憑證指紋: '3F:A1:C6:2E:9B:0D:7A:4F:8C:11:E5:D0:B2:A9:E7:F6:C4:D3:B2:A1:90:8F:7E:6D:5C:4B:3A:29:18:07:F6:E5',
  到期日: '2027-10-24',
  剩餘天數: '22',
  新地址: '0x347b08e8b2a1c5d9e7f6a3b2c1d0e9f8a7b6c5d4',
  操作: '撤銷 API Key',
  狀態: '停用',
  原因: '契約到期，待續約後恢復',
  期間: '2026-10-24 10:00～11:00',
  失敗率: '12%',
  錯誤統計: 'FORBIDDEN_IP 23 次、INVALID_REQUEST 4 次',
  連續失敗次數: '3',
  項目: '資料磁碟',
  等級: '警告',
  說明: '用量 83%',
  簽名地址: '0x347b08e8b2a1c5d9e7f6a3b2c1d0e9f8a7b6c5d4',
  變更內容: '新增簽核鎖位址 0x70997970c51812dc3a010c7d01b50e0d17dc79c8（覆核）',
  舊Email: 'it-ops@client.example',
  新Email: 'tech-ops@client.example',
  續收期限: '2026-10-25 10:31:12',
  變更編號: 'chg_7k3m9x2p4q8w',
  生效時間: '2026-10-25 10:31:12',
  結果: '取消',
  冷卻期: '24 小時',
}

export function renderTemplate(template: string): string {
  return template.replace(/\{\{\s*([^}]+?)\s*\}\}/g, (_, key: string) => SAMPLE_VALUES[key] ?? `{{${key}}}`)
}

/** 安全通知的一種事件：主旨前的標籤、事件摘要「事件」那一行，以及預覽用的事件各行（標籤、範例值）。 */
interface SecurityEvent { tag: string; what: string; facts: [string, string][] }

const FP_NEW = SAMPLE_VALUES['憑證指紋']
const FP_OLD = '8B:27:D4:1C:6E:F0:93:A5:4D:2B:C8:71:0E:9F:36:B4:A2:5C:E1:07:D8:6F:43:90:1A:BE:72:C5:08:F3:6D:29'
const LOCK = '0x70997970c51812dc3a010c7d01b50e0d17dc79c8'

/**
 * 與後端 mail/SecurityEvent.java、MailService 的事件摘要同步：安全通知寄出時，系統在主旨前加事件標籤、內文最前面加事件摘要，
 * 不是範本的欄位，改範本拿不掉。同一種信可能有幾種事件（例如停用、恢復都寄「客戶停用與恢復」），預覽用第一種。
 */
const SECURITY_EVENTS: Record<string, SecurityEvent[]> = {
  'activation-done': [{ tag: '啟用完成', what: '以啟用碼換取了 API Key', facts: [['來源 IP', SAMPLE_VALUES['來源IP']], ['API Key', SAMPLE_VALUES['API Key']]] }],
  'address-changed': [{ tag: '簽名地址變更', what: '簽名地址已變更，舊地址停止簽名', facts: [['舊簽名地址（已停止簽名）', SAMPLE_VALUES['舊地址']], ['新簽名地址', SAMPLE_VALUES['新地址']]] }],
  'cert-changed': [{
    tag: '憑證更換', what: '客戶端憑證已更換，API 連線只接受新憑證',
    facts: [['新憑證指紋（SHA-256）', FP_NEW], ['新憑證到期日', SAMPLE_VALUES['到期日']], ['舊憑證指紋（SHA-256，已不接受）', FP_OLD], ['生效方式', `冷卻期到期（變更編號 ${SAMPLE_VALUES['變更編號']}）`]],
  }],
  'sign-lock-changed': [{ tag: '簽核鎖變更', what: '簽核鎖設定已變更', facts: [['簽名地址', SAMPLE_VALUES['簽名地址']], ['變更內容', SAMPLE_VALUES['變更內容']], ['新增的簽核鎖位址', LOCK]] }],
  'key-revoked': [
    { tag: 'API Key 撤銷', what: 'API Key 已撤銷', facts: [['撤銷的 API Key', SAMPLE_VALUES['API Key']]] },
    { tag: '啟用碼重新產生', what: '已重新產生啟用碼，原有的 API Key 全部撤銷', facts: [] },
  ],
  'institution-status': [
    { tag: '服務停用', what: '簽名服務已停用，所有 API 呼叫都會被拒絕', facts: [['停用方式', '由本服務停用'], ['原因', SAMPLE_VALUES['原因']]] },
    { tag: '服務恢復', what: '簽名服務已恢復', facts: [] },
  ],
  'contact-email-changed': [{
    tag: '聯絡 Email 變更', what: '登記的聯絡 Email 已變更',
    facts: [['舊 Email', SAMPLE_VALUES['舊Email']], ['新 Email', SAMPLE_VALUES['新Email']], ['舊 Email 續收安全通知至', SAMPLE_VALUES['續收期限']]],
  }],
  'change-pending': [{
    tag: '待生效變更', what: '登記了一筆變更，冷卻期過後生效',
    facts: [['變更內容', '更換客戶端憑證：新憑證指紋 3FA1C62E9B0D7A4F…，到期 2027-10-24'], ['變更編號', SAMPLE_VALUES['變更編號']], ['生效時間', SAMPLE_VALUES['生效時間']],
      ['目前的憑證指紋（SHA-256）', FP_OLD], ['新憑證指紋（SHA-256）', FP_NEW], ['新憑證到期日', SAMPLE_VALUES['到期日']]],
  }],
  'change-not-applied': [
    {
      tag: '變更取消', what: '待生效的變更已取消，不會生效',
      facts: [['變更內容', '更換客戶端憑證：新憑證指紋 3FA1C62E9B0D7A4F…，到期 2027-10-24'], ['變更編號', SAMPLE_VALUES['變更編號']], ['原定生效時間', SAMPLE_VALUES['生效時間']],
        ['原因', '服務窗口取消了這筆變更'], ['目前的憑證指紋（SHA-256）', FP_OLD], ['新憑證指紋（SHA-256）', FP_NEW], ['新憑證到期日', SAMPLE_VALUES['到期日']]],
    },
    { tag: '變更未生效', what: '待生效的變更在生效時條件已不成立，沒有生效', facts: [] },
  ],
}

/** 安全通知的標籤與事件摘要（以範例值預覽）；不是安全通知時是 null。 */
export interface SecurityNotice {
  /** 這種信可能出現的標籤，含括號，例如「[服務停用]」「[服務恢復]」。 */
  tags: string[]
  /** 預覽用：主旨前面加的那一段（第一種事件的標籤加一個空白）。 */
  subjectPrefix: string
  /** 預覽用：內文最前面加的那一段（含最後的空行）。 */
  summary: string
}

export function securityNotice(id: string): SecurityNotice | null {
  const events = SECURITY_EVENTS[id]
  if (!events) return null
  const e = events[0]
  const lines = [
    '【事件摘要】以下由系統依實際發生的事件產生，與內文不一致時以這段為準。',
    `事件：${e.what}`,
    `客戶：${SAMPLE_VALUES['客戶名稱']}（客戶編號 ${SAMPLE_VALUES['客戶編號']}）`,
    `時間：${SAMPLE_VALUES['時間']}`,
    ...e.facts.map(([k, v]) => `${k}：${v}`),
    '------------------------------',
  ]
  return { tags: events.map((x) => `[${x.tag}]`), subjectPrefix: `[${e.tag}] `, summary: `${lines.join('\n')}\n\n` }
}
