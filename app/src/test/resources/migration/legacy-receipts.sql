INSERT INTO fixture_markets (fixture_id,selection_rule,result_basis,market_key,closes_at_utc,closed_at_utc,availability,
                             home_odds,draw_odds,away_odds,bookmaker_key,bookmaker_name,
                             quote_checked_at_utc,published_at_utc,odds_obs_utc)
VALUES (301,'THREE_WAY','REGULATION','1834','2030-01-01 12:03',NULL,'OPEN',2.55,3.2,2.8,'desk','Desk',
        '2030-01-01 10:00','2030-01-01 10:00:01','2030-01-01 09:59'),
       (302,'THREE_WAY','REGULATION','1834','2029-12-30 15:00','2029-12-30 15:00','OPEN',2.55,3.2,2.8,'desk','Desk',
        '2029-12-30 12:00','2029-12-30 12:00:01','2029-12-30 11:59');
INSERT INTO fixture_tracking (fixture_id) VALUES (301),(302);
INSERT INTO fixture_preview_sections (fixture_id,section_kind,display_state,payload,request_at_utc,checked_at_utc,source_at_utc)
VALUES (302,'STANDINGS','AVAILABLE',JSON_OBJECT('rank',2),'2029-12-29 09:00','2029-12-29 09:01','2029-12-29 08:00');
INSERT INTO fixture_results (fixture_id,decision,reason,winner,score_home,score_away,decided_at_utc,evidence)
VALUES (302,'FINAL','NORMAL','HOME',2,1,'2029-12-30 17:05',JSON_OBJECT('period','FT'));

INSERT INTO members (member_id,oidc_issuer,oidc_subject,nickname,created_at_utc) VALUES
  (401,'https://accounts.google.com','subject-1','미정산 회원','2029-12-28'),
  (402,'https://kauth.kakao.com','subject-1','정산 회원','2029-12-28');
INSERT INTO point_wallets (member_id,balance,updated_at_utc) VALUES
  (401,899,'2030-01-01 11:59'), (402,1156,'2029-12-30 17:06');
INSERT INTO predictions (prediction_id,member_id,fixture_id,selection_rule,picked_side,stake_points,status,
                         settled_points,placed_at_utc,settled_at_utc)
VALUES (501,401,301,'THREE_WAY','HOME',101,'OPEN',NULL,'2030-01-01 11:59',NULL),
       (502,402,302,'THREE_WAY','HOME',101,'WON',257,'2029-12-30 14:00','2029-12-30 17:06');
INSERT INTO point_entries (entry_id,member_id,prediction_id,entry_kind,delta_points,created_at_utc) VALUES
  (601,401,NULL,'SIGNUP',1000,'2029-12-28'), (602,401,501,'STAKE',-101,'2030-01-01 11:59'),
  (603,402,NULL,'SIGNUP',1000,'2029-12-28'), (604,402,502,'STAKE',-101,'2029-12-30 14:00'),
  (605,402,502,'RETURN',257,'2029-12-30 17:06');
