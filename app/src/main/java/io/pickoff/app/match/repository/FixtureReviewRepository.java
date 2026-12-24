package io.pickoff.app.match.repository;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.match.DecisionWrite;
import io.pickoff.app.match.FixtureReview;
import io.pickoff.app.match.ReviewCommand;
import io.pickoff.app.match.ReviewResult;
import io.pickoff.app.match.RoundKey;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

@Repository
public class FixtureReviewRepository {
    public static final String HOLD_TIMING_FIELD = "_holdTiming";

    // 회차의 보류 기산점은 운영 상태를 해소할 때 지워질 수 있다. 종결하는 리뷰에 먼저 고정한다.
    // 근거에 내부 필드로 저장해 기존 명령의 resolution 영수증과 재전송 규격을 유지한다.
    private static final String CLOSE_WITH_HOLD_TIMING = """
            UPDATE fixture_reviews v
            JOIN prediction_rounds r ON r.fixture_id=v.fixture_id AND r.round_no=v.round_no
            SET v.candidate=IF(v.review_kind='RESULT',JSON_SET(v.candidate,'$.%s',JSON_OBJECT(
                'holdSince',DATE_FORMAT(COALESCE(r.result_hold_since_utc,r.postponed_since_utc),'%%Y-%%m-%%dT%%H:%%i:%%s.%%fZ'),
                'refundEligibleAt',DATE_FORMAT(CASE
                    WHEN r.result_hold_since_utc IS NOT NULL THEN r.result_hold_since_utc + INTERVAL 24 HOUR
                    WHEN r.postponed_since_utc IS NOT NULL THEN r.base_starts_at_utc + INTERVAL 24 HOUR + INTERVAL 1 MICROSECOND
                END,'%%Y-%%m-%%dT%%H:%%i:%%s.%%fZ')
            )),v.candidate),
            """.formatted(HOLD_TIMING_FIELD);

    private final JdbcClient jdbc;

    public FixtureReviewRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<FixtureReview> lockOpenForUpdate(FixtureId fixtureId) {
        return jdbc.sql("SELECT * FROM fixture_reviews WHERE open_fixture_id=? FOR UPDATE")
                .param(fixtureId.value()).query(FixtureReviewRepository::review).optional();
    }

    public Optional<RoundKey> findReviewRound(BigInteger reviewId) {
        return jdbc.sql("SELECT fixture_id,round_no FROM fixture_reviews WHERE review_id=?")
                .param(reviewId)
                .query(
                        (r, i) ->
                                new RoundKey(
                                        new FixtureId(r.getBigDecimal(1).toBigIntegerExact()),
                                        r.getLong(2)))
                .optional();
    }

    public Optional<FixtureReview> findById(BigInteger reviewId) {
        return jdbc.sql("SELECT * FROM fixture_reviews WHERE review_id=?")
                .param(reviewId).query(FixtureReviewRepository::review).optional();
    }

    public Optional<FixtureReview> lockByIdForUpdate(BigInteger reviewId) {
        return jdbc.sql("SELECT * FROM fixture_reviews WHERE review_id=? FOR UPDATE")
                .param(reviewId).query(FixtureReviewRepository::review).optional();
    }

    private static FixtureReview review(ResultSet row, int index) throws SQLException {
        var state = row.getString("state");
        var operator = row.getBigDecimal("operator_member_id");
        var resolution = "OPEN".equals(state) ? null : new FixtureReview.Resolution(
                FixtureReview.Decision.valueOf(state),
                operator == null ? null : new MemberId(operator.toBigIntegerExact()),
                row.getString("reason"), row.getString("resolution"),
                TrackingRepository.instant(row, "decided_at_utc"));
        var round = new RoundKey(new FixtureId(row.getBigDecimal("fixture_id").toBigIntegerExact()), row.getLong("round_no"));
        return new FixtureReview(row.getBigDecimal("review_id").toBigIntegerExact(), round,
                FixtureReview.Kind.valueOf(row.getString("review_kind")), row.getLong("evidence_version"),
                row.getString("candidate"), TrackingRepository.instant(row, "opened_at_utc"), resolution);
    }

    public boolean isStatPal(RoundKey round) {
        return jdbc.sql("SELECT 1 FROM fixtures WHERE fixture_id=? AND origin='STATPAL'")
                .param(round.fixtureId().value())
                .query(Integer.class)
                .optional()
                .isPresent();
    }

    /** 호출자가 리뷰를 잠그고 버전을 확인한 거래에서 영수증을 기록한다. */
    public void saveRecheck(ReviewCommand command, ReviewResult.Recheck receipt, Instant now) {
        int changed =
                jdbc.sql(CLOSE_WITH_HOLD_TIMING + """
                v.state='RECHECK_REQUESTED',v.operator_member_id=?,v.reason=?,
                  v.resolution=JSON_OBJECT('scheduledAt',?),v.decided_at_utc=?
                WHERE v.review_id=? AND v.state='OPEN' AND v.evidence_version=?
                """)
                        .params(
                                command.operator().value(),
                                command.reason().strip(),
                                receipt.scheduledAt().toString(),
                                TrackingRepository.utc(now),
                                receipt.reviewId(),
                                command.expectedVersion())
                        .update();
        if (changed != 1) throw new IllegalStateException("잠긴 리뷰의 상태 또는 근거 버전이 변경됐습니다");
    }

    /** 경기·회차를 잠근 자동 전이에서 보류 근거와 기산점을 함께 보존한다. */
    void autoCloseResult(RoundKey round, String reason, String evidenceJson, Instant now) {
        jdbc.sql(CLOSE_WITH_HOLD_TIMING + """
                v.state='AUTO_CLOSED',v.reason=?,v.resolution=CAST(? AS JSON),v.decided_at_utc=?
                WHERE v.open_fixture_id=? AND v.round_no=? AND v.review_kind='RESULT'
                """).params(reason, evidenceJson, TrackingRepository.utc(now), round.fixtureId().value(), round.roundNo())
                .update();
    }

    public FixtureReview open(RoundKey round, FixtureReview.Kind kind, String candidateJson, Instant writerNow) {
        var fixture = round.fixtureId();
        var existing = lockOpenForUpdate(fixture).orElse(null);
        if (existing != null) {
            if (existing.round().equals(round) && existing.kind() == kind) {
                return updateEvidence(existing.reviewId(), existing.evidenceVersion(), candidateJson).recorded();
            }
            if (existing.kind() != FixtureReview.Kind.RESULT || kind != FixtureReview.Kind.IDENTITY) {
                throw new IllegalStateException("현재 경기의 열린 리뷰와 새 리뷰가 충돌합니다");
            }
            close(existing.reviewId(), existing.evidenceVersion(),
                    new FixtureReview.Resolution(FixtureReview.Decision.AUTO_CLOSED, null, "대진 식별 재검토",
                            candidateJson, writerNow));
        }
        jdbc.sql("""
                INSERT INTO fixture_reviews(fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(?,?,?,CAST(? AS JSON),?)
                """).params(fixture.value(), round.roundNo(), kind.name(), candidateJson, TrackingRepository.utc(writerNow)).update();
        return lockOpenForUpdate(fixture).orElseThrow();
    }

    public DecisionWrite<FixtureReview> updateEvidence(BigInteger reviewId, long expectedVersion, String candidateJson) {
        var before = lockByIdForUpdate(reviewId).orElseThrow();
        if (before.resolution() != null || before.evidenceVersion() != expectedVersion) {
            return new DecisionWrite<>(DecisionWrite.Status.CONFLICT, before);
        }
        int changed = jdbc.sql("""
                UPDATE fixture_reviews SET candidate=CAST(? AS JSON),evidence_version=evidence_version+1
                WHERE review_id=? AND candidate<>CAST(? AS JSON)
                """).params(candidateJson, reviewId, candidateJson).update();
        return changed == 0 ? new DecisionWrite<>(DecisionWrite.Status.ALREADY_SAME, before)
                : new DecisionWrite<>(DecisionWrite.Status.APPLIED, lockByIdForUpdate(reviewId).orElseThrow());
    }

    public DecisionWrite<FixtureReview> close(BigInteger reviewId, long expectedVersion, FixtureReview.Resolution resolution) {
        var before = lockByIdForUpdate(reviewId).orElseThrow();
        if (before.evidenceVersion() != expectedVersion) return new DecisionWrite<>(DecisionWrite.Status.CONFLICT, before);
        if (before.resolution() != null) {
            var old = before.resolution();
            boolean same = old.decision() == resolution.decision() && Objects.equals(old.operator(), resolution.operator())
                    && old.reason().equals(resolution.reason());
            return new DecisionWrite<>(same ? DecisionWrite.Status.ALREADY_SAME : DecisionWrite.Status.CONFLICT, before);
        }
        int changed = jdbc.sql(CLOSE_WITH_HOLD_TIMING + """
                v.state=?,v.operator_member_id=?,v.reason=?,v.resolution=CAST(? AS JSON),v.decided_at_utc=?
                WHERE v.review_id=? AND v.state='OPEN' AND v.evidence_version=?
                """).params(resolution.decision().name(), resolution.operator() == null ? null : resolution.operator().value(),
                        resolution.reason(), resolution.receiptJson(), TrackingRepository.utc(resolution.decidedAt()),
                        reviewId, expectedVersion).update();
        if (changed != 1) throw new IllegalStateException("잠긴 리뷰의 종결을 저장할 수 없습니다");
        return new DecisionWrite<>(DecisionWrite.Status.APPLIED, lockByIdForUpdate(reviewId).orElseThrow());
    }
}
