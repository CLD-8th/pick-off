ALTER TABLE point_wallets
  DROP CHECK point_wallets_chk_1,
  MODIFY balance DECIMAL(38,0) NOT NULL,
  ADD CONSTRAINT ck_wallet_nonnegative CHECK (balance >= 0);

ALTER TABLE predictions
  DROP CHECK predictions_chk_2, DROP CHECK predictions_chk_3,
  MODIFY stake_points DECIMAL(38,0) NOT NULL,
  MODIFY settled_points DECIMAL(38,0) NULL,
  ADD CONSTRAINT ck_pick_positive CHECK (stake_points >= 1),
  ADD CONSTRAINT ck_pick_settlement CHECK (
    (status='OPEN' AND settled_points IS NULL AND settled_at_utc IS NULL)
    OR (settled_at_utc IS NOT NULL AND settled_points IS NOT NULL AND
       ((status='WON' AND settled_points>=stake_points) OR
        (status='LOST' AND settled_points=0) OR (status='VOID' AND settled_points=stake_points))));

ALTER TABLE point_entries
  DROP CHECK point_entries_chk_1,
  MODIFY delta_points DECIMAL(38,0) NOT NULL,
  ADD CONSTRAINT ck_entry_amount CHECK (
    (entry_kind='SIGNUP' AND prediction_id IS NULL AND delta_points=1000) OR
    (entry_kind='STAKE' AND prediction_id IS NOT NULL AND delta_points<0) OR
    (entry_kind='RETURN' AND prediction_id IS NOT NULL AND delta_points>0));
