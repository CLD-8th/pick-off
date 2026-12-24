package io.pickoff.app.operations.repository;

import static io.pickoff.app.match.repository.FixtureReviewRepository.HOLD_TIMING_FIELD;

import io.pickoff.app.match.FixtureReview.Kind;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.ReviewResult.Step;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.operations.dto.ReviewViews.Hold;
import io.pickoff.app.operations.dto.ReviewViews.HoldDetail;
import io.pickoff.app.operations.dto.ReviewViews.IdentityReview;
import io.pickoff.app.operations.dto.ReviewViews.Resolution;
import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Repository
public class ReviewQueryRepository {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String HOLD_FIELDS = """
            h.name AS home_team_name,a.name AS away_team_name,
            COALESCE(t.detail_step,'IDLE') AS step,
            CASE WHEN v.review_kind='IDENTITY' THEN v.opened_at_utc
                 ELSE COALESCE(r.result_hold_since_utc,r.postponed_since_utc) END AS hold_since,
            CASE WHEN v.review_kind='IDENTITY' OR t.detail_reason='IDENTITY'
                        OR JSON_UNQUOTE(JSON_EXTRACT(t.evidence,'$.identityRecheckPending'))='true' THEN NULL
                 WHEN r.result_hold_since_utc IS NOT NULL
                      AND (f.origin='STATPAL' OR (f.phase='FINISHED' AND r.closed_at_utc IS NOT NULL
                           AND t.detail_reason='MANUAL_RESULT_UNVERIFIED' AND t.started_observed_at_utc IS NOT NULL))
                   THEN r.result_hold_since_utc + INTERVAL 24 HOUR
                 WHEN r.postponed_since_utc IS NOT NULL AND f.phase='POSTPONED'
                      AND f.starts_at_utc IS NULL AND t.started_observed_at_utc IS NULL
                   THEN r.base_starts_at_utc + INTERVAL 24 HOUR + INTERVAL 1 MICROSECOND
            END AS refund_eligible,
            t.next_detail_at_utc
            """;
    private static final String RESOLUTION_FIELDS = "v.operator_member_id,v.reason AS resolution_reason,v.decided_at_utc,v.resolution";
    private final JdbcClient jdbc;

    public ReviewQueryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Hold> findHolds(@Nullable RoundKey after, int fetchSize) {
        return jdbc.sql("""
                SELECT r.fixture_id,r.round_no,v.review_id,v.review_kind,v.evidence_version,
                       COALESCE(t.detail_reason,IF(v.review_kind='IDENTITY','IDENTITY',NULL),
                           IF(r.result_hold_since_utc IS NOT NULL,'FEED_DELAY','POSTPONED')) AS hold_reason,
                """ + HOLD_FIELDS + """
                FROM prediction_rounds r
                JOIN fixture_markets m USING(fixture_id,round_no)
                JOIN fixtures f USING(fixture_id)
                JOIN fixture_tracking t USING(fixture_id)
                LEFT JOIN teams h ON h.team_id=f.home_team_id
                LEFT JOIN teams a ON a.team_id=f.away_team_id
                LEFT JOIN fixture_reviews v ON v.open_fixture_id=r.fixture_id AND v.round_no=r.round_no
                WHERE r.reason IS NULL AND NOT EXISTS (SELECT 1 FROM fixture_results x WHERE x.fixture_id=r.fixture_id)
                  AND (t.detail_step<>'IDLE' OR v.review_id IS NOT NULL OR r.result_hold_since_utc IS NOT NULL
                       OR (r.postponed_since_utc IS NOT NULL AND f.phase='POSTPONED'
                           AND f.starts_at_utc IS NULL AND t.started_observed_at_utc IS NULL))
                  AND (r.fixture_id>:fixture OR (r.fixture_id=:fixture AND r.round_no>:round))
                ORDER BY r.fixture_id,r.round_no
                LIMIT :fetchSize
                """)
                .param("fixture", after == null ? BigInteger.ZERO : after.fixtureId().value())
                .param("round", after == null ? 0 : after.roundNo())
                .param("fetchSize", fetchSize)
                .query((row, index) -> {
                    var reviewId = row.getString("review_id");
                    return new Hold(row.getString("fixture_id"), row.getString("home_team_name"),
                            row.getString("away_team_name"), row.getLong("round_no"), row.getString("hold_reason"),
                            Step.valueOf(row.getString("step")), reviewId,
                            reviewId == null ? null : Kind.valueOf(row.getString("review_kind")),
                            reviewId == null ? null : row.getLong("evidence_version"), instant(row, "hold_since"),
                            instant(row, "refund_eligible"), instant(row, "next_detail_at_utc"));
                }).list();
    }

    public Optional<HoldDetail> findHold(BigInteger reviewId) {
        return jdbc.sql("""
                SELECT v.review_id,v.fixture_id,v.round_no,v.review_kind,v.state,v.evidence_version,v.candidate,
                       t.detail_reason,t.detail_obs_utc,
                       r.result_hold_since_utc,r.postponed_since_utc,r.base_starts_at_utc,
                       CASE WHEN v.state<>'OPEN' AND f.origin='MANUAL'
                            AND JSON_UNQUOTE(JSON_EXTRACT(v.candidate,'$.reason'))='MANUAL_RESULT_UNVERIFIED'
                            AND NOT JSON_CONTAINS_PATH(v.candidate,'one','$.%s')
                            THEN (SELECT MIN(c.recorded_at_utc) FROM manual_fixture_commands c
                                  WHERE c.fixture_id=v.fixture_id AND c.action='HOLD_RESULT'
                                    AND JSON_VALUE(c.receipt,'$.state.roundNo' RETURNING UNSIGNED)=v.round_no
                                    AND c.recorded_at_utc<=v.decided_at_utc)
                       END AS legacy_manual_hold_since,
                """.formatted(HOLD_TIMING_FIELD) + RESOLUTION_FIELDS + ",\n" + HOLD_FIELDS + """
                FROM fixture_reviews v
                JOIN prediction_rounds r ON r.fixture_id=v.fixture_id AND r.round_no=v.round_no
                JOIN fixtures f ON f.fixture_id=v.fixture_id
                LEFT JOIN teams h ON h.team_id=f.home_team_id
                LEFT JOIN teams a ON a.team_id=f.away_team_id
                LEFT JOIN fixture_markets m ON m.fixture_id=r.fixture_id AND m.round_no=r.round_no
                LEFT JOIN fixture_tracking t ON t.fixture_id=m.fixture_id
                WHERE v.review_id=?
                """).param(reviewId)
                .query((row, index) -> {
                    var evidence = JSON.readTree(row.getString("candidate"));
                    var kind = Kind.valueOf(row.getString("review_kind"));
                    var state = row.getString("state");
                    var resolution = resolution(row);
                    var archived = evidence instanceof ObjectNode object ? object.remove(HOLD_TIMING_FIELD) : null;
                    var times = kind == Kind.RESULT && resolution != null
                            ? closedHoldTimes(row, evidence, archived, resolution.decidedAt())
                            : new HoldTimes(instant(row, "hold_since"), instant(row, "refund_eligible"));
                    var nextCheckAt = "RECHECK_REQUESTED".equals(state) && resolution != null
                            ? timestamp(resolution.receipt().path("scheduledAt")) : instant(row, "next_detail_at_utc");
                    return new HoldDetail(row.getString("review_id"), row.getString("fixture_id"),
                            row.getString("home_team_name"), row.getString("away_team_name"), row.getLong("round_no"),
                            kind, state, holdReason(kind, evidence, row.getString("detail_reason")),
                            Step.valueOf(row.getString("step")), row.getLong("evidence_version"), evidence,
                            observedAt(evidence, instant(row, "detail_obs_utc")), times.holdSince(),
                            times.refundEligibleAt(), nextCheckAt, resolution);
                }).optional();
    }

    private static HoldTimes closedHoldTimes(ResultSet row, JsonNode evidence, @Nullable JsonNode archived,
                                             Instant decidedAt) throws SQLException {
        if (archived != null && archived.isObject()) {
            return new HoldTimes(timestamp(archived.path("holdSince")), timestamp(archived.path("refundEligibleAt")));
        }

        // 기존 리뷰는 보관한 근거·명령 영수증과 종결 이전에 기록된 회차 시각만 사용한다.
        var resultHold = timestamp(evidence.path("resultHoldSince"));
        if (resultHold == null) resultHold = instant(row, "legacy_manual_hold_since");
        if (resultHold == null) resultHold = recordedBy(row, "result_hold_since_utc", decidedAt);
        if (resultHold != null) return new HoldTimes(resultHold, resultHold.plus(1, ChronoUnit.DAYS));

        var postponed = timestamp(evidence.path("postponedSince"));
        if (postponed == null) postponed = recordedBy(row, "postponed_since_utc", decidedAt);
        if (postponed == null) return new HoldTimes(null, null);
        var base = timestamp(evidence.path("baseKickoff"));
        if (base == null) base = instant(row, "base_starts_at_utc");
        return new HoldTimes(postponed, base == null ? null : base.plus(1, ChronoUnit.DAYS).plus(1, ChronoUnit.MICROS));
    }

    private static @Nullable Instant recordedBy(ResultSet row, String column, Instant decidedAt) throws SQLException {
        var recorded = instant(row, column);
        return recorded != null && !recorded.isAfter(decidedAt) ? recorded : null;
    }

    private record HoldTimes(@Nullable Instant holdSince, @Nullable Instant refundEligibleAt) {}

    public Optional<IdentityReview> findIdentityReview(BigInteger reviewId) {
        return jdbc.sql("""
                SELECT v.review_id,v.fixture_id,v.round_no,v.state,v.evidence_version,v.candidate,
                       l.src_league_id,f.season_key,h.src_team_id AS home,a.src_team_id AS away,
                """ + RESOLUTION_FIELDS + "\n" + """
                FROM fixture_reviews v JOIN fixtures f ON f.fixture_id=v.fixture_id
                JOIN leagues l ON l.league_id=f.league_id
                LEFT JOIN teams h ON h.team_id=f.home_team_id
                LEFT JOIN teams a ON a.team_id=f.away_team_id
                WHERE v.review_id=? AND v.review_kind='IDENTITY'
                """).param(reviewId)
                .query((row, index) -> {
                    var original = new ObservedFixture.Identity(row.getString("src_league_id"), row.getString("season_key"),
                            row.getString("home"), row.getString("away"));
                    return new IdentityReview(row.getString("review_id"), row.getString("fixture_id"), row.getLong("round_no"),
                            row.getLong("evidence_version"), row.getString("state"), original,
                            JSON.readTree(row.getString("candidate")), resolution(row));
                }).optional();
    }

    private static String holdReason(Kind kind, JsonNode evidence, @Nullable String trackingReason) {
        if (kind == Kind.IDENTITY) return "IDENTITY";
        var reason = evidence.path("reason");
        if (reason.isString()) return reason.stringValue();
        return trackingReason == null ? "FEED_DELAY" : trackingReason;
    }

    private static @Nullable Instant observedAt(JsonNode evidence, @Nullable Instant latestDetail) {
        for (var observation : List.of(evidence, evidence.path("observation"),
                evidence.path("current").path("observation"), evidence.path("evidence"))) {
            var checkedAt = observation.path("request").path("checkedAt");
            if (!checkedAt.isString()) checkedAt = observation.path("fixture").path("request").path("checkedAt");
            if (!checkedAt.isString()) checkedAt = observation.path("observedAt");
            var parsed = timestamp(checkedAt);
            if (parsed != null) return parsed;
        }
        return latestDetail;
    }

    private static @Nullable Instant timestamp(JsonNode node) {
        if (!node.isString()) return null;
        var text = node.stringValue();
        try {
            return text.indexOf(' ') < 0 ? Instant.parse(text)
                    : LocalDateTime.parse(text.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static @Nullable Resolution resolution(ResultSet row) throws SQLException {
        var decidedAt = instant(row, "decided_at_utc");
        if (decidedAt == null) return null;
        return new Resolution(row.getString("operator_member_id"), row.getString("resolution_reason"), decidedAt,
                JSON.readTree(row.getString("resolution")));
    }

    private static @Nullable Instant instant(ResultSet row, String name) throws SQLException {
        var value = row.getObject(name, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
