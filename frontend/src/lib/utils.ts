import { clsx, type ClassValue } from "clsx"
import { twMerge } from "tailwind-merge"

export function cn(...inputs: ClassValue[]) {
  return twMerge(clsx(inputs))
}

/**
 * 沒指定 autoComplete 的欄位一律 off，另外加各家密碼管理工具的略過標記；密碼欄不加，再驗密碼仍可從工具手動填入。
 * 這些只是盡量：Bitwarden 不看 off，略過標記要使用者在它的設定裡開啟才理會，
 * 標籤含「Email」「帳號」這類字的欄位它仍會當成登入帳號、顯示填入選單（不會自己填）。
 */
export function autofillProps(autoComplete = "off", type?: string) {
  return autoComplete === "off" && type !== "password"
    ? { autoComplete, "data-bwignore": "true", "data-1p-ignore": "", "data-lpignore": "true" }
    : { autoComplete }
}
