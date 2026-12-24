ALTER TABLE big_match_reservations
    ADD COLUMN published_at_utc DATETIME(6) NULL,
    ADD COLUMN publication_available_at_utc DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    ADD COLUMN publication_claim_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD KEY ix_big_match_publication (published_at_utc, publication_available_at_utc, fixture_id);

UPDATE big_match_reservations SET publication_available_at_utc=UTC_TIMESTAMP(6);
