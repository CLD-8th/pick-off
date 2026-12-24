INSERT INTO leagues (sport_code,src_league_id,name,selection_rule,result_basis,market_key,enabled)
VALUES ('soccer','3037','잉글랜드 프리미어리그(EPL)','THREE_WAY','REGULATION','1834',TRUE),
       ('soccer','3232','스페인 라리가','THREE_WAY','REGULATION','1834',TRUE),
       ('soccer','3062','독일 분데스리가','THREE_WAY','REGULATION','1834',TRUE),
       ('soccer','3102','이탈리아 세리에 A','THREE_WAY','REGULATION','1834',TRUE),
       ('soccer','3115','대한민국 K리그1','THREE_WAY','REGULATION','1834',TRUE),
       ('soccer','2838','UEFA 챔피언스리그(UCL)','THREE_WAY','REGULATION','1834',TRUE) AS seed
ON DUPLICATE KEY UPDATE name=seed.name, selection_rule=seed.selection_rule,
                        result_basis=seed.result_basis, market_key=seed.market_key, enabled=seed.enabled;
