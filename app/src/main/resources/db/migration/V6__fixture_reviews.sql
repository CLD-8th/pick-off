-- 승인되지 않은 기존 대진 보류를 다른 종류의 리뷰로 인수하지 않는다.
CREATE TEMPORARY TABLE v6_review_preflight (
  valid BOOLEAN NOT NULL, CONSTRAINT ck_v6_open_identity_review CHECK (valid = 1)
);
INSERT INTO v6_review_preflight
SELECT FALSE FROM fixture_identity_reviews AS v
LEFT JOIN fixture_tracking AS t USING (fixture_id)
LEFT JOIN fixture_results AS r USING (fixture_id)
WHERE v.state='OPEN'
  AND (r.fixture_id IS NOT NULL OR t.fixture_id IS NULL OR t.detail_step<>'REVIEW'
       OR NOT (t.detail_reason <=> 'IDENTITY'))
LIMIT 1;
DROP TEMPORARY TABLE v6_review_preflight;

ALTER TABLE fixture_identity_reviews
  DROP CHECK fixture_identity_reviews_chk_2;
ALTER TABLE fixture_identity_reviews
  MODIFY COLUMN state ENUM('OPEN','SPLIT','REPLACED','KEEP_ORIGINAL','RECHECK_REQUESTED','AUTO_CLOSED') NOT NULL DEFAULT 'OPEN',
  ADD COLUMN review_kind ENUM('IDENTITY','RESULT') NOT NULL DEFAULT 'IDENTITY',
  ADD CONSTRAINT ck_review_kind_state CHECK (
    (review_kind='IDENTITY' AND state IN ('OPEN','SPLIT','REPLACED','KEEP_ORIGINAL')) OR
    (review_kind='RESULT' AND state IN ('OPEN','RECHECK_REQUESTED','AUTO_CLOSED'))),
  ADD CONSTRAINT ck_review_resolution CHECK (
    (state='OPEN' AND operator_member_id IS NULL AND reason IS NULL AND resolution IS NULL AND decided_at_utc IS NULL) OR
    (state<>'OPEN' AND ((state='AUTO_CLOSED') = (operator_member_id IS NULL))
     AND reason IS NOT NULL AND CHAR_LENGTH(TRIM(reason)) BETWEEN 1 AND 500
     AND resolution IS NOT NULL AND JSON_TYPE(resolution)='OBJECT' AND decided_at_utc IS NOT NULL));
RENAME TABLE fixture_identity_reviews TO fixture_reviews;

INSERT INTO fixture_reviews (fixture_id,review_kind,candidate,opened_at_utc)
SELECT t.fixture_id, IF(t.detail_reason='IDENTITY','IDENTITY','RESULT'),
       JSON_OBJECT('reason',t.detail_reason,'evidence',t.evidence), UTC_TIMESTAMP(6)
FROM fixture_tracking AS t
LEFT JOIN fixture_results AS r ON r.fixture_id=t.fixture_id
LEFT JOIN fixture_reviews AS v ON v.open_fixture_id=t.fixture_id
WHERE t.detail_step='REVIEW' AND r.fixture_id IS NULL AND v.review_id IS NULL;

UPDATE fixture_tracking AS t
JOIN fixture_results AS r ON r.fixture_id=t.fixture_id
SET t.detail_step='IDLE', t.detail_reason=NULL, t.next_detail_at_utc=NULL
WHERE t.detail_step<>'IDLE' OR t.detail_reason IS NOT NULL OR t.next_detail_at_utc IS NOT NULL;
