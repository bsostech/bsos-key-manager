/**
 * 整份重抓與管理員操作的先後：客戶與郵件通知各用一個。
 * 整份重抓的出發序號不低於畫面的序號才套用；操作的回應一律套用，並把畫面的序號往前推。
 * 比操作早出發的重抓，讀到的可能是操作之前的資料，回來時就不套用；兩次重抓亂序回來時，只套用較晚出發的那一次。
 *
 * depart()：整份重抓出發時呼叫，回傳「回來時呼叫」的函式，畫面已經比它新就回 false，否則畫面的序號換成它的、回 true。
 * wrote()：套用操作的回應之前呼叫。
 */
export function freshness(): { depart(): () => boolean; wrote(): void } {
  let clock = 0
  let shown = 0
  return {
    depart() {
      const mine = ++clock
      return () => {
        if (mine < shown) return false
        shown = mine
        return true
      }
    },
    wrote() {
      shown = ++clock
    },
  }
}
