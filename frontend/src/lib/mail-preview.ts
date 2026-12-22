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
