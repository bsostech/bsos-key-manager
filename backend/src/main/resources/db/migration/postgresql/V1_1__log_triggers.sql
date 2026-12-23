set search_path to custody;

create or replace function custody_reject_change() returns trigger
language plpgsql as $$
begin
  raise exception 'table % is append-only', tg_table_name using errcode = 'restrict_violation';
end $$;

-- logged_at／created_at 一律由資料庫決定。seq 不在這裡處理：identity 已取號，
-- 再呼叫 nextval 會讓每筆跳號；指定 seq（含 OVERRIDING SYSTEM VALUE）由欄位層 INSERT 授權擋下。
create or replace function custody_force_log_columns() returns trigger
language plpgsql as $$
begin
  new.logged_at := clock_timestamp();
  return new;
end $$;

create or replace function custody_force_created_at() returns trigger
language plpgsql as $$
begin
  new.created_at := clock_timestamp();
  return new;
end $$;

-- 保存 months 個月的期限：資料庫的時鐘（交易開始的時間）取 UTC 的日期，減掉 months 個月，那一天的 UTC 00:00；
-- logged_at 早於它的列是過期的。以天為單位：月底減月份會被夾到較短月份的最後一天（3/29、3/30 減 1 個月都是 2/28），
-- 先取日期再減，期限只會往後走，不會在跨過午夜時倒退。months 是 null 時回 null（什麼都不算過期）。
create or replace function call_log_cutoff_for(months integer) returns timestamptz
language sql stable set search_path = pg_catalog, custody, pg_temp as $$
  select (date_trunc('day', now() at time zone 'UTC') - make_interval(months => $1)) at time zone 'UTC'
$$;

-- 目前的期限：生效的保存月數是所有列裡最長的（只能延長，所以也是最新的；同時新增時短的那列不會讓期限變短）。
-- 刪除的觸發器、call_log_purge()（V1_4）與系統檢查都用它。保存期限沒有任何一列時回 null。
create or replace function call_log_cutoff() returns timestamptz
language sql stable set search_path = pg_catalog, custody, pg_temp as $$
  select custody.call_log_cutoff_for(max(r.months)) from custody.call_log_retention r
$$;
revoke execute on function call_log_cutoff_for(integer), call_log_cutoff() from public;

-- 呼叫紀錄只能刪過期的列：擁有者直接下 DELETE 也一樣，保存期限內的列誰都刪不掉。
create or replace function call_log_delete_expired_only() returns trigger
language plpgsql set search_path = pg_catalog, custody, pg_temp as $$
declare
  cutoff timestamptz := custody.call_log_cutoff();
begin
  if cutoff is null or old.logged_at >= cutoff then
    raise exception 'call_log row % is within the retention period', old.seq using errcode = 'restrict_violation';
  end if;
  return old;
end $$;

-- 保存期限：只能延長。新的一列不能比目前生效的（所有列裡最長的）短；時間與帳號由資料庫填。
-- 不另外加鎖：兩個連線同時新增、短的那列沒被擋下也沒關係，生效的是最長的，期限不會因此變短。
create or replace function call_log_retention_extend_only() returns trigger
language plpgsql set search_path = pg_catalog, custody, pg_temp as $$
declare
  current_months integer;
begin
  select max(r.months) into current_months from custody.call_log_retention r;
  if new.months < current_months then
    raise exception 'call_log retention can only be extended: % months is shorter than the current % months', new.months, current_months
      using errcode = 'check_violation';
  end if;
  new.set_at := clock_timestamp();
  new.set_by := session_user;
  return new;
end $$;

create trigger trg_admin_log_append_only before update or delete on admin_log
  for each row execute function custody_reject_change();
create trigger trg_admin_log_force before insert on admin_log
  for each row execute function custody_force_log_columns();

create trigger trg_call_log_no_update before update on call_log
  for each row execute function custody_reject_change();
create trigger trg_call_log_expired_only before delete on call_log
  for each row execute function call_log_delete_expired_only();
create trigger trg_call_log_force before insert on call_log
  for each row execute function custody_force_log_columns();

create trigger trg_sign_request_append_only before update or delete on sign_request
  for each row execute function custody_reject_change();
create trigger trg_sign_request_force before insert on sign_request
  for each row execute function custody_force_created_at();

-- TRUNCATE 不經過逐列觸發器，另外用陳述式觸發器擋。擁有者仍可先停用觸發器，那一步由資料庫稽核留下紀錄。
create trigger trg_admin_log_no_truncate before truncate on admin_log
  for each statement execute function custody_reject_change();
create trigger trg_call_log_no_truncate before truncate on call_log
  for each statement execute function custody_reject_change();
create trigger trg_sign_request_no_truncate before truncate on sign_request
  for each statement execute function custody_reject_change();

-- 保存期限與清理紀錄：只能新增
create trigger trg_call_log_retention_append_only before update or delete on call_log_retention
  for each row execute function custody_reject_change();
create trigger trg_call_log_retention_extend_only before insert on call_log_retention
  for each row execute function call_log_retention_extend_only();
create trigger trg_call_log_retention_no_truncate before truncate on call_log_retention
  for each statement execute function custody_reject_change();
create trigger trg_call_log_purge_log_append_only before update or delete on call_log_purge_log
  for each row execute function custody_reject_change();
create trigger trg_call_log_purge_log_no_truncate before truncate on call_log_purge_log
  for each statement execute function custody_reject_change();

-- 每一筆簽名由哪幾把簽核鎖放行：與 sign_request 相同，只能新增
create trigger trg_sign_request_approval_append_only before update or delete on sign_request_approval
  for each row execute function custody_reject_change();
create trigger trg_sign_request_approval_no_truncate before truncate on sign_request_approval
  for each statement execute function custody_reject_change();

-- ENABLE ALWAYS：session_replication_role 設成 replica 時一般觸發器不會觸發，ALWAYS 仍會
alter table admin_log enable always trigger trg_admin_log_append_only;
alter table admin_log enable always trigger trg_admin_log_force;
alter table admin_log enable always trigger trg_admin_log_no_truncate;
alter table call_log enable always trigger trg_call_log_no_update;
alter table call_log enable always trigger trg_call_log_expired_only;
alter table call_log enable always trigger trg_call_log_force;
alter table call_log enable always trigger trg_call_log_no_truncate;
alter table sign_request enable always trigger trg_sign_request_append_only;
alter table sign_request enable always trigger trg_sign_request_force;
alter table sign_request enable always trigger trg_sign_request_no_truncate;
alter table sign_request_approval enable always trigger trg_sign_request_approval_append_only;
alter table sign_request_approval enable always trigger trg_sign_request_approval_no_truncate;
alter table call_log_retention enable always trigger trg_call_log_retention_append_only;
alter table call_log_retention enable always trigger trg_call_log_retention_extend_only;
alter table call_log_retention enable always trigger trg_call_log_retention_no_truncate;
alter table call_log_purge_log enable always trigger trg_call_log_purge_log_append_only;
alter table call_log_purge_log enable always trigger trg_call_log_purge_log_no_truncate;
