CREATE TABLE team_emblems (
    team_id BIGINT UNSIGNED NOT NULL,
    png MEDIUMBLOB NULL,
    sha256 BINARY(32) NULL,
    fetched_at_utc DATETIME(6) NULL,
    available_at_utc DATETIME(6) NULL,
    claim_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    PRIMARY KEY (team_id),
    KEY ix_team_emblems_available (available_at_utc, team_id),
    CONSTRAINT fk_team_emblems_team FOREIGN KEY (team_id) REFERENCES teams(team_id) ON DELETE CASCADE,
    CONSTRAINT ck_team_emblems_state CHECK (
        (png IS NULL AND sha256 IS NULL AND fetched_at_utc IS NULL AND available_at_utc IS NOT NULL)
        OR (png IS NOT NULL AND OCTET_LENGTH(png) BETWEEN 1 AND 524288 AND sha256 IS NOT NULL
            AND fetched_at_utc IS NOT NULL AND available_at_utc IS NULL AND claim_token IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
