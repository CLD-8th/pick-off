CREATE TABLE fixture_preview_tasks (
    task_id BIGINT NOT NULL AUTO_INCREMENT,
    fixture_id BIGINT UNSIGNED NOT NULL,
    round_no INT UNSIGNED NOT NULL,
    kickoff_at_utc DATETIME(6) NOT NULL,
    edition BINARY(32) NOT NULL,
    preview_stage ENUM('PREVIEW_24H','PREVIEW_2H','PREVIEW_1H','PREVIEW_30M') NOT NULL,
    item ENUM('STANDINGS','HEAD_TO_HEAD','LINEUPS','PREMATCH_ODDS') NOT NULL,
    slot_utc DATETIME(6) NOT NULL,
    recovery_slot_utc DATETIME(6) NULL,
    completed_at_utc DATETIME(6) NULL,
    completion ENUM('PUBLISHED','RETAINED','SKIPPED') NULL,
    request_id VARCHAR(64) NULL,
    PRIMARY KEY (task_id),
    UNIQUE KEY uq_preview_reservation (fixture_id, round_no, kickoff_at_utc, edition, preview_stage, item),
    FOREIGN KEY (fixture_id, round_no) REFERENCES prediction_rounds(fixture_id, round_no),
    CHECK ((completion IS NULL) = (completed_at_utc IS NULL)),
    CHECK (recovery_slot_utc IS NULL OR
        (item='LINEUPS' AND preview_stage='PREVIEW_30M' AND recovery_slot_utc > slot_utc))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
