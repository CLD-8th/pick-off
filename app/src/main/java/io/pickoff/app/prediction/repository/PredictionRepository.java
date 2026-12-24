package io.pickoff.app.prediction.repository;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.match.MarketPrices.SelectionRule;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.prediction.PredictionStatus;
import io.pickoff.app.prediction.SettlementCandidate;
import io.pickoff.app.prediction.SettlementCandidate.Position;
import io.pickoff.app.prediction.dto.PredictionReceipt;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail;
import io.pickoff.app.prediction.dto.PublicPredictionView;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

@Repository
public class PredictionRepository {
    private static final String RECEIPT_COLUMNS = """
            SELECT p.prediction_id,p.fixture_id,p.round_no,p.picked_side,p.stake_points,
                   p.status,p.settled_points,p.placed_at_utc,p.settled_at_utc,
                   CASE p.picked_side
                     WHEN 'HOME' THEN JSON_VALUE(r.snapshot,'$.odds.HOME')
                     WHEN 'DRAW' THEN JSON_VALUE(r.snapshot,'$.odds.DRAW')
                     WHEN 'AWAY' THEN JSON_VALUE(r.snapshot,'$.odds.AWAY')
                   END AS applied_odds,
                   r.reason,r.decided_at_utc,r.result_hold_since_utc,r.postponed_since_utc,r.base_starts_at_utc,
                   r.candidate IS NOT NULL AS has_candidate,
                   f.phase,f.origin,f.starts_at_utc,h.name AS home_team_name,a.name AS away_team_name,
                   t.detail_reason,t.next_detail_at_utc,t.started_observed_at_utc,v.review_kind,
                   JSON_UNQUOTE(JSON_EXTRACT(t.evidence,'$.identityRecheckPending'))='true' AS identity_recheck_pending,
                   x.winner,x.score_home,x.score_away
            """;
    private static final String RECEIPT_TABLES = """
            FROM predictions p
            JOIN prediction_rounds r ON r.fixture_id=p.fixture_id AND r.round_no=p.round_no
            JOIN fixtures f ON f.fixture_id=p.fixture_id
            LEFT JOIN teams h ON h.team_id=f.home_team_id
            LEFT JOIN teams a ON a.team_id=f.away_team_id
            JOIN fixture_markets m ON m.fixture_id=p.fixture_id
            LEFT JOIN fixture_tracking t ON t.fixture_id=p.fixture_id AND m.round_no=p.round_no
            LEFT JOIN fixture_reviews v ON v.open_fixture_id=p.fixture_id AND v.round_no=p.round_no
            LEFT JOIN fixture_results x ON x.fixture_id=p.fixture_id AND r.reason='NORMAL' AND x.decision='FINAL'
            """;
    private static final String OWNED_RECEIPT = " WHERE p.member_id=:owner AND p.prediction_id=:prediction";

    private final JdbcClient jdbc;

    public PredictionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<PredictionReceipt> findExistingReceipt(MemberId owner, RoundKey round) {
        return jdbc.sql(RECEIPT_COLUMNS + RECEIPT_TABLES
                        + " WHERE p.member_id=:owner AND p.fixture_id=:fixture AND p.round_no=:round")
                .param("owner", owner.value())
                .param("fixture", round.fixtureId().value())
                .param("round", round.roundNo())
                .query(PredictionReceiptRows::receipt)
                .optional();
    }

    public PredictionId insertOpen(MemberId owner, RoundKey round, SelectionRule rule, Side side, BigInteger stakePoints,
                                   Instant placedAt) {
        var key = new GeneratedKeyHolder();
        int inserted = jdbc.sql("""
                INSERT INTO predictions (member_id,fixture_id,round_no,selection_rule,picked_side,stake_points,placed_at_utc)
                VALUES (?,?,?,?,?,?,?)
                """)
                .params(owner.value(), round.fixtureId().value(), round.roundNo(), rule.name(), side.name(),
                        stakePoints, LocalDateTime.ofInstant(placedAt, ZoneOffset.UTC))
                .update(key);
        Number id = key.getKey();
        if (inserted != 1 || id == null) throw new IllegalStateException("예측 ID를 발급하지 못했습니다");
        return new PredictionId(new BigDecimal(id.toString()).toBigIntegerExact());
    }

    public Optional<Publication> findPublication(FixtureId fixtureId, @Nullable Long selectedRound) {
        return jdbc.sql("""
                SELECT COALESCE(:round,m.round_no,1) AS selected_round,
                       (t.started_observed_at_utc IS NOT NULL OR x.fixture_id IS NOT NULL) AS visible,
                       r.round_no IS NOT NULL AS round_exists
                FROM fixtures f
                LEFT JOIN fixture_markets m ON m.fixture_id=f.fixture_id
                LEFT JOIN fixture_tracking t ON t.fixture_id=f.fixture_id
                LEFT JOIN fixture_results x ON x.fixture_id=f.fixture_id
                LEFT JOIN prediction_rounds r ON r.fixture_id=f.fixture_id AND r.round_no=COALESCE(:round,m.round_no)
                WHERE f.fixture_id=:fixture
                """)
                .param("fixture", fixtureId.value())
                .param("round", selectedRound)
                .query((row, index) -> new Publication(new RoundKey(fixtureId, row.getLong("selected_round")),
                        row.getBoolean("visible"), row.getBoolean("round_exists")))
                .optional();
    }

    public List<PublicRow> findPublicPage(RoundKey round, @Nullable PredictionId after, int fetchSize) {
        return jdbc.sql("""
                SELECT p.prediction_id,COALESCE(m.nickname,CONCAT('팬-',m.member_id)) AS nickname,p.picked_side,p.stake_points
                FROM predictions p JOIN members m ON m.member_id=p.member_id
                WHERE p.fixture_id=:fixture AND p.round_no=:round AND p.prediction_id>:after
                ORDER BY p.prediction_id LIMIT :page
                """)
                .param("fixture", round.fixtureId().value())
                .param("round", round.roundNo())
                .param("after", after == null ? BigInteger.ZERO : after.value())
                .param("page", fetchSize)
                .query((row, index) -> new PublicRow(new PredictionId(row.getBigDecimal("prediction_id").toBigIntegerExact()),
                        new PublicPredictionView(row.getString("nickname"), Side.valueOf(row.getString("picked_side")),
                                row.getBigDecimal("stake_points").toBigIntegerExact())))
                .list();
    }

    public List<PredictionReceipt> findMemberPage(MemberId owner, @Nullable MemberPosition after, int fetchSize) {
        String seek = after == null ? "" : """
                 AND (p.placed_at_utc<:placedAt OR (p.placed_at_utc=:placedAt AND p.prediction_id<:after))
                """;
        var statement = jdbc.sql(RECEIPT_COLUMNS + RECEIPT_TABLES + " WHERE p.member_id=:owner" + seek
                        + " ORDER BY p.placed_at_utc DESC,p.prediction_id DESC LIMIT :page")
                .param("owner", owner.value())
                .param("page", fetchSize);
        if (after != null) {
            statement.param("placedAt", LocalDateTime.ofInstant(after.placedAt(), ZoneOffset.UTC))
                    .param("after", after.predictionId().value());
        }
        return statement.query(PredictionReceiptRows::receipt).list();
    }

    public Optional<PredictionReceipt> findReceipt(MemberId owner, PredictionId predictionId) {
        return jdbc.sql(RECEIPT_COLUMNS + RECEIPT_TABLES + OWNED_RECEIPT)
                .param("owner", owner.value())
                .param("prediction", predictionId.value())
                .query(PredictionReceiptRows::receipt)
                .optional();
    }

    public Optional<PredictionReceiptDetail> findReceiptDetail(MemberId owner, PredictionId predictionId) {
        return jdbc.sql(RECEIPT_COLUMNS + ",r.snapshot,r.closed_at_utc\n" + RECEIPT_TABLES + OWNED_RECEIPT)
                .param("owner", owner.value())
                .param("prediction", predictionId.value())
                .query(PredictionReceiptRows::detail)
                .optional();
    }

    public List<SettlementCandidate> findCandidates(@Nullable RoundKey round, @Nullable Position after,
                                                    int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("정산 후보 조회 범위는 1~100입니다");
        return jdbc.sql(
                        """
                SELECT p.fixture_id,p.round_no,p.prediction_id,p.member_id
                FROM predictions p JOIN prediction_rounds r USING(fixture_id,round_no)
                WHERE r.reason IS NOT NULL AND p.status='OPEN'
                AND (:fixture IS NULL OR (p.fixture_id=:fixture AND p.round_no=:round))
                AND (p.fixture_id>:afterFixture OR (p.fixture_id=:afterFixture AND p.prediction_id>:afterPick))
                ORDER BY p.fixture_id,p.prediction_id LIMIT :page
                """)
                .param("fixture", round == null ? null : round.fixtureId().value())
                .param("round", round == null ? null : round.roundNo())
                .param("afterFixture", after == null ? BigInteger.ZERO : after.fixtureId().value())
                .param("afterPick", after == null ? BigInteger.ZERO : after.predictionId().value())
                .param("page", limit)
                .query(
                        (r, i) ->
                                new SettlementCandidate(
                                        new RoundKey(
                                                new FixtureId(
                                                        r.getBigDecimal(1).toBigIntegerExact()),
                                                r.getLong(2)),
                                        new PredictionId(r.getBigDecimal(3).toBigIntegerExact()),
                                        new MemberId(r.getBigDecimal(4).toBigIntegerExact())))
                .list();
    }

    public Optional<LockedPrediction> lockByIdForUpdate(PredictionId predictionId) {
        return jdbc.sql("""
                SELECT member_id,fixture_id,round_no,picked_side,stake_points,status,settled_points
                FROM predictions WHERE prediction_id=? FOR UPDATE
                """)
                .param(predictionId.value())
                .query((row, index) -> {
                    var round = new RoundKey(new FixtureId(row.getBigDecimal("fixture_id").toBigIntegerExact()),
                            row.getLong("round_no"));
                    var owner = new MemberId(row.getBigDecimal("member_id").toBigIntegerExact());
                    var settled = row.getBigDecimal("settled_points");
                    return new LockedPrediction(new SettlementCandidate(round, predictionId, owner),
                            Side.valueOf(row.getString("picked_side")), row.getBigDecimal("stake_points").toBigIntegerExact(),
                            PredictionStatus.valueOf(row.getString("status")), settled == null ? null : settled.toBigIntegerExact());
                })
                .optional();
    }

    public boolean finishIfOpen(PredictionId predictionId, PredictionStatus status, BigInteger settledPoints) {
        return jdbc.sql("""
                UPDATE predictions SET status=?,settled_points=?,settled_at_utc=UTC_TIMESTAMP(6)
                WHERE prediction_id=? AND status='OPEN'
                """)
                .params(status.name(), settledPoints, predictionId.value())
                .update() == 1;
    }

    public record LockedPrediction(SettlementCandidate candidate, Side side, BigInteger stakePoints,
                                   PredictionStatus status, @Nullable BigInteger settledPoints) {}
    public record Publication(RoundKey round, boolean visible, boolean roundExists) {}
    public record PublicRow(PredictionId predictionId, PublicPredictionView view) {}
    public record MemberPosition(Instant placedAt, PredictionId predictionId) {}
}
