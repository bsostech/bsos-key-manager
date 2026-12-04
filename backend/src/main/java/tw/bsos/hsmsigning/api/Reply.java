package tw.bsos.hsmsigning.api;

/** 一個端點的成功結果：body 是回給客戶的內容；logged 是寫進呼叫紀錄的版本（祕密已換掉），沒有祕密時為 null。 */
record Reply(Object body, String summary, Object logged) {}
