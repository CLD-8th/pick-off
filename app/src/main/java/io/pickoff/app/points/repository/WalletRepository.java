package io.pickoff.app.points.repository;

import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.points.EntryKind;
import io.pickoff.app.points.WalletBalance;
import io.pickoff.app.points.dto.LedgerEntryView;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class WalletRepository {
    private static final BigInteger MAX_POINTS = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    private static final String WALLET_BY_MEMBER = """
            SELECT member_id, balance, updated_at_utc
            FROM point_wallets
            WHERE member_id = :memberId
            """;

    private final JdbcClient jdbc;

    public WalletRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<WalletBalance> findWallet(MemberId memberId) {
        return readWallet(memberId, WALLET_BY_MEMBER);
    }

    public List<LedgerEntryView> findEntries(MemberId memberId, @Nullable LedgerCursor after, int fetchSize) {
        String boundary = after == null ? "" : """
                AND (created_at_utc < :createdAt OR (created_at_utc = :createdAt AND entry_id < :entryId))
                """;
        var query = jdbc.sql("""
                SELECT entry_id, entry_kind, delta_points, prediction_id, created_at_utc
                FROM point_entries
                WHERE member_id = :memberId
                """ + boundary + """
                ORDER BY created_at_utc DESC, entry_id DESC
                LIMIT :fetchSize
                """).param("memberId", memberId.value()).param("fetchSize", fetchSize);
        if (after != null) {
            query.param("createdAt", LocalDateTime.ofInstant(after.createdAt(), ZoneOffset.UTC))
                    .param("entryId", after.entryId());
        }
        return query.query((row, index) -> {
            BigDecimal predictionId = row.getBigDecimal("prediction_id");
            return new LedgerEntryView(row.getBigDecimal("entry_id").toBigIntegerExact().toString(),
                    EntryKind.valueOf(row.getString("entry_kind")),
                    row.getBigDecimal("delta_points").toBigIntegerExact().toString(),
                    predictionId == null ? null : predictionId.toBigIntegerExact().toString(),
                    row.getObject("created_at_utc", LocalDateTime.class).toInstant(ZoneOffset.UTC));
        }).list();
    }

    public boolean hasEntry(MemberId memberId, LedgerCursor cursor) {
        return jdbc.sql("""
                SELECT 1 FROM point_entries
                WHERE member_id = :memberId AND entry_id = :entryId AND created_at_utc = :createdAt
                """).param("memberId", memberId.value()).param("entryId", cursor.entryId())
                .param("createdAt", LocalDateTime.ofInstant(cursor.createdAt(), ZoneOffset.UTC))
                .query(Integer.class).optional().isPresent();
    }

    public Optional<ReplenishmentSnapshot> findReplenishment(MemberId memberId) {
        return jdbc.sql("""
                SELECT w.balance,
                    COALESCE((SELECT SUM(p.stake_points) FROM predictions p
                        WHERE p.member_id=w.member_id AND p.status='OPEN'), 0) AS unsettled_points,
                    (SELECT MAX(e.created_at_utc) FROM point_entries e
                        WHERE e.member_id=w.member_id AND e.entry_kind='REPLENISHMENT') AS last_grant,
                    UTC_TIMESTAMP(6) AS checked_at
                FROM point_wallets w
                WHERE w.member_id=:memberId
                """).param("memberId", memberId.value()).query((row, index) -> {
            var lastGrant = row.getObject("last_grant", LocalDateTime.class);
            return new ReplenishmentSnapshot(row.getBigDecimal("balance").toBigIntegerExact(),
                    row.getBigDecimal("unsettled_points").toBigIntegerExact(),
                    lastGrant == null ? null : lastGrant.toInstant(ZoneOffset.UTC),
                    row.getObject("checked_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
        }).optional();
    }

    public void insertWallet(MemberId memberId, BigInteger balance) {
        jdbc.sql("""
                INSERT INTO point_wallets (member_id, balance, updated_at_utc)
                VALUES (:memberId, :balance, UTC_TIMESTAMP(6))
                """).param("memberId", memberId.value()).param("balance", decimal(balance)).update();
    }

    public Optional<WalletBalance> lockForUpdate(MemberId memberId) {
        return readWallet(memberId, WALLET_BY_MEMBER + "FOR UPDATE");
    }

    public boolean debitIfSufficient(MemberId memberId, BigInteger points) {
        BigDecimal amount = positiveDecimal(points);
        int changed = jdbc.sql("""
                UPDATE point_wallets
                SET balance = balance - :points, updated_at_utc = UTC_TIMESTAMP(6)
                WHERE member_id = :memberId AND balance >= :points
                """).param("memberId", memberId.value()).param("points", amount).update();
        if (changed == 1) {
            return true;
        }
        if (lockForUpdate(memberId).isEmpty()) {
            throw new IllegalStateException("회원 지갑이 없습니다");
        }
        return false;
    }

    public void credit(MemberId memberId, BigInteger points) {
        BigDecimal amount = positiveDecimal(points);
        int changed = jdbc.sql("""
                UPDATE point_wallets
                SET balance = balance + :points, updated_at_utc = UTC_TIMESTAMP(6)
                WHERE member_id = :memberId AND balance <= :maxPreviousBalance
                """).param("memberId", memberId.value()).param("points", amount)
                .param("maxPreviousBalance", new BigDecimal(MAX_POINTS.subtract(points))).update();
        if (changed != 1) {
            throw new IllegalStateException("회원 지갑이 없거나 지급 후 잔액이 범위를 초과합니다");
        }
    }

    public void appendEntry(MemberId memberId, @Nullable PredictionId predictionId, EntryKind kind, BigInteger deltaPoints) {
        appendEntry(memberId, predictionId, kind, deltaPoints, null);
    }

    public void appendEntry(MemberId memberId, @Nullable PredictionId predictionId, EntryKind kind,
                            BigInteger deltaPoints, @Nullable Instant createdAt) {
        jdbc.sql("""
                INSERT INTO point_entries (member_id, prediction_id, entry_kind, delta_points, created_at_utc)
                VALUES (:memberId, :predictionId, :kind, :delta, COALESCE(:createdAt, UTC_TIMESTAMP(6)))
                """).param("memberId", memberId.value())
                .param("predictionId", predictionId == null ? null : new BigDecimal(predictionId.value()), Types.DECIMAL)
                .param("kind", kind.name()).param("delta", decimal(deltaPoints))
                .param("createdAt", createdAt == null ? null : LocalDateTime.ofInstant(createdAt, ZoneOffset.UTC),
                        Types.TIMESTAMP).update();
    }

    private Optional<WalletBalance> readWallet(MemberId memberId, String statement) {
        return jdbc.sql(statement).param("memberId", memberId.value())
                .query((row, index) -> new WalletBalance(new MemberId(row.getBigDecimal("member_id").toBigIntegerExact()),
                        row.getBigDecimal("balance").toBigIntegerExact(),
                        row.getObject("updated_at_utc", LocalDateTime.class).toInstant(ZoneOffset.UTC)))
                .optional();
    }

    private static BigDecimal positiveDecimal(BigInteger points) {
        if (points.signum() <= 0) {
            throw new IllegalArgumentException("포인트는 양수여야 합니다");
        }
        return decimal(points);
    }

    private static BigDecimal decimal(BigInteger points) {
        if (points.abs().compareTo(MAX_POINTS) > 0) {
            throw new IllegalArgumentException("포인트가 DECIMAL(38,0) 범위를 초과합니다");
        }
        return new BigDecimal(points);
    }

    public record LedgerCursor(Instant createdAt, BigInteger entryId) {}

    public record ReplenishmentSnapshot(BigInteger balance, BigInteger unsettledPoints,
                                        @Nullable Instant lastGrant, Instant checkedAt) {}
}
