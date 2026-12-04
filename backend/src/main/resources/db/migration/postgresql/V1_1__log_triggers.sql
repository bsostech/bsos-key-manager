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

create trigger trg_admin_log_append_only before update or delete on admin_log
  for each row execute function custody_reject_change();
create trigger trg_admin_log_force before insert on admin_log
  for each row execute function custody_force_log_columns();

create trigger trg_call_log_append_only before update or delete on call_log
  for each row execute function custody_reject_change();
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

-- 每一筆簽名由哪幾把簽核鎖放行：與 sign_request 相同，只能新增
create trigger trg_sign_request_approval_append_only before update or delete on sign_request_approval
  for each row execute function custody_reject_change();
create trigger trg_sign_request_approval_no_truncate before truncate on sign_request_approval
  for each statement execute function custody_reject_change();

-- ENABLE ALWAYS：session_replication_role 設成 replica 時一般觸發器不會觸發，ALWAYS 仍會
alter table admin_log enable always trigger trg_admin_log_append_only;
alter table admin_log enable always trigger trg_admin_log_force;
alter table admin_log enable always trigger trg_admin_log_no_truncate;
alter table call_log enable always trigger trg_call_log_append_only;
alter table call_log enable always trigger trg_call_log_force;
alter table call_log enable always trigger trg_call_log_no_truncate;
alter table sign_request enable always trigger trg_sign_request_append_only;
alter table sign_request enable always trigger trg_sign_request_force;
alter table sign_request enable always trigger trg_sign_request_no_truncate;
alter table sign_request_approval enable always trigger trg_sign_request_approval_append_only;
alter table sign_request_approval enable always trigger trg_sign_request_approval_no_truncate;
