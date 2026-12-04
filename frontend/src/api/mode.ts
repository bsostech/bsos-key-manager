/**
 * 資料來源：mock＝瀏覽器裡的模擬後端（預設，不需要後端）；prod＝呼叫真的後台 API。
 * 由 Vite 的 mode 決定（npm run dev:mock／dev:prod、build／build:demo），建置時固定，不能在畫面上切換。
 */
export type ApiMode = 'mock' | 'prod'

export const API_MODE: ApiMode = import.meta.env.MODE === 'prod' ? 'prod' : 'mock'
