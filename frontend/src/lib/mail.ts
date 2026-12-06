/** 寄信功能未開啟時，頁面與彈窗共用的說明（文案從操作者的角度寫：信不會寄出、找誰開）。 */
export const MAIL_SENDING_OFF = '寄信功能未開啟，通知信不會寄出。要開啟請洽維運人員。'
export const MAIL_SENDING_OFF_DETAIL = '寄信功能未開啟，通知信不會寄出。要開啟請洽維運人員在部署設定加上寄信設定（見部署文件「寄出通知信」）。'

/** 從別處跳到「通知信寄送紀錄」時預帶的篩選：信件種類與狀態。 */
export interface DeliveriesPreset { type?: string; status?: 'pending' | 'sent' | 'failed' }
