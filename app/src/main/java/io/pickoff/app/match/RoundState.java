package io.pickoff.app.match;

import io.pickoff.app.match.ResultEvidence.Candidate;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 요청한 회차의 접수·정산 근거. 최초 킥오프가 미정일 수 있고 결과 보류와 후보도 독립적이다. */
public record RoundState(
        RoundKey key,
        @Nullable Instant baseKickoffAt,
        @Nullable Instant opensAt,
        @Nullable Instant postponedSince,
        @Nullable RoundSnapshot snapshot,
        @Nullable Candidate candidate,
        @Nullable ResultHold resultHold,
        @Nullable Decision decision
) {
    public record Decision(Reason reason, Instant decidedAt) {}

    public enum Reason { NORMAL, CANCELLED, REPLACED, POSTPONED_OVER_24H, POSTPONEMENT_TIMEOUT, RESULT_TIMEOUT }

    /** since는 같은 미해결 건의 최초 DB 시각. 점수 충돌 뒤 재조회 예약이 유효해진 UTC 경계도 함께 읽는다. */
    public record ResultHold(HoldReason reason, Instant since, @Nullable Instant operatorRecheckNotBefore) {}

    public enum HoldReason {
        AWAITING_CONFIRMATION, MISSING_SCORE, SCORE_CONFLICT, MISSING_MATCH, FEED_DELAY, INTERRUPTED, MANUAL_RESULT_UNVERIFIED
    }
}
