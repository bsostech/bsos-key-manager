/**
 * 呼叫紀錄、操作紀錄與通知信寄送紀錄的查詢、匯出。mock 在瀏覽器裡篩選、自己組 CSV；prod 交給後端（量大，不能整份載入）。
 * 篩選條件的 from、to 是台北時間的日期（YYYY-MM-DD）。
 */
import type { AdminLog, AdminSession, CallLog, MailDelivery } from '@/mock/types'
import { prodLogs } from './prod/logs'

export interface CallLogFilters { keyword: string; institutionId: string; endpoint: string; result: string; errorCode: string; from: string; to: string }
/** 從客戶詳情跳到呼叫紀錄時預帶的篩選：客戶與日期區間（台北日期 YYYY-MM-DD）。 */
export type CallsPreset = Pick<CallLogFilters, 'institutionId' | 'from' | 'to'>
export interface AdminLogFilters { keyword: string; institutionId: string; action: string; from: string; to: string }
/** 寄送紀錄的篩選：type 是通知信的 id，status 是 pending、sent、failed（sending 算在 pending）。 */
export interface MailDeliveryFilters { type: string; status: string; from: string; to: string }
/** more：符合的筆數超過後端的計數上限，total 就是上限（畫面顯示「超過 N 筆」）。 */
export interface Paged<T> { rows: T[]; total: number; more?: boolean }

export interface LogsApi {
  queryCallLogs(f: CallLogFilters, page: number, pageSize: number): Promise<Paged<CallLog>>
  /** 點開一筆時取完整內容（請求與回應本文）；列表上的資料沒有本文。 */
  loadCallLog(log: CallLog): Promise<CallLog>
  queryAdminLogs(f: AdminLogFilters, page: number, pageSize: number): Promise<Paged<AdminLog>>
  /** 呼叫紀錄的錯誤碼下拉選單：prod 由後端提供（與客戶 API 文件同步），前端不另抄一份。 */
  errorCodes(): Promise<string[]>
  /** 匯出符合條件的全部紀錄並下載；total 是目前查到的筆數（提示用）。 */
  exportCallLogs(session: AdminSession, f: CallLogFilters, total: number): Promise<void>
  exportAdminLogs(session: AdminSession, f: AdminLogFilters, total: number): Promise<void>
  /** 通知信的寄送紀錄（每個收件人一筆，新的在前）。 */
  queryMailDeliveries(f: MailDeliveryFilters, page: number, pageSize: number): Promise<Paged<MailDelivery>>
  exportMailDeliveries(session: AdminSession, f: MailDeliveryFilters, total: number): Promise<void>
}

// mock 的實作只在 mock 模式動態載入：prod 的建置產物不含模擬後端
export const logs: LogsApi = import.meta.env.MODE === 'prod' ? prodLogs : (await import('./mock-logs')).mockLogs
