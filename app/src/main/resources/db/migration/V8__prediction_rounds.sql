-- 회차를 복원할 근거가 빠졌으면 영구 테이블에 손대기 전에 중단한다.
CREATE TEMPORARY TABLE v8_round_preflight (
  valid BOOLEAN NOT NULL, CONSTRAINT ck_v8_round_evidence CHECK (valid = 1)
);
INSERT INTO v8_round_preflight
SELECT FALSE FROM fixtures AS f
LEFT JOIN fixture_markets AS m USING (fixture_id)
LEFT JOIN fixture_tracking AS t USING (fixture_id)
LEFT JOIN fixture_results AS r USING (fixture_id)
WHERE m.fixture_id IS NULL OR t.fixture_id IS NULL
   OR (r.fixture_id IS NOT NULL AND m.closed_at_utc IS NULL)
LIMIT 1;
DROP TEMPORARY TABLE v8_round_preflight;

CREATE TABLE prediction_rounds (
  fixture_id BIGINT UNSIGNED NOT NULL, round_no INT UNSIGNED NOT NULL,
  base_starts_at_utc DATETIME(6) NULL, created_at_utc DATETIME(6) NOT NULL,
  closed_at_utc DATETIME(6) NULL, snapshot JSON NULL,
  candidate JSON NULL, result_hold_since_utc DATETIME(6) NULL, postponed_since_utc DATETIME(6) NULL,
  reason ENUM('NORMAL','CANCELLED','REPLACED','POSTPONED_OVER_24H','POSTPONEMENT_TIMEOUT','RESULT_TIMEOUT') NULL,
  decided_at_utc DATETIME(6) NULL,
  PRIMARY KEY (fixture_id,round_no),
  KEY ix_round_result_due (reason,result_hold_since_utc,fixture_id),
  KEY ix_round_postponed_due (reason,base_starts_at_utc,fixture_id),
  FOREIGN KEY (fixture_id) REFERENCES fixtures(fixture_id),
  CHECK (round_no >= 1),
  CHECK ((closed_at_utc IS NULL) = (snapshot IS NULL)),
  CHECK (snapshot IS NULL OR JSON_TYPE(snapshot)='OBJECT'),
  CHECK (candidate IS NULL OR JSON_TYPE(candidate)='OBJECT'),
  CHECK ((reason IS NULL) = (decided_at_utc IS NULL)),
  CHECK (reason IS NULL OR closed_at_utc IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO prediction_rounds (fixture_id,round_no,base_starts_at_utc,created_at_utc,closed_at_utc,
                              snapshot,result_hold_since_utc,postponed_since_utc,reason,decided_at_utc)
SELECT f.fixture_id,1,f.starts_at_utc,UTC_TIMESTAMP(6),m.closed_at_utc,
       IF(m.closed_at_utc IS NULL,NULL,JSON_OBJECT(
          'odds',JSON_OBJECT('HOME',CAST(m.home_odds AS CHAR),'DRAW',CAST(m.draw_odds AS CHAR),'AWAY',CAST(m.away_odds AS CHAR)),
          'basis',m.result_basis,'availability',m.availability,'bookmakerId',CONVERT(m.bookmaker_key USING utf8mb4),'bookmaker',m.bookmaker_name,
          'quotedAt',m.quoted_at_utc,'quoteCheckedAt',m.quote_checked_at_utc,'publishedAt',m.published_at_utc,
          'oddsRequestedAt',m.odds_obs_utc,
          'closesAt',m.closes_at_utc,'closedAt',m.closed_at_utc,'sections',COALESCE(s.sections,JSON_OBJECT()))),
       IF(r.fixture_id IS NULL AND (f.phase='FINISHED' OR (v.review_kind='RESULT' AND f.phase NOT IN ('SCHEDULED','POSTPONED','DELAYED','LIVE'))),
          COALESCE(v.opened_at_utc,UTC_TIMESTAMP(6)),NULL),
       IF(r.fixture_id IS NULL AND f.phase='POSTPONED',COALESCE(f.phase_obs_utc,UTC_TIMESTAMP(6)),NULL),
       r.reason,r.decided_at_utc
FROM fixtures AS f JOIN fixture_markets AS m USING (fixture_id)
LEFT JOIN fixture_results AS r USING (fixture_id)
LEFT JOIN fixture_reviews AS v ON v.open_fixture_id=f.fixture_id AND v.review_kind='RESULT'
LEFT JOIN (SELECT fixture_id,JSON_OBJECTAGG(section_kind,
             JSON_OBJECT('state',display_state,'requestedAt',request_at_utc,'checkedAt',checked_at_utc,
                         'sourceAt',source_at_utc,'data',payload)) AS sections
           FROM fixture_preview_sections GROUP BY fixture_id) AS s ON s.fixture_id=f.fixture_id;

ALTER TABLE fixture_markets ADD COLUMN round_no INT UNSIGNED NOT NULL DEFAULT 1,
  ADD FOREIGN KEY (fixture_id,round_no) REFERENCES prediction_rounds(fixture_id,round_no);
ALTER TABLE predictions ADD COLUMN round_no INT UNSIGNED NOT NULL DEFAULT 1,
  ADD UNIQUE KEY uq_pick_round (member_id,fixture_id,round_no),
  ADD KEY ix_pick_round_state (fixture_id,round_no,status,prediction_id),
  ADD FOREIGN KEY (fixture_id,round_no) REFERENCES prediction_rounds(fixture_id,round_no);
ALTER TABLE predictions DROP INDEX uq_pick;
ALTER TABLE fixture_tracking ADD COLUMN started_observed_at_utc DATETIME(6) NULL;
UPDATE fixture_tracking AS t JOIN fixtures AS f USING (fixture_id)
LEFT JOIN fixture_results AS r USING (fixture_id)
SET t.started_observed_at_utc=COALESCE(f.phase_obs_utc,r.decided_at_utc,UTC_TIMESTAMP(6))
WHERE f.phase IN ('LIVE','INTERRUPTED','FINISHED') OR r.decision='FINAL';
ALTER TABLE fixture_reviews DROP CHECK ck_review_kind_state, DROP CHECK ck_review_resolution;
ALTER TABLE fixture_reviews ADD COLUMN round_no INT UNSIGNED NOT NULL DEFAULT 1,
  MODIFY state ENUM('OPEN','SPLIT','REPLACED','KEEP_ORIGINAL','RECHECK_REQUESTED','AUTO_CLOSED','REFUNDED') NOT NULL DEFAULT 'OPEN',
  ADD FOREIGN KEY (fixture_id,round_no) REFERENCES prediction_rounds(fixture_id,round_no),
  ADD CONSTRAINT ck_review_kind_state CHECK (
    (review_kind='IDENTITY' AND state IN ('OPEN','SPLIT','REPLACED','KEEP_ORIGINAL')) OR
    (review_kind='RESULT' AND state IN ('OPEN','RECHECK_REQUESTED','AUTO_CLOSED','REFUNDED'))),
  ADD CONSTRAINT ck_review_resolution CHECK (
    (state='OPEN' AND operator_member_id IS NULL AND reason IS NULL AND resolution IS NULL AND decided_at_utc IS NULL) OR
    (state<>'OPEN' AND ((state='AUTO_CLOSED') = (operator_member_id IS NULL))
     AND reason IS NOT NULL AND CHAR_LENGTH(TRIM(reason)) BETWEEN 1 AND 500
     AND resolution IS NOT NULL AND JSON_TYPE(resolution)='OBJECT' AND decided_at_utc IS NOT NULL));
