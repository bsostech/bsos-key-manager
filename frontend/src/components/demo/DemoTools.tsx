import { toast } from 'sonner'
import { ConfirmDialog } from '@/components/shared/ConfirmDialog'
import { PlaygroundDialog } from '@/components/demo/PlaygroundDialog'
import { resetDemoData } from '@/mock/admin-api'

export default function DemoTools({ playground, onPlaygroundChange, resetting, onResettingChange }: {
  playground: boolean
  onPlaygroundChange: (open: boolean) => void
  resetting: boolean
  onResettingChange: (open: boolean) => void
}) {
  return (
    <>
      <PlaygroundDialog open={playground} onOpenChange={onPlaygroundChange} />
      <ConfirmDialog
        open={resetting}
        onOpenChange={onResettingChange}
        title="重設示範資料"
        tone="danger"
        description="清除目前所有模擬資料（客戶、API Key、呼叫與操作紀錄），重新產生示範內容。只影響這台瀏覽器。"
        confirmLabel="重設"
        onConfirm={async () => { await resetDemoData(); onResettingChange(false); toast.success('已重設示範資料') }}
      />
    </>
  )
}
