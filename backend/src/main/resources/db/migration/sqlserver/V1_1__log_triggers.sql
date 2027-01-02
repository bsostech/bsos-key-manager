-- 紀錄表 append-only：INSTEAD OF UPDATE, DELETE 拒絕修改。SQL Server 沒有 TRUNCATE 觸發器，擁有者帳號的 TRUNCATE 擋不住，靠資料庫稽核。
-- 時間戳一律是資料庫的時間（與 PostgreSQL 相同，送來的值不算數）：INSTEAD OF INSERT 觸發器自己寫入，時間欄位填 SYSDATETIMEOFFSET()。
-- 不用「檢查送來的時間跟資料庫差幾秒」：預設值在 INSERT 開始時就算好，外鍵檢查等鎖或資料庫變慢時，正常的寫入也會超過門檻被擋下。
-- 也不用「寫入後再 UPDATE 成資料庫時間」：每筆寫入會多一次修改，SQL Server Audit 對紀錄表 UPDATE 的稽核（docs/database-setup.md）會被正常寫入淹沒。
-- INSTEAD OF INSERT 的代價：觸發器要列出每個欄位，表加欄位時要一起改（SqlServerSchemaTest 檢查沒有漏列）；SCOPE_IDENTITY() 會回 NULL，後端不讀回自動編號；
-- 觸發器裡的錯誤（重複鍵、外鍵、鎖逾時）會讓整個交易作廢，不能像直接 INSERT 那樣接住錯誤、在同一個交易繼續。
CREATE TRIGGER custody.trg_admin_log_append_only
ON custody.admin_log INSTEAD OF UPDATE, DELETE
AS BEGIN
  THROW 50001, 'admin_log is append-only', 1;
END;
GO
CREATE TRIGGER custody.trg_admin_log_force
ON custody.admin_log INSTEAD OF INSERT
AS BEGIN
  SET NOCOUNT ON;
  INSERT INTO custody.admin_log (logged_at, admin, admin_name, action, target_id, target_name, detail, ip, result)
    SELECT SYSDATETIMEOFFSET(), admin, admin_name, action, target_id, target_name, detail, ip, result FROM inserted;
END;
GO
-- 保存 @months 個月的期限：資料庫的時鐘取 UTC 的日期，減掉 @months 個月，那一天的 UTC 00:00；logged_at 早於它的列是過期的。
-- 以天為單位：月底減月份會被夾到較短月份的最後一天（3/29、3/30 減 1 個月都是 2/28），先取日期再減，期限只會往後走。
-- 觸發器、預存程序都跟這兩個函式同一個擁有者（擁有權鏈），呼叫的帳號不用另外有它們的 EXECUTE。
-- 預存程序與刪除的觸發器各自讀一次時鐘，觸發器讀到的期限不會比預存程序早，預存程序刪的列觸發器一定放行。@months 是 NULL 時回 NULL。
CREATE FUNCTION custody.call_log_cutoff_for(@months int) RETURNS datetimeoffset(6)
AS BEGIN
  RETURN TODATETIMEOFFSET(DATEADD(MONTH, -@months, CAST(CAST(SYSUTCDATETIME() AS date) AS datetime2(6))), '+00:00');
END;
GO
-- 目前的期限：生效的保存月數是所有列裡最長的（只能延長，所以也是最新的；同時新增時短的那列不會讓期限變短）。
-- 刪除的觸發器、custody.call_log_purge（V1_4）與系統檢查都用它。保存期限沒有任何一列時回 NULL（什麼都不算過期）。
CREATE FUNCTION custody.call_log_cutoff() RETURNS datetimeoffset(6)
AS BEGIN
  RETURN custody.call_log_cutoff_for((SELECT MAX(months) FROM custody.call_log_retention));
END;
GO
-- 呼叫紀錄：修改一律拒絕；刪除只放行過期的列，擁有者直接下 DELETE 也一樣，保存期限內的列誰都刪不掉。
-- 刪除用 AFTER 觸發器檢查、有一列沒過期就整句撤銷（INSTEAD OF DELETE 要自己再刪一次）。
CREATE TRIGGER custody.trg_call_log_no_update
ON custody.call_log INSTEAD OF UPDATE
AS BEGIN
  THROW 50001, 'call_log is append-only', 1;
END;
GO
CREATE TRIGGER custody.trg_call_log_expired_only
ON custody.call_log AFTER DELETE
AS BEGIN
  SET NOCOUNT ON;
  DECLARE @cutoff datetimeoffset(6) = custody.call_log_cutoff();
  IF EXISTS (SELECT 1 FROM deleted WHERE @cutoff IS NULL OR logged_at >= @cutoff)
    THROW 50003, 'call_log rows within the retention period cannot be deleted', 1;
END;
GO
CREATE TRIGGER custody.trg_call_log_force
ON custody.call_log INSTEAD OF INSERT
AS BEGIN
  SET NOCOUNT ON;
  INSERT INTO custody.call_log (request_id, logged_at, institution_id, api_key_id, method, path, endpoint, http_status, error_code, error_message,
                                latency_ms, ip, reference, summary, request_body, response_body)
    SELECT request_id, SYSDATETIMEOFFSET(), institution_id, api_key_id, method, path, endpoint, http_status, error_code, error_message,
           latency_ms, ip, reference, summary, request_body, response_body FROM inserted;
END;
GO
CREATE TRIGGER custody.trg_sign_request_append_only
ON custody.sign_request INSTEAD OF UPDATE, DELETE
AS BEGIN
  THROW 50001, 'sign_request is append-only', 1;
END;
GO
CREATE TRIGGER custody.trg_sign_request_force
ON custody.sign_request INSTEAD OF INSERT
AS BEGIN
  SET NOCOUNT ON;
  INSERT INTO custody.sign_request (id, request_id, institution_id, api_key_id, address, digest, reference, idempotency_key, status,
                                    signature_hex, error_code, error_message, latency_ms, created_at)
    SELECT id, request_id, institution_id, api_key_id, address, digest, reference, idempotency_key, status,
           signature_hex, error_code, error_message, latency_ms, SYSDATETIMEOFFSET() FROM inserted;
END;
GO
CREATE TRIGGER custody.trg_sign_request_approval_append_only
ON custody.sign_request_approval INSTEAD OF UPDATE, DELETE
AS BEGIN
  THROW 50001, 'sign_request_approval is append-only', 1;
END;
GO
-- 保存期限：只能新增、只能延長。新的一列不能比之前任何一列短（生效的是最長的一列；同時新增、短的那列沒被擋下也不會讓期限變短）；
-- 時間與帳號一律由資料庫填（資料庫的時間、登入的帳號，送來的值不算數）
CREATE TRIGGER custody.trg_call_log_retention_append_only
ON custody.call_log_retention INSTEAD OF UPDATE, DELETE
AS BEGIN
  THROW 50001, 'call_log_retention is append-only', 1;
END;
GO
CREATE TRIGGER custody.trg_call_log_retention_extend_only
ON custody.call_log_retention INSTEAD OF INSERT
AS BEGIN
  SET NOCOUNT ON;
  -- 同一句寫入多列時也算：任何一列比這句裡或表裡最長的月數短就整句拒絕
  IF EXISTS (SELECT 1 FROM inserted
             WHERE months < (SELECT MAX(m) FROM (SELECT months FROM custody.call_log_retention UNION ALL SELECT months FROM inserted) x (m)))
    THROW 50004, 'call_log retention can only be extended', 1;
  INSERT INTO custody.call_log_retention (months, set_at, set_by, note)
    SELECT months, SYSDATETIMEOFFSET(), ORIGINAL_LOGIN(), note FROM inserted;
END;
GO
CREATE TRIGGER custody.trg_call_log_purge_log_append_only
ON custody.call_log_purge_log INSTEAD OF UPDATE, DELETE
AS BEGIN
  THROW 50001, 'call_log_purge_log is append-only', 1;
END;
GO
