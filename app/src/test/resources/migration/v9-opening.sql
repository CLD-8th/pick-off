UPDATE prediction_rounds SET base_starts_at_utc='2030-01-01 18:00' WHERE fixture_id=301;
SET @league = (SELECT league_id FROM fixtures WHERE fixture_id=301);
INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,starts_at_utc,phase,schedule_obs_utc)
VALUES (303,@league,'soccer','2029/30',201,202,'2030-01-04 15:00','SCHEDULED','2030-01-01'),
       (304,@league,'soccer','2029/30',201,202,NULL,'POSTPONED','2030-01-01'),
       (305,@league,'soccer','2029/30',201,202,NULL,'SCHEDULED','2030-01-01');
INSERT INTO prediction_rounds (fixture_id,round_no,base_starts_at_utc,created_at_utc)
SELECT fixture_id,1,starts_at_utc,'2029-12-28' FROM fixtures WHERE fixture_id BETWEEN 303 AND 305;
INSERT INTO fixture_markets (fixture_id,selection_rule,result_basis,market_key,availability,home_odds,draw_odds,away_odds,
                             bookmaker_key,bookmaker_name,quote_checked_at_utc,published_at_utc,odds_obs_utc)
SELECT fixture_id,'THREE_WAY','REGULATION','1834','OPEN',2.55,3.2,2.8,'desk','Desk',
       '2029-12-30 16:00','2029-12-30 16:01','2029-12-30 15:59' FROM fixtures WHERE fixture_id IN (303,304);
INSERT INTO fixture_markets (fixture_id,selection_rule,result_basis,market_key) VALUES (305,'THREE_WAY','REGULATION','1834');
INSERT INTO fixture_tracking (fixture_id) VALUES (303),(304),(305);
INSERT INTO predictions (prediction_id,member_id,fixture_id,selection_rule,picked_side,stake_points,placed_at_utc)
VALUES (503,402,303,'THREE_WAY','HOME',1,'2030-01-01 08:00'), (504,402,304,'THREE_WAY','AWAY',1,'2030-01-01 09:00');
INSERT INTO point_entries (member_id,prediction_id,entry_kind,delta_points,created_at_utc)
VALUES (402,503,'STAKE',-1,'2030-01-01 08:00'), (402,504,'STAKE',-1,'2030-01-01 09:00');
UPDATE point_wallets SET balance=balance-2,updated_at_utc='2030-01-01 09:00' WHERE member_id=402;

-- 같은 회차에 더 늦은 두 번째 영수증이 있어도 최초 영수증이 개시 근거다.
INSERT INTO members (member_id,oidc_issuer,oidc_subject,created_at_utc)
VALUES (403,'https://kauth.kakao.com','second-pick','2029-12-28');
INSERT INTO point_wallets (member_id,balance,updated_at_utc) VALUES (403,999,'2030-01-01 09:15');
INSERT INTO predictions (prediction_id,member_id,fixture_id,selection_rule,picked_side,stake_points,placed_at_utc)
VALUES (505,403,303,'THREE_WAY','AWAY',1,'2030-01-01 09:15');
INSERT INTO point_entries (member_id,prediction_id,entry_kind,delta_points,created_at_utc) VALUES
  (403,NULL,'SIGNUP',1000,'2029-12-28'), (403,505,'STAKE',-1,'2030-01-01 09:15');
