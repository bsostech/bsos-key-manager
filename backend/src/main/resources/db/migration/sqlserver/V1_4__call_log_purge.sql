-- 呼叫紀錄的保存期限與清理（表在 V1、觸發器在 V1_1）。
-- 初始的保存期限：24 個月。之後只能由擁有者新增一列延長（docs/database-setup.md 第 4 節）
INSERT INTO custody.call_log_retention (months, note) VALUES (24, 'initial');
GO

-- 刪一批過期的呼叫紀錄：最舊的先刪，每次最多 2,000 筆（約 5,000 個鎖會升級成表鎖，擋住寫入）；回傳這次刪了幾筆（deleted）、
-- 還有沒有過期的列（more）。後端每天呼叫（迴圈到沒有剩）。程式帳號本身沒有 call_log 的 DELETE（V1_3 還 DENY），靠擁有權鏈刪：
-- 預存程序、表、函式都屬於 schema custody 的擁有者，同一個擁有者的物件之間不再檢查權限（DENY 也一樣），程式帳號只需要這個預存程序的 EXECUTE。
-- 不用 EXECUTE AS OWNER：那要切換成擁有者的資料庫使用者，資料庫還原到別台、使用者與登入對不上時會失敗；擁有權鏈不換身分。
-- 期限由資料庫的時鐘算（call_log_cutoff_for），沒有參數，呼叫的人改不了要刪哪些。刪除的觸發器會再檢查一次每一列都過期。
-- 同時只跑一個：拿不到鎖（另一個清理還沒結束）就什麼都不做，回傳 0。每一批在 call_log_purge_log 留一列。
-- 表上有觸發器，OUTPUT 要寫進表變數（OUTPUT INTO），不能直接回傳。呼叫的帳號用 ORIGINAL_LOGIN()（連線登入的帳號，誰在什麼情境下呼叫都一樣）。
CREATE PROCEDURE custody.call_log_purge
AS BEGIN
  SET NOCOUNT ON;
  SET XACT_ABORT ON;
  DECLARE @deleted int = 0, @more bit = 0, @lock int, @months int, @cutoff datetimeoffset(6);
  DECLARE @gone TABLE (seq bigint NOT NULL, logged_at datetimeoffset(6) NOT NULL);
  BEGIN TRANSACTION;
    EXEC @lock = sp_getapplock @Resource = 'custody.call_log_purge', @LockMode = 'Exclusive', @LockOwner = 'Transaction', @LockTimeout = 0;
    IF @lock < 0
    BEGIN
      COMMIT;
      SELECT 0 AS deleted, CAST(0 AS bit) AS more;
      RETURN;
    END;
    -- 保存月數只讀一次，期限由同一個值算出來：清理紀錄的 months 與 cutoff 一定對得上
    SELECT @months = MAX(months) FROM custody.call_log_retention;
    SET @cutoff = custody.call_log_cutoff_for(@months);
    IF @cutoff IS NULL
    BEGIN
      COMMIT;
      SELECT 0 AS deleted, CAST(0 AS bit) AS more;
      RETURN;
    END;
    WITH batch AS (
      SELECT TOP (2000) seq, logged_at FROM custody.call_log WHERE logged_at < @cutoff ORDER BY logged_at, seq
    )
    DELETE FROM batch OUTPUT deleted.seq, deleted.logged_at INTO @gone;
    SET @deleted = (SELECT COUNT(*) FROM @gone);
    INSERT INTO custody.call_log_purge_log (cutoff, months, deleted, min_seq, max_seq, min_logged_at, max_logged_at, caller)
      SELECT @cutoff, @months, @deleted, MIN(seq), MAX(seq), MIN(logged_at), MAX(logged_at), ORIGINAL_LOGIN() FROM @gone;
    IF EXISTS (SELECT 1 FROM custody.call_log WHERE logged_at < @cutoff) SET @more = 1;
  COMMIT;
  SELECT @deleted AS deleted, @more AS more;
END;
GO

-- 只給程式帳號（唯讀帳號不能執行）。物件都不要另外指定擁有者（ALTER AUTHORIZATION）：擁有者不同，擁有權鏈就斷了
GRANT EXECUTE ON custody.call_log_purge TO custody_app;
DENY EXECUTE ON custody.call_log_purge TO custody_readonly;
GO
