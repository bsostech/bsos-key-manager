/** 機構 API 路由定義（純資料；供路由、呼叫紀錄篩選與示範呼叫共用）。 */
export type HttpMethod = 'GET' | 'POST'

export interface EndpointDef {
  id: string
  method: HttpMethod
  /** 路徑樣板，{id} 為路徑參數 */
  path: string
  /** 呼叫紀錄顯示的名稱：方法＋路徑樣板 */
  name: string
  group: '啟用' | '連線' | '簽名地址' | '簽名' | 'API Key' | '緊急' | '待生效的變更'
  description: string
  /** 不需 API Key */
  public?: boolean
  samplePath?: string
  sampleBody?: string
}

export const ENDPOINTS: EndpointDef[] = [
  { id: 'activate', method: 'POST', path: '/v1/activate', name: 'POST /v1/activate', group: '啟用', description: '以一次性啟用碼換取第一把 API Key', public: true, sampleBody: JSON.stringify({ activationCode: 'ACT-XXXX-XXXX-XXXX-XXXX', taxId: '00000000' }, null, 2) },
  { id: 'ping', method: 'GET', path: '/v1/ping', name: 'GET /v1/ping', group: '連線', description: '確認 API Key 有效、取得伺服器時間、本服務的版本與金鑰存放位置' },
  { id: 'addresses', method: 'GET', path: '/v1/addresses', name: 'GET /v1/addresses', group: '簽名地址', description: '列出客戶所有簽名地址' },
  {
    id: 'sign', method: 'POST', path: '/v1/sign', name: 'POST /v1/sign', group: '簽名', description: '對 32 bytes 摘要（digest）簽名（只收摘要，看不到原始內容）',
    sampleBody: JSON.stringify({ address: '0x…', hash: '0x…', reference: 'ORD-20261024-0001' }, null, 2),
  },
  { id: 'sign-requests', method: 'GET', path: '/v1/sign-requests', name: 'GET /v1/sign-requests', group: '簽名', description: '查詢歷史簽名紀錄', samplePath: '/v1/sign-requests?page=1&pageSize=20' },
  { id: 'sign-request', method: 'GET', path: '/v1/sign-requests/{id}', name: 'GET /v1/sign-requests/{id}', group: '簽名', description: '查詢單筆簽名結果（可重新取得簽章）', samplePath: '/v1/sign-requests/sr_…' },
  { id: 'api-keys', method: 'GET', path: '/v1/api-keys', name: 'GET /v1/api-keys', group: 'API Key', description: '列出客戶的 API Key 與狀態' },
  { id: 'api-keys-rotate', method: 'POST', path: '/v1/api-keys/rotate', name: 'POST /v1/api-keys/rotate', group: 'API Key', description: '輪替目前使用的 API Key，舊 API Key 進入寬限期', sampleBody: JSON.stringify({ graceHours: 24 }, null, 2) },
  { id: 'suspend', method: 'POST', path: '/v1/suspend', name: 'POST /v1/suspend', group: '緊急', description: '自助凍結：立即停用整戶（所有 API Key 與簽名），須經服務窗口核身後才能恢復', sampleBody: JSON.stringify({ reason: '疑似 API Key 外洩' }, null, 2) },
  { id: 'pending-changes', method: 'GET', path: '/v1/pending-changes', name: 'GET /v1/pending-changes', group: '待生效的變更', description: '列出還在冷卻期、還沒生效的變更（不需 API Key，用客戶端憑證）', public: true },
  {
    id: 'pending-changes-approve', method: 'POST', path: '/v1/pending-changes/{id}/approve', name: 'POST /v1/pending-changes/{id}/approve', group: '待生效的變更',
    description: '提早同意一筆待生效的變更，同意後立即生效（不需 API Key；開啟簽核鎖時附每一個簽核鎖的簽名）', public: true,
    samplePath: '/v1/pending-changes/chg_…/approve', sampleBody: JSON.stringify({ approvals: [] }, null, 2),
  },
  { id: 'api-keys-revoke', method: 'POST', path: '/v1/api-keys/{id}/revoke', name: 'POST /v1/api-keys/{id}/revoke', group: 'API Key', description: '立即撤銷指定 API Key', samplePath: '/v1/api-keys/key_…/revoke' },
]

export const ENDPOINT_BY_ID = Object.fromEntries(ENDPOINTS.map((e) => [e.id, e])) as Record<string, EndpointDef>
