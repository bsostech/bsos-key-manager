package tw.bsos.hsmsigning.api;

import java.util.List;

/**
 * 客戶 API 會寫進呼叫紀錄的錯誤碼，給後台呼叫紀錄的錯誤碼下拉選單。前端不另抄一份。
 * 與 docs/openapi.yaml、程式裡丟出的錯誤碼同步：ClientErrorCodesTest 對不上就失敗。
 */
public final class ClientErrorCodes {
    private ClientErrorCodes() {}

    public static final List<String> ALL = List.of(
        "ACTIVATION_CODE_EXPIRED", "ACTIVATION_CODE_USED", "ADDRESS_NOT_FOUND", "ADDRESS_RETIRED", "CLIENT_CERT_EXPIRED", "CLIENT_CERT_MISMATCH",
        "CLIENT_CERT_REQUIRED", "CONCURRENT_OPERATION", "FORBIDDEN_IP", "HSM_UNAVAILABLE", "IDEMPOTENCY_CONFLICT", "INSTITUTION_SUSPENDED",
        "INTERNAL_ERROR", "INVALID_ACTIVATION_CODE", "INVALID_JSON", "INVALID_LOCK_SIGNATURE", "INVALID_REQUEST", "KEY_ALREADY_REVOKED", "KEY_EXPIRED",
        "KEY_NOT_ACTIVE", "KEY_NOT_FOUND", "KEY_REVOKED", "LAST_KEY_CANNOT_REVOKE", "LOCK_APPROVAL_INSUFFICIENT", "NOT_FOUND", "RATE_LIMITED",
        "SIGN_REQUEST_NOT_FOUND", "UNAUTHORIZED");
}
