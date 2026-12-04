package tw.bsos.hsmsigning.api;

/**
 * 會改變狀態的呼叫，在同一個交易裡寫呼叫紀錄：紀錄寫不進去，狀態變更一起回滾，客戶重試就好，
 * 不會出現「事情做了、客戶卻沒收到結果」。服務在交易內、提交之前呼叫 {@link #record}。
 * body 是回給客戶的內容，logged 是寫進紀錄的版本（祕密已換掉），沒有祕密時為 null。
 */
@FunctionalInterface
interface Audit {
    void record(String institutionId, String apiKeyId, String summary, Object body, Object logged);
}
