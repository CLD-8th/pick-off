package io.pickoff.app.match;

import io.pickoff.app.match.ObservedFixture.Identity;
import java.time.Instant;
import java.time.LocalDate;
import org.jspecify.annotations.Nullable;

/** 접수 판단에 필요한 경기·현재 시장의 writer 조회값. 현재 회차는 요청 회차와 다를 수 있다. */
public record FixtureMarket(
        RoundKey currentRound,
        Origin origin,
        @Nullable Identity identity,
        boolean identityResolved,
        @Nullable LocalDate sourceDate,
        ObservedFixture.Phase phase,
        Instant scheduleObservedAt,
        @Nullable Instant phaseObservedAt,
        @Nullable Instant kickoffAt,
        @Nullable Instant closesAt,
        @Nullable Instant startedObservedAt,
        @Nullable Instant closedAt,
        @Nullable FixtureResult fixtureResult,
        @Nullable BlockReason blockReason,
        MarketPrices prices
) {
    public enum Origin { STATPAL, MANUAL }

    public enum BlockReason { IDENTITY, CANCEL_CANDIDATE, UNKNOWN_STATUS, FEED_CONFLICT }
}
