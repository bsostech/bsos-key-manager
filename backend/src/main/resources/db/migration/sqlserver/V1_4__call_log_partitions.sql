-- 呼叫紀錄的分割（分割函式、配置與表在 V1）：維護排程用的預存程序。
-- 讓一個台北月份有自己的分割（左右兩個邊界都在）；回傳這次新增幾個邊界。
CREATE PROCEDURE custody.call_log_create_partition @month date, @created int OUTPUT
AS BEGIN
  SET NOCOUNT ON;
  IF @month <> DATEFROMPARTS(YEAR(@month), MONTH(@month), 1) THROW 50011, 'month must be the first day of a month', 1;
  SET @created = 0;
  DECLARE @i int = 0, @b datetimeoffset(6);
  WHILE @i <= 1
  BEGIN
    SET @b = TODATETIMEOFFSET(CAST(DATEADD(MONTH, @i, @month) AS datetime2(6)), '+08:00');
    IF NOT EXISTS (SELECT 1 FROM sys.partition_range_values v JOIN sys.partition_functions f ON f.function_id = v.function_id
                   WHERE f.name = 'pf_call_log_month' AND CAST(v.value AS datetimeoffset(6)) = @b)
    BEGIN
      ALTER PARTITION SCHEME ps_call_log_month NEXT USED [PRIMARY];
      ALTER PARTITION FUNCTION pf_call_log_month() SPLIT RANGE (@b);
      SET @created += 1;
    END;
    SET @i += 1;
  END;
END;
GO

-- 從這個月到 @months_ahead 個月後都要有自己的分割；回傳這次新增幾個邊界。主機或 SQL Server Agent 每天的維護排程呼叫。
CREATE PROCEDURE custody.call_log_ensure_partitions @months_ahead int
AS BEGIN
  SET NOCOUNT ON;
  DECLARE @this_month date = DATEFROMPARTS(YEAR(SWITCHOFFSET(SYSDATETIMEOFFSET(), '+08:00')), MONTH(SWITCHOFFSET(SYSDATETIMEOFFSET(), '+08:00')), 1);
  DECLARE @i int = 0, @total int = 0, @n int, @m date;
  WHILE @i <= @months_ahead
  BEGIN
    SET @m = DATEADD(MONTH, @i, @this_month);
    EXEC custody.call_log_create_partition @m, @n OUTPUT;
    SET @total += @n;
    SET @i += 1;
  END;
  SELECT @total AS created;
END;
GO

-- 卸下一個已經備份的月份：筆數要與備份一致才切換出去、清掉並併掉邊界；這個月與之後的月份不能卸下。
CREATE PROCEDURE custody.call_log_drop_month @month date, @expected_rows bigint
AS BEGIN
  SET NOCOUNT ON;
  SET XACT_ABORT ON;
  IF @month <> DATEFROMPARTS(YEAR(@month), MONTH(@month), 1) THROW 50011, 'month must be the first day of a month', 1;
  DECLARE @this_month date = DATEFROMPARTS(YEAR(SWITCHOFFSET(SYSDATETIMEOFFSET(), '+08:00')), MONTH(SWITCHOFFSET(SYSDATETIMEOFFSET(), '+08:00')), 1);
  IF @month >= @this_month THROW 50012, 'cannot drop the current or a future month', 1;
  DECLARE @from datetimeoffset(6) = TODATETIMEOFFSET(CAST(@month AS datetime2(6)), '+08:00');
  DECLARE @to datetimeoffset(6) = TODATETIMEOFFSET(CAST(DATEADD(MONTH, 1, @month) AS datetime2(6)), '+08:00');
  IF NOT EXISTS (SELECT 1 FROM sys.partition_range_values v JOIN sys.partition_functions f ON f.function_id = v.function_id
                 WHERE f.name = 'pf_call_log_month' AND CAST(v.value AS datetimeoffset(6)) = @from)
     OR NOT EXISTS (SELECT 1 FROM sys.partition_range_values v JOIN sys.partition_functions f ON f.function_id = v.function_id
                    WHERE f.name = 'pf_call_log_month' AND CAST(v.value AS datetimeoffset(6)) = @to)
    THROW 50013, 'this month is not its own partition', 1;
  IF EXISTS (SELECT 1 FROM custody.call_log_switch_out) THROW 50014, 'call_log_switch_out is not empty', 1;
  BEGIN TRANSACTION;
    DECLARE @actual bigint = (SELECT COUNT_BIG(*) FROM custody.call_log WITH (TABLOCKX, HOLDLOCK) WHERE logged_at >= @from AND logged_at < @to);
    IF @actual <> @expected_rows THROW 50015, 'the partition row count does not match the archive', 1;
    DECLARE @p int = $PARTITION.pf_call_log_month(@from);
    ALTER TABLE custody.call_log SWITCH PARTITION @p TO custody.call_log_switch_out;
    TRUNCATE TABLE custody.call_log_switch_out;
    ALTER PARTITION FUNCTION pf_call_log_month() MERGE RANGE (@from);
  COMMIT;
  SELECT @actual AS dropped;
END;
GO

-- 只有擁有者能用（程式帳號與唯讀帳號沒有 EXECUTE）
DENY EXECUTE ON custody.call_log_create_partition TO custody_app, custody_readonly;
DENY EXECUTE ON custody.call_log_ensure_partitions TO custody_app, custody_readonly;
DENY EXECUTE ON custody.call_log_drop_month TO custody_app, custody_readonly;
GO
