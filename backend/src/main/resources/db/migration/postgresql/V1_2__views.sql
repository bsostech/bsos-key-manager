set search_path to custody;
create view v_api_key as
  select id, institution_id, hint, status, created_by, created_at, grace_until, revoked_at, revoked_by, last_used_at
  from api_key;
create view v_activation_code as
  select id, institution_id, hint, status, created_by, created_at, activated_at, activated_ip, api_key_id, usable_from
  from activation_code;
