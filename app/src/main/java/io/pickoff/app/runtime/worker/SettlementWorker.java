package io.pickoff.app.runtime.worker;

import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.match.RoundDecided;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.prediction.SettlementCandidate;
import io.pickoff.app.prediction.SettlementCandidate.Position;
import io.pickoff.app.prediction.service.SettlementService;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class SettlementWorker {
    private static final int PAGE_SIZE = 100;
    private static final List<Duration> CANDIDATE_RETRY_DELAYS =
            List.of(Duration.ofMillis(200), Duration.ofMillis(400), Duration.ofMillis(800));
    private static final Logger log = LoggerFactory.getLogger(SettlementWorker.class);
    private final SettlementService settlements;
    private final WorkerExecutors executors;
    private boolean busy;
    private boolean scanPending;
    private @Nullable RoundKey pendingRound;

    public SettlementWorker(SettlementService settlements, WorkerExecutors executors) {
        this.settlements = settlements;
        this.executors = executors;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRoundDecided(RoundDecided event) {
        afterRoundDecision(event.round());
    }

    public void afterRoundDecision(RoundKey round) {
        submit(round);
    }

    public void recover(Trigger trigger) {
        submit(null);
    }

    // 대기 중인 전체 순회는 그 전에 커밋한 회차도 포함한다. 넘치는 개별 알림은 다음 순회에서 복구한다.
    synchronized boolean submit(@Nullable RoundKey round) {
        if (!executors.accepting()) return false;
        if (!busy) {
            busy = executors.submitSettlement(() -> drain(round));
            return busy;
        }
        if (round == null) {
            scanPending = true;
            pendingRound = null;
        } else if (!scanPending) {
            if (pendingRound != null && !pendingRound.equals(round)) return false;
            pendingRound = round;
        }
        return true;
    }

    private void drain(@Nullable RoundKey round) {
        while (true) {
            try {
                scan(round);
            } catch (RuntimeException failure) {
                log.warn("미정산 후보 조회 실패 ({})", failure.getClass().getSimpleName());
            }
            synchronized (this) {
                if (!executors.accepting() || (!scanPending && pendingRound == null)) {
                    busy = false;
                    scanPending = false;
                    pendingRound = null;
                    return;
                }
                round = pendingRound;
                scanPending = false;
                pendingRound = null;
            }
        }
    }

    private void scan(@Nullable RoundKey round) {
        Position after = null;
        while (executors.accepting()) {
            var candidates = findCandidates(round, after);
            if (candidates.isEmpty()) return;
            var last = candidates.getLast();
            var next = new Position(last.round().fixtureId(), last.predictionId());
            if (next.equals(after)) throw new IllegalStateException("정산 후보 조회 위치가 전진하지 않았습니다.");
            for (var candidate : candidates) {
                if (!executors.accepting()) return;
                try {
                    settlements.settleOne(candidate);
                } catch (RuntimeException failure) {
                    log.warn("예측 {} 정산 실패 ({})", candidate.predictionId().value(), failure.getClass().getSimpleName());
                }
            }
            if (candidates.size() < PAGE_SIZE) return;
            after = next;
        }
    }

    private List<SettlementCandidate> findCandidates(@Nullable RoundKey round, @Nullable Position after) {
        for (int attempt = 0; executors.accepting() && !Thread.currentThread().isInterrupted(); attempt++) {
            try {
                return settlements.findCandidates(round, after, PAGE_SIZE);
            } catch (DatabaseBusyException failure) {
                // 연결 경합이 발생한 후보 조회만 같은 위치에서 다시 읽는다.
                if (attempt == CANDIDATE_RETRY_DELAYS.size()) throw failure;
                try {
                    Thread.sleep(CANDIDATE_RETRY_DELAYS.get(attempt));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return List.of();
                }
            }
        }
        return List.of();
    }

    public enum Trigger { STARTUP, TAKEOVER, FIVE_MINUTE_SCAN }
}
