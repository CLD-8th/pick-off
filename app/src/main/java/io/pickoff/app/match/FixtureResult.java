package io.pickoff.app.match;

import java.time.Instant;

/** 실제 경기당 한 번 확정하는 결과. 증거 부족이나 장기 연기로 인한 포인트 환불은 RoundState.Decision에 둔다. */
public sealed interface FixtureResult {
    record Final(ResultEvidence.Score score, MarketPrices.Side winner, Instant decidedAt) implements FixtureResult {}

    record Voided(VoidReason reason, Instant decidedAt) implements FixtureResult {}

    enum VoidReason { CANCELLED, REPLACED }
}
