package io.pickoff.app.match.repository;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.DecisionWrite;
import io.pickoff.app.match.ManualFixtureCommand;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.ResultEvidence;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundSnapshot;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.service.MatchService.HoldRecovery;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 회차별 게시본·후보·판정을 보존한다. 잠금과 쓰기는 호출자의 거래에 참여한다. */
@Repository
public class RoundRepository {
    private final JdbcClient jdbc;

    public RoundRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    static final String ROUND_FIELDS = """
            r.base_starts_at_utc,r.opens_at_utc,r.postponed_since_utc,r.snapshot,r.candidate,r.result_hold_since_utc,
            r.closed_at_utc AS round_closed_at_utc,r.reason AS round_reason,r.decided_at_utc AS round_decided_at_utc
            """;

    private static final String ROUND_SELECT = "SELECT " + ROUND_FIELDS + """
            ,m.selection_rule,t.detail_reason,t.detail_step,t.next_detail_at_utc
            FROM prediction_rounds r JOIN fixture_markets m ON m.fixture_id=r.fixture_id
            LEFT JOIN fixture_tracking t ON t.fixture_id=r.fixture_id AND m.round_no=r.round_no
            WHERE r.fixture_id=? AND r.round_no=?
            """;

    public Optional<RoundState> lockForShare(RoundKey requested) {
        return readRound(requested, "FOR SHARE OF r");
    }

    private Optional<RoundState> readRound(RoundKey key, String lock) {
        return jdbc.sql(ROUND_SELECT + lock).params(key.fixtureId().value(), key.roundNo())
                .query((row, index) -> round(key, row)).optional();
    }

    static RoundState round(RoundKey key, ResultSet row) throws SQLException {
        var snapshot = row.getString("snapshot");
        var candidate = row.getString("candidate");
        var decision = row.getString("round_reason");
        var holdAt = TrackingRepository.instant(row, "result_hold_since_utc");
        var hold = holdAt == null ? null : new RoundState.ResultHold(
                holdReason(row.getString("detail_reason")),
                holdAt, "DUE_RECHECK".equals(row.getString("detail_step"))
                        ? TrackingRepository.instant(row, "next_detail_at_utc") : null);
        return new RoundState(key, TrackingRepository.instant(row, "base_starts_at_utc"),
                TrackingRepository.instant(row, "opens_at_utc"), TrackingRepository.instant(row, "postponed_since_utc"),
                snapshot == null ? null : RoundSnapshotReader.read(key, snapshot,
                        MarketPrices.SelectionRule.valueOf(row.getString("selection_rule")),
                        TrackingRepository.instant(row, "round_closed_at_utc")),
                candidate == null ? null : JSON.readValue(candidate, ResultEvidence.Candidate.class),
                hold, decision == null ? null : new RoundState.Decision(RoundState.Reason.valueOf(decision),
                        TrackingRepository.instant(row, "round_decided_at_utc")));
    }

    private static RoundState.HoldReason holdReason(@Nullable String reason) {
        return switch (reason) {
            case "AWAITING_CONFIRMATION", "MISSING_SCORE", "SCORE_CONFLICT", "MISSING_MATCH", "INTERRUPTED",
                 "MANUAL_RESULT_UNVERIFIED" -> RoundState.HoldReason.valueOf(reason);
            case null, default -> RoundState.HoldReason.FEED_DELAY;
        };
    }

    private static final String RESULT_DUE = """
            r.result_hold_since_utc<=UTC_TIMESTAMP(6)-INTERVAL 24 HOUR
            AND (f.origin='STATPAL' OR (f.phase='FINISHED' AND r.closed_at_utc IS NOT NULL
                 AND t.detail_reason='MANUAL_RESULT_UNVERIFIED' AND t.started_observed_at_utc IS NOT NULL))
            """;
    private static final String POSTPONEMENT_DUE = """
            r.postponed_since_utc IS NOT NULL AND r.base_starts_at_utc<UTC_TIMESTAMP(6)-INTERVAL 24 HOUR
            AND f.phase='POSTPONED' AND f.starts_at_utc IS NULL AND t.started_observed_at_utc IS NULL
            """;
    private static final String DUE_HOLD = """
            FROM prediction_rounds r JOIN fixture_markets m USING(fixture_id,round_no)
            JOIN fixtures f USING(fixture_id) JOIN fixture_tracking t USING(fixture_id)
            WHERE r.reason IS NULL AND NOT EXISTS(SELECT 1 FROM fixture_results x WHERE x.fixture_id=r.fixture_id)
              AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(t.evidence,'$.identityRecheckPending')),'false')<>'true'
            """ + " AND ((" + RESULT_DUE + ") OR (" + POSTPONEMENT_DUE + ")) ";

    public Optional<RoundState.Reason> refundableHold(RoundKey round) {
        return jdbc.sql("SELECT CASE WHEN " + RESULT_DUE
                        + " THEN 'RESULT_TIMEOUT' ELSE 'POSTPONEMENT_TIMEOUT' END " + DUE_HOLD
                        + " AND r.fixture_id=? AND r.round_no=?")
                .params(round.fixtureId().value(), round.roundNo())
                .query((row, index) -> RoundState.Reason.valueOf(row.getString(1))).optional();
    }

    public List<RoundKey> findDueHolds(@Nullable RoundKey after, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("보류 조회 범위는 1~100입니다");
        return jdbc.sql(
                        "SELECT r.fixture_id,r.round_no "
                                + DUE_HOLD
                                + """
                AND (r.fixture_id>:id OR (r.fixture_id=:id AND r.round_no>:round))
                AND NOT EXISTS(SELECT 1 FROM fixture_reviews v WHERE v.open_fixture_id=r.fixture_id)
                ORDER BY r.fixture_id,r.round_no LIMIT :page
                """)
                .param("id", after == null ? BigInteger.ZERO : after.fixtureId().value())
                .param("round", after == null ? 0 : after.roundNo())
                .param("page", limit)
                .query(
                        (r, i) ->
                                new RoundKey(
                                        new FixtureId(r.getBigDecimal(1).toBigIntegerExact()),
                                        r.getLong(2)))
                .list();
    }

    public HoldRecovery openDueHold(RoundKey key) {
        if (!TrackingRepository.lockRound(jdbc, key)) return HoldRecovery.SKIPPED;
        var evidence =
                jdbc.sql(
                                """
                SELECT JSON_OBJECT('origin',f.origin,'round',r.round_no,'phase',f.phase,'baseKickoff',r.base_starts_at_utc,
                    'postponedSince',r.postponed_since_utc,'resultHoldSince',r.result_hold_since_utc,'candidate',r.candidate,
                    'reason',t.detail_reason,'evidence',t.evidence,'sourceDate',f.source_date,'home',f.home_team_id,'away',f.away_team_id)
                """
                                        + DUE_HOLD
                                        + " AND r.fixture_id=? AND r.round_no=?")
                        .params(key.fixtureId().value(), key.roundNo())
                        .query(String.class)
                        .optional();
        if (evidence.isEmpty()) return HoldRecovery.SKIPPED;
        var existing =
                jdbc.sql(
                                "SELECT review_kind FROM fixture_reviews WHERE open_fixture_id=? FOR UPDATE")
                        .param(key.fixtureId().value())
                        .query(String.class)
                        .optional();
        if (existing.isPresent())
            return existing.get().equals("IDENTITY")
                    ? HoldRecovery.IDENTITY_PENDING
                    : HoldRecovery.ALREADY_OPEN;
        jdbc.sql(
                        """
                INSERT INTO fixture_reviews(fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(?,?,'RESULT',CAST(? AS JSON),UTC_TIMESTAMP(6))
                """)
                .params(key.fixtureId().value(), key.roundNo(), evidence.get())
                .update();
        return HoldRecovery.OPENED;
    }

    public Optional<RoundState> lockForUpdate(RoundKey requested) {
        return readRound(requested, "FOR UPDATE OF r");
    }

    public boolean hasPredictions(RoundKey round) {
        return jdbc.sql("SELECT 1 FROM predictions WHERE fixture_id=? AND round_no=? LIMIT 1")
                .params(round.fixtureId().value(), round.roundNo())
                .query(Integer.class)
                .optional()
                .isPresent();
    }

    public boolean hasEarlierOpenPredictions(RoundKey current) {
        if (current.roundNo() == 1) return false;
        return jdbc.sql("""
                SELECT 1 FROM predictions WHERE fixture_id=? AND round_no<? AND status='OPEN' LIMIT 1
                """).params(current.fixtureId().value(), current.roundNo()).query(Integer.class).optional().isPresent();
    }

    public void recordManualResultHold(RoundKey round, Instant writerNow) {
        jdbc.sql("""
                UPDATE prediction_rounds SET result_hold_since_utc=COALESCE(result_hold_since_utc,?)
                WHERE fixture_id=? AND round_no=? AND closed_at_utc IS NOT NULL AND reason IS NULL
                """).params(TrackingRepository.utc(writerNow), round.fixtureId().value(), round.roundNo()).update();
    }

    public void clearManualHold(RoundKey round) {
        jdbc.sql("""
                UPDATE prediction_rounds SET result_hold_since_utc=NULL,postponed_since_utc=NULL
                WHERE fixture_id=? AND round_no=? AND reason IS NULL
                """).params(round.fixtureId().value(), round.roundNo()).update();
    }

    public DecisionWrite<RoundState.Decision> decideIfPending(RoundKey round, RoundState.Decision proposed) {
        int changed =
                jdbc.sql(
                                """
                UPDATE prediction_rounds r SET reason=?,decided_at_utc=?
                WHERE fixture_id=? AND round_no=? AND closed_at_utc IS NOT NULL AND reason IS NULL
                  AND CASE ? WHEN 'NORMAL' THEN EXISTS(SELECT 1 FROM fixture_results x WHERE x.fixture_id=r.fixture_id AND x.decision='FINAL')
                      WHEN 'CANCELLED' THEN EXISTS(SELECT 1 FROM fixture_results x WHERE x.fixture_id=r.fixture_id AND x.reason='CANCELLED')
                      WHEN 'REPLACED' THEN EXISTS(SELECT 1 FROM fixture_results x WHERE x.fixture_id=r.fixture_id AND x.reason='REPLACED')
                      WHEN 'RESULT_TIMEOUT' THEN result_hold_since_utc<=UTC_TIMESTAMP(6)-INTERVAL 24 HOUR
                      WHEN 'POSTPONEMENT_TIMEOUT' THEN postponed_since_utc IS NOT NULL AND base_starts_at_utc<UTC_TIMESTAMP(6)-INTERVAL 24 HOUR
                        AND EXISTS(SELECT 1 FROM fixtures f JOIN fixture_tracking t USING(fixture_id) WHERE f.fixture_id=r.fixture_id
                                   AND f.phase='POSTPONED' AND f.starts_at_utc IS NULL AND t.started_observed_at_utc IS NULL)
                      ELSE TRUE END
                """)
                        .params(
                                proposed.reason().name(),
                                TrackingRepository.utc(proposed.decidedAt()),
                                round.fixtureId().value(),
                                round.roundNo(),
                                proposed.reason().name())
                        .update();
        if (changed == 1) return new DecisionWrite<>(DecisionWrite.Status.APPLIED, proposed);
        var recorded =
                jdbc.sql(
                                "SELECT reason,decided_at_utc FROM prediction_rounds WHERE fixture_id=? AND round_no=? AND reason IS NOT NULL")
                        .params(round.fixtureId().value(), round.roundNo())
                        .query(
                                (r, i) ->
                                        new RoundState.Decision(
                                                RoundState.Reason.valueOf(r.getString(1)),
                                                TrackingRepository.instant(r, "decided_at_utc")))
                        .optional()
                        .orElseThrow(() -> new IllegalStateException("회차 마감 또는 판정 근거 미충족"));
        return new DecisionWrite<>(
                recorded.reason() == proposed.reason()
                        ? DecisionWrite.Status.ALREADY_SAME
                        : DecisionWrite.Status.CONFLICT,
                recorded);
    }
}
