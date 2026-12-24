package io.pickoff.app.prediction.dto;

import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.prediction.PredictionStatus;
import java.math.BigInteger;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 접수한 회차의 봉인 배당·판정과 회원에게 실제 반환된 금액을 표시한다. */
public record PredictionReceipt(
        String predictionId, String fixtureId, @Nullable String homeTeamName, @Nullable String awayTeamName,
        long roundNo, SettlementStage settlementStage,
        @Nullable String holdReason, @Nullable Instant nextCheckAt, @Nullable Instant refundEligibleAt,
        Side side, BigInteger stakePoints, PredictionStatus status, @Nullable String appliedOdds,
        @Nullable RoundResult result, @Nullable String settledPoints, Instant placedAt, @Nullable Instant settledAt
) {
    public enum SettlementStage { AWAITING_MATCH, VERIFYING_RESULT, ON_HOLD, PAYOUT_PENDING, SETTLED }

    public record RoundResult(Decision decision, RoundState.Reason reason, @Nullable Side winner,
                              @Nullable Integer scoreHome, @Nullable Integer scoreAway, Instant decidedAt) {}
    public enum Decision { FINAL, VOID }
}
