CREATE TABLE leagues (
    league_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    sport_code VARCHAR(24) NOT NULL,
    src_league_id VARBINARY(48) NOT NULL,
    name VARCHAR(160) NOT NULL,
    selection_rule ENUM('THREE_WAY','TWO_WAY') NOT NULL,
    result_basis VARCHAR(40) NOT NULL,
    market_key VARBINARY(48) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    PRIMARY KEY (league_id),
    UNIQUE KEY uq_league_source (sport_code, src_league_id),
    UNIQUE KEY uq_league_sport (league_id, sport_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE teams (
    team_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    sport_code VARCHAR(24) NOT NULL,
    src_team_id VARBINARY(48) NOT NULL,
    name VARCHAR(200) NOT NULL,
    observed_at_utc DATETIME(6) NOT NULL,
    PRIMARY KEY (team_id),
    UNIQUE KEY uq_team_source (sport_code, src_team_id),
    UNIQUE KEY uq_team_sport (team_id, sport_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE fixtures (
    fixture_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    league_id BIGINT UNSIGNED NOT NULL,
    sport_code VARCHAR(24) NOT NULL,
    season_key VARCHAR(32) NOT NULL,
    stage_key VARBINARY(48) NULL,
    stage_name VARCHAR(160) NULL,
    home_team_id BIGINT UNSIGNED NULL,
    away_team_id BIGINT UNSIGNED NULL,
    source_date DATE NULL,
    starts_at_utc DATETIME(6) NULL,
    phase ENUM('SCHEDULED','LIVE','DELAYED','INTERRUPTED','POSTPONED','FINISHED','CANCELLED','UNKNOWN') NOT NULL,
    source_status VARCHAR(64) NULL,
    schedule_obs_utc DATETIME(6) NOT NULL,
    phase_obs_utc DATETIME(6) NULL,
    PRIMARY KEY (fixture_id),
    KEY ix_fixture_calendar (league_id, starts_at_utc, fixture_id),
    KEY ix_fixture_watch (phase, starts_at_utc, fixture_id),
    KEY ix_fixture_pair (home_team_id, away_team_id, starts_at_utc, fixture_id),
    FOREIGN KEY (league_id, sport_code) REFERENCES leagues (league_id, sport_code),
    FOREIGN KEY (home_team_id, sport_code) REFERENCES teams (team_id, sport_code),
    FOREIGN KEY (away_team_id, sport_code) REFERENCES teams (team_id, sport_code),
    CHECK (home_team_id <> away_team_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE fixture_source_ids (
    fixture_id BIGINT UNSIGNED NOT NULL,
    id_kind ENUM('MAIN','FALLBACK_1','FALLBACK_2','FALLBACK_3') NOT NULL,
    source_value VARBINARY(64) NOT NULL,
    PRIMARY KEY (fixture_id, id_kind, source_value),
    KEY ix_source_candidates (id_kind, source_value, fixture_id),
    FOREIGN KEY (fixture_id) REFERENCES fixtures (fixture_id),
    CHECK (OCTET_LENGTH(source_value) > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE fixture_markets (
    fixture_id BIGINT UNSIGNED NOT NULL,
    selection_rule ENUM('THREE_WAY','TWO_WAY') NOT NULL,
    result_basis VARCHAR(40) NOT NULL,
    market_key VARBINARY(48) NOT NULL,
    closes_at_utc DATETIME(6) NULL,
    closed_at_utc DATETIME(6) NULL,
    availability ENUM('WAITING','OPEN','SUSPENDED') NOT NULL DEFAULT 'WAITING',
    home_odds DECIMAL(16,6) NULL,
    draw_odds DECIMAL(16,6) NULL,
    away_odds DECIMAL(16,6) NULL,
    bookmaker_key VARBINARY(48) NULL,
    bookmaker_name VARCHAR(100) NULL,
    quoted_at_utc DATETIME(6) NULL,
    quote_checked_at_utc DATETIME(6) NULL,
    published_at_utc DATETIME(6) NULL,
    odds_obs_utc DATETIME(6) NULL,
    PRIMARY KEY (fixture_id),
    UNIQUE KEY uq_market_rule (fixture_id, selection_rule),
    KEY ix_market_due (closed_at_utc, closes_at_utc, fixture_id),
    FOREIGN KEY (fixture_id) REFERENCES fixtures (fixture_id),
    CHECK ((published_at_utc IS NULL AND quote_checked_at_utc IS NULL AND home_odds IS NULL AND draw_odds IS NULL AND away_odds IS NULL AND bookmaker_key IS NULL AND bookmaker_name IS NULL AND quoted_at_utc IS NULL)
        OR (published_at_utc IS NOT NULL AND quote_checked_at_utc IS NOT NULL AND quote_checked_at_utc <= published_at_utc AND home_odds IS NOT NULL AND home_odds >= 1 AND away_odds IS NOT NULL AND away_odds >= 1 AND bookmaker_key IS NOT NULL AND bookmaker_name IS NOT NULL
            AND ((selection_rule = 'THREE_WAY' AND draw_odds IS NOT NULL AND draw_odds >= 1) OR (selection_rule = 'TWO_WAY' AND draw_odds IS NULL)))),
    CHECK (availability <> 'OPEN' OR published_at_utc IS NOT NULL),
    CHECK (availability <> 'WAITING' OR published_at_utc IS NULL),
    CHECK ((availability = 'WAITING') = (odds_obs_utc IS NULL)),
    CHECK (published_at_utc IS NULL OR closed_at_utc IS NULL OR published_at_utc < closed_at_utc)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE fixture_preview_sections (
    fixture_id BIGINT UNSIGNED NOT NULL,
    section_kind ENUM('STANDINGS','H2H','LINEUPS') NOT NULL,
    display_state ENUM('AVAILABLE','PROJECTED','CONFIRMED','UNAVAILABLE') NOT NULL,
    payload JSON NULL,
    request_at_utc DATETIME(6) NOT NULL,
    checked_at_utc DATETIME(6) NOT NULL,
    source_at_utc DATETIME(6) NULL,
    PRIMARY KEY (fixture_id, section_kind),
    FOREIGN KEY (fixture_id) REFERENCES fixture_markets (fixture_id),
    CHECK ((display_state = 'UNAVAILABLE') = (payload IS NULL)),
    CHECK (payload IS NULL OR JSON_TYPE(payload) = 'OBJECT'),
    CHECK (request_at_utc <= checked_at_utc),
    CHECK ((section_kind = 'LINEUPS' AND display_state IN ('PROJECTED','CONFIRMED','UNAVAILABLE'))
        OR (section_kind <> 'LINEUPS' AND display_state IN ('AVAILABLE','UNAVAILABLE')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE fixture_tracking (
    fixture_id BIGINT UNSIGNED NOT NULL,
    live_home SMALLINT UNSIGNED NULL,
    live_away SMALLINT UNSIGNED NULL,
    feed_at_utc DATETIME(6) NULL,
    fresh_feed_at_utc DATETIME(6) NULL,
    feed_signature BINARY(32) NULL,
    seen_at_utc DATETIME(6) NULL,
    missing_since_utc DATETIME(6) NULL,
    detail_step ENUM('IDLE','DUE','WAIT_HOUR','DUE_RECHECK','REVIEW') NOT NULL DEFAULT 'IDLE',
    detail_reason VARCHAR(48) NULL,
    next_detail_at_utc DATETIME(6) NULL,
    detail_obs_utc DATETIME(6) NULL,
    evidence JSON NULL,
    PRIMARY KEY (fixture_id),
    KEY ix_tracking_due (detail_step, next_detail_at_utc, fixture_id),
    FOREIGN KEY (fixture_id) REFERENCES fixtures (fixture_id),
    CHECK ((detail_step IN ('DUE','WAIT_HOUR','DUE_RECHECK')) = (next_detail_at_utc IS NOT NULL)),
    CHECK (detail_step = 'IDLE' OR detail_reason IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE fixture_results (
    fixture_id BIGINT UNSIGNED NOT NULL,
    decision ENUM('FINAL','VOID') NOT NULL,
    reason ENUM('NORMAL','CANCELLED','REPLACED') NOT NULL,
    winner ENUM('HOME','DRAW','AWAY') NULL,
    score_home SMALLINT UNSIGNED NULL,
    score_away SMALLINT UNSIGNED NULL,
    decided_at_utc DATETIME(6) NOT NULL,
    operator_ref VARCHAR(128) NULL,
    evidence JSON NOT NULL,
    PRIMARY KEY (fixture_id),
    FOREIGN KEY (fixture_id) REFERENCES fixtures (fixture_id),
    CHECK ((decision='FINAL' AND reason='NORMAL' AND winner IS NOT NULL AND score_home IS NOT NULL AND score_away IS NOT NULL
            AND winner=CASE WHEN score_home>score_away THEN 'HOME' WHEN score_home<score_away THEN 'AWAY' ELSE 'DRAW' END)
        OR (decision='VOID' AND reason IN ('CANCELLED','REPLACED') AND winner IS NULL AND score_home IS NULL AND score_away IS NULL)),
    CHECK (reason <> 'REPLACED' OR (operator_ref IS NOT NULL AND CHAR_LENGTH(TRIM(operator_ref)) > 0)),
    CHECK (JSON_TYPE(evidence) = 'OBJECT')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE members (
    member_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    oidc_issuer VARBINARY(512) NOT NULL,
    oidc_subject VARBINARY(255) NOT NULL,
    nickname VARCHAR(40) NULL,
    created_at_utc DATETIME(6) NOT NULL,
    PRIMARY KEY (member_id),
    UNIQUE KEY uq_member_identity (oidc_issuer, oidc_subject),
    CHECK (OCTET_LENGTH(oidc_issuer)>0 AND OCTET_LENGTH(oidc_subject)>0),
    CHECK (nickname IS NULL OR CHAR_LENGTH(TRIM(nickname))>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE point_wallets (
    member_id BIGINT UNSIGNED NOT NULL,
    balance BIGINT NOT NULL,
    updated_at_utc DATETIME(6) NOT NULL,
    PRIMARY KEY (member_id),
    KEY ix_wallet_rank (balance DESC, member_id ASC),
    FOREIGN KEY (member_id) REFERENCES members (member_id),
    CHECK (balance >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE predictions (
    prediction_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    member_id BIGINT UNSIGNED NOT NULL,
    fixture_id BIGINT UNSIGNED NOT NULL,
    selection_rule ENUM('THREE_WAY','TWO_WAY') NOT NULL,
    picked_side ENUM('HOME','DRAW','AWAY') NOT NULL,
    stake_points SMALLINT UNSIGNED NOT NULL,
    status ENUM('OPEN','WON','LOST','VOID') NOT NULL DEFAULT 'OPEN',
    settled_points BIGINT NULL,
    placed_at_utc DATETIME(6) NOT NULL,
    settled_at_utc DATETIME(6) NULL,
    PRIMARY KEY (prediction_id),
    UNIQUE KEY uq_pick (member_id, fixture_id),
    UNIQUE KEY uq_pick_owner (prediction_id, member_id),
    KEY ix_pick_settle (status, fixture_id, prediction_id),
    KEY ix_pick_member (member_id, placed_at_utc DESC, prediction_id DESC),
    FOREIGN KEY (member_id) REFERENCES point_wallets (member_id),
    FOREIGN KEY (fixture_id, selection_rule) REFERENCES fixture_markets (fixture_id, selection_rule),
    CHECK (selection_rule='THREE_WAY' OR picked_side<>'DRAW'),
    CHECK (stake_points BETWEEN 1 AND 1000),
    CHECK ((status='OPEN' AND settled_points IS NULL AND settled_at_utc IS NULL)
        OR (settled_at_utc IS NOT NULL AND settled_points IS NOT NULL AND
            ((status='WON' AND settled_points>=stake_points) OR (status='LOST' AND settled_points=0) OR (status='VOID' AND settled_points=stake_points))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE point_entries (
    entry_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    member_id BIGINT UNSIGNED NOT NULL,
    prediction_id BIGINT UNSIGNED NULL,
    entry_kind ENUM('SIGNUP','STAKE','RETURN') NOT NULL,
    delta_points BIGINT NOT NULL,
    created_at_utc DATETIME(6) NOT NULL,
    signup_member_id BIGINT UNSIGNED GENERATED ALWAYS AS (CASE WHEN entry_kind='SIGNUP' THEN member_id ELSE NULL END) STORED,
    PRIMARY KEY (entry_id),
    UNIQUE KEY uq_entry_signup (signup_member_id),
    UNIQUE KEY uq_entry_action (prediction_id, entry_kind),
    KEY ix_entry_member (member_id, created_at_utc, entry_id),
    FOREIGN KEY (member_id) REFERENCES point_wallets (member_id),
    FOREIGN KEY (prediction_id, member_id) REFERENCES predictions (prediction_id, member_id),
    CHECK ((entry_kind='SIGNUP' AND prediction_id IS NULL AND delta_points=1000)
        OR (entry_kind='STAKE' AND prediction_id IS NOT NULL AND delta_points BETWEEN -1000 AND -1)
        OR (entry_kind='RETURN' AND prediction_id IS NOT NULL AND delta_points>0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
