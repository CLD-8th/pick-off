package io.pickoff.app.runtime.worker;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Component
@Profile("!contract")
public final class WorkerSchedule implements SmartLifecycle, ApplicationListener<ContextClosedEvent> {
    private static final Logger log = LoggerFactory.getLogger(WorkerSchedule.class);
    private static final Duration BACKLOG_REFRESH_OFFSET = Duration.ofSeconds(5);
    private final FeedWorker feed;
    private final SettlementWorker settlements;
    private final WorkerExecutors executors;
    private final WorkerMetrics metrics;
    private final TeamEmblemWorker emblems;
    private final @Nullable BigMatchDispatch bigMatches;
    private final Clock clock;
    private final ApplicationContext context;
    private final Duration shutdownTimeout;
    private volatile boolean running;
    // 마지막 수집 슬롯과 다음 지표 조회 시각은 일정 스레드 한 개가 관리한다.
    private @Nullable Instant lastSlot;
    private Instant nextBacklogRefresh = Instant.MIN;

    public WorkerSchedule(FeedWorker feed, SettlementWorker settlements, WorkerExecutors executors,
                          WorkerMetrics metrics, Clock clock, ApplicationContext context,
                          @Value("${spring.lifecycle.timeout-per-shutdown-phase:20s}") Duration shutdownTimeout,
                          @Nullable BigMatchDispatch bigMatches, TeamEmblemWorker emblems) {
        this.emblems = emblems;
        this.bigMatches = bigMatches;
        this.feed = feed;
        this.settlements = settlements;
        this.executors = executors;
        this.metrics = metrics;
        this.clock = clock;
        this.context = context;
        this.shutdownTimeout = shutdownTimeout;
    }

    @Override
    public void start() {
        running = true;
        executors.start(this::tick);
    }

    void tick() {
        if (!executors.accepting()) return;
        executors.submitLookup(WorkerExecutors.Lookup.TEAM_EMBLEMS, emblems::runOne);
        if (bigMatches != null) executors.submitLookup(WorkerExecutors.Lookup.BIG_MATCH_SCHEDULE, bigMatches::runOne);
        Instant now = clock.instant();
        Instant slot = liveSlot(now);
        Instant previous = lastSlot;
        if (previous != null && slot.isBefore(previous)) return;
        lastSlot = slot;

        if (previous == null) {
            runIfReady("미정산 복구", () -> settlements.recover(SettlementWorker.Trigger.STARTUP));
            runIfReady("수집 복구", () -> feed.recover(now));
            nextBacklogRefresh = nextMinuteBacklogRefresh(now);
            runIfReady("정산 대기 지표", metrics::requestRefresh);
            return;
        }
        if (Math.floorDiv(slot.getEpochSecond(), 300) != Math.floorDiv(previous.getEpochSecond(), 300)) {
            runIfReady("미정산 복구", () -> settlements.recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN));
            runIfReady("보류 기한 조회", feed::checkDueHolds);
            // 일정 스레드가 늦게 깨어나도 밀린 지표 조회를 복구 작업과 같은 시점에 제출하지 않는다.
            Instant afterRecovery = now.plus(BACKLOG_REFRESH_OFFSET);
            if (nextBacklogRefresh.isBefore(afterRecovery)) nextBacklogRefresh = afterRecovery;
        }
        runIfReady("수집 슬롯", () -> feed.tick(slot));
        if (!now.isBefore(nextBacklogRefresh)) {
            nextBacklogRefresh = nextMinuteBacklogRefresh(now);
            runIfReady("정산 대기 지표", metrics::requestRefresh);
        }
    }

    private static Instant nextMinuteBacklogRefresh(Instant now) {
        return now.truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES).plus(BACKLOG_REFRESH_OFFSET);
    }

    static Instant liveSlot(Instant now) {
        return io.pickoff.app.common.time.CollectionSlot.at(now);
    }

    private void runIfReady(String operation, Runnable action) {
        if (!executors.accepting()) return;
        try {
            action.run();
        } catch (RuntimeException failure) {
            log.warn("{} 실패 ({})", operation, failure.getClass().getSimpleName());
        }
    }

    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        if (event.getApplicationContext() == context) executors.stopAccepting();
    }

    @Override
    public void stop() {
        executors.stopAccepting();
        executors.awaitTermination(shutdownTimeout);
        running = false;
    }

    @Override
    public void stop(Runnable callback) {
        executors.stopAccepting();
        Thread.ofVirtual().name("worker-shutdown").start(() -> {
            try {
                stop();
            } finally {
                callback.run();
            }
        });
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
