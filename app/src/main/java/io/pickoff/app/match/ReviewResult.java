package io.pickoff.app.match;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.RoundState.Decision;
import java.math.BigInteger;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 리뷰에 저장하는 최초 판정·예약. 재전송 때도 같은 키·시각을 사용한다. */
public final class ReviewResult {
    private ReviewResult() {}

    public enum Step { IDLE, DUE, WAIT_HOUR, DUE_RECHECK, REVIEW }
    public record Identity(BigInteger reviewId, RoundKey round, ReviewCommand.IdentityAction action, long evidenceVersion,
                           @Nullable FixtureId splitFixtureId, Step nextStep, @Nullable Decision decision) {}
    public record Recheck(BigInteger reviewId, RoundKey round, FixtureReview.Decision state, long evidenceVersion,
                          Instant scheduledAt) {}
    public record Refund(BigInteger reviewId, RoundKey round, RoundState.Decision decision) {}
}
