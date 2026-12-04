// 聯絡電話規則前後端對不對得上：`npm run check:phone`。
// 1. 前端 src/lib/institution-profile.ts 與後端 InstitutionAdminService.java 的 PHONE 是同一個正規表示式。
// 2. 前端的規則對 backend/src/test/resources/phone-examples.json 的每個例子給出預期的結果；後端測試讀同一份檔案。
// 前端沒有測試框架，這裡直接從原始碼讀出規則，不用編譯。
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const at = (path) => fileURLToPath(new URL(`../../${path}`, import.meta.url))
const ts = readFileSync(at('frontend/src/lib/institution-profile.ts'), 'utf8')
const java = readFileSync(at('backend/src/main/java/tw/bsos/hsmsigning/admin/InstitutionAdminService.java'), 'utf8')
const examples = JSON.parse(readFileSync(at('backend/src/test/resources/phone-examples.json'), 'utf8'))

const front = /export const PHONE = \/(.+)\/\n/.exec(ts)?.[1]
const back = /Pattern PHONE = Pattern\.compile\("(.+)"\);/.exec(java)?.[1].replaceAll('\\\\', '\\')
if (!front || !back) throw new Error('讀不到 PHONE：兩邊的寫法變了，這支檢查要跟著改')

const failures = []
if (front !== back) failures.push(`前後端的規則不同：\n  前端 ${front}\n  後端 ${back}`)

// 與 cleanProfile 相同：先去掉前後空白，空的不檢查
const accepts = (phone) => new RegExp(front).test(phone.trim())
for (const phone of examples.accept) if (!accepts(phone)) failures.push(`該收卻沒收：${JSON.stringify(phone)}`)
for (const phone of examples.reject) if (accepts(phone)) failures.push(`不該收卻收了：${JSON.stringify(phone)}`)

if (failures.length) {
  console.error(failures.join('\n'))
  process.exit(1)
}
console.log(`電話規則前後端相同，${examples.accept.length + examples.reject.length} 個例子都符合預期。`)
