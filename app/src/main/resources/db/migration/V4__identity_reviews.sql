CREATE TABLE fixture_identity_reviews (
  review_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  fixture_id BIGINT UNSIGNED NOT NULL,
  state ENUM('OPEN','SPLIT','REPLACED') NOT NULL DEFAULT 'OPEN',
  evidence_version INT UNSIGNED NOT NULL DEFAULT 1,
  candidate JSON NOT NULL,
  opened_at_utc DATETIME(6) NOT NULL,
  operator_member_id BIGINT UNSIGNED NULL,
  reason VARCHAR(500) NULL,
  resolution JSON NULL,
  decided_at_utc DATETIME(6) NULL,
  open_fixture_id BIGINT UNSIGNED GENERATED ALWAYS AS
    (CASE WHEN state='OPEN' THEN fixture_id ELSE NULL END) STORED,
  UNIQUE KEY uq_open_review (open_fixture_id),
  KEY ix_review_fixture (fixture_id,review_id),
  FOREIGN KEY (fixture_id) REFERENCES fixtures(fixture_id),
  FOREIGN KEY (operator_member_id) REFERENCES members(member_id),
  CHECK (evidence_version >= 1 AND JSON_TYPE(candidate) = 'OBJECT'),
  CHECK ((state='OPEN' AND operator_member_id IS NULL AND reason IS NULL
          AND resolution IS NULL AND decided_at_utc IS NULL)
      OR (state<>'OPEN' AND operator_member_id IS NOT NULL AND reason IS NOT NULL
          AND CHAR_LENGTH(TRIM(reason)) BETWEEN 1 AND 500 AND resolution IS NOT NULL
          AND JSON_TYPE(resolution)='OBJECT' AND decided_at_utc IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
