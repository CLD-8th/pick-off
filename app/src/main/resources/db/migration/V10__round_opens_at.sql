ALTER TABLE prediction_rounds ADD COLUMN opens_at_utc DATETIME(6) NULL;

UPDATE prediction_rounds AS q
LEFT JOIN fixture_markets AS m ON m.fixture_id=q.fixture_id AND m.round_no=q.round_no
LEFT JOIN fixtures AS f ON f.fixture_id=m.fixture_id
SET q.opens_at_utc=COALESCE(LEAST(q.base_starts_at_utc,f.starts_at_utc),
                            q.base_starts_at_utc,f.starts_at_utc) - INTERVAL 24 HOUR;

UPDATE prediction_rounds AS q
JOIN (SELECT fixture_id,round_no,MIN(placed_at_utc) AS first_pick
      FROM predictions GROUP BY fixture_id,round_no) AS p USING (fixture_id,round_no)
SET q.opens_at_utc=p.first_pick
WHERE q.opens_at_utc IS NULL OR p.first_pick<q.opens_at_utc;
