package io.pickoff.app.match;

import io.pickoff.app.common.id.MemberId;
import java.math.BigInteger;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 경기당 하나인 열린 리뷰와 그 근거 버전. 종결 후에도 원본 근거와 영수증을 보존한다. */
public record FixtureReview(BigInteger reviewId, RoundKey round, Kind kind, long evidenceVersion,
                            String candidateJson, Instant openedAt, @Nullable Resolution resolution) {
    public enum Kind { IDENTITY, RESULT }
    public enum Decision { KEEP_ORIGINAL, SPLIT, REPLACED, RECHECK_REQUESTED, REFUNDED, AUTO_CLOSED, MANUAL_CLOSED }

    public record Resolution(Decision decision, @Nullable MemberId operator, String reason,
                             String receiptJson, Instant decidedAt) {}
}
