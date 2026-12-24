CREATE TABLE big_match_reservations (
    fixture_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL,
    starts_at_utc DATETIME(6) NOT NULL,
    ends_at_utc DATETIME(6) NOT NULL,
    operator_member_id BIGINT UNSIGNED NOT NULL,
    FOREIGN KEY (fixture_id) REFERENCES fixtures (fixture_id),
    FOREIGN KEY (operator_member_id) REFERENCES members (member_id),
    CHECK (revision > 0),
    CHECK (ends_at_utc >= starts_at_utc + INTERVAL 30 MINUTE)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE big_match_schedule_tasks (
    fixture_id BIGINT UNSIGNED NOT NULL,
    revision BIGINT NOT NULL,
    boundary ENUM('START','END') NOT NULL,
    operation ENUM('PUT','DELETE') NOT NULL,
    starts_at_utc DATETIME(6) NOT NULL,
    ends_at_utc DATETIME(6) NOT NULL,
    pending BOOLEAN NOT NULL DEFAULT TRUE,
    available_at_utc DATETIME(6) NOT NULL,
    claim_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    PRIMARY KEY (fixture_id, revision, boundary),
    KEY ix_big_match_pending (pending, available_at_utc, fixture_id, revision, boundary),
    FOREIGN KEY (fixture_id) REFERENCES big_match_reservations (fixture_id),
    CHECK (revision > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
