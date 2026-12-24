INSERT INTO leagues (league_id,sport_code,origin,name,selection_rule,result_basis)
VALUES (101,'soccer','MANUAL','수동 대회','THREE_WAY','REGULATION');
INSERT INTO teams (team_id,sport_code,origin,name,observed_at_utc) VALUES
  (201,'soccer','MANUAL','홈 팀','2029-12-28'), (202,'soccer','MANUAL','원정 팀','2029-12-28');
INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,starts_at_utc,phase,
                      schedule_obs_utc,origin,manual_revision)
VALUES (301,101,'soccer','2029/30',201,202,'2030-01-01 12:00','SCHEDULED','2029-12-28','MANUAL',1);
INSERT INTO prediction_rounds (fixture_id,round_no,created_at_utc,base_starts_at_utc,opens_at_utc)
VALUES (301,1,'2029-12-28','2030-01-01 12:00','2029-12-31 12:00');
INSERT INTO fixture_markets (fixture_id,selection_rule,result_basis,closes_at_utc)
VALUES (301,'THREE_WAY','REGULATION','2030-01-01 11:55');
INSERT INTO fixture_tracking (fixture_id) VALUES (301);
INSERT INTO members (member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES (401,'https://accounts.google.com','operator','2029-12-28');
INSERT INTO manual_fixture_commands (operator_member_id,command_id,fixture_id,action,canonical_request,receipt,recorded_at_utc)
VALUES (401,UNHEX('00000000000000000000000000000001'),301,'PUBLISH_ODDS',JSON_OBJECT('home','2.55','draw','3.20','away','2.80'),
        JSON_OBJECT('fixtureId','301','revision',2),'2030-01-01 10:00'),
       (401,UNHEX('00000000000000000000000000000002'),301,'CONFIRM_RESULT',JSON_OBJECT('home',1,'away',0),
        JSON_OBJECT('fixtureId','301','revision',3),'2030-01-01 14:00');
