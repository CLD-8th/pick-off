package io.pickoff.app.prediction;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.match.RoundKey;

/** 건별 지급 거래 전에 읽어 잠글 경기·회차·지갑·예측을 결정한다. */
public record SettlementCandidate(RoundKey round, PredictionId predictionId, MemberId memberId) {
    public record Position(FixtureId fixtureId, PredictionId predictionId) {}
}
