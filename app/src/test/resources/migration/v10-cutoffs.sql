-- 이 시험의 writer 시각은 2030-01-01 12:00:00 UTC다. 304의 후보 마감은 그 시각과 같다.
SET @league = (SELECT league_id FROM fixtures WHERE fixture_id=301);
INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,starts_at_utc,phase,schedule_obs_utc)
VALUES (303,@league,'soccer','2029/30',201,202,'2030-01-01 14:00','SCHEDULED','2029-12-28'),
       (304,@league,'soccer','2029/30',201,202,'2030-01-01 12:05','SCHEDULED','2029-12-28'),
       (305,@league,'soccer','2029/30',201,202,'2030-01-01 12:02','SCHEDULED','2029-12-28'),
       (306,@league,'soccer','2029/30',201,202,NULL,'POSTPONED','2029-12-28'),
       (307,@league,'soccer','2029/30',201,202,'2030-01-01 14:00','LIVE','2029-12-28'),
       (308,@league,'soccer','2029/30',201,202,'2030-01-01 14:00','SCHEDULED','2029-12-28'),
       (309,@league,'soccer','2029/30',201,202,'2030-01-01 14:00','CANCELLED','2029-12-28'),
       (310,@league,'soccer','2029/30',201,202,'2030-01-01 14:00','DELAYED','2029-12-28');
INSERT INTO prediction_rounds (fixture_id,round_no,base_starts_at_utc,created_at_utc,closed_at_utc,snapshot)
SELECT fixture_id,1,starts_at_utc,'2029-12-28',
       IF(fixture_id IN (308,309),'2030-01-01 10:00',NULL),
       IF(fixture_id IN (308,309),JSON_OBJECT('marker','sealed'),NULL)
FROM fixtures WHERE fixture_id BETWEEN 303 AND 310;
UPDATE prediction_rounds SET opens_at_utc=base_starts_at_utc - INTERVAL 24 HOUR;
UPDATE prediction_rounds SET reason='CANCELLED',decided_at_utc='2030-01-01 10:00' WHERE fixture_id=309;
INSERT INTO fixture_results (fixture_id,decision,reason,decided_at_utc,evidence)
VALUES (309,'VOID','CANCELLED','2030-01-01 10:00',JSON_OBJECT('cancelled',true));
INSERT INTO fixture_tracking (fixture_id,started_observed_at_utc)
SELECT fixture_id, IF(fixture_id IN (307,310),'2030-01-01 10:00',NULL) FROM fixtures WHERE fixture_id BETWEEN 303 AND 310;
INSERT INTO fixture_markets (fixture_id,selection_rule,result_basis,market_key,closes_at_utc,closed_at_utc,availability,odds_obs_utc)
SELECT fixture_id,'THREE_WAY','REGULATION','1834',
       CASE fixture_id WHEN 304 THEN '2030-01-01 11:57' WHEN 305 THEN NULL WHEN 306 THEN '2029-12-31 18:00' ELSE starts_at_utc END,
       IF(fixture_id IN (308,309),'2030-01-01 10:00',NULL),
       IF(fixture_id=303,'SUSPENDED','WAITING'), IF(fixture_id=303,'2030-01-01 09:00',NULL)
FROM fixtures WHERE fixture_id BETWEEN 303 AND 310;
