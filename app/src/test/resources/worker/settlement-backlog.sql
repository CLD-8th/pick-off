-- manual-market.sql이 등록한 경기 301의 1회차는 아직 미판정이다.
INSERT INTO members (member_id, oidc_issuer, oidc_subject, created_at_utc)
SELECT 500+n, 'fixture', CONCAT('metric-', n), '2029-12-28'
  FROM (SELECT 1 AS n UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
        UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7) m;
INSERT INTO point_wallets (member_id, balance, updated_at_utc)
SELECT member_id, 999, '2030-01-01' FROM members WHERE member_id BETWEEN 501 AND 507;
INSERT INTO prediction_rounds (fixture_id, round_no, created_at_utc, closed_at_utc, snapshot, reason, decided_at_utc)
VALUES (301, 2, '2029-12-29', '2029-12-30', JSON_OBJECT(), 'NORMAL', '2030-01-01 12:01:10'),
       (301, 3, '2029-12-29', '2029-12-30', JSON_OBJECT(), 'RESULT_TIMEOUT', '2030-01-01 12:00:30'),
       (301, 4, '2029-12-28', '2029-12-29', JSON_OBJECT(), 'NORMAL', '2029-12-30');
INSERT INTO predictions (member_id, fixture_id, round_no, selection_rule, picked_side, stake_points, placed_at_utc)
SELECT member_id, 301, 1, 'THREE_WAY', 'HOME', 1, '2029-12-29' FROM point_wallets;
INSERT INTO predictions (member_id, fixture_id, round_no, selection_rule, picked_side, stake_points, placed_at_utc)
VALUES (501, 301, 2, 'THREE_WAY', 'HOME', 1, '2029-12-29'),
       (502, 301, 2, 'THREE_WAY', 'HOME', 1, '2029-12-29'),
       (501, 301, 3, 'THREE_WAY', 'HOME', 1, '2029-12-29');
INSERT INTO predictions (member_id, fixture_id, round_no, selection_rule, picked_side, stake_points, placed_at_utc,
                         status, settled_points, settled_at_utc)
VALUES (501, 301, 4, 'THREE_WAY', 'HOME', 1, '2029-12-28', 'WON', 2, '2029-12-30'),
       (502, 301, 4, 'THREE_WAY', 'AWAY', 1, '2029-12-28', 'LOST', 0, '2029-12-30'),
       (503, 301, 3, 'THREE_WAY', 'HOME', 1, '2029-12-29', 'VOID', 1, '2030-01-01 12:00:31');
