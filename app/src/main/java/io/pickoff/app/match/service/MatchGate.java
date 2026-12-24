package io.pickoff.app.match.service;

import io.pickoff.app.match.FixtureMarket;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import java.time.Instant;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MatchGate {
    private final MatchRepository matches;
    private final RoundRepository rounds;

    public MatchGate(MatchRepository matches, RoundRepository rounds) {
        this.matches = matches;
        this.rounds = rounds;
    }

    public MarketState state(FixtureMarket market, RoundState currentRound, boolean earlierRefundsOpen,
                             Instant writerNow) {
        return state(market, currentRound.opensAt(), currentRound.snapshot() != null || currentRound.decision() != null,
                earlierRefundsOpen, writerNow);
    }

    MarketState state(FixtureMarket market, @Nullable Instant opensAt, boolean roundClosed,
                      boolean earlierRefundsOpen, Instant writerNow) {
        if (roundClosed || market.closedAt() != null
                || market.startedObservedAt() != null || market.fixtureResult() != null
                || market.phase() == Phase.LIVE || market.phase() == Phase.FINISHED || market.phase() == Phase.CANCELLED
                || (market.closesAt() != null && !writerNow.isBefore(market.closesAt()))) {
            return MarketState.CLOSED;
        }
        if (market.blockReason() != null || market.phase() != Phase.SCHEDULED || earlierRefundsOpen) {
            return MarketState.ON_HOLD;
        }
        if (!market.identityResolved() || market.kickoffAt() == null || market.closesAt() == null
                || opensAt == null || writerNow.isBefore(opensAt)) {
            return MarketState.WAITING;
        }
        var prices = market.prices();
        if (prices.availability() == MarketPrices.Availability.SUSPENDED) {
            return prices.rule() == MarketPrices.SelectionRule.TWO_WAY && prices.lastQuote() == null
                    ? MarketState.WAITING : MarketState.SUSPENDED;
        }

        var quote = prices.lastQuote();
        return prices.availability() == MarketPrices.Availability.OPEN && quote != null
                && (prices.rule() == MarketPrices.SelectionRule.TWO_WAY || quote.draw() != null)
                ? MarketState.OPEN : MarketState.WAITING;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<LockedRound> lockRequestedRound(RoundKey requested) {
        return matches.lockFixtureAndMarketForShare(requested.fixtureId()).map(market -> {
            var round = rounds.lockForShare(requested).orElse(null);
            if (round == null && market.currentRound().equals(requested)) {
                throw new IllegalStateException("현재 회차 행이 없습니다");
            }
            return new LockedRound(requested, market, round);
        });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public NewAdmission checkNewPrediction(LockedRound locked) {
        var current = locked.currentMarket().currentRound();
        if (!current.equals(locked.requested())) return new NewAdmission.RoundChanged(current);
        var round = locked.requestedRound();
        if (round == null) throw new IllegalStateException("현재 회차 행이 없습니다");

        boolean earlierRefundsOpen = rounds.hasEarlierOpenPredictions(current);
        // 이 SQL은 호출자의 지갑 잠금과 기존 접수 조회를 마친 뒤 실행된다.
        Instant checkedAt = matches.readWriterTime();
        return new NewAdmission.Current(state(locked.currentMarket(), round, earlierRefundsOpen, checkedAt), checkedAt);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<SettlementRound> lockRoundForSettlement(RoundKey requested) {
        return lockRequestedRound(requested).flatMap(locked ->
                Optional.ofNullable(locked.requestedRound())
                        .map(round -> new SettlementRound(round, locked.currentMarket().fixtureResult())));
    }

    public record LockedRound(RoundKey requested, FixtureMarket currentMarket, @Nullable RoundState requestedRound) {}
    public record SettlementRound(RoundState round, @Nullable FixtureResult fixtureResult) {}

    public sealed interface NewAdmission {
        record Current(MarketState state, Instant checkedAt) implements NewAdmission {}
        record RoundChanged(RoundKey current) implements NewAdmission {}
    }
}
