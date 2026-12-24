-- V8부터 시장·예측보다 먼저 회차를 만든다.
INSERT INTO prediction_rounds (fixture_id,round_no,base_starts_at_utc,created_at_utc,closed_at_utc,snapshot,reason,decided_at_utc)
VALUES (301,1,'2030-01-01 12:03','2029-12-28',NULL,NULL,NULL,NULL),
       (302,1,'2029-12-30 15:00','2029-12-28','2029-12-30 15:00',
        JSON_OBJECT('odds',JSON_OBJECT('HOME','2.550000','DRAW','3.200000','AWAY','2.800000'),'basis','REGULATION'),
        'NORMAL','2029-12-30 17:05');
