ALTER TABLE big_match_reservations
    DROP CHECK big_match_reservations_chk_2,
    ADD CONSTRAINT ck_big_match_window CHECK (TIMESTAMPDIFF(MINUTE, starts_at_utc, ends_at_utc) >= 5);
