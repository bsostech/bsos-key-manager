-- 呼叫紀錄的保存期限與清理（表在 V1、觸發器在 V1_1）。
set search_path to custody;

-- 初始的保存期限：24 個月。之後只能由擁有者新增一列延長（docs/database-setup.md 第 4 節）
insert into call_log_retention (months, note) values (24, 'initial');

-- 刪一批過期的呼叫紀錄：最舊的先刪，每次最多 2,000 筆；回傳這次刪了幾筆、還有沒有過期的列。
-- 後端每天呼叫（迴圈到沒有剩），以擁有者的權限執行（SECURITY DEFINER），程式帳號本身沒有 call_log 的 DELETE。
-- 期限由資料庫的時鐘算（call_log_cutoff_for），沒有參數，呼叫的人改不了要刪哪些。刪除的觸發器會再檢查一次每一列都過期。
-- 同時只跑一個：拿不到鎖（另一個清理還沒結束）就什麼都不做，回傳 0。
-- 每一批在 call_log_purge_log 留一列，資料庫日誌也記一行（raise log）。
create function call_log_purge(out deleted integer, out more boolean)
language plpgsql security definer set search_path = pg_catalog, custody, pg_temp as $$
declare
  months integer;
  cutoff timestamptz;
  min_seq bigint;
  max_seq bigint;
  min_logged_at timestamptz;
  max_logged_at timestamptz;
begin
  deleted := 0;
  more := false;
  if not pg_try_advisory_xact_lock(hashtext('custody.call_log_purge')) then
    return;
  end if;
  -- 保存月數只讀一次，期限由同一個值算出來：清理紀錄的 months 與 cutoff 一定對得上
  select max(r.months) into months from custody.call_log_retention r;
  cutoff := custody.call_log_cutoff_for(months);
  if cutoff is null then
    return;
  end if;
  with batch as (
    select c.seq from custody.call_log c where c.logged_at < cutoff order by c.logged_at, c.seq limit 2000
  ), gone as (
    delete from custody.call_log c using batch b where c.seq = b.seq returning c.seq, c.logged_at
  )
  select count(*), min(g.seq), max(g.seq), min(g.logged_at), max(g.logged_at)
    into deleted, min_seq, max_seq, min_logged_at, max_logged_at from gone g;
  insert into custody.call_log_purge_log (cutoff, months, deleted, min_seq, max_seq, min_logged_at, max_logged_at, caller)
    values (cutoff, months, deleted, min_seq, max_seq, min_logged_at, max_logged_at, session_user);
  raise log 'call_log_purge: deleted % rows (seq % to %, logged_at % to %), cutoff %, retention % months, caller %',
    deleted, min_seq, max_seq, min_logged_at, max_logged_at, cutoff, months, session_user;
  more := exists (select 1 from custody.call_log c where c.logged_at < cutoff);
end $$;

-- 函式預設開放給所有人執行：先收回，只給程式帳號（唯讀帳號不能執行）
revoke execute on function call_log_purge() from public;
grant execute on function call_log_purge() to custody_app;
