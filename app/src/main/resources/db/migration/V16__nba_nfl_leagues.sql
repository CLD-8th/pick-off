-- v1 routes identify a whole league. NFL stage IDs identify parts of the season.
INSERT INTO leagues (sport_code, src_league_id, name, selection_rule, result_basis, market_key, enabled)
VALUES ('basketball', 'nba', 'NBA', 'TWO_WAY', 'INCLUDING_OVERTIME', '1501', TRUE),
       ('american_football', 'nfl', 'NFL', 'TWO_WAY', 'INCLUDING_OVERTIME', '1501', TRUE);
