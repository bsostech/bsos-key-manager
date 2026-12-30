CREATE VIEW custody.v_api_key AS
  SELECT id, institution_id, hint, status, created_by, created_at, grace_until, revoked_at, revoked_by, last_used_at
  FROM custody.api_key;
GO
CREATE VIEW custody.v_activation_code AS
  SELECT id, institution_id, hint, status, created_by, created_at, activated_at, activated_ip, api_key_id, usable_from
  FROM custody.activation_code;
GO
