SELECT m.member_id, w.balance, COALESCE(SUM(CAST(e.delta_points AS DECIMAL(65,0))),0) AS ledger_balance
FROM members AS m
LEFT JOIN point_wallets AS w ON w.member_id=m.member_id
LEFT JOIN point_entries AS e ON e.member_id=m.member_id
GROUP BY m.member_id,w.balance
HAVING w.balance IS NULL
    OR w.balance <> ledger_balance
    OR SUM(CASE WHEN e.entry_kind='SIGNUP' THEN 1 ELSE 0 END) <> 1;
