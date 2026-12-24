WITH entry_totals AS (
    SELECT prediction_id,
           SUM(CASE WHEN entry_kind='STAKE' THEN delta_points ELSE 0 END) AS debit,
           SUM(CASE WHEN entry_kind='RETURN' THEN delta_points ELSE 0 END) AS credit
    FROM point_entries WHERE prediction_id IS NOT NULL GROUP BY prediction_id
), expected AS (
    SELECT p.prediction_id, p.stake_points, p.status, p.settled_points,
           p.placed_at_utc, q.closed_at_utc,
           CASE WHEN q.reason IS NOT NULL AND q.reason<>'NORMAL' THEN 'VOID'
                WHEN q.reason='NORMAL' AND r.decision='FINAL' THEN IF(r.winner=p.picked_side,'WON','LOST') END AS expected_status,
           CASE WHEN q.reason IS NOT NULL AND q.reason<>'NORMAL' THEN p.stake_points
                WHEN q.reason='NORMAL' AND r.decision='FINAL' AND r.winner=p.picked_side THEN
                     FLOOR(p.stake_points * CAST(JSON_UNQUOTE(JSON_EXTRACT(q.snapshot, CONCAT('$.odds.',p.picked_side))) AS DECIMAL(16,6)))
                WHEN q.reason='NORMAL' AND r.decision='FINAL' THEN 0 END AS expected_points
    FROM predictions AS p JOIN prediction_rounds AS q USING (fixture_id,round_no)
    LEFT JOIN fixture_results AS r USING (fixture_id)
)
SELECT x.prediction_id
FROM expected AS x LEFT JOIN entry_totals AS e USING (prediction_id)
WHERE COALESCE(e.debit,0) <> -x.stake_points
   OR COALESCE(e.credit,0) <> COALESCE(x.settled_points,0)
   OR (x.closed_at_utc IS NOT NULL AND x.placed_at_utc >= x.closed_at_utc)
   OR (x.status <> 'OPEN' AND (x.closed_at_utc IS NULL
       OR NOT (x.status <=> x.expected_status)
       OR NOT (x.settled_points <=> x.expected_points)));
