import { isValidIpOrCidr } from './format'

/** 多行文字（或逗號分隔）→ IP 清單；回傳去重後的合法項目與不合法項目。 */
export function parseIpList(text: string): { ips: string[]; invalid: string[] } {
  const ips: string[] = []
  const invalid: string[] = []
  for (const raw of text.split(/[\n,，、;]+/)) {
    const v = raw.trim()
    if (!v) continue
    if (!isValidIpOrCidr(v)) {
      invalid.push(v)
      continue
    }
    if (!ips.includes(v)) ips.push(v)
  }
  return { ips, invalid }
}

/** 清單不能送出的原因；可以送出回 undefined。留空表示不檢查來源 IP，不算問題。 */
export function ipListProblem({ ips, invalid }: { ips: string[]; invalid: string[] }): string | undefined {
  if (invalid.length) return `格式不正確：${invalid.join('、')}`
  if (ips.length > 20) return '最多 20 筆'
  return undefined
}
