ALTER TABLE point_entries
  DROP CHECK ck_entry_amount,
  MODIFY entry_kind ENUM('SIGNUP','STAKE','RETURN','REPLENISHMENT') NOT NULL,
  ADD CONSTRAINT ck_entry_amount CHECK (
    (entry_kind='SIGNUP' AND prediction_id IS NULL AND delta_points=1000) OR
    (entry_kind='STAKE' AND prediction_id IS NOT NULL AND delta_points<0) OR
    (entry_kind='RETURN' AND prediction_id IS NOT NULL AND delta_points>0) OR
    (entry_kind='REPLENISHMENT' AND prediction_id IS NULL AND delta_points=50)),
  ADD KEY ix_entry_member_kind_time (member_id, entry_kind, created_at_utc);

ALTER TABLE predictions
  ADD KEY ix_pick_member_status (member_id, status);
