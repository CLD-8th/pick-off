CREATE TABLE app_operator_policy (
  singleton_id TINYINT UNSIGNED NOT NULL PRIMARY KEY,
  revision BIGINT UNSIGNED NOT NULL,
  member_ids JSON NOT NULL,
  applied_at_utc DATETIME(6) NOT NULL,
  CHECK (singleton_id = 1),
  CHECK (JSON_TYPE(member_ids) = 'ARRAY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO app_operator_policy (singleton_id,revision,member_ids,applied_at_utc)
VALUES (1,0,JSON_ARRAY(),UTC_TIMESTAMP(6));
