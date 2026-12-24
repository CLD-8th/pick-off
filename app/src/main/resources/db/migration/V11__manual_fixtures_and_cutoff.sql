ALTER TABLE leagues
  ADD origin ENUM('STATPAL','MANUAL') NOT NULL DEFAULT 'STATPAL',
  MODIFY src_league_id VARBINARY(48) NULL,
  MODIFY market_key VARBINARY(48) NULL,
  ADD CONSTRAINT ck_league_origin CHECK (
    (origin='STATPAL' AND src_league_id IS NOT NULL AND market_key IS NOT NULL) OR
    (origin='MANUAL' AND src_league_id IS NULL AND market_key IS NULL));

ALTER TABLE teams
  ADD origin ENUM('STATPAL','MANUAL') NOT NULL DEFAULT 'STATPAL',
  MODIFY src_team_id VARBINARY(48) NULL,
  ADD CONSTRAINT ck_team_origin CHECK ((origin='STATPAL') = (src_team_id IS NOT NULL));

ALTER TABLE fixtures
  ADD origin ENUM('STATPAL','MANUAL') NOT NULL DEFAULT 'STATPAL',
  ADD manual_revision INT UNSIGNED NULL,
  ADD CONSTRAINT ck_fixture_origin CHECK (
    (origin='STATPAL' AND manual_revision IS NULL) OR
    (origin='MANUAL' AND manual_revision IS NOT NULL AND manual_revision >= 1
     AND source_date IS NULL AND home_team_id IS NOT NULL AND away_team_id IS NOT NULL));

ALTER TABLE fixture_markets
  DROP CHECK fixture_markets_chk_1, DROP CHECK fixture_markets_chk_4,
  MODIFY market_key VARBINARY(48) NULL,
  ADD odds_source ENUM('STATPAL','MANUAL') NULL,
  ADD manual_odds_operator_member_id BIGINT UNSIGNED NULL,
  ADD manual_odds_command_id BINARY(16) NULL;

-- 최초 게시 전에 SUSPENDED가 될 수 있다. 출처는 실제 게시 이력으로 판별한다.
UPDATE fixture_markets SET odds_source='STATPAL' WHERE published_at_utc IS NOT NULL;

ALTER TABLE fixture_markets
  ADD CONSTRAINT ck_market_observation CHECK (
    (market_key IS NOT NULL AND ((availability='WAITING') = (odds_obs_utc IS NULL))) OR
    (market_key IS NULL AND odds_obs_utc IS NULL AND selection_rule='THREE_WAY')),
  ADD CONSTRAINT ck_market_publication CHECK (
    (published_at_utc IS NULL AND odds_source IS NULL AND quote_checked_at_utc IS NULL
     AND home_odds IS NULL AND draw_odds IS NULL AND away_odds IS NULL
     AND bookmaker_key IS NULL AND bookmaker_name IS NULL AND quoted_at_utc IS NULL
     AND manual_odds_operator_member_id IS NULL AND manual_odds_command_id IS NULL) OR
    (published_at_utc IS NOT NULL AND odds_source IS NOT NULL AND quote_checked_at_utc IS NOT NULL
     AND quote_checked_at_utc <= published_at_utc
     AND home_odds IS NOT NULL AND home_odds >= 1 AND away_odds IS NOT NULL AND away_odds >= 1
     AND ((selection_rule='THREE_WAY' AND draw_odds IS NOT NULL AND draw_odds >= 1) OR
          (selection_rule='TWO_WAY' AND draw_odds IS NULL))
     AND ((odds_source='STATPAL' AND market_key IS NOT NULL
           AND bookmaker_key IS NOT NULL AND bookmaker_name IS NOT NULL
           AND manual_odds_operator_member_id IS NULL AND manual_odds_command_id IS NULL) OR
          (odds_source='MANUAL' AND market_key IS NULL
           AND bookmaker_key IS NULL AND bookmaker_name IS NULL AND quoted_at_utc IS NULL
           AND manual_odds_operator_member_id IS NOT NULL AND manual_odds_command_id IS NOT NULL))));

ALTER TABLE fixture_tracking
  ADD CONSTRAINT ck_manual_result_review CHECK (
    detail_reason <> 'MANUAL_RESULT_UNVERIFIED' OR (detail_step='REVIEW' AND next_detail_at_utc IS NULL));

ALTER TABLE fixture_reviews
  DROP CHECK ck_review_kind_state,
  MODIFY state ENUM('OPEN','SPLIT','REPLACED','KEEP_ORIGINAL','RECHECK_REQUESTED','AUTO_CLOSED','REFUNDED','MANUAL_CLOSED') NOT NULL DEFAULT 'OPEN',
  ADD CONSTRAINT ck_review_kind_state_v11 CHECK (
    (review_kind='IDENTITY' AND state IN ('OPEN','SPLIT','REPLACED','KEEP_ORIGINAL')) OR
    (review_kind='RESULT' AND state IN ('OPEN','RECHECK_REQUESTED','AUTO_CLOSED','REFUNDED','MANUAL_CLOSED')));

CREATE TABLE manual_fixture_registry (
  sport_code VARCHAR(24) PRIMARY KEY
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO manual_fixture_registry (sport_code) VALUES ('soccer');

CREATE TABLE manual_fixture_commands (
  operator_member_id BIGINT UNSIGNED NOT NULL,
  command_id BINARY(16) NOT NULL,
  fixture_id BIGINT UNSIGNED NOT NULL,
  action ENUM('REGISTER','PUBLISH_ODDS','CHANGE_SCHEDULE','HOLD_RESULT','CONFIRM_RESULT') NOT NULL,
  canonical_request JSON NOT NULL,
  receipt JSON NOT NULL,
  recorded_at_utc DATETIME(6) NOT NULL,
  PRIMARY KEY (operator_member_id, command_id),
  KEY ix_manual_fixture_history (fixture_id, recorded_at_utc),
  FOREIGN KEY (operator_member_id) REFERENCES members(member_id),
  FOREIGN KEY (fixture_id) REFERENCES fixtures(fixture_id),
  CHECK (JSON_TYPE(canonical_request) = 'OBJECT'),
  CHECK (JSON_TYPE(receipt) = 'OBJECT')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 같은 전환 시각을 사용해 유효했던 기존 영수증을 소급해서 마감하지 않는다.
SET @cutover_utc = UTC_TIMESTAMP(6);
UPDATE fixture_markets AS m
JOIN fixtures AS f ON f.fixture_id=m.fixture_id
JOIN prediction_rounds AS q ON q.fixture_id=m.fixture_id AND q.round_no=m.round_no
JOIN fixture_tracking AS t ON t.fixture_id=m.fixture_id
LEFT JOIN fixture_results AS r ON r.fixture_id=m.fixture_id
SET m.closes_at_utc = CASE
    WHEN f.starts_at_utc - INTERVAL 5 MINUTE > @cutover_utc THEN f.starts_at_utc - INTERVAL 5 MINUTE
    ELSE LEAST(COALESCE(m.closes_at_utc, @cutover_utc), @cutover_utc)
END
WHERE f.starts_at_utc IS NOT NULL AND t.started_observed_at_utc IS NULL
  AND f.phase NOT IN ('LIVE','INTERRUPTED','FINISHED','CANCELLED') AND r.fixture_id IS NULL
  AND m.closed_at_utc IS NULL AND q.closed_at_utc IS NULL AND q.reason IS NULL;
