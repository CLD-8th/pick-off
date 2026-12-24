SET @league = (SELECT league_id FROM fixtures WHERE fixture_id=301);
INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,starts_at_utc,phase,schedule_obs_utc)
VALUES (303,@league,'soccer','2029/30',201,202,'2029-12-29 15:00','FINISHED','2029-12-28'),
       (304,@league,'soccer','2029/30',201,202,'2029-12-29 15:00','FINISHED','2029-12-28'),
       (305,@league,'soccer','2029/30',201,202,'2029-12-29 15:00','FINISHED','2029-12-28');
INSERT INTO fixture_markets (fixture_id,selection_rule,result_basis,market_key,closes_at_utc,closed_at_utc)
SELECT fixture_id,'THREE_WAY','REGULATION','1834',starts_at_utc,starts_at_utc FROM fixtures WHERE fixture_id BETWEEN 303 AND 305;
INSERT INTO fixture_tracking (fixture_id,detail_step,detail_reason) VALUES
  (303,'REVIEW','SCORE_CONFLICT'), (304,'REVIEW','IDENTITY'), (305,'IDLE',NULL);
INSERT INTO fixture_reviews (review_id,fixture_id,review_kind,candidate,opened_at_utc)
VALUES (701,303,'RESULT',JSON_OBJECT('score','1-0'),'2029-12-31 17:00'),
       (702,304,'IDENTITY',JSON_OBJECT('team',201),'2029-12-30 21:00');
