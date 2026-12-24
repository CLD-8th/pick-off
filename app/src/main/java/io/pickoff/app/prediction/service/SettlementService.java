package io.pickoff.app.prediction.service;

import static io.pickoff.app.common.db.DatabaseRole.Kind.WORKER;
import static io.pickoff.app.prediction.SettlementOutcome.Disposition.ALREADY_SETTLED;
import static io.pickoff.app.prediction.SettlementOutcome.Disposition.APPLIED;
import static io.pickoff.app.prediction.SettlementOutcome.Disposition.NOT_FOUND;
import static io.pickoff.app.prediction.SettlementOutcome.Disposition.NOT_READY;

import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.MarketPrices.Basis;
import io.pickoff.app.match.MarketPrices.SelectionRule;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.match.service.MatchGate.SettlementRound;
import io.pickoff.app.points.service.WalletService;
import io.pickoff.app.points.service.WalletService.ReturnPosting;
import io.pickoff.app.prediction.PredictionStatus;
import io.pickoff.app.prediction.SettlementCandidate;
import io.pickoff.app.prediction.SettlementCandidate.Position;
import io.pickoff.app.prediction.SettlementOutcome;
import io.pickoff.app.prediction.repository.PredictionRepository;
import io.pickoff.app.prediction.repository.PredictionRepository.LockedPrediction;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.List;

@DatabaseRole(WORKER)
@Service
public class SettlementService {
    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);
    private static final BigInteger POINT_LIMIT = BigInteger.TEN.pow(38);
    private static final BigDecimal ODDS_LIMIT = BigDecimal.TEN.pow(10);

    private final MatchGate gate;
    private final WalletService wallets;
    private final PredictionRepository predictions;

    public SettlementService(MatchGate gate, WalletService wallets, PredictionRepository predictions) {
        this.gate = gate;
        this.wallets = wallets;
        this.predictions = predictions;
    }

    public List<SettlementCandidate> findCandidates(@Nullable RoundKey round, @Nullable Position after,
                                                    @Min(1) @Max(100) int limit) {
        return predictions.findCandidates(round, after, limit);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SettlementOutcome settleOne(SettlementCandidate candidate) {
        var round = gate.lockRoundForSettlement(candidate.round()).orElse(null);
        if (round == null || !round.round().key().equals(candidate.round())) {
            return new SettlementOutcome(NOT_FOUND, null, null);
        }
        var wallet = wallets.lockWallet(candidate.memberId());
        var pick = predictions.lockByIdForUpdate(candidate.predictionId()).orElse(null);
        if (pick == null || !pick.candidate().equals(candidate)) {
            return new SettlementOutcome(NOT_FOUND, null, null);
        }
        if (pick.status() != PredictionStatus.OPEN) return alreadySettled(pick);

        var decision = round.round().decision();
        if (decision == null) return new SettlementOutcome(NOT_READY, PredictionStatus.OPEN, null);
        var payout = decision.reason() == RoundState.Reason.NORMAL
                ? normalPayout(round, pick)
                : new Payout(PredictionStatus.VOID, pick.stakePoints());
        if (payout.points().compareTo(POINT_LIMIT) >= 0) throw failure(candidate, "지급액이 DECIMAL(38,0) 범위를 초과했습니다");
        if (wallet.balance().add(payout.points()).compareTo(POINT_LIMIT) >= 0) {
            throw failure(candidate, "지급 뒤 잔액이 DECIMAL(38,0) 범위를 초과했습니다");
        }

        if (!predictions.finishIfOpen(candidate.predictionId(), payout.status(), payout.points())) {
            var stored = predictions.lockByIdForUpdate(candidate.predictionId()).orElse(null);
            if (stored == null || !stored.candidate().equals(candidate) || stored.status() == PredictionStatus.OPEN) {
                throw failure(candidate, "잠근 예측의 종료를 확인할 수 없습니다");
            }
            return alreadySettled(stored);
        }
        if (payout.points().signum() > 0) {
            wallets.creditReturn(new ReturnPosting(candidate.memberId(), candidate.predictionId(), payout.points()));
        }
        return new SettlementOutcome(APPLIED, payout.status(), payout.points());
    }

    private static Payout normalPayout(SettlementRound round, LockedPrediction pick) {
        var candidate = pick.candidate();
        var snapshot = round.round().snapshot();
        if (!(round.fixtureResult() instanceof FixtureResult.Final result) || snapshot == null
                || !snapshot.round().equals(candidate.round())) {
            throw failure(candidate, "확정 결과 또는 대상 회차의 봉인본이 없습니다");
        }
        var prices = snapshot.prices();
        boolean overtime = prices.basis() == Basis.INCLUDING_OVERTIME;
        if (prices.basis() != Basis.REGULATION && (!overtime || prices.rule() != SelectionRule.TWO_WAY
                || pick.side() == Side.DRAW))
            throw failure(candidate, "봉인된 승부 기준과 예측 선택지가 일치하지 않습니다");
        var quote = prices.lastQuote();
        if (quote == null) throw failure(candidate, "대상 회차의 봉인 배당이 없습니다");
        BigDecimal odds = switch (pick.side()) {
            case HOME -> quote.home();
            case DRAW -> quote.draw();
            case AWAY -> quote.away();
        };
        if (odds == null || odds.compareTo(BigDecimal.ONE) < 0 || odds.compareTo(ODDS_LIMIT) >= 0
                || odds.stripTrailingZeros().scale() > 6) {
            throw failure(candidate, "대상 회차의 봉인 배당이 DECIMAL(16,6) 범위를 벗어났습니다");
        }
        if (overtime && result.winner() == Side.DRAW) return new Payout(PredictionStatus.VOID, pick.stakePoints());
        if (pick.side() != result.winner()) return new Payout(PredictionStatus.LOST, BigInteger.ZERO);
        var points = new BigDecimal(pick.stakePoints()).multiply(odds).setScale(0, RoundingMode.FLOOR).toBigIntegerExact();
        return new Payout(PredictionStatus.WON, points);
    }

    private static SettlementOutcome alreadySettled(LockedPrediction pick) {
        return new SettlementOutcome(ALREADY_SETTLED, pick.status(), pick.settledPoints());
    }

    private static IllegalStateException failure(SettlementCandidate candidate, String reason) {
        log.warn("예측 정산 실패 predictionId={} reason={}", candidate.predictionId().value(), reason);
        return new IllegalStateException(reason);
    }

    private record Payout(PredictionStatus status, BigInteger points) {}
}
