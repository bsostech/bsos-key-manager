-- 呼叫紀錄的分割（表在 V1）：建立、列出、卸下月份的函式，以及這個月到四個月後的分割。
-- 分割要在觸發器函式（V1_1）建好之後才建：每個分割各掛一個擋 TRUNCATE 的觸發器。
set search_path to custody;

-- 建一個台北月份的分割（月初 00:00 到下個月月初 00:00）。TRUNCATE 觸發器不會從母表帶到分割，每個分割自己掛一個。
create function call_log_create_partition(month date) returns boolean
language plpgsql set search_path = pg_catalog, custody as $$
declare
  name text := format('call_log_%s', to_char(month, 'YYYY_MM'));
begin
  if month <> date_trunc('month', month)::date then
    raise exception 'month must be the first day of a month: %', month;
  end if;
  if to_regclass('custody.' || name) is not null then
    return false;
  end if;
  execute format('create table custody.%I partition of custody.call_log for values from (%L) to (%L)', name,
    month::timestamp at time zone 'Asia/Taipei', (month + interval '1 month')::timestamp at time zone 'Asia/Taipei');
  execute format('create trigger trg_call_log_no_truncate before truncate on custody.%I for each statement execute function custody.custody_reject_change()', name);
  execute format('alter table custody.%I enable always trigger trg_call_log_no_truncate', name);
  return true;
end $$;

-- 從這個月到 months_ahead 個月後都要有分割；回傳這次新建幾個。主機每天的維護排程呼叫。
create function call_log_ensure_partitions(months_ahead integer) returns integer
language plpgsql set search_path = pg_catalog, custody as $$
declare
  this_month date := date_trunc('month', clock_timestamp() at time zone 'Asia/Taipei')::date;
  created integer := 0;
begin
  for i in 0..months_ahead loop
    if custody.call_log_create_partition((this_month + make_interval(months => i))::date) then
      created := created + 1;
    end if;
  end loop;
  return created;
end $$;

-- 現有的分割月份（舊的在前），維護排程與系統檢查用。
create function call_log_partition_months() returns table (month date)
language sql stable set search_path = pg_catalog, custody as $$
  select to_date(substring(c.relname from 'call_log_(\d{4}_\d{2})$'), 'YYYY_MM')
  from pg_inherits i join pg_class c on c.oid = i.inhrelid
  where i.inhparent = 'custody.call_log'::regclass
  order by 1
$$;

-- 卸下一個已經備份的月份：筆數要與備份一致才卸下並刪除，這個月與之後的月份不能卸下。
-- 卸下是結構變更，不經過只能新增的觸發器；擁有者的每一句都由資料庫稽核記下（log_statement）。
create function call_log_drop_month(month date, expected_rows bigint) returns bigint
language plpgsql set search_path = pg_catalog, custody as $$
declare
  name text := format('call_log_%s', to_char(month, 'YYYY_MM'));
  actual bigint;
begin
  if month <> date_trunc('month', month)::date then
    raise exception 'month must be the first day of a month: %', month;
  end if;
  if month >= date_trunc('month', clock_timestamp() at time zone 'Asia/Taipei')::date then
    raise exception 'cannot drop the current or a future month: %', month;
  end if;
  if to_regclass('custody.' || name) is null then
    raise exception 'partition % does not exist', name;
  end if;
  execute format('lock table custody.%I in access exclusive mode', name);
  execute format('select count(*) from custody.%I', name) into actual;
  if actual <> expected_rows then
    raise exception 'partition % has % rows but the archive has %', name, actual, expected_rows;
  end if;
  execute format('alter table custody.call_log detach partition custody.%I', name);
  execute format('drop table custody.%I', name);
  return actual;
end $$;

-- 只有擁有者能用；函式預設開放給所有人執行。search_path 固定，函式裡不會被別的 schema 的同名物件換掉
revoke execute on function call_log_create_partition(date), call_log_ensure_partitions(integer), call_log_partition_months(),
  call_log_drop_month(date, bigint) from public;

select call_log_ensure_partitions(4);
