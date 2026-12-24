INSERT INTO teams (team_id,sport_code,src_team_id,name,observed_at_utc) VALUES
  (201,'soccer','team-a','Home','2029-12-28'), (202,'soccer','team-b','Away','2029-12-28');

SET @league = (SELECT league_id FROM leagues WHERE sport_code='soccer' AND src_league_id='3037');
INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,source_date,
                      starts_at_utc,phase,schedule_obs_utc,phase_obs_utc) VALUES
  (301,@league,'soccer','2029/30',201,202,'2030-01-01','2030-01-01 12:03','SCHEDULED','2029-12-28',NULL),
  (302,@league,'soccer','2029/30',202,201,'2029-12-30','2029-12-30 15:00','FINISHED','2029-12-28','2029-12-30 17:00');
INSERT INTO fixture_source_ids VALUES (301,'MAIN','a-301'), (302,'MAIN','a-302');
